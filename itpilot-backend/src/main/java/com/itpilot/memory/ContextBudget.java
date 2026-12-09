package com.itpilot.memory;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class ContextBudget {
    public record Limits(int modelWindow, int inputBudget, int outputReserve) {}
    public record Frame(List<Message> messages, int estimatedInput, int toolSchemaTokens, int omittedMessages) {}

    private final int modelWindow;

    public ContextBudget(Environment environment) {
        int window = environment.getProperty("ITPILOT_CONTEXT_MODEL_WINDOW", Integer.class, 16384);
        this.modelWindow = Math.max(4096, Math.min(262144, window));
    }

    public Limits limits(int configuredOutput) {
        return limits(configuredOutput, this.modelWindow);
    }

    public Limits limits(int configuredOutput, int modelWindowOverride) {
        int win = modelWindowOverride > 0
                ? Math.max(4096, Math.min(262144, modelWindowOverride))
                : this.modelWindow;
        int output = Math.max(1, Math.min(configuredOutput, win / 2));
        int cap = win <= 16384 ? 12288 : (int) (win * 0.75);
        return new Limits(win, Math.min(cap, win - output - 384), output);
    }

    public Frame fit(List<Message> messages, Set<Message> optional, List<ToolCallback> tools, Limits limits) {
        int schema = tools.stream().mapToInt(callback -> {
            var def = callback.getToolDefinition();
            return tokens(def.name()) + tokens(def.description()) + tokens(def.inputSchema()) + 12;
        }).sum();
        var selected = new ArrayList<>(messages);
        int total = schema + estimateMessages(selected);
        for (int i = 1; i < selected.size() && total > limits.inputBudget();) {
            Message candidate = selected.get(i);
            if (!optional.contains(candidate)) {
                i++;
                continue;
            }
            total -= estimate(selected.remove(i));
            if (candidate instanceof UserMessage) {
                while (i < selected.size() && optional.contains(selected.get(i))
                        && selected.get(i) instanceof AssistantMessage) total -= estimate(selected.remove(i));
            }
        }
        // 模型要求每条工具请求与其响应成对保留。预算紧张时只移除较早的完整工具轮。
        for (int i = 1; i + 1 < selected.size() - 2 && total > limits.inputBudget();) {
            if (selected.get(i) instanceof AssistantMessage assistant && assistant.hasToolCalls()
                    && selected.get(i + 1) instanceof ToolResponseMessage) {
                total -= estimate(selected.remove(i)) + estimate(selected.remove(i));
            } else i++;
        }
        if (total > limits.inputBudget()) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "当前输入和任务证据超过模型上下文预算");
        }
        return new Frame(List.copyOf(selected), total, schema, messages.size() - selected.size());
    }

    public static int estimateMessages(List<Message> messages) {
        return 3 + messages.stream().mapToInt(ContextBudget::estimate).sum();
    }

    public static int estimate(Message message) {
        int estimate = 5 + tokens(message.getText());
        if (message instanceof AssistantMessage assistant) {
            estimate += assistant.getToolCalls().stream()
                    .mapToInt(call -> 8 + tokens(call.id()) + tokens(call.name()) + tokens(call.arguments())).sum();
        } else if (message instanceof ToolResponseMessage response) {
            estimate += response.getResponses().stream()
                    .mapToInt(item -> 6 + tokens(item.id()) + tokens(item.name()) + tokens(item.responseData())).sum();
        }
        return estimate;
    }

    public static int tokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        int weight = 0;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            weight += weight(cp);
            i += Character.charCount(cp);
        }
        return (weight + 3) / 4;
    }

    public static String clip(String text, int limit) {
        int remaining = Math.max(0, limit) * 4;
        int end = 0;
        while (end < text.length()) {
            int cp = text.codePointAt(end);
            remaining -= weight(cp);
            if (remaining < 0) break;
            end += Character.charCount(cp);
        }
        return text.substring(0, end);
    }

    private static int weight(int cp) {
        if (cp >= 0x10000) return 8;
        if (cp > 127) return 4;
        return Character.isLetterOrDigit(cp) || Character.isWhitespace(cp) ? 1 : 2;
    }
}
