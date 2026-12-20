package dev.taskpilot;

import java.io.*;
import java.nio.file.*;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static dev.taskpilot.AgentLoop.*;
import static java.util.concurrent.TimeUnit.*;

/**
 * Event-level replay. Concurrent workers stop at model calls, not at arbitrary sleeps.
 * The independent oracle keeps one FIFO per conversation, selecting the earliest
 * submitted eligible head. Server-assigned IDs and wall-clock times are not inputs.
 */
public final class ScheduleReplay implements AutoCloseable {
    private static final List<String> PREFIX=List.of(
            "submit A","submit B","submit A","disconnect C","submit D",
            "finish B","submit B","finish A","cancel B 0","finish C",
            "submit A","cancel A 1","submit A","restart","submit D","finish D");
    private static final List<String> LANES=List.of("A","B","C","D");
    private static final int TIMEOUT=8;
    private final String url=AgentDemo.db();
    private final Map<String,String> threads=new HashMap<>();
    private final List<Job> accepted=new ArrayList<>();
    private final Map<String,Job> lookup=new ConcurrentHashMap<>();
    private final Map<String,List<Job>> queue=new TreeMap<>();
    private final ExecutorService streams=Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicInteger workers=new AtomicInteger();
    private AgentWorkspace workspace;
    private int rejected,finished,cancelled,queueCancels,disconnectedDone,restarts,interrupted;

    private static final class Job {
        final int order;
        final String lane,question;
        final boolean detached;
        final AgentWorkspace.Run run;
        final CountDownLatch ready=new CountDownLatch(1), entered=new CountDownLatch(1), gate=new CountDownLatch(1);
        final List<String> events=new ArrayList<>();
        Future<String> reader;
        Frame frame;
        String phase="QUEUED";
        Job(int order,String lane,boolean detached,AgentWorkspace.Run run) {
            this.order=order;
            this.lane=lane;
            this.detached=detached;
            this.run=run;
            this.question=order+"+1";
        }
        void emit(String name,Object value) throws IOException {
            events.add(name);
            if(name.equals("start")) {
                var event=(Map<?,?>)value;
                require(run.id().equals(event.get("id")) && run.thread().equals(event.get("thread")),"start crossed streams");
                ready.countDown();
                if(detached) throw new EOFException("fixture reader disconnected");
            }
            if(name.equals("step")) require(question.equals(((Step)value).input()),"step crossed streams");
        }
    }

    private static void require(boolean ok,String detail) {
        if(!ok) throw new AssertionError(detail);
    }

    private ScheduleReplay() throws Exception {
        open();
        for(String lane:LANES) {
            threads.put(lane,lane.equals("A")?"inbox":workspace.createThread());
            queue.put(lane,new ArrayList<>());
        }
    }

    private void open() throws Exception {
        workspace=new AgentWorkspace(url,frame->{
            var job=lookup.get(frame.question());
            if(!frame.steps().isEmpty()) return new Decision("answer",frame.steps().getFirst().output(),0,0);
            try {
                require(workers.incrementAndGet()<=2,"parallelism exceeded");
                job.frame=frame;
                job.entered.countDown();
                require(job.gate.await(30,SECONDS),"unreleased fixture");
            } finally { workers.decrementAndGet(); }
            return new Decision("calculate",frame.question(),0,0);
        },"fixture");
    }

    private void submit(String lane,boolean detach) throws Exception {
        var local=queue.get(lane);
        int size=queue.values().stream().mapToInt(List::size).sum();
        boolean full=size>=4 || local.size()>=2;
        int n=accepted.size()+1;
        AgentWorkspace w=workspace;
        AgentWorkspace.Run run;
        try { run=w.start(threads.get(lane),n+"+1",true); }
        catch(AgentWorkspace.Busy b) {
            require(full,"refused request with spare capacity");
            rejected++;
            return;
        }
        require(!full,"admitted over capacity");
        Job j=new Job(n,lane,detach,run);
        local.add(j);
        accepted.add(j);
        lookup.put(j.question,j);
        j.reader=streams.submit(()->{
            try { return w.execute(run,j::emit).status(); }
            catch(EOFException expected) { return "DISCONNECTED"; }
        });
        require(j.ready.await(TIMEOUT,SECONDS),"missing start");
    }

    private void end(Job j,String outcome) throws Exception {
        String status=j.reader.get(TIMEOUT,SECONDS);
        require((j.detached?"DISCONNECTED":outcome).equals(status),"reader outcome "+status);
        var expected=new ArrayList<>(List.of("start"));
        if(!j.detached) {
            if(j.phase.equals("RUNNING")) expected.add("running");
            if(outcome.equals("DONE")) expected.add("step");
            expected.add("finish");
        }
        require(j.events.equals(expected),"events for "+j.order+" "+j.events);
        j.phase=outcome;
        queue.get(j.lane).remove(j);
    }

    private List<Job> running() {
        return queue.values().stream().filter(q->!q.isEmpty()).map(List::getFirst)
                .filter(j->j.phase.equals("RUNNING")).toList();
    }

    private void dispatchExpected() throws Exception {
        var next=queue.values().stream().filter(q->!q.isEmpty()).map(List::getFirst)
                .filter(j->j.phase.equals("QUEUED")).sorted(Comparator.comparingInt(j->j.order))
                .limit(2-running().size()).toList();
        for(var j:next) {
            j.phase="RUNNING";
            require(j.entered.await(TIMEOUT,SECONDS),"earliest eligible head starved: "+j.order);
            List<Exchange> answers=accepted.stream().filter(old->old.lane.equals(j.lane) && old.phase.equals("DONE"))
                    .map(old->new Exchange(old.question,Integer.toString(old.order+1))).toList();
            require(j.frame.history().equals(answers.subList(Math.max(0,answers.size()-4),answers.size())),
                    "wrong prior messages for "+j.order);
        }
    }

    private void verify() throws Exception {
        dispatchExpected();
        var expected=new HashMap<String,String>();
        for(var jobs:queue.values()) for(var job:jobs) expected.put(job.run.id(),job.phase);
        // A cancelled worker may still be draining. A detached reader does not signal completion.
        long deadline=System.nanoTime()+SECONDS.toNanos(TIMEOUT);
        while(true) {
            var actual=new HashMap<String,String>();
            for(Object value:(List<?>)workspace.overview().get("activeRuns")) {
                var r=(Map<?,?>)value;
                actual.put((String)r.get("id"),(String)r.get("status"));
            }
            if(expected.equals(actual) && workers.get()==running().size()) break;
            require(System.nanoTime()<deadline,"worker leak or wrong queue");
            LockSupport.parkNanos(MILLISECONDS.toNanos(1));
        }
        for(String lane:LANES) {
            var jobs=accepted.stream().filter(j->j.lane.equals(lane)).toList();
            var rows=workspace.history(threads.get(lane));
            require(rows.size()==Math.min(40,jobs.size()),"history size "+lane);
            for(int i=0;i<rows.size();i++) {
                var row=rows.get(i);
                var j=jobs.get(jobs.size()-rows.size()+i);
                require(row.id().equals(j.run.id()) && row.question().equals(j.question)
                        && row.result().status().equals(j.phase),"persisted state for "+j.order);
                if(j.phase.equals("DONE")) require(row.result().answer().equals(Integer.toString(j.order+1)),
                        "wrong answer for "+j.order);
            }
        }
    }

    private void apply(String command) throws Exception {
        require(command.matches("(submit|disconnect|finish) [A-D]|cancel [A-D] [01]|restart"),"invalid event");
        String[] parts=command.split(" ");
        String lane=parts.length>1?parts[1]:"";
        switch(parts[0]) {
            case "submit","disconnect" -> submit(lane,parts[0].equals("disconnect"));
            case "finish" -> {
                Job j=queue.get(lane).getFirst();
                require(j.phase.equals("RUNNING"),"cannot finish queued turn");
                j.gate.countDown();
                end(j,"DONE");
                if(j.detached) disconnectedDone++;
                finished++;
            }
            case "cancel" -> {
                Job j=queue.get(lane).get(Integer.parseInt(parts[2]));
                String other=threads.get(lane.equals("A")?"B":"A");
                require(!workspace.cancel(other,j.run.id()),"foreign cancellation");
                require(workspace.cancel(j.run.thread(),j.run.id()),"cancel refused");
                require(!workspace.cancel(j.run.thread(),j.run.id()),"duplicate cancel");
                if(j.phase.equals("QUEUED")) queueCancels++;
                end(j,"CANCELLED");
                cancelled++;
            }
            case "restart" -> {
                workspace.close();
                for(var jobs:queue.values()) for(var j:List.copyOf(jobs)) {
                    end(j,"INTERRUPTED");
                    interrupted++;
                }
                open();
                restarts++;
            }
            default -> throw new IllegalArgumentException();
        }
        verify();
    }

    private String choose(SplittableRandom rng) {
        int op=rng.nextInt(100);
        var executing=running();
        if(op<5 && !executing.isEmpty())return "restart";
        if(op<30 && !executing.isEmpty())return "finish "+executing.get(rng.nextInt(executing.size())).lane;
        if(op<50 && !executing.isEmpty()) {
            var lanes=LANES.stream().filter(lane->!queue.get(lane).isEmpty()).toList();
            var lane=lanes.get(rng.nextInt(lanes.size()));
            return "cancel "+lane+" "+rng.nextInt(queue.get(lane).size());
        }
        return (op<66?"disconnect ":"submit ")+LANES.get(rng.nextInt(LANES.size()));
    }

    private void replay(long seed,int steps,Path source,Path target) throws Exception {
        var rng=new SplittableRandom(seed);
        var script=source==null?List.<String>of():Files.readAllLines(source).stream()
                .map(String::strip).filter(s->!s.isEmpty() && !s.startsWith("#")).toList();
        var trace=new ArrayList<String>();
        if(source!=null) steps=script.size();
        require(steps>0 && steps<=(source==null?2000:2004),"too many or no steps");
        try {
            for(int i=0;i<steps;i++) {
                String command=source!=null?script.get(i):i<PREFIX.size()?PREFIX.get(i):choose(rng);
                trace.add(command);
                apply(command);
            }
            if(source==null) {
                while(!running().isEmpty()) {
                    String drain="finish "+running().getFirst().lane;
                    trace.add(drain);
                    apply(drain);
                }
            }
        } catch(Exception | AssertionError error) {
            System.err.println("Failing prefix ("+trace.size()+" events)\n"+String.join("\n",trace));
            throw error;
        } finally {
            if(target!=null) Files.writeString(target,"# seed "+seed+"\n"+String.join("\n",trace)+"\n",
                    StandardOpenOption.CREATE_NEW);
        }
        System.out.printf("PASS events=%d admitted=%d rejected=%d completed=%d cancelled=%d queued_cancel=%d "
                        +"disconnected_done=%d restarts=%d interrupted=%d%n",
                trace.size(),accepted.size(),rejected,finished,cancelled,queueCancels,disconnectedDone,restarts,interrupted);
    }

    @Override public void close() throws Exception {
        try { workspace.close(); }
        finally {
            streams.shutdownNow();
            try(var c=DriverManager.getConnection(url);var s=c.createStatement()) { s.execute("SHUTDOWN"); }
        }
    }

    public static void main(String[] args) throws Exception {
        int steps=64;
        long seed=20261220;
        Path source=null,target=null;
        for(int i=0;i<args.length;i++)switch(args[i]) {
            case "--steps" -> steps=Integer.parseInt(args[++i]);
            case "--seed" -> seed=Long.parseLong(args[++i]);
            case "--out" -> target=Path.of(args[++i]);
            case "--replay" -> source=Path.of(args[++i]);
            default -> throw new IllegalArgumentException(args[i]);
        }
        try(var test=new ScheduleReplay()) { test.replay(seed,steps,source,target); }
    }
}
