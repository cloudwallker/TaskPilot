package dev.taskpilot;

import java.util.concurrent.atomic.AtomicInteger;
import static dev.taskpilot.AgentDemo.*;

/** An envelope from one conversation must never carry a write into another one. */
public final class SessionTest {
    public static void main(String[] args) {
        var lab = AgentTest.fresh();
        var modelCalls = new AtomicInteger();
        var agent = new WorkAgent(KEY, user(), prompt -> {
            modelCalls.incrementAndGet();
            return response(call("open_ticket", SandboxTickets.INPUT));
        }, lab.tool());
        var valid = user();
        for (var other : new ActorSession[] {
                new ActorSession("someone", valid.channel(), valid.conversation(), false),
                new ActorSession(valid.actor(), "other", valid.conversation(), false),
                new ActorSession(valid.actor(), valid.channel(), "elsewhere", false),
                new ActorSession(valid.actor(), valid.channel(), valid.conversation(), true) }) {
            if (!"DENIED".equals(agent.process(valid, new InboundMessage(other, INTENT)))
                    || !"DENIED".equals(agent.process(other, msg(INTENT))))
                throw new AssertionError("mismatched session");
        }
        if (modelCalls.get()!=0 || lab.ledger().get(KEY)!=null)
            throw new AssertionError("untrusted envelope reached the planner");
        var result = agent.process(valid, new InboundMessage(valid, INTENT));
        if (!result.startsWith("PENDING ") || modelCalls.get()!=1 || lab.sink().count()!=0)
            throw new AssertionError("a valid request must only create a proposal");
        System.out.println("PASS  会话、身份、通道及群聊隔离，合法消息只能创建提议");
    }
}
