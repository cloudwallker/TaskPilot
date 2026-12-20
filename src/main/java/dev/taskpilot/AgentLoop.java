package dev.taskpilot;

import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import static dev.taskpilot.KnowledgeIndex.Source;

/** Iterative policy: decide, execute one host tool, then let the model inspect its observation. */
public final class AgentLoop {
    public static final int MAX_STEPS=6;
    static final long BUDGET_MILLIS=Duration.ofSeconds(120).toMillis();
    private static final long BUDGET_NANOS=Duration.ofMillis(BUDGET_MILLIS).toNanos();
    private static final Pattern REF=Pattern.compile("\\[(D[0-9]+(?:\\.[0-9]+)?)\\]");
    private static final Pattern FORMULA=Pattern.compile("(?i)^(?:计算|算一下|帮我算|算|calculate|calc)?[\\s:：]*([+\\-*/%()\\d\\s.×÷]+)[=？?]?$");
    public record Exchange(String question, String answer,List<Source> references) {
        public Exchange(String question,String answer) { this(question,answer,List.of()); }
        public Exchange { references=List.copyOf(references); }
    }
    public record Decision(String action,String input,int inputTokens,int outputTokens) {}
    public record Step(int number,String tool,String input,String output,boolean ok,long elapsedMs,List<Source> sources) {
        public Step { sources=List.copyOf(sources); }
    }
    public record Frame(String question,List<Exchange> history,Map<String,String> tools,List<Step> steps,
                        String feedback,long remainingMs) {}
    public record Result(String status,String answer,List<Step> steps,int modelCalls,
                         int inputTokens,int outputTokens,long elapsedMs,List<Source> references,
                         int corrections,int duplicates) {
        Result withStatus(String phase,String message) {
            return new Result(phase,message,steps,modelCalls,inputTokens,outputTokens,elapsedMs,
                    references,corrections,duplicates);
        }
        public Result { steps=List.copyOf(steps); references=references==null?List.of():List.copyOf(references); }
        public Result(String status,String answer,List<Step> steps,int modelCalls,int inputTokens,int outputTokens,long elapsedMs,List<Source> references) {
            this(status,answer,steps,modelCalls,inputTokens,outputTokens,elapsedMs,references,0,0);
        }
        public Result(String status,String answer,List<Step> steps,int modelCalls,int inputTokens,int outputTokens,long elapsedMs) {
            this(status,answer,steps,modelCalls,inputTokens,outputTokens,elapsedMs,List.of());
        }
    }
    @FunctionalInterface public interface Model {
        Decision next(Frame frame) throws IOException, InterruptedException;
    }
    private final Model model;
    private final AgentTools tools;
    public AgentLoop(Model model,AgentTools tools) {
        this.model=model;
        this.tools=Objects.requireNonNull(tools);
    }
    private static final class Progress {
        final long start;
        final List<Step> steps=new ArrayList<>();
        int calls,promptTokens,replyTokens,corrections,duplicates;
        Progress(Result saved) {
            start=System.nanoTime()-saved.elapsedMs()*1_000_000L;
            steps.addAll(saved.steps());
            calls=saved.modelCalls();
            promptTokens=saved.inputTokens();
            replyTokens=saved.outputTokens();
            corrections=saved.corrections();
            duplicates=saved.duplicates();
        }
        Result finish(String status,String text) {
            return new Result(status,text,steps,calls,promptTokens,replyTokens,millis(start),List.of(),corrections,duplicates);
        }
    }
    private static long millis(long start) { return (System.nanoTime()-start)/1_000_000L; }
    private static void interrupted() throws InterruptedException {
        if(Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }

    public Result run(String question,List<Exchange> prior,Consumer<Step> events) throws InterruptedException {
        return continueFrom(question,prior,new Result("QUEUED","",List.of(),0,0,0,0),
                snapshot->events.accept(snapshot.steps().getLast()));
    }

    // A checkpoint is taken only after a read-only tool completes. A model call in flight
    // at a crash has no durable receipt. Resuming explicitly may repeat that model call.
    Result continueFrom(String question,List<Exchange> prior,Result saved,Consumer<Result> checkpoint)
            throws InterruptedException {
        if(question==null || question.isBlank() || question.length()>2048)
            throw new IllegalArgumentException("问题限 1 到 2048 个字符");
        var progress=new Progress(saved);
        var seen=new HashSet<Decision>();
        for(Step step:saved.steps()) seen.add(toolKey(step.tool(),step.input()));
        var history=List.copyOf(prior.subList(Math.max(0,prior.size()-4),prior.size()));
        String feedback="";
        while(progress.steps.size()<MAX_STEPS) {
            interrupted();
            long left=BUDGET_NANOS-(System.nanoTime()-progress.start);
            if(left<=0) return progress.finish("TIMEOUT","执行时间已到，已保留本轮工具记录。");
            var frame=new Frame(question,history,tools.descriptions(),List.copyOf(progress.steps),feedback,left/1_000_000L);
            Decision choice;
            if(model==null) choice=offline(frame);
            else {
                progress.calls++;
                try { choice=model.next(frame); }
                catch (java.net.http.HttpTimeoutException e) {return progress.finish("TIMEOUT","本机模型响应超时。");}
                catch (IOException e) {return progress.finish("MODEL_UNAVAILABLE","模型未返回有效结果。请检查本机 Ollama 服务、模型名称和格式支持。");}
            }
            interrupted();
            if(System.nanoTime()-progress.start>=BUDGET_NANOS)
                return progress.finish("TIMEOUT","本轮时间预算耗尽。");
            if(choice==null || choice.action()==null || choice.input()==null || choice.input().length()>5000)
                return progress.finish("INVALID","模型输出的动作无效。");
            progress.promptTokens+=Math.max(0,choice.inputTokens());
            progress.replyTokens+=Math.max(0,choice.outputTokens());
            String action=choice.action().strip(),input=choice.input().strip();
            feedback="";
            if(action.equals("answer")) {
                String reason=validate(input,frame);
                if(reason.isEmpty()) {
                    var citations=verifiedSources(frame).values().stream()
                            .filter(s->input.contains("["+s.ref()+"]")).toList();
                    return new Result("DONE",input,progress.steps,progress.calls,progress.promptTokens,
                            progress.replyTokens,millis(progress.start),citations,progress.corrections,progress.duplicates);
                }
                if(++progress.corrections>1 || model==null) return progress.finish("UNGROUNDED","未能验证回答中的来源。可展开工具记录查看已查到的材料。");
                feedback=reason;
                continue;
            }
            if(!seen.add(toolKey(action,input))) {
                if (++progress.duplicates>1) return progress.finish("REPEATED","检测到重复调用，已停止。请补充条件后再试。");
                feedback="该动作已完成，不会重复执行。请使用上一步的返回值，选择另一个工具或输出最终答案。";
                continue;
            }
            var start=System.nanoTime();
            Step step;
            try {
                var value=tools.execute(action,input);
                step=new Step(progress.steps.size()+1,action,input,value.text(),true,millis(start),value.sources());
            } catch(IllegalArgumentException e) {
                step=new Step(progress.steps.size()+1,action,input,e.getMessage(),false,millis(start),List.of());
            }
            progress.steps.add(step);
            checkpoint.accept(progress.finish("RUNNING",""));
        }
        return progress.finish("LIMIT","已达到 "+MAX_STEPS+" 步工具预算。请缩小任务范围。");
    }

    private static Decision toolKey(String tool,String input) {
        return new Decision(tool,input.replaceAll("\\s+"," "),0,0);
    }

    private static Map<String,Source> verifiedSources(Frame f) {
        var sources=new LinkedHashMap<String,Source>();
        // A prior answer's text alone never grants a reference. Require the original passage.
        for(var old:f.history()) for(var src:old.references())
            if(old.answer().contains("["+src.ref()+"]"))sources.put(src.ref(),src);
        for(var step:f.steps()) if(step.ok()) for(var src:step.sources())sources.put(src.ref(),src);
        return sources;
    }
    private static String validate(String answer,Frame frame) {
        if(answer.isBlank()) return "请给出非空的最终答复。";
        var refs=frame.steps().stream().flatMap(s->s.sources().stream()).map(Source::ref).collect(Collectors.toSet());
        var verified=verifiedSources(frame);
        var match=REF.matcher(answer);
        boolean cited=false;
        while(match.find()) {
            if(!verified.containsKey(match.group(1))) return "引用无效，只能使用已查证的 [D编号.段号]。请重新检索或改正。";
            if(refs.contains(match.group(1))) cited=true;
        }
        if(!refs.isEmpty() && !cited) return "上次回答漏掉了编号，请在答复末尾逐个写上适用的资料来源，例如 "
                +refs.stream().sorted().map(r->"["+r+"]").collect(Collectors.joining(" "))+"。不要重复调用工具。";
        return "";
    }

    private static Decision offline(Frame f) {
        if(!f.steps().isEmpty()) {
            Step last=f.steps().getLast();
            return new Decision("answer",last.ok()?last.output():"参数错误。"+last.output(),0,0);
        }
        String q=f.question().strip();
        var match=FORMULA.matcher(q);
        if(match.matches() && match.group(1).matches("(?s).*\\d.*"))
            return new Decision("calculate",match.group(1),0,0);
        if(q.matches("列出(所有)?资料|资料列表|有哪些资料[？?]?")) return new Decision("list_docs","",0,0);
        if(q.matches("(?i)^D[0-9]+\\|[^|]+$")) return new Decision("table_stats","D"+q.substring(1),0,0);
        if(q.startsWith("时间 ")) return new Decision("current_time",q.substring(3),0,0);
        return new Decision("search_docs",q,0,0);
    }
}
