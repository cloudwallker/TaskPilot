package dev.taskpilot;

import java.util.List;
import java.util.UUID;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

/** Converts a validated local plan into Spring AI tool calls. */
final class ToolResponses {
    private ToolResponses() {}

    static AssistantMessage.ToolCall call(String name, String arguments) {
        return new AssistantMessage.ToolCall(UUID.randomUUID().toString(), "function", name, arguments);
    }

    static ChatResponse response(AssistantMessage.ToolCall... calls) {
        var message = AssistantMessage.builder().content("").toolCalls(List.of(calls)).build();
        return new ChatResponse(List.of(new Generation(message)));
    }
}
