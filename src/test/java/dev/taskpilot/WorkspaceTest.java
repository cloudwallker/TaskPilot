package dev.taskpilot;

import java.util.*;
import java.sql.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static dev.taskpilot.AgentLoop.*;

public final class WorkspaceTest {
    static int checks;
    static void check(boolean ok) {
        if (!ok) throw new AssertionError("workspace test "+(checks+1));
        checks++;
    }
    public static void main(String[] args) throws Exception {
        String url=AgentDemo.db();
        var entered=new CountDownLatch(1);
        var seen=new AtomicInteger(-1);
        Model model=f->{
            seen.set(f.history().size());
            if (f.question().equals("wait")) { entered.countDown(); Thread.sleep(8000); }
            return new Decision("answer","测试答复",12,4);
        };
        String thread,other;
        try(var w=new AgentWorkspace(url,model,"test")) {
            thread=w.threads().getFirst().id();
            other=w.createThread();
            check(!thread.equals(other));
            check(w.history(thread).isEmpty());
            var doc=w.add("自定义文档","宇宙快递的配送面积为 24 平方米。");
            check(w.document(doc.id()).text().contains("24"));
            var events=new ArrayList<String>();
            var r=w.start(thread,"宇宙快递",false);
            var actual=w.execute(r,(name,item)->events.add(name));
            check(actual.answer().contains("24") && actual.status().equals("DONE"));
            check(events.equals(List.of("start","running","step","finish")));
            w.execute(w.start(thread,"读历史",true),(s,x)->{});
            check(seen.get()==1 && w.history(thread).size()==2);
            w.execute(w.start(other,"读历史",true),(s,x)->{});
            check(seen.get()==0 && w.history(other).size()==1);
            try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
                var run=w.start(thread,"wait",true);
                var f=pool.submit(()->w.execute(run,(n,x)->{}));
                check(entered.await(4,TimeUnit.SECONDS));
                var queued=w.start(thread,"先排队",true);
                var second=pool.submit(()->w.execute(queued,(n,x)->{}));
                check(!second.isDone());
                try { w.start(thread,"冲突",true); throw new AssertionError("queue limit exceeded"); }
                catch(AgentWorkspace.Busy busy) { checks++; }
                check(w.cancel(thread,queued.id()));
                check(second.get(5,TimeUnit.SECONDS).status().equals("CANCELLED"));
                check(!w.cancel(other,run.id()));
                check(w.cancel(thread,run.id()));
                check(f.get(5,TimeUnit.SECONDS).status().equals("CANCELLED"));
                check(!w.cancel(thread,run.id()));
            }
            check(w.threads().size()==2);
            w.start(other,"尚未完成",false);
        }
        try(var w = new AgentWorkspace(url,null,null)) {
            check(w.history(thread).size()==4 && w.history(thread).getLast().result().status().equals("CANCELLED"));
            check(w.history(other).getLast().result().status().equals("INTERRUPTED"));
            check(w.history(thread).getFirst().result().steps().getFirst().sources().getFirst().title().equals("自定义文档"));
        }
        try(var c=DriverManager.getConnection(url);var s=c.createStatement()) { s.execute("SHUTDOWN"); }
        System.out.println("PASS  "+checks+" 项会话隔离、进度事件、取消、并发控制与中断恢复断言");
    }
}
