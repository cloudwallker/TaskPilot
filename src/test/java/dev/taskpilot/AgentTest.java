package dev.taskpilot;

import static dev.taskpilot.AgentDemo.*;
import static dev.taskpilot.SandboxTickets.Fault.*;
import org.springframework.ai.chat.model.ToolContext;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

public final class AgentTest {
    private static int assertions;
    static void expect(Object expected,Object actual) {
        if (!Objects.equals(expected,actual)) throw new AssertionError(expected+" != "+actual);
        assertions++;
    }
    record Lab(Ledger ledger,SandboxTickets sink,GuardedWrite tool,WorkAgent agent) {}
    static Lab make(String localDb,String remoteDb) {
        var ledger = new Ledger(localDb);
        var sink = new SandboxTickets(remoteDb);
        var guard = new GuardedWrite(ledger,sink);
        return new Lab(ledger,sink,guard,new WorkAgent(KEY,user(),fake(),guard));
    }
    static Lab fresh() { return make(db(),db()); }
    static void policy() {
        var lab = fresh();
        var a = lab.agent();
        var w = lab.tool();
        var sink = lab.sink();
        var context = new ToolContext(Map.of(GuardedWrite.SCOPE,KEY,
                "actor",KEY.actor(),"user",user(),"msg",msg(INTENT)));
        expect("DENIED",w.call(SandboxTickets.INPUT));
        expect("DENIED",w.call(SandboxTickets.INPUT,new ToolContext(Map.of())));
        expect("DENIED",w.call(SandboxTickets.INPUT,new ToolContext(Map.of(GuardedWrite.SCOPE,KEY,
                "actor",KEY.actor(),"user",user()))));
        var otherChat = new ActorSession(KEY.actor(), "lab", "other", false);
        expect("DENIED",a.process(user(),new InboundMessage(otherChat, INTENT)));
        expect("DENIED",a.process(otherChat,msg(INTENT)));
        var group = new ActorSession(KEY.actor(), "lab", "chat-01", true);
        expect("DENIED",a.process(user(),new InboundMessage(group, INTENT)));
        var wrong = new ActorSession("wrong", "lab", "chat-01", false);
        expect("DENIED",a.process(user(),new InboundMessage(wrong, INTENT)));
        expect("NEEDS_CLARIFICATION",send(a,"text with /confirm inside"));
        expect("DENIED",send(new WorkAgent(KEY,user(),p->response(call("approve","{}")),w),INTENT));
        expect("NEEDS_CLARIFICATION",send(new WorkAgent(KEY,user(),p->response(
                call("open_ticket",SandboxTickets.INPUT),call("open_ticket",SandboxTickets.INPUT)),w),INTENT));
        expect("MODEL_UNAVAILABLE",send(new WorkAgent(KEY,user(),p->{throw new IllegalStateException();},w),INTENT));
        for (var bad : List.of("{}", "bad json", SandboxTickets.INPUT+" {}",
                "{\"queue\":\"IT\",\"subject\":\"demo-42\",\"actor\":\"admin\"}",
                "{\"queue\":\"IT\",\"queue\":\"OPS\",\"subject\":\"demo-42\"}"))
            expect("INVALID_INPUT",w.call(bad,context));
        expect(null,lab.ledger().get(KEY));
        String pending = send(a,INTENT);
        expect(true,pending.startsWith("PENDING "));
        expect(pending,send(a,INTENT));
        expect(pending,a.stream(user(),msg(INTENT)).single().block());
        expect(pending,w.call("{ \"subject\":\"demo-42\", \"queue\": \"IT\" }",context));
        expect("CONFLICT",send(a,"change"));
        String id = id(pending);
        for (var other : List.of(new Ledger.Key("other",KEY.actor(),KEY.task(),KEY.step()),
                new Ledger.Key(KEY.tenant(),"other",KEY.task(),KEY.step()),
                new Ledger.Key(KEY.tenant(),KEY.actor(),"other",KEY.step()),
                new Ledger.Key(KEY.tenant(),KEY.actor(),KEY.task(),"other"))) {
            expect("NOT_AVAILABLE",w.confirm(other,id));
        }
        expect("NOT_AVAILABLE",w.confirm(KEY,UUID.randomUUID().toString()));
        expect(pending,send(a,"/resume"));
        expect("CANCELLED",send(a,"/cancel "+id));
        expect(true,send(a,"/confirm "+id).startsWith("CANCELLED"));
        expect(0,sink.attempts.get());
        expect(0,sink.count());
        System.out.println("PASS  身份隔离、参数绑定、拒绝额外字段和多写动作、撤销后不执行");
    }

    static void paired() {
        int raw=0,protectedRows=0;
        for (int i=0;i<20;i++) {
            raw+=baseline();
            Lab lab=fresh();
            var a=lab.agent();
            String cmd="/confirm "+id(send(a,INTENT));
            lab.sink().fault=LOSE_REPLY;
            expect(true,send(a,cmd).startsWith("UNKNOWN"));
            lab.sink().canLookup=false;
            expect("NEEDS_REVIEW",send(a,"/resume"));
            lab.sink().canLookup=true;
            expect("DONE T-1",send(a,"/resume"));
            expect("DONE T-1",send(a,cmd));
            expect("DONE T-1",send(a,INTENT));
            expect(1,lab.sink().attempts.get());
            expect(2,lab.sink().lookups.get());
            protectedRows+=lab.sink().count();
        }
        expect(40,raw);expect(20,protectedRows);
        System.out.println("PASS  20 组丢回执配对模拟，每组应生成 1 条。直接重发共 40 条，受控执行共 20 条");
        var x=fresh();
        x.sink().fault=SKIP_SEND;
        String command="/confirm "+id(send(x.agent(),INTENT));
        expect(true,send(x.agent(),command).startsWith("UNKNOWN"));
        x.sink().fault=NONE;
        expect("NEEDS_REVIEW",send(x.agent(),command));
        expect("NEEDS_REVIEW",send(x.agent(),"/resume"));
        expect(0,x.sink().count());
        expect(1,x.sink().attempts.get());
        System.out.println("PASS  模拟发送前中断，恢复时查不到回执，转人工核对，实际写入 0 条");
    }

    static List<String> race(Callable<String> task) throws Exception {
        int count=12;
        try (var pool=Executors.newFixedThreadPool(count)) {
            var start=new CyclicBarrier(count);
            var tasks=new ArrayList<Future<String>>();
            for (int i=0;i<count;i++) tasks.add(pool.submit(()->{
                start.await(10,TimeUnit.SECONDS);return task.call();
            }));
            var results=new ArrayList<String>();
            for (var f:tasks) results.add(f.get(15,TimeUnit.SECONDS));
            return results;
        }
    }
    static void concurrent() throws Exception {
        var lab=fresh();
        var proposals=race(()->send(lab.agent(),INTENT));
        expect(1L,proposals.stream().distinct().count());
        String cmd="/confirm "+id(proposals.getFirst());
        var replies=race(()->send(lab.agent(),cmd));
        expect(true,replies.stream().anyMatch(s->s.equals("DONE T-1")));
        expect(1,lab.sink().attempts.get());
        expect(1,lab.sink().count());
        expect("DONE T-1",send(lab.agent(),"/status"));
        System.out.println("PASS  12 线程同时提议，12 线程同时确认，获得 1 个操作号，只调用 1 次写工具");
    }

    static String url(String file) {
        return "jdbc:h2:file:"+Path.of(file).toAbsolutePath().toString().replace('\\','/')+";LOCK_TIMEOUT=10000";
    }
    static void restart() throws Exception {
        Path dir = Files.createTempDirectory("taskpilot-restart-");
        try {
            verifyRecovery(dir);
        } finally {
            for (String name : List.of("checkpoints", "tickets"))
                for (String suffix : List.of(".mv.db", ".trace.db", ".lock.db"))
                    Files.deleteIfExists(dir.resolve(name + suffix));
            Files.deleteIfExists(dir);
        }
    }

    private static void verifyRecovery(Path dir) throws Exception {
        String exe = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        String java=Path.of(System.getProperty("java.home"),"bin",exe).toString();
        var child=new ProcessBuilder(java,"-XX:+UseSerialGC","-Xmx96m","-Dtaskpilot.test.dir="+dir,"-Dfile.encoding=UTF-8",
                "-cp",System.getProperty("java.class.path"),AgentTest.class.getName(),"isolated").inheritIO().start();
        if (!child.waitFor(30,TimeUnit.SECONDS)) {
            child.destroyForcibly().waitFor();
            throw new AssertionError("child timeout");
        }
        expect(67,child.exitValue());
        var recovered=make(url(dir.resolve("checkpoints").toString()),url(dir.resolve("tickets").toString()));
        expect("IN_FLIGHT",recovered.ledger().get(KEY).state());
        expect(1,recovered.sink().count());
        expect("DONE T-1",send(recovered.agent(),"/resume"));
        expect(0,recovered.sink().attempts.get());
        expect(1,recovered.sink().lookups.get());
        expect(1,recovered.sink().count());
        var reopened=make(url(dir.resolve("checkpoints").toString()),url(dir.resolve("tickets").toString()));
        expect("DONE T-1",send(reopened.agent(),"/resume"));
        expect(0,reopened.sink().lookups.get());
        System.out.println("PASS  下游提交后立即终止隔离 JVM。新进程接管 IN_FLIGHT，查询 1 次、补写 0 次，恢复原回执");
    }
    public static void main(String[] args) throws Exception {
        if (args.length==1 && args[0].equals("isolated") && System.getProperty("taskpilot.test.dir")!=null) {
            var dir = Path.of(System.getProperty("taskpilot.test.dir"));
            var ledger = new Ledger(url(dir.resolve("checkpoints").toString()));
            var sink = new SandboxTickets(url(dir.resolve("tickets").toString()), () -> Runtime.getRuntime().halt(67));
            var agent = new WorkAgent(KEY, user(), fake(), new GuardedWrite(ledger, sink));
            send(agent,"/confirm "+id(send(agent,INTENT)));
            throw new AssertionError("did not terminate");
        }
        policy();paired();concurrent();restart();
        System.out.println("通过 "+assertions+" 个断言。仅离线合成场景，未启用公司接口或在线模型。");
    }
}
