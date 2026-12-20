package dev.taskpilot;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static dev.taskpilot.AgentLoop.*;

/**
 * Compile once against each shaded jar. The harness deliberately uses the shared API
 * so it also runs on the single-slot implementation. One printed row per offer.
 */
public final class ConversationProbe {
    static final int[] LANES={0,1,0,2,0,3};
    static final int ROUNDS=20;
    private final List<Long> waits=new ArrayList<>();
    private int denied, cancelled, done, misplaced, wrongCancel;
    private final AtomicInteger peak=new AtomicInteger();

    static final class Offer {
        final String question;
        final CountDownLatch entered=new CountDownLatch(1);
        long admitted, firstCall;
        AgentWorkspace.Run run;
        Future<Result> future;
        boolean badEvent;
        Offer(int number) { question=number+"+1"; }
        void event(String event,Object data) {
            switch (event) {
                case "start" -> {
                    var record=(Map<?,?>)data;
                    badEvent |= !run.id().equals(record.get("id")) || !run.thread().equals(record.get("thread"));
                }
                case "step" -> badEvent |= !question.equals(((Step)data).input());
                case "finish" -> {
                    Result r=(Result)data;
                    if (r.status().equals("DONE")) badEvent |= !r.answer().equals(question);
                }
            }
        }
    }

    private void burst(int round) throws Exception {
        var release=new CountDownLatch(1);
        var offers=new LinkedHashMap<String,Offer>();
        for (int i=0;i<LANES.length;i++) {
            var o=new Offer(10000+10*round+i);
            offers.put(o.question,o);
        }
        var active=new AtomicInteger();
        Model model=f->{
            if (!f.steps().isEmpty()) return new Decision("answer", f.question(), 0, 0);
            Offer o=offers.get(f.question());
            o.firstCall=System.nanoTime();
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            try {
                o.entered.countDown();
                if(!release.await(10,SECONDS)) throw new AssertionError("barrier timeout");
            } finally { active.decrementAndGet(); }
            return new Decision("calculate",f.question(),0,0);
        };
        boolean stop=round%2==1;
        try(var w=new AgentWorkspace("jdbc:h2:mem:"+UUID.randomUUID(),model,"fixture");
            var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            String[] threads={"inbox",w.createThread(),w.createThread(),w.createThread()};
            try {
                int i=0;
                for(var o:offers.values()) {
                    int n=i++;
                    try { o.run=w.start(threads[LANES[n]],o.question,true); }
                    catch(AgentWorkspace.Busy rejected) { denied++; continue; }
                    o.admitted=System.nanoTime();
                    o.future=pool.submit(()->w.execute(o.run,o::event));
                    if(n<2 && !o.entered.await(5,SECONDS)) throw new AssertionError("worker did not start");
                }
                var first=offers.values().iterator().next().run;
                if(w.cancel(threads[1],first.id())) wrongCancel++;
                if(stop && !w.cancel(threads[0],first.id())) wrongCancel++;
            } finally { release.countDown(); }
            int i=0;
            for(var o:offers.values()) {
                int n=i++;
                if (o.run==null) {
                    System.out.printf("%d,%d,REJECTED,,,%n",round,n);
                    continue;
                }
                Result result=o.future.get(10,SECONDS);
                if(o.firstCall==0) throw new AssertionError("missing first model call");
                long wait=o.firstCall-o.admitted;
                waits.add(wait);
                if(o.badEvent) misplaced++;
                if(result.status().equals("DONE")) done++;
                if(result.status().equals("CANCELLED")) cancelled++;
                boolean wrong=!result.status().equals(stop && n==0?"CANCELLED":"DONE");
                if(wrong) wrongCancel++;
                System.out.printf("%d,%d,%s,%d,%s,%s%n",round,n,result.status(),wait,o.badEvent,wrong);
            }
        }
    }
    public static void main(String[] args) throws Exception {
        System.out.println("round,offer,status,wait_ns,misplaced_event,wrong_status");
        var probe=new ConversationProbe();
        for(int r=0;r<ROUNDS;r++)probe.burst(r);
        var waits=probe.waits;
        Collections.sort(waits);
        long p95=waits.get((int)Math.ceil(waits.size()*.95)-1);
        System.out.printf(Locale.ROOT,"# admitted=%d rejected=%d done=%d cancelled=%d peak=%d wait_p95_ms=%.3f misplaced=%d wrong_cancel=%d%n",
                waits.size(),probe.denied,probe.done,probe.cancelled,probe.peak.get(),p95/1e6,probe.misplaced,probe.wrongCancel);
        if(probe.wrongCancel!=0 || probe.misplaced!=0) throw new AssertionError("event or cancellation mismatch");
    }
}
