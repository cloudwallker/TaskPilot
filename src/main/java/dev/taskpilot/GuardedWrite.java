package dev.taskpilot;

import java.util.*;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/**
 * 只向模型注册外层 ToolCallback。审批、撤销、执行和查证属于宿主控制面。
 * 跟踪的是一项已授权业务动作，不依赖模型每次生成的 tool_call_id。
 */
public final class GuardedWrite implements ToolCallback {
    public static final String SCOPE = "dev.taskpilot.trustedScope";

    /** 新工具必须提供严格的参数校验、写入和只读查证能力。缺回执时不得在 lookup 内重发。 */
    public interface Connector {
        ToolDefinition definition();
        String canonical(String arguments);
        String send(Ledger.Entry approved);
        Optional<String> lookup(Ledger.Entry operation);
    }

    private final Ledger ledger;
    private final Connector connector;
    public GuardedWrite(Ledger ledger, Connector connector) {
        this.ledger = Objects.requireNonNull(ledger);
        this.connector = Objects.requireNonNull(connector);
    }
    @Override public ToolDefinition getToolDefinition() { return connector.definition(); }
    @Override public String call(String input) { return "DENIED"; }
    @Override public String call(String input, ToolContext context) {
        if (context == null || !(context.getContext().get(SCOPE) instanceof Ledger.Key key)
                || !valid(key.tenant()) || !valid(key.actor()) || !valid(key.task()) || !valid(key.step()))
            return "DENIED";
        var ctx = context.getContext();
        if (!(ctx.get("user") instanceof ActorSession user) ||
                !(ctx.get("msg") instanceof InboundMessage msg) ||
                user.group() || !user.equals(msg.session()) || !key.actor().equals(user.actor())
                || !key.actor().equals(ctx.get("actor")) || !valid(user.channel())
                || !valid(user.conversation())) return "DENIED";
        if (input == null || input.length() > 4096) return "INVALID_INPUT";
        String canonical;
        try { canonical = connector.canonical(input); }
        catch (IllegalArgumentException invalid) { return "INVALID_INPUT"; }
        String name = getToolDefinition().name();
        Ledger.Entry e = ledger.prepare(key, name, canonical);
        if (!name.equals(e.tool()) || !canonical.equals(e.payload())) return "CONFLICT";
        return describe(e);
    }

    private static boolean valid(String part) {
        return part != null && !part.isBlank() && part.length() <= 128 && !"guest".equalsIgnoreCase(part);
    }
    private Ledger.Entry owned(Ledger.Key k) {
        Ledger.Entry e = ledger.get(k);
        return e != null && getToolDefinition().name().equals(e.tool()) ? e : null;
    }
    private static String describe(Ledger.Entry e) {
        if (e == null) return "NOT_AVAILABLE";
        return switch (e.state()) {
            case "PENDING" -> "PENDING " + e.id() + " " + e.tool() + " " + e.payload();
            case "DONE" -> "DONE " + e.receipt();
            default -> e.state() + " " + e.id();
        };
    }
    public String status(Ledger.Key key) { return describe(owned(key)); }

    public String confirm(Ledger.Key key, String id) {
        Ledger.Entry e = owned(key);
        if (e == null || !e.id().equals(id)) return "NOT_AVAILABLE";
        ledger.approve(key,id);
        return resume(key);
    }
    public String cancel(Ledger.Key key, String id) {
        Ledger.Entry e = owned(key);
        if (e == null || !e.id().equals(id)) return "NOT_AVAILABLE";
        return ledger.cancel(key,id) ? "CANCELLED" : status(key);
    }

    /** READY 原子抢占一次。发送已开始即只查结果。故意牺牲自动重试率，避免不确定写入。 */
    public String resume(Ledger.Key key) {
        Ledger.Entry e = owned(key);
        if (e == null) return "NOT_AVAILABLE";
        if (e.state().equals("READY") && ledger.claim(key,e.id())) {
            String receipt;
            try {
                receipt = connector.send(owned(key));
                if (receipt == null || receipt.isBlank()) throw new IllegalStateException("no receipt");
            } catch (RuntimeException ambiguous) {
                ledger.uncertain(key,e.id());
                return status(key);
            }
            ledger.complete(key,e.id(),receipt);
            return status(key);
        }
        e = owned(key);
        if (e.state().equals("IN_FLIGHT") || e.state().equals("UNKNOWN")) {
            Optional<String> found;
            try { found = connector.lookup(e); }
            catch (RuntimeException unavailable) { return "NEEDS_REVIEW"; }
            if (found.isEmpty() || found.get().isBlank()) return "NEEDS_REVIEW";
            ledger.complete(key,e.id(),found.get());
        }
        return status(key);
    }
}
