package dev.taskpilot;

import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import com.fasterxml.jackson.databind.ObjectMapper;
import static dev.taskpilot.AgentDemo.*;

public final class AgentPlannerTest {
    private static int assertions;
    private static void yes(boolean ok) {
        if(!ok) throw new AssertionError("test "+(assertions+1));
        ++assertions;
    }
    public static void main(String[] args) throws Exception {
        var sink=new SandboxTickets(db());
        var ledger=new Ledger(db());
        var cat=SandboxRead.directory(new GuardedWrite(ledger,sink),(k,n)->true);
        var options=cat.select(KEY,INTENT);
        var ask=AgentPlanner.Local.build(options,INTENT);
        var root=new ObjectMapper().readTree(ask);
        yes(root.path("tools").size()==1);
        yes(root.path("messages").size()==2);
        yes(root.at("/tools/0/function/name").asText().equals("open_ticket"));
        String prompt=new String(ask,StandardCharsets.UTF_8);
        yes(!prompt.contains(KEY.actor()) && !prompt.contains(KEY.task()) && !prompt.contains(KEY.tenant()));
        yes(!prompt.contains("ticket_status") && !prompt.contains("toolContext"));
        var hits=new AtomicInteger();
        var a=new AgentPlanner((o,t)->{hits.incrementAndGet();return response(call("open_ticket",SandboxTickets.INPUT));});
        yes(a.decide(options,"请提交工单").stop().equals("MISSING_ARGUMENTS") && hits.get()==0);
        yes(a.decide(options,INTENT).stop()==null && hits.get()==1);
        yes(a.decide(options,INTENT.replace("IT","OPS")).stop().equals("ARGUMENT_MISMATCH"));
        yes(a.decide(options,INTENT.replace("-42","-43")).stop().equals("ARGUMENT_MISMATCH"));
        var unauthorized=new AgentPlanner((o,t)->response(call("on_call","{}")));
        yes(unauthorized.decide(options,INTENT).stop().equals("DENIED"));
        var multi=new AgentPlanner((o,t)->response(call("open_ticket",SandboxTickets.INPUT),call("open_ticket",SandboxTickets.INPUT)));
        yes(multi.decide(options,INTENT).stop().equals("NEEDS_CLARIFICATION"));
        var unavailable=new AgentPlanner((o,t)->{throw new IOException();});
        yes(unavailable.decide(options,INTENT).stop().equals("MODEL_UNAVAILABLE"));
        var empty=cat.select(KEY,"谢谢");
        yes(a.decide(empty,"谢谢").stop().equals("NEEDS_CLARIFICATION") && hits.get()==3);
        String fixture="""
            {"done":true,"done_reason":"stop","message":{"role":"assistant","tool_calls":[
            {"function":{"name":"open_ticket","arguments":{"subject":"demo-42","queue":"IT"}}}]}}
            """;
        var answered=new AgentPlanner((o,t)->AgentPlanner.Local.decode(fixture.getBytes(StandardCharsets.UTF_8)));
        yes(answered.decide(options,INTENT).stop()==null);
        for(String invalid:new String[]{fixture.replace("stop","length"),fixture.replace("assistant","user"),
                fixture.replace("true","false"),"{}"}) {
            yes(AgentPlanner.Local.decode(invalid.getBytes(StandardCharsets.UTF_8)).getResult().getOutput().getToolCalls().isEmpty());
        }
        try {AgentPlanner.Local.decode(new byte[32769]);throw new AssertionError();}
        catch(IOException invalid){yes(true);}
        yes(sink.count()==0 && ledger.get(KEY)==null);
        var read=cat.select(KEY,"查一下工单进度");
        yes(unavailable.decide(read,"查一下工单进度").stop()==null && unavailable.modelRequests()==1);
        for(String q:java.util.List.of("我并不打算向 IT 提一张 demo-450 工单。","暂停给 OPS 创建主题为 demo-200 的工单。",
                "我想了解给 OPS 提交工单 demo-52 的流程。","不用给 IT 新建 demo-19 工单，已经处理好了。",
                "请勿在 IT 队列新建标题为 demo-30215 的工单。","先查这张工单的进度，再告诉我现在谁值班。"))
            yes(cat.select(KEY,q).tools().isEmpty());
        System.out.println("PASS  "+assertions+" 项本地模型协议与参数断言，未请求模型");
    }
}
