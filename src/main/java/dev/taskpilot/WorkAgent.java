package dev.taskpilot;

import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.publisher.Flux;

import java.util.*;
import java.util.regex.Pattern;

/** 独立TaskPilot。每个实例只处理宿主绑定的一个操作，后续消息必须继续携带同一可信身份。 */
public final class WorkAgent {
    private static final Pattern COMMAND = Pattern.compile("/(confirm|cancel) ([a-f0-9-]{36})");
    private final Ledger.Key scope;
    private final ChatModel model;
    private final GuardedWrite tool;
    private final ToolCatalog catalog;
    private final String channel, conversation;

    public WorkAgent(Ledger.Key scope, ActorSession session, ChatModel model, GuardedWrite tool) {
        this(scope,session,model,ToolCatalog.single(tool));
    }
    public WorkAgent(Ledger.Key scope, ActorSession session, ChatModel model, ToolCatalog catalog) {
        this.scope = Objects.requireNonNull(scope);
        this.model = Objects.requireNonNull(model);
        this.catalog = Objects.requireNonNull(catalog);
        this.tool = catalog.write();
        if (scope.tenant()==null || scope.tenant().isBlank() || scope.task()==null || scope.task().isBlank()
                || scope.step()==null || scope.step().isBlank()
                || !scope.actor().equals(session.actor()) || scope.actor().isBlank()
                || scope.actor().equalsIgnoreCase("guest") || session.group()) throw new IllegalArgumentException();
        channel = Objects.requireNonNull(session.channel());
        conversation = Objects.requireNonNull(session.conversation());
    }
    /** 确认来自会话控制命令，不能从模型消息或者工具返回值中解析。 */
    public String process(ActorSession user, InboundMessage msg) {
        if (user == null || msg == null || user.group() || !user.equals(msg.session())
                || !channel.equals(user.channel()) || !conversation.equals(user.conversation())
                || !scope.actor().equals(user.actor())) return "DENIED";
        String input = Objects.toString(msg.text(),"").strip();
        if (input.startsWith("/") && !catalog.canWrite(scope)) return "DENIED";
        if (input.equals("/status")) return tool.status(scope);
        if (input.equals("/resume")) return tool.resume(scope);
        var approval = COMMAND.matcher(input);
        if (approval.matches()) {
            String id = approval.group(2);
            return approval.group(1).equals("confirm") ? tool.confirm(scope,id) : tool.cancel(scope,id);
        }
        if (input.isEmpty() || input.startsWith("/") || input.length() > 1024) return "BAD_COMMAND";

        var selected = catalog.select(scope,input);
        if (selected.tools().isEmpty()) return selected.status();
        // 权限与预算均由宿主控制。未入选的回调不会注册给本轮模型。
        var options = ToolCallingChatOptions.builder().internalToolExecutionEnabled(false)
                .toolCallbacks(selected.tools()).toolContext(Map.of(
                        "actor", user.actor(), "user", user, "msg", msg,
                        GuardedWrite.SCOPE, scope)).build();
        var request = new Prompt(List.of(
                new SystemMessage("只从本轮提供的工具中选一个。只读工具查询当前任务样例。写操作只允许提议，不能代替用户确认。"),
                new UserMessage(input)),options);
        List<AssistantMessage.ToolCall> calls;
        try { calls = model.call(request).getResult().getOutput().getToolCalls(); }
        catch (RuntimeException unavailable) { return "MODEL_UNAVAILABLE"; }
        if (calls == null || calls.size()!=1) return "NEEDS_CLARIFICATION";
        var call = calls.getFirst();
        if (!"function".equals(call.type())) return "DENIED";
        return catalog.dispatch(scope,selected,call.name(),call.arguments(),new ToolContext(options.getToolContext()));
    }
    public Flux<String> stream(ActorSession user, InboundMessage message) {
        return Flux.defer(() -> Flux.just(process(user, message)));
    }
}
