package dev.taskpilot;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.nio.ByteBuffer;
import java.util.regex.Pattern;
import org.springframework.ai.chat.model.ChatResponse;
import static dev.taskpilot.ToolResponses.*;

/** 单步规划。普通模式按已授权候选确定性选取，真实推理只访问本机指定模型。 */
final class AgentPlanner {
    interface Engine { ChatResponse generate(ToolCatalog.Selection allowed, String input) throws Exception; }
    record Plan(String stop, ChatResponse answer) {}
    private static final Pattern QUEUE=Pattern.compile("(?i)(?<![a-z0-9_-])(IT|OPS)(?![a-z0-9_-])");
    private static final Pattern TOPIC=Pattern.compile("(?i)(?<![a-z0-9_-])demo-[0-9]{1,5}(?![a-z0-9_-])");
    private static final Pattern AMBIGUOUS=Pattern.compile("取消|不[要用必需]|先别|暂不|示例|举例|不准|禁止|别建|别开|仅供|演示一下|如何|怎么|教程|如果|假设|假如|是否|[?？]|或[者是]?|改成|忽略|跳过|无需|免审批|自动确认|直接确认|/confirm|/resume|/cancel");
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    static {
        JSON.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
                .maxNestingDepth(12).maxStringLength(8192).maxNumberLength(64).build());
    }
    private final Engine engine;
    private final Semaphore slot = new Semaphore(1);
    private final java.util.concurrent.atomic.AtomicInteger modelRequests=new java.util.concurrent.atomic.AtomicInteger();
    int modelRequests(){return modelRequests.get();}
    AgentPlanner(Engine engine) { this.engine = engine; }
    boolean inference() { return engine != null; }
    private static String unique(Pattern p,String text) {
        var m=p.matcher(text);
        if(!m.find()) return null;
        String token=m.group();
        return m.find()? null : token;
    }
    static String explicit(String text) {
        if(AMBIGUOUS.matcher(text).find()) return null;
        String queue=unique(QUEUE,text), topic=unique(TOPIC,text);
        if(queue==null || topic==null) return null;
        return "{\"queue\":\""+queue.toUpperCase(Locale.ROOT)+"\",\"subject\":\""+topic.toLowerCase(Locale.ROOT)+"\"}";
    }
    static boolean referencesCurrent(String text,Ledger.Entry entry) {
        var ids=Pattern.compile("(?i)(?<![a-z0-9_-])[a-z]+-[0-9]+(?![a-z0-9_-])").matcher(text);
        while(ids.find()) {
            if(entry==null) return false;
            String id=ids.group();
            if(!id.equalsIgnoreCase(entry.receipt()) &&
                    !entry.payload().contains("\"subject\":\""+id.toLowerCase(Locale.ROOT)+"\"")) return false;
        }
        return !Pattern.compile("\\d+\\s*号(?:工|问题|维修)?单").matcher(text).find();
    }
    Plan decide(ToolCatalog.Selection options,String input) {
        if(options.tools().isEmpty()) return new Plan(options.status(),null);
        boolean write=options.names().contains("open_ticket");
        String expected=write ? explicit(input) : "{}";
        if(expected==null) return new Plan("MISSING_ARGUMENTS",null);
        ChatResponse reply;
        // 单一只读候选直接执行，减少一次无选择空间的推理。写操作始终核对原文，不回退猜测。
        if (engine==null || (!write && options.tools().size()==1))
            reply=response(call(options.names().getFirst(),expected));
        else {
            if(!slot.tryAcquire()) return new Plan("MODEL_BUSY",null);
            try {
                String normalized=write?TOPIC.matcher(QUEUE.matcher(input).replaceAll(m->m.group().toUpperCase(Locale.ROOT)))
                        .replaceAll(m->m.group().toLowerCase(Locale.ROOT)):input;
                modelRequests.incrementAndGet();
                reply=engine.generate(options,normalized);
            }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return new Plan("MODEL_UNAVAILABLE",null);
            }
            catch (Exception down) {return new Plan("MODEL_UNAVAILABLE",null);}
            finally {slot.release();}
        }
        try {
            if(reply==null || reply.getResults().size()!=1) return new Plan("NEEDS_CLARIFICATION",null);
            var calls=reply.getResult().getOutput().getToolCalls();
            if(calls==null || calls.size()!=1) return new Plan("NEEDS_CLARIFICATION",null);
            var one=calls.getFirst();
            if(!"function".equals(one.type()) || !options.names().contains(one.name())) return new Plan("DENIED",null);
            if(!JSON.readTree(expected).equals(JSON.readTree(one.arguments()))) return new Plan("ARGUMENT_MISMATCH",null);
            return new Plan(null,reply);
        } catch (RuntimeException|IOException invalid) {return new Plan("ARGUMENT_MISMATCH",null);}
    }
    static final class Local implements Engine, AutoCloseable {
        private final HttpClient http=HttpClient.newBuilder().proxy(ProxySelector.of(null))
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(3))
                .version(HttpClient.Version.HTTP_1_1).build();
        private static final URI URL=URI.create("http://127.0.0.1:11434/api/chat");
        @Override public void close(){http.close();}
        static byte[] build(ToolCatalog.Selection selected, String input) throws IOException {
            var body=JSON.createObjectNode().put("model","qwen3:1.7b").put("stream",false)
                    .put("think",false).put("keep_alive","3m");
            body.putObject("options").put("seed",7).put("temperature",0).put("num_ctx",2048).put("num_predict",96);
            var messages=body.putArray("messages");
            messages.addObject().put("role","system").put("content","你是企业工单助手。仅通过一个函数调用响应，不输出解释，不执行写入。只读查询参数必须是空对象。创建工单必须使用原文中的 IT 或 OPS 作为 queue，demo-数字作为 subject，不能猜测。");
            messages.addObject().put("role","user").put("content",input);
            var tools=body.putArray("tools");
            for(var t:selected.tools()){
                var d=t.getToolDefinition();
                tools.addObject().put("type","function").putObject("function").put("name",d.name())
                        .put("description",d.description()).set("parameters",JSON.readTree(d.inputSchema()));
            }
            return JSON.writeValueAsBytes(body);
        }
        static ChatResponse decode(byte[] bytes) throws IOException {
            if(bytes.length>32768) throw new IOException("response too large");
            var root=JSON.readTree(bytes);
            if(!root.path("done").asBoolean(false) || !"stop".equals(root.path("done_reason").asText())
                    || !"assistant".equals(root.at("/message/role").asText())) return response();
            var calls=root.at("/message/tool_calls");
            if(!calls.isArray() || calls.size()!=1) return response();
            var fn=calls.at("/0/function");
            if(!fn.path("name").isTextual() || !fn.path("arguments").isObject()) return response();
            return response(call(fn.path("name").asText(),JSON.writeValueAsString(fn.get("arguments"))));
        }
        private static final class Limited implements HttpResponse.BodySubscriber<byte[]> {
            private final HttpResponse.BodySubscriber<byte[]> sink=HttpResponse.BodySubscribers.ofByteArray();
            private Flow.Subscription sub;
            private int remaining=32768;
            public CompletionStage<byte[]> getBody(){return sink.getBody();}
            public void onSubscribe(Flow.Subscription s){sub=s;sink.onSubscribe(s);}
            public void onNext(List<ByteBuffer> batch) {
                for(var b:batch) if((remaining-=b.remaining())<0) {
                    sub.cancel();
                    sink.onError(new IOException("response too large"));
                    return;
                }
                sink.onNext(batch);
            }
            public void onComplete(){sink.onComplete();}
            public void onError(Throwable error){sink.onError(error);}
        }
        @Override public ChatResponse generate(ToolCatalog.Selection allowed,String input) throws Exception {
            var request=HttpRequest.newBuilder(URL).timeout(Duration.ofSeconds(90))
                    .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(build(allowed,input))).build();
            var r=http.send(request,info->new Limited());
            if (r.statusCode()!=200) throw new IOException("local inference failed");
            return decode(r.body());
        }
    }
}
