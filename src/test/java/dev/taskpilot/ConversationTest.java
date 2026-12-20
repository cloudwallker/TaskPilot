package dev.taskpilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static dev.taskpilot.AgentLoop.*;
import static java.util.concurrent.TimeUnit.SECONDS;

/** Controlled interleavings, real H2, real loopback streams, no model service. */
public final class ConversationTest {
    private static final ObjectMapper JSON=new ObjectMapper();

    private static void check(boolean ok,String label) {
        if(!ok) throw new AssertionError(label);
    }
    private static void await(CountDownLatch gate) throws InterruptedException {
        check(gate.await(15,SECONDS),"barrier timeout");
    }
    private static void drop(String url) throws SQLException {
        try(var c=DriverManager.getConnection(url);var q=c.createStatement()) { q.execute("SHUTDOWN"); }
    }

    // A newer HTTP handler can subscribe first. It must still see the preceding committed answer.
    private static void priorAtDispatch() throws Exception {
        String url=AgentDemo.db();
        var frames=new CopyOnWriteArrayList<Frame>();
        var waiting=new CountDownLatch(1);
        try(var w=new AgentWorkspace(url,f->{
            frames.add(f);
            return new Decision("answer","reply-"+f.question(),0,0);
        },"fixture");var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var first=w.start("inbox","one",true);
            var second=w.start("inbox","two",true);
            var next=pool.submit(()->w.execute(second,(name,value)->{
                if(name.equals("start")) waiting.countDown();
            }));
            await(waiting);
            check(frames.isEmpty(),"unsubscribed predecessor passed");
            var independent=w.createThread();
            var other=w.execute(w.start(independent,"other",true),(n,v)->{});
            check(other.answer().equals("reply-other"),"head of line blocking across conversations");
            w.execute(first,(n,v)->{});
            check(next.get(5,SECONDS).status().equals("DONE"),"follow-up failed");
            check(frames.stream().map(Frame::question).toList().equals(List.of("other","one","two")),"dispatch order");
            check(frames.get(2).history().equals(List.of(new Exchange("one","reply-one"))),"stale context");

            var beforeAttach=w.start("inbox","do not run",true);
            check(w.cancel("inbox",beforeAttach.id()),"cancel before subscribe");
            check(w.execute(beforeAttach,(n,v)->{}).status().equals("CANCELLED"),"lost terminal frame");
            check(frames.size()==3,"cancelled request reached model");
            var history=w.history("inbox");
            check(history.getFirst().waitMs()!=null && history.getLast().waitMs()==null,"fabricated queue time");
            try {
                w.execute(beforeAttach,(n,v)->{});
                throw new AssertionError("duplicate subscription");
            } catch(IllegalStateException expected) { /* one consumer per run */ }
        } finally { drop(url); }
    }

    // The fixture deliberately ignores interruption to represent a late model reply.
    private static void lateReply() throws Exception {
        String url=AgentDemo.db();
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var queued=new CountDownLatch(1);
        var followUp=new AtomicBoolean();
        try(var w=new AgentWorkspace(url,f->{
            if(f.question().equals("late")) {
                entered.countDown();
                try { await(release); } catch(InterruptedException ignored) { await(release); }
                return new Decision("calculate","1+2",0,0);
            }
            check(f.history().isEmpty(),"cancelled answer reached context");
            followUp.set(true);
            return new Decision("answer","second",0,0);
        },"fixture");var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var first=w.start("inbox","late",true);
            var events=new ArrayList<String>();
            var pending=pool.submit(()->w.execute(first,(n,v)->events.add(n)));
            try {
                await(entered);
                check(w.cancel("inbox",first.id()),"cancel running");
                check(pending.get(5,SECONDS).status().equals("CANCELLED"),"cancel did not unblock reader");
                check(!w.cancel("inbox",first.id()),"duplicate cancellation accepted");
                var second=w.start("inbox","second",true);
                var next=pool.submit(()->w.execute(second,(n,v)->{if(n.equals("start"))queued.countDown();}));
                await(queued);
                check(!followUp.get(),"a cancelled worker was still in the model");
                release.countDown();
                check(next.get(5,SECONDS).status().equals("DONE"),"slot not released");
                check(events.equals(List.of("start","running","finish")),"late step escaped cancellation");
                check(w.history("inbox").getFirst().result().status().equals("CANCELLED"),"late result overwrote cancellation");
            } finally { release.countDown(); }
        } finally { drop(url); }
    }

    private static void shutdown() throws Exception {
        String url=AgentDemo.db();
        var stepSaved=new CountDownLatch(1);
        try {
            try(var w=new AgentWorkspace(url,f->{
                if(f.steps().isEmpty())return new Decision("calculate","8+8",0,0);
                stepSaved.countDown();
                await(new CountDownLatch(1));
                return null;
            },"fixture");var pool=Executors.newVirtualThreadPerTaskExecutor()) {
                var first=w.start("inbox","active",true);
                var second=w.start("inbox","queued",true);
                var a=pool.submit(()->w.execute(first,(n,v)->{}));
                var b=pool.submit(()->w.execute(second,(n,v)->{}));
                await(stepSaved);
                w.shutdown();
                for(var reader:List.of(a,b))
                    check(reader.get(5,SECONDS).status().equals("INTERRUPTED"),"shutdown left reader waiting");
                try { w.start("inbox","closed",true); throw new AssertionError("accepted on shutdown"); }
                catch(AgentWorkspace.Busy expected) { /* closed for admission */ }
            }
            // Simulate a crash before the shutdown hook could change either phase.
            try(var c=DriverManager.getConnection(url);var s=c.createStatement()) {
                check(s.executeUpdate("UPDATE agent_runs SET phase=CASE question WHEN 'active' THEN 'RUNNING' ELSE 'QUEUED' END WHERE phase='INTERRUPTED'")==2,
                        "graceful shutdown did not persist both states");
            }
            try(var w=new AgentWorkspace(url,null,null)) {
                var rows=w.history("inbox");
                check(rows.size()==2 && rows.stream().allMatch(m->m.result().status().equals("INTERRUPTED")),"crash recovery");
                check(rows.getFirst().waitMs()!=null && rows.getLast().waitMs()==null,"wait time lost on restart");
                check(rows.getFirst().result().steps().size()==1 && rows.getLast().result().steps().isEmpty(),"lost checkpoint");
            }
        } finally { drop(url); }
    }

    private final HttpClient client;
    private final String origin;

    private ConversationTest(HttpClient client,String origin) {
        this.client=client;
        this.origin=origin;
    }

    private HttpRequest request(String path,Map<String,Object> body) throws IOException {
        var b=HttpRequest.newBuilder(URI.create(origin+"/api/agent/"+path)).timeout(Duration.ofSeconds(8));
        if(body!=null) b.header("Origin",origin).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        return b.build();
    }

    private JsonNode json(String path,Map<String,Object> body,int expected) throws Exception {
        var reply=client.send(request(path,body),HttpResponse.BodyHandlers.ofString());
        check(reply.statusCode()==expected,"unexpected HTTP status on "+path);
        return JSON.readTree(reply.body());
    }

    private boolean cancel(String thread,String id) throws Exception {
        return json("cancel",Map.of("thread",thread,"id",id),200).path("cancelled").asBoolean();
    }

    private final class Stream implements Closeable {
        final String id,thread;
        final BufferedReader reader;

        Stream(String thread,String question) throws Exception {
            this.thread=thread;
            var response=client.send(request("run",Map.of("thread",thread,"question",question,"model",true)),
                    HttpResponse.BodyHandlers.ofInputStream());
            check(response.statusCode()==200,"stream not accepted");
            reader=new BufferedReader(new InputStreamReader(response.body(),StandardCharsets.UTF_8));
            var event=read("start");
            id=event.path("id").asText();
            check(!id.isBlank() && id.equals(event.at("/value/id").asText()) &&
                    thread.equals(event.at("/value/thread").asText()),"start identity mismatch");
        }

        JsonNode read(String expected) throws Exception {
            check(("event: "+expected).equals(reader.readLine()),"expected "+expected);
            String line=reader.readLine();
            check(line!=null && line.startsWith("data: ") && "".equals(reader.readLine()),"invalid SSE");
            var event=JSON.readTree(line.substring(6));
            check(expected.equals(event.path("event").asText()) && thread.equals(event.path("thread").asText())
                    && (id==null || id.equals(event.path("id").asText())),"stream identity mismatch");
            return event;
        }

        void finish(String status) throws Exception {
            check(read("finish").at("/value/status").asText().equals(status),"unexpected finish state");
            check(reader.readLine()==null,"event after finish");
        }

        @Override public void close() throws IOException { reader.close(); }
    }

    private void interleave(CountDownLatch gate) throws Exception {
        String a="inbox";
        String b=json("new",Map.of(),200).get("id").asText();
        String c=json("new",Map.of(),200).get("id").asText();
        try(var first=new Stream(a,"1+1");var follow=new Stream(a,"2+2");var other=new Stream(b,"3+3")) {
            first.read("running");
            other.read("running");
            json("run",Map.of("thread",a,"question","rejected"),429);
            try(var waiting=new Stream(c,"4+4")) {
                check(json("state",null,200).path("activeRuns").size()==4,"missing in-flight run");
                json("run",Map.of("thread",b,"question","also rejected"),429);
                check(!cancel(a,other.id),"cancelled a foreign run");
                check(cancel(c,waiting.id),"queued cancellation");
                waiting.finish("CANCELLED");
            }
            try(var replacement=new Stream(c,"5+5")) {
                check(cancel(a,first.id),"active cancellation");
                first.finish("CANCELLED");
                follow.read("running");
                gate.countDown();
                replacement.read("running");
                for(var s:List.of(follow,other,replacement)) {
                    String input=s==follow?"2+2":s==other?"3+3":"5+5";
                    check(input.equals(s.read("step").at("/value/input").asText()),"wrong tool input");
                    s.finish("DONE");
                    check(!cancel(s.thread,s.id),"cancelled completed run");
                }
            }
            check(json("history",Map.of("thread",a),200).size()==2,"rejected turn persisted");
            check(json("history",Map.of("thread",b),200).size()==1,"rejected turn persisted");
            check(json("state",null,200).path("activeRuns").isEmpty(),"leaked worker");
        } finally { gate.countDown(); }
    }

    private static AgentServer fixture(CountDownLatch gate) throws IOException, SQLException {
        return new AgentServer(0,Path.of(System.getProperty("taskpilot.web.dir","web")),null,null,frame->{
            if(frame.steps().isEmpty()) {
                if(!gate.await(120,SECONDS)) throw new IOException("fixture timed out");
                return new Decision("calculate",frame.question(),0,0);
            }
            return new Decision("answer",frame.steps().getFirst().output(),0,0);
        });
    }

    public static void main(String[] args) throws Exception {
        if(args.length==1 && args[0].equals("--demo")) {
            var gate=new CountDownLatch(1);
            try(var app=fixture(gate)) {
                app.start();
                System.out.println(app.origin()+"/");
                System.out.println("演示模型会等待。可提交算式，按 Enter 放行，再按 Enter 退出。");
                var input=new BufferedReader(new InputStreamReader(System.in));
                input.readLine();
                gate.countDown();
                input.readLine();
            }
            return;
        }
        priorAtDispatch();
        lateReply();
        shutdown();
        var gate=new CountDownLatch(1);
        try(var app=fixture(gate);var client=HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()) {
            app.start();
            new ConversationTest(client,app.origin()).interleave(gate);
        }
        System.out.println("PASS  FIFO memory, late replies, crash recovery, bounded admissions and scoped SSE cancellation");
    }
}
