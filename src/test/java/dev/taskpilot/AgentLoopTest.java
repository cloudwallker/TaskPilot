package dev.taskpilot;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static dev.taskpilot.AgentLoop.*;
import static dev.taskpilot.KnowledgeIndex.*;

public final class AgentLoopTest {
    static int checks;
    static void check(boolean condition) {
        if (!condition) throw new AssertionError("agent loop check " + (checks+1));
        checks++;
    }
    static void reject(Runnable operation) {
        try { operation.run(); throw new AssertionError("invalid input accepted"); }
        catch (IllegalArgumentException expected) { checks++; }
    }
    static AgentTools csv(String text) {
        return AgentTools.standard(new KnowledgeIndex(List.of(new Document("D4","usage.csv",text))));
    }
    static void csvDistribution() {
        var hours=csv("hours\n12\n19\n5").execute("table_stats","D4|hours");
        check(hours.text().contains("中位数 12，P90 19，不同数值 3 个"));
        var repeated=csv("n\n-1.0\n-1\n2.50\n2.5").execute("table_stats","D4|n");
        check(repeated.text().contains("中位数 0.75，P90 2.5，不同数值 2 个"));
        var tail=csv("n\n900\n1\n3\n5\n7\n9\n2\n4\n6\n8").execute("table_stats","D4|n");
        check(tail.text().contains("中位数 5.5，P90 9，不同数值 10 个"));
        var precise=csv("n\n0\n0.000000000001").execute("table_stats","D4|n");
        check(precise.text().contains("中位数 0.0000000000005"));
        check(csv("n\n-8").execute("table_stats","D4|n").text()
                .contains("中位数 -8，P90 -8，不同数值 1 个"));
    }
    static void csvRecords() {
        var tools=csv("\ufeff\"hours\",note\r\n12.5,\"first, \"\"quoted\"\"\r\n\r\nlast\"\r\n\r\n-2.5,other");
        var result=tools.execute("table_stats","D4|hours");
        check(result.text().contains("共 2 行，合计 10.0，平均 5，最小 -2.5，最大 12.5"));
        check(result.sources().getFirst().ref().equals("D4.1"));
        check(csv("name,hours\r\"a\rb\",2\rtest,\"4\"\r").execute("table_stats","D4|hours")
                .text().contains("共 2 行，合计 6，平均 3"));
        var broken=csv("hours,note\n\n1,\"part\ntwo\"\nno,invalid");
        try {
            broken.execute("table_stats","D4|hours");
            throw new AssertionError("invalid number accepted");
        } catch(IllegalArgumentException e) { check(e.getMessage().contains("第 5 行")); }
        for(String bad:List.of("1,\"unclosed\n2,last", "1,\"closed\"extra", "1,he\"llo", "1,too,many", "1", "\"\",note"))
            reject(() -> csv("hours,note\n"+bad).execute("table_stats","D4|hours"));
        reject(() -> csv("hours,hours\n1,2").execute("table_stats","D4|hours"));
        reject(() -> csv("hours\n\n  ").execute("table_stats","D4|hours"));
    }
    public static void main(String[] args) throws Exception {
        var docs = List.of(new Document("D1","测试算力","离线编译每小时 7.5 元。"),
                           new Document("D2","季度计划","自动化测试运行 12 小时。"),
                           new Document("D3","收支","team,amount\nA,27.5\nB,75\nC,0.1"));
        var index = new KnowledgeIndex(docs);
        check(index.search("离线编译 价格").getFirst().ref().equals("D1.1"));
        check(index.search("无关信息 XXZY").isEmpty());
        check(index.read("D2.1").text().contains("12 小时"));
        check(index.search("D3").getFirst().ref().equals("D3.1"));
        check(index.search("D3 的 amount 数据").getFirst().ref().equals("D3.1"));
        check(index.search("D88000").isEmpty());
        var source=new Source("D8.1","运力","上月运量为 110 吨。本月运量是 50 吨。下月将下降 30%。单价是每吨 9 元。");
        var point=new Step(1,"search_docs","运力",source.quote(),true,1,List.of(source));
        var current=OllamaAgent.observation(point,"请算本月运费");
        check(current.contains("50 吨") && current.contains("9 元") && !current.contains("30%") && !current.contains("110 吨"));
        check(OllamaAgent.observation(point,"比较本月和下月").equals(source.quote()));
        check(OllamaAgent.observation(point,"概述运力资料").equals(source.quote()));
        check(OllamaAgent.observation(point,"请算上月费用").contains("110 吨"));
        check(OllamaAgent.observation(point,"请算下月的预计运量").contains("30%"));
        reject(() -> index.read("../D1"));
        check(DecimalFormula.calculate("(5.25 - 3) * 12 / 3").equals("9"));
        check(DecimalFormula.calculate("-0.1 + 0.2").equals("0.1"));
        for (var q : List.of("2/0", "1--", "3;99", "1 2", "(".repeat(50)+"1"+")".repeat(50)))
            reject(() -> DecimalFormula.calculate(q));
        var tools = AgentTools.standard(index);
        var steps = new ArrayList<Step>();
        var calls = new AtomicInteger();
        var model = (Model) frame -> {
            check(frame.history().size()==1 && frame.history().getFirst().question().equals("以前的问题"));
            return switch (calls.getAndIncrement()) {
                case 0 -> new Decision("search_docs","离线编译",12,3);
                case 1 -> {
                    check(frame.steps().getLast().output().contains("7.5"));
                    yield new Decision("read_doc","D2.1",4,2);
                }
                case 2 -> {
                    check(frame.steps().getLast().output().contains("12 小时"));
                    yield new Decision("calculate","7.5 * 12",6,3);
                }
                case 3 -> {
                    check(frame.steps().getLast().output().equals("90"));
                    yield new Decision("answer","费用为 90 元 [D1.1] [D2.1]",10,7);
                }
                default -> throw new AssertionError();
            };
        };
        var r = new AgentLoop(model, tools).run("根据材料算费用",List.of(new Exchange("以前的问题","以前的答复")),steps::add);
        check(r.status().equals("DONE") && r.answer().contains("90"));
        check(r.modelCalls()==4 && r.inputTokens()==32 && r.outputTokens()==15);
        check(steps.size()==3 && steps.getFirst().sources().getFirst().title().equals("测试算力"));
        check(r.steps().equals(steps));
        reject(() -> tools.execute("shell","anything"));
        reject(() -> tools.execute("current_time","/something"));
        check(tools.execute("table_stats","D3|amount").text().contains("102.6"));
        reject(() -> tools.execute("table_stats","D3|missing"));
        csvRecords();
        csvDistribution();
        var fakeSource = new AgentLoop(f -> new Decision("answer","数据 [D66.5]",1,1), tools);
        check(!fakeSource.run("数据",List.of(),s -> {}).status().equals("DONE"));
        var follow = new AgentLoop(f -> new Decision("answer","继续沿用 [D1.1]",2,2), tools);
        var previous = new Exchange("此前费用","费用 90 元 [D1.1]",List.of(index.read("D1.1")));
        check(follow.run("继续",List.of(previous),s -> {}).references().getFirst().equals(index.read("D1.1")));
        check(follow.run("继续",List.of(new Exchange("D1","错误回答 [D1.1]")),s -> {}).status().equals("UNGROUNDED"));
        check(follow.run("继续",List.of(),s -> {}).status().equals("UNGROUNDED"));
        var repeated = new AgentLoop(f -> new Decision("calculate","1+2",1,1), tools);
        var loop = repeated.run("重复",List.of(),s -> {});
        check(loop.status().equals("REPEATED") && loop.steps().stream().filter(Step::ok).count()==1);
        var capped = new AgentLoop(f -> new Decision("calculate",f.steps().size()+"+2",1,1), tools);
        var cappedRun = capped.run("无限循环",List.of(),s -> {});
        check(cappedRun.status().equals("LIMIT") && cappedRun.steps().size()==AgentLoop.MAX_STEPS);
        var repaired = new AgentLoop(f -> f.steps().isEmpty() ? new Decision("calculate","1/0",1,1)
            : new Decision("answer","不能除以零",1,1), tools).run("除法",List.of(),s -> {});
        check(!repaired.steps().getFirst().ok() && repaired.answer().contains("零"));
        var installed = new AgentTools.Tool("text_length","字符计数",s -> AgentTools.Value.plain(
            Integer.toString(s.codePointCount(0,s.length()))));
        var custom = tools.with(installed);
        check(custom.execute("text_length","工程🙂").text().equals("3"));
        reject(() -> custom.with(installed));
        reject(() -> tools.execute("text_length","工程"));
        var offline = new AgentLoop(null,tools).run("计算 (150-12)*0.8",List.of(),s -> {});
        check(offline.answer().contains("110.4") && offline.modelCalls()==0);
        System.out.println("PASS  "+checks+" 项多步规划、来源校验、数值、工具扩展和停止条件断言");
    }
}
