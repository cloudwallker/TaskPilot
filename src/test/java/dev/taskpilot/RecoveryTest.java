package dev.taskpilot;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static java.util.concurrent.TimeUnit.SECONDS;
import static dev.taskpilot.AgentLoop.*;
import static dev.taskpilot.RunJournal.Conflict;
import static dev.taskpilot.RunJournal.Receipt;

/** Deterministic interleavings using the real H2 journal. No online model is required. */
public final class RecoveryTest {
    private static void check(boolean ok,String label) {
        if(!ok) throw new AssertionError(label);
    }
    private static void await(CountDownLatch signal) throws InterruptedException {
        check(signal.await(10,SECONDS),"fixture timed out");
    }
    @FunctionalInterface interface Action { void run() throws Exception; }
    private static void fails(Class<? extends Exception> type,Action action) throws Exception {
        try {action.run();}
        catch(Exception e) {if(type.isInstance(e)) return;throw e;}
        throw new AssertionError("expected "+type.getSimpleName());
    }
    private static Result finish(AgentWorkspace w,Receipt r) throws Exception {
        int cursor=0;
        while(true) {
            var stream=w.follow(r.thread(),r.id(),cursor);
            check(!stream.frames().isEmpty(),"missing event");
            for(var frame:stream.frames()) {
                check(frame.seq()==++cursor && frame.id().equals(r.id()),"out of order");
                if("finish".equals(frame.event())) return (Result)frame.value();
            }
        }
    }

    private static void sameKeyAndOverload() throws Exception {
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var calls=new AtomicInteger();
        Model m=frame->{
            calls.incrementAndGet();
            entered.countDown();
            await(release);
            return new Decision("answer","ok",2,1);
        };
        try(var w=new AgentWorkspace("jdbc:h2:mem:"+UUID.randomUUID(),m,"fixture");
            var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var start=new CyclicBarrier(16);
            List<Future<Receipt>> requests=new ArrayList<>();
            for(int i=0;i<16;i++) requests.add(pool.submit(()->{
                start.await(5,SECONDS);
                return w.submit("inbox","one",true,"request-1");
            }));
            Set<String> ids=new HashSet<>();
            int accepted=0;
            for(var request:requests) {
                Receipt receipt=request.get(8,SECONDS);
                ids.add(receipt.id());
                if(!receipt.replayed()) accepted++;
            }
            await(entered);
            check(accepted==1 && ids.size()==1 && calls.get()==1,"concurrent duplicate admission");
            var first=w.lookup("inbox","request-1");
            var queued=w.submit("inbox","two",true,"request-2");
            fails(AgentWorkspace.Busy.class,()->w.submit("inbox","three",true,"request-3"));
            check(w.submit("inbox","one",true,"request-1").equals(first),"capacity before lookup");
            fails(Conflict.class,()->w.submit("inbox","one",false,"request-1"));
            fails(Conflict.class,()->w.submit("inbox","changed",true,"request-1"));
            fails(IllegalArgumentException.class,()->w.submit("inbox","no",true,"bad key"));
            String other=w.createThread();
            fails(RunJournal.Missing.class,()->w.events(other,first.id(),0));
            fails(RunJournal.Missing.class,()->w.lookup(other,"request-1"));
            var independent=w.submit(other,"2+2",false,"request-1");
            check(!ids.contains(independent.id()) && finish(w,independent).answer().equals("4"),"thread scope");
            check(w.cancel("inbox",queued.id()),"cancel queued");
            var events=w.events("inbox",queued.id(),0).frames();
            check(events.size()==2 && events.get(1).event().equals("finish"),"invented running event");
            check(w.submit("inbox","two",true,"request-2").replayed(),"resurrected cancellation");
            release.countDown();
            check(finish(w,first).answer().equals("ok") && calls.get()==1,"repeated model call");
            for(int i=0;i<42;i++) finish(w,w.submit("inbox","3+4",false,"later-"+i));
            check(w.history("inbox").size()==40 && w.lookup("inbox","request-1").equals(first),
                    "request lost outside history window");
            check(w.events("inbox",first.id(),3).frames().isEmpty(),"terminal cursor");
            fails(Conflict.class,()->w.events("inbox",first.id(),4));
        } finally {release.countDown();}
    }

    private static void restoreContext(String db) throws Exception {
        var entered=new CountDownLatch(1);
        Receipt first,queued;
        Model original=f->{
            if(f.steps().isEmpty()) return new Decision("search_docs","星桥 计算 本月",8,5);
            entered.countDown();
            new CountDownLatch(1).await(15,SECONDS);
            throw new AssertionError("interrupt expected");
        };
        try(var w=new AgentWorkspace(db,original,"model-v1")) {
            finish(w,w.submit("inbox","3+4",false,"prior"));
            first=w.submit("inbox","resume me",true,"first");
            await(entered);
            queued=w.submit("inbox","queued",true,"queued");
            check(w.history("inbox").get(1).lastSeq()==3,"unexpected checkpoint");
            w.add("后添加","资料不能进入旧任务");
        }
        try(var w=new AgentWorkspace(db,f->null,"model-v2")) {
            check(w.lookup("inbox","first").id().equals(first.id()),"locked out lookup after change");
            fails(Conflict.class,()->w.resume("inbox",first.id(),"wrong-model"));
            fails(Conflict.class,()->w.resume("inbox",queued.id(),"no-dispatch"));
            check(!w.history("inbox").get(1).resumable(),"wrong model offered");
        }
        AtomicInteger calls=new AtomicInteger();
        Model continuation=f->{
            check(f.history().size()==1 && f.history().getFirst().answer().equals("7"),"history drift");
            check(f.steps().getFirst().number()==1,"checkpoint missing");
            return switch(calls.incrementAndGet()) {
                case 1 -> new Decision("search_docs","星桥   计算 本月",4,1);
                case 2 -> {
                    check(!f.feedback().isBlank(),"duplicate guard reset");
                    yield new Decision("list_docs","",4,1);
                }
                default -> {
                    check(!f.steps().getLast().output().contains("后添加"),"corpus drift");
                    String source=f.steps().getFirst().sources().getFirst().ref();
                    yield new Decision("answer","已恢复 ["+source+"]",4,1);
                }
            };
        };
        Receipt child;
        try(var w=new AgentWorkspace(db,continuation,"model-v1")) {
            var initial=w.events("inbox",first.id(),0);
            check(initial.terminal() && initial.frames().size()==4,"missing interruption");
            var old=(Result)initial.frames().getLast().value();
            check(old.modelCalls()==1 && old.inputTokens()==8 && old.steps().size()==1,"counters lost");
            finish(w,w.submit("inbox","9+9",false,"newer"));
            child=w.resume("inbox",first.id(),"continue-key");
            check(!child.replayed() && child.reusedSteps()==1 && first.id().equals(child.resumedFrom()),"lineage");
            check(w.resume("inbox",first.id(),"continue-key").id().equals(child.id()),"retry created child");
            fails(Conflict.class,()->w.resume("inbox",first.id(),"another-key"));
            fails(Conflict.class,()->w.submit("inbox","resume me",true,"continue-key"));
            fails(Conflict.class,()->w.resume("inbox",first.id(),"first"));
            var result=finish(w,child);
            check(result.status().equals("DONE") && result.steps().size()==2 && result.duplicates()==1,"bad restore");
            check(result.modelCalls()==4 && result.inputTokens()==20 && result.outputTokens()==8,"accounting");
            check(result.references().size()==1 && result.steps().getFirst().equals(old.steps().getFirst()),"citation lost");
            check(w.events("inbox",first.id(),0).equals(initial),"changed parent stream");
            for(int n=0;n<=5;n++) {
                var all=w.events("inbox",child.id(),0);
                check(w.events("inbox",child.id(),n).frames().equals(all.frames().subList(n,5)),"cursor "+n);
            }
        }
        try(var w=new AgentWorkspace(db,null,null)) {
            check(w.resume("inbox",first.id(),"continue-key").id().equals(child.id()),"lost resume receipt");
            check(w.submit("inbox","resume me",true,"first").id().equals(first.id()),"lost original receipt");
            var parent=w.history("inbox").get(1);
            check(!parent.resumable() && child.id().equals(parent.resumedBy()),"link missing");
        }
    }

    private static void badSnapshots() throws Exception {
        String db="jdbc:h2:mem:"+UUID.randomUUID();
        try(var c=DriverManager.getConnection(db)) {
            var reached=new CountDownLatch(1);
            Receipt receipt;
            try(var w=new AgentWorkspace(db,RecoveryDemo.model(true,reached),"demo")) {
                receipt=w.submit("inbox","test",true,"snapshot");
                await(reached);
            }
            try(var w=new AgentWorkspace(db,frame->null,"demo");
                var stmt=c.prepareStatement("UPDATE agent_requests SET snapshot=? WHERE run_id=?")) {
                for(String encoded:List.of("{", "{\"version\":1,\"history\":[]}",
                        "{\"version\":2,\"futureField\":\"v2\"}",
                        "{\"version\":1,\"history\":[],\"revision\":{\"count\":1,\"digest\":\"old\"}}")) {
                    stmt.setString(1,encoded);
                    stmt.setString(2,receipt.id());
                    check(stmt.executeUpdate()==1,"fixture not installed");
                    var row=w.history("inbox").getFirst();
                    check(!row.resumable() && !row.resumeHint().isEmpty(),"broken snapshot allowed");
                    check(w.lookup("inbox","snapshot").id().equals(receipt.id()),"hidden receipt");
                    check(w.events("inbox",receipt.id(),0).frames().size()==4,"hidden timeline");
                    fails(Conflict.class,()->w.resume("inbox",receipt.id(),"bad"));
                }
            }
        }
    }

    private static void budgetAndLegacy() throws Exception {
        var calls=new AtomicInteger();
        var loop=new AgentLoop(f->{calls.incrementAndGet();return new Decision("calculate","4+5",1,1);},
                AgentTools.standard(new KnowledgeIndex(List.of())));
        var steps=new ArrayList<Step>();
        for(int i=1;i<=5;i++) steps.add(new Step(i,"calculate",i+"+1","ok",true,0,List.of()));
        var seed=new Result("INTERRUPTED","",steps,5,5,5,40);
        var limited=loop.continueFrom("test",List.of(),seed,r->{});
        check(calls.get()==1 && limited.status().equals("LIMIT") && limited.steps().size()==6,"step budget reset");
        var timed=new Result("INTERRUPTED","",steps,5,5,5,120000);
        check(loop.continueFrom("test",List.of(),timed,r->{}).status().equals("TIMEOUT") && calls.get()==1,
                "elapsed time reset");
        try(var w=new AgentWorkspace("jdbc:h2:mem:"+UUID.randomUUID(),null,null)) {
            var legacy=w.start("inbox","7+8",false);
            check(w.execute(legacy,(n,v)->{}).answer().equals("15"),"legacy run");
            check(w.history("inbox").getFirst().lastSeq()==0,"invented legacy sequence");
            fails(Conflict.class,()->w.events("inbox",legacy.id(),0));
        }
    }

    public static void main(String[] args) throws Exception {
        sameKeyAndOverload();
        String db="jdbc:h2:mem:"+UUID.randomUUID();
        try(var keepAlive=DriverManager.getConnection(db)) {restoreContext(db);}
        budgetAndLegacy();
        badSnapshots();
        System.out.println("PASS  scoped keys, durable cursors, one child, pinned history and corpus, retained budgets");
    }
}
