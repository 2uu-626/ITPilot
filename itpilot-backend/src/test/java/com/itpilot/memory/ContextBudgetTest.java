package com.itpilot.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itpilot.memory.ConversationMemory.SavedMessage;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

class ContextBudgetTest {
    @Test
    void changesInputBudgetWhenTheModelReservesMoreOutput() {
        var budget = new ContextBudget(new MockEnvironment().withProperty("ITPILOT_CONTEXT_MODEL_WINDOW", "8192"));
        assertTrue(budget.limits(1000).inputBudget() > budget.limits(3000).inputBudget());
        assertEquals(4096, budget.limits(18000).outputReserve());
    }

    @Test
    void removesOptionalHistoryWithoutLosingTheCurrentQuestionOrCheckpoint() {
        var budget = new ContextBudget(new MockEnvironment());
        var system = new SystemMessage("system");
        var older = new UserMessage("较旧消息".repeat(700));
        var oldAnswer = new AssistantMessage("旧答复");
        var current = new UserMessage("当前请求");
        var evidence = new UserMessage("审批已执行");
        var limits = new ContextBudget.Limits(4096, 1600, 512);
        var fitted = budget.fit(List.of(system, older, oldAnswer, current, evidence), Set.of(older, oldAnswer), List.of(), limits);
        assertEquals(List.of(system, current, evidence), fitted.messages());
        assertEquals(2, fitted.omittedMessages());
        assertThrows(ResponseStatusException.class,
                () -> budget.fit(List.of(system, older), Set.of(), List.of(), limits));
    }

    @Test
    void doesNotSplitSupplementaryCharactersWhenClipping() {
        assertEquals("工😀", ContextBudget.clip("工😀单", 3));
        assertEquals(4, ContextBudget.tokens("工😀单"));
    }

    @Test
    void startsWindowOnAUserMessage() {
        var rows = java.util.stream.IntStream.rangeClosed(1, 9)
                .mapToObj(id -> new SavedMessage(id, id % 2 == 1 ? "USER" : "ASSISTANT", "test", "COMPLETE",
                        UUID.randomUUID(), OffsetDateTime.now(), null)).toList();
        var recent = ContextManager.window(rows);
        assertEquals(3, recent.getFirst().id());
        assertEquals(9, recent.getLast().id());
    }

    @Test
    void labelsBusinessAndApprovalStatesAndCompactsSensitiveToolData() {
        var json = JsonMapper.builder().build();
        var tools = new ToolContext(json);
        var result = json.readTree(tools.compact("""
                {"name":"create_ticket","state":"EXECUTED","result":{"id":7,"title":"demo",
                "status":"PENDING","description":"api key: sk-secret-example-9834","extra":"not needed"}}
                """));
        assertEquals("待处理", result.path("result").path("statusLabel").asText());
        assertEquals("已执行", result.path("approvalLabel").asText());
        assertFalse(result.toString().contains("sk-secret-example"));
        assertFalse(result.path("result").has("extra"));
        result = json.readTree(tools.compact("{\"name\":\"create_ticket\",\"state\":\"PENDING\"}"));
        assertEquals("待确认", result.path("approvalLabel").asText());
        assertFalse(result.has("statusLabel"));
    }
}
