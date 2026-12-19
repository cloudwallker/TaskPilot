package dev.taskpilot;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import java.util.*;

public final class AgentDemo {
    static final Ledger.Key KEY = new Ledger.Key("demo-tenant","demo-user","task-07","ticket");
    static final String INTENT = "给 IT 建一张 demo-42 工单";
    static ActorSession user() { return new ActorSession(KEY.actor(),"lab","chat-01",false); }
    static InboundMessage msg(String line) {
        return new InboundMessage(user(), line);
    }
    static String send(WorkAgent agent, String line) { return agent.process(user(),msg(line)); }
    static String id(String proposed) { return proposed.split(" ")[1]; }
    static String db() { return "jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"; }
    static AssistantMessage.ToolCall call(String name, String payload) {
        return new AssistantMessage.ToolCall(UUID.randomUUID().toString(),"function",name,payload);
    }
    static ChatResponse response(AssistantMessage.ToolCall... calls) {
        var output = AssistantMessage.builder().content("").toolCalls(List.of(calls)).build();
        return new ChatResponse(List.of(new Generation(output)));
    }
    /** 离线 fixture 按确定输入生成新的 Spring AI 调用编号。没有连接真实模型。 */
    static ChatModel fake() {
        return prompt -> {
            var opts = (ToolCallingChatOptions)prompt.getOptions();
            if (!Boolean.FALSE.equals(opts.getInternalToolExecutionEnabled())
                    || opts.getToolCallbacks().size()!=1 || !(opts.getToolCallbacks().getFirst() instanceof GuardedWrite))
                throw new AssertionError("Unexpected tool registration");
            String text = prompt.getUserMessage().getText();
            if (INTENT.equals(text)) return response(call("open_ticket",SandboxTickets.INPUT));
            if ("change".equals(text)) return response(call("open_ticket",SandboxTickets.INPUT.replace("IT","OPS")));
            return response();
        };
    }

    /** 故障对照组是人为构建的直接重试，用于模拟丢回执时再次发送的后果。 */
    static int baseline() {
        var remote = new SandboxTickets(db());
        var op = new Ledger.Entry(UUID.randomUUID().toString(),KEY,"open_ticket",SandboxTickets.INPUT,"IN_FLIGHT",null);
        remote.fault = SandboxTickets.Fault.LOSE_REPLY;
        try { remote.send(op); }
        catch (IllegalStateException lost) {
            remote.fault = SandboxTickets.Fault.NONE;
            remote.send(op);
        }
        return remote.count();
    }
    public static void main(String[] args) {
        var ledger = new Ledger(db());
        var remote = new SandboxTickets(db());
        var guard = new GuardedWrite(ledger,remote);
        var agent = new WorkAgent(KEY,user(),fake(),guard);
        System.out.println("TaskPilot | Spring AI 工具调用 | 模型替身与两个独立 H2 库");
        if (args.length>0 && args[0].equals("--interactive")) {
            System.out.println("输入 new 拟建模拟工单，change 用同一步骤改参数。/status 查询。");
            System.out.println("输入 /confirm 编号 执行，或 /cancel 编号 撤销。/resume 只在已获准时恢复。");
            System.out.println("第一次提交会模拟丢回执。/exit 结束并清空。");
            try (var in=new Scanner(System.in)) {
                while (in.hasNextLine()) {
                    String cmd = in.nextLine().strip();
                    if (cmd.equals("/exit")) break;
                    remote.fault = SandboxTickets.Fault.LOSE_REPLY;
                    System.out.println(send(agent,cmd.equals("new")? INTENT:cmd));
                    System.out.println("模拟下游记录数  " + remote.count());
                }
            }
            return;
        }
        System.out.println("同一个故障场景，下游提交成功，响应丢失");
        System.out.println("对照组 | 直接重发，下游记录 " + baseline() + " 条");
        String proposal = send(agent,INTENT);
        System.out.println("1  模型提议，等待用户核对     " + proposal);
        System.out.println("2  换调用号重复提议           " + send(agent,INTENT));
        System.out.println("3  同操作改参数               " + send(agent,"change"));
        remote.fault = SandboxTickets.Fault.LOSE_REPLY;
        String cmd = "/confirm " + id(proposal);
        System.out.println("4  用户确认，模拟丢回执       " + send(agent,cmd));
        remote.canLookup = false;
        System.out.println("5  查证不可用，暂停           " + send(agent,"/resume"));
        remote.canLookup = true;
        System.out.println("6  恢复查询，取回原回执       " + send(agent,"/resume"));
        System.out.println("7  重复确认，复用同一结果     " + send(agent,cmd));
        System.out.println("受控组 | 写调用 " + remote.attempts + " 次，查证 " + remote.lookups
                + " 次，下游记录 " + remote.count() + " 条");
    }
}
