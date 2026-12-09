package com.itpilot.multiagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class TaskRouterTest {
    private final TaskRouter router = new TaskRouter();

    @Test
    void routesEnterpriseKnowledgeQuestionToRagWithoutCallingClassifier() {
        AtomicInteger classifierCalls = new AtomicInteger(0);
        var decision = router.route(
                "公司VPN动态验证码的有效期是多少秒？请依据公司知识库直接回答。",
                null,
                ExecutionMode.AUTO,
                null,
                true,
                true,
                prompt -> {
                    classifierCalls.incrementAndGet();
                    return "{\"mode\":\"MULTI_AGENT\"}";
                });
        assertEquals(ExecutionMode.KNOWLEDGE_RAG, decision.resolvedMode());
        assertEquals("RULE", decision.routeSource());
        assertEquals(0, classifierCalls.get(), "Simple KB query must not call intent classifier model");
    }

    @Test
    void routesSimpleTicketQueryToLowCostSingleAgentWithScopedReadTools() {
        AtomicInteger classifierCalls = new AtomicInteger(0);
        var decision = router.route(
                "请帮我查询工单 IT-00007 的当前业务状态。",
                null,
                ExecutionMode.AUTO,
                null,
                true,
                true,
                prompt -> {
                    classifierCalls.incrementAndGet();
                    return "{\"mode\":\"MULTI_AGENT\"}";
                });
        assertEquals(ExecutionMode.SINGLE_AGENT, decision.resolvedMode());
        assertEquals("SIMPLE_TICKET", decision.taskCategory());
        assertEquals(Set.of("get_ticket", "list_tickets"), decision.scopedTools());
        assertEquals(0, classifierCalls.get());
    }

    @Test
    void routesCrossDomainFaultAndManualAndTicketToMultiAgent() {
        var decision = router.route(
                "我的电脑DEV-0001 VPN连接不上，帮我检查设备、网络和VPN服务状态，再查一下公司的处理手册。如果不能解决，就帮我创建高优先级工单。",
                null,
                ExecutionMode.AUTO,
                null,
                true,
                true,
                prompt -> "{\"mode\":\"SINGLE_AGENT\"}");
        assertEquals(ExecutionMode.MULTI_AGENT, decision.resolvedMode());
        assertEquals("CROSS_AGENT_COMPLEX", decision.taskCategory());
    }

    @Test
    void routesCasualChatToDirectChatWithoutToolsOrRag() {
        AtomicInteger classifierCalls = new AtomicInteger(0);
        var decision = router.route(
                "你好，请介绍一下你能帮我做什么？",
                null,
                ExecutionMode.AUTO,
                null,
                true,
                true,
                prompt -> {
                    classifierCalls.incrementAndGet();
                    return "{\"mode\":\"KNOWLEDGE_RAG\"}";
                });
        assertEquals(ExecutionMode.DIRECT_CHAT, decision.resolvedMode());
        assertEquals("CASUAL_CHAT", decision.taskCategory());
        assertEquals(0, classifierCalls.get());
    }

    @Test
    void preservesActiveExecutionModeAcrossWaitingUserInputContinuation() {
        AtomicInteger classifierCalls = new AtomicInteger(0);
        var decision = router.route(
                "DEV-0001",
                null,
                ExecutionMode.AUTO,
                ExecutionMode.MULTI_AGENT,
                true,
                true,
                prompt -> {
                    classifierCalls.incrementAndGet();
                    return "{\"mode\":\"DIRECT_CHAT\"}";
                });
        assertEquals(ExecutionMode.MULTI_AGENT, decision.resolvedMode());
        assertEquals("CONTINUATION", decision.routeSource());
        assertEquals(0, classifierCalls.get());
    }

    @Test
    void usesIntentModelClassifierOnlyForAmbiguousAutoPromptsAndFallsBackSafely() {
        AtomicInteger classifierCalls = new AtomicInteger(0);
        var modelRouted = router.route(
                "我想确认一下最近那件事的后续跟进方案到底合理吗？",
                null,
                ExecutionMode.AUTO,
                null,
                true,
                true,
                prompt -> {
                    classifierCalls.incrementAndGet();
                    return "{\"mode\":\"SINGLE_AGENT\",\"reason\":\"需要核查单一工单记录\"}";
                });
        assertEquals(1, classifierCalls.get());
        assertEquals(ExecutionMode.SINGLE_AGENT, modelRouted.resolvedMode());
        assertEquals("MODEL_INTENT", modelRouted.routeSource());

        var safeFallback = router.route(
                "我想确认一下最近那件事的后续跟进方案到底合理吗？",
                null,
                ExecutionMode.AUTO,
                null,
                true,
                true,
                prompt -> { throw new RuntimeException("Model unreachable"); });
        assertNotNull(safeFallback.resolvedMode());
        assertTrue(safeFallback.resolvedMode() == ExecutionMode.KNOWLEDGE_RAG
                || safeFallback.resolvedMode() == ExecutionMode.DIRECT_CHAT);
    }
}
