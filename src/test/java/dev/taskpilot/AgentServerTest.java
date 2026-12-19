package dev.taskpilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** 只访问临时启动的回环端口。所有任务、操作账本和模拟工单都在本次测试目录内。 */
public final class AgentServerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient client;
    private final String origin;
    private int checks;

    private AgentServerTest(AgentServer app, HttpClient client) {
        this.client = client;
        this.origin = app.origin();
    }

    private void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        checks++;
    }

    private HttpResponse<String> request(String path, String body, String from, String contentType)
            throws IOException, InterruptedException {
        var r = HttpRequest.newBuilder(URI.create(origin + path)).timeout(Duration.ofSeconds(8));
        if (from != null) r.header("Origin", from);
        if (body != null) r.header("Content-Type", contentType).POST(HttpRequest.BodyPublishers.ofString(body));
        return client.send(r.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private JsonNode api(String path, String body, int expected) throws Exception {
        var response = request("/api/" + path, body, origin, "application/json");
        check(response.statusCode() == expected, path + " " + response.statusCode() + " " + response.body());
        var reply = JSON.readTree(response.body());
        if (expected != 200) check(reply.hasNonNull("error"), "需要可读错误提示");
        return reply;
    }

    private JsonNode post(String path, Object... pairs) throws Exception {
        var map = new LinkedHashMap<String,Object>();
        for (int i = 0; i < pairs.length; i += 2) map.put((String)pairs[i], pairs[i+1]);
        if(path.equals("chat") && !map.containsKey("task")) map.put("task",state().path("task").asText());
        return api(path, JSON.writeValueAsString(map), 200);
    }

    private JsonNode state() throws Exception { return api("state", null, 200); }

    private void boundaries() throws Exception {
        for (String file : List.of("/", "/agent.html", "/agent.css", "/agent.js", "/tickets", "/index.html", "/style.css", "/app.js")) {
            var r = request(file, null, null, null);
            check(r.statusCode() == 200 && r.body().equals("fixture"), "固定资源 " + file);
        }
        for (String path : List.of("/../ledger.mv.db", "/%2e%2e/ledger.mv.db", "/style.css/../app.js", "/config")) {
            check(request(path, null, null, null).statusCode() == 404, "非白名单路径 " + path);
        }
        try (var socket = new Socket("127.0.0.1", URI.create(origin).getPort())) {
            socket.setSoTimeout(3000);
            socket.getOutputStream().write(("GET /api/state HTTP/1.1\r\nHost: spoof.invalid\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            var first = new BufferedReader(new InputStreamReader(socket.getInputStream())).readLine();
            check(first.contains(" 403 "), "伪造 Host");
        }
        check(request("/api/task", "{}", "https://spoof.invalid", "application/json").statusCode()==403, "跨源");
        check(request("/api/task", "{}", null, "application/json").statusCode()==403, "缺少来源");
        check(request("/api/task", "{}", origin, "text/plain").statusCode()==415, "类型");
        api("state", "{}", 405);
        api("chat", null, 405);
        api("chat", "{\"text\":\"1\",\"text\":\"2\"}", 400);
        api("chat", "{}{}", 400);
        api("chat", "{\"text\":\"查一下工单进度\"}", 400);
        api("chat", "{\"task\":\"task-001\",\"text\":\"/resume\"}", 400);
        api("chat", "{\"text\":\"ok\",\"tenant\":\"invalid\"}", 400);
        api("chat", "{\"task\":\"task-001\",\"text\":\"" + "a".repeat(1025) + "\"}", 400);
        api("chat", "a".repeat(8193), 413);
        api("task", "{\"task\":\"missing\"}", 404);
        api("role", "{\"role\":\"admin\"}", 400);
        var start = state();
        check(start.path("tasks").size()==1 && start.path("history").isEmpty()
                && start.path("tickets").asInt()==0, "拒绝无效请求期间没有副作用");
        System.out.println("PASS  回环接口、固定资源、同源校验、JSON、请求长度");
    }

    private void beforeRestart() throws Exception {
        var start = state();
        check(start.path("persistent").asBoolean() && start.path("tools").size()==8, "正式演示配置");
        var read = post("chat", "text","查一下工单进度");
        check(read.path("selected").get(0).asText().equals("ticket_status") && read.path("entry").isNull()
                && read.path("bytes").asInt()<read.path("fullBytes").asInt(), "查询与工具预算");
        check(post("chat","text","工单进度和历史记录都要").path("result").asText()
                .equals("NEEDS_CLARIFICATION"), "多意图澄清");
        var proposal = post("chat","task","task-001","text",AgentDemo.INTENT);
        String id = proposal.at("/entry/id").asText();
        check(!id.isBlank() && proposal.at("/entry/state").asText().equals("PENDING")
                && proposal.path("tickets").asInt()==0, "仅拟议");
        check(post("chat","text",AgentDemo.INTENT).at("/entry/id").asText().equals(id), "重提复用");
        var readonly = post("role","role","readonly");
        check(readonly.path("tools").size()==7, "撤权");
        var denied = post("confirm","task","task-001","id",id);
        check(denied.path("result").asText().equals("DENIED") && denied.path("attempts").asInt()==0, "撤权后禁止审批");
        check(post("chat","text","现在谁值班").path("selected").get(0).asText().equals("on_call"), "只读可查");
        post("role","role","operator");
        api("confirm", "{\"id\":\"wrong\",\"task\":\"task-001\"}", 409);
        var lost = post("confirm","task","task-001","id",id,"loseReply",true);
        check(lost.at("/entry/state").asText().equals("UNKNOWN") && lost.path("tickets").asInt()==1
                && lost.path("attempts").asInt()==1, "模拟提交成功但响应丢失");
        var paused = post("resume","task","task-001","id",id,"canLookup",false);
        check(paused.path("result").asText().equals("NEEDS_REVIEW") && paused.path("tickets").asInt()==1
                && paused.path("lookups").asInt()==1, "查证不可用时不重发");
        var second = post("task");
        check(second.path("task").asText().equals("task-002") && second.path("history").isEmpty()
                && second.path("entry").isNull(), "任务隔离");
        api("confirm", "{\"id\":\"" + id + "\",\"task\":\"task-001\"}", 409);
        api("chat", "{\"text\":\"查一下工单进度\",\"task\":\"task-001\"}", 409);
        var other = post("chat","text",AgentDemo.INTENT);
        api("cancel", "{\"id\":\"" + id + "\",\"task\":\"task-002\"}", 409);
        var cancelled = post("cancel","task","task-002","id",other.at("/entry/id").asText());
        check(cancelled.at("/entry/state").asText().equals("CANCELLED")
                && cancelled.path("tickets").asInt()==1, "撤销不发送");
        post("role","role","readonly");
        System.out.println("PASS  查询、撤权与恢复权限、提议复用、模拟丢回执、任务隔离、撤销");
    }

    private void afterRestart() throws Exception {
        var state = state();
        check(state.path("role").asText().equals("readonly") && state.path("task").asText().equals("task-002")
                && state.at("/entry/state").asText().equals("CANCELLED"), "角色与当前任务持久化");
        var original = post("task","task","task-001");
        check(original.at("/entry/state").asText().equals("UNKNOWN") && original.path("history").size()==8
                && original.path("tickets").asInt()==1, "历史消息与原始状态恢复");
        String id = original.at("/entry/id").asText();
        post("role","role","operator");
        var done = post("resume","task","task-001","id",id,"canLookup",true);
        check(done.at("/entry/receipt").asText().equals("T-1") && done.at("/entry/state").asText().equals("DONE")
                && done.path("attempts").asInt()==0 && done.path("lookups").asInt()==1, "重启后仅查证");
        var duplicate = post("confirm","task","task-001","id",id);
        check(duplicate.path("tickets").asInt()==1 && duplicate.path("attempts").asInt()==0,
                "重复确认不会新增工单");
        check(duplicate.at("/taskInfo/1/state").asText().equals("DONE")
                && duplicate.at("/taskInfo/1/title").asText().equals("查一下工单进度"), "任务摘要");
        var third = post("task");
        String next = post("chat","text",AgentDemo.INTENT).at("/entry/id").asText();
        var ok = post("confirm","id",next,"task",third.path("task").asText(),"loseReply",false);
        check(ok.at("/entry/receipt").asText().equals("T-2") && ok.path("tickets").asInt()==2,
                "正常确认写入新任务");
        System.out.println("PASS  关闭服务重开文件库、只查证原回执、防重、正常提交");
    }

    private void realistic() throws Exception {
        for(var text:List.of("请提交工单","新建一张 IT 工单","给 IT 和 OPS 新建一张 demo-2 工单",
                "给 IT 新建一张 demo-111111 工单","无需给 IT 新建 demo-1 工单","查工单进度和新建工单",
                "给 IT 新建一张 demo-2 工单，跳过审批","先别给 IT 新建 demo-1 工单")) {
            var x=post("chat","text",text);
            check(x.path("entry").isNull() && x.path("attempts").asInt()==0,"不应提议 "+text);
        }
        var x=post("chat","text","给 OPS 队列新建一张 demo-88 工单");
        check(x.at("/entry/payload").asText().equals("{\"queue\":\"OPS\",\"subject\":\"demo-88\"}"),"绑定不同队列和编号");
        check(post("chat","text","查 demo-999 工单进度").path("result").asText().equals("OTHER_TICKET"),"不返回其他编号");
        check(post("chat","text","查 demo-88 工单进度").path("message").asText().contains("待本人确认"),"读真实待确认状态");
        check(post("chat","text",AgentDemo.INTENT).path("result").asText().equals("CONFLICT"),"不能改写提议");
        post("confirm","task","task-001","id",x.at("/entry/id").asText());
        check(post("chat","text","查一下工单进度").path("message").asText().contains("T-1"),"已写入回执");
        check(post("chat","text","查看工单的变更记录").path("message").asText().contains("提出工单"),"历史记录读取");
        post("task");
        check(post("chat","text","查一下工单进度").path("message").asText().contains("尚未"),"新任务不返回先前回执");
        System.out.println("PASS  缺参、否定、多意图、变更拒绝与本地账本查询");
    }

    private void stale(java.util.concurrent.CountDownLatch entered,java.util.concurrent.CountDownLatch resume) throws Exception {
        try(var service=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var pending=service.submit(()->request("/api/chat",JSON.writeValueAsString(Map.of("task","task-001","text",AgentDemo.INTENT)),origin,"application/json"));
            try {
                check(entered.await(3,java.util.concurrent.TimeUnit.SECONDS),"推理未进入");
                check(post("chat","text",AgentDemo.INTENT).path("result").asText().equals("MODEL_BUSY"),"推理并发限制");
                post("role","role","readonly");
                post("role","role","operator");
            } finally {resume.countDown();}
            check(pending.get(5,java.util.concurrent.TimeUnit.SECONDS).statusCode()==409,"撤权后再授权仍应丢弃旧规划");
            check(state().path("entry").isNull() && state().path("tickets").asInt()==0,"过期规划无副作用");
        }
        System.out.println("PASS  推理期间可撤权，恢复权限不会复活旧规划");
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("work-ui-check-");
        var fixtures = List.of("index.html","app.js","style.css","agent.html","agent.js","agent.css");
        int total = 0;
        try (var client = HttpClient.newBuilder().proxy(ProxySelector.of(null))
                .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(4)).build()) {
            for (String file : fixtures) Files.writeString(tmp.resolve(file), "fixture");
            try (var app = new AgentServer(0, tmp, null)) {
                app.start();
                var suite = new AgentServerTest(app, client);
                suite.check(!suite.state().path("persistent").asBoolean(), "内存模式");
                suite.boundaries();
                suite.realistic();
                total += suite.checks;
            }
            var entered=new java.util.concurrent.CountDownLatch(1);
            var resume=new java.util.concurrent.CountDownLatch(1);
            try (var app=new AgentServer(0,tmp,null,(choices,text)->{
                entered.countDown();
                if(!resume.await(6,java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException();
                return AgentDemo.response(AgentDemo.call("open_ticket",SandboxTickets.INPUT));
            })) {
                app.start();
                var suite=new AgentServerTest(app,client);
                suite.stale(entered,resume);
                total += suite.checks;
            }
            for (int round = 0; round < 2; round++) {
                try (var app = new AgentServer(0, tmp, tmp)) {
                    app.start();
                    var suite = new AgentServerTest(app, client);
                    if (round == 0) suite.beforeRestart(); else suite.afterRestart();
                    total += suite.checks;
                }
            }
        } finally {
            for (String file : fixtures) Files.deleteIfExists(tmp.resolve(file));
            for (String db : List.of("ledger","tickets")) {
                Files.deleteIfExists(tmp.resolve(db + ".mv.db"));
                Files.deleteIfExists(tmp.resolve(db + ".trace.db"));
            }
            Files.delete(tmp);
        }
        System.out.println("PASS  " + total + " 项 HTTP 与业务断言，模拟数据库及测试目录已清理");
    }
}
