package com.itpilot.multiagent;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Hybrid low-cost intelligent task router deciding among {@code DIRECT_CHAT}, {@code KNOWLEDGE_RAG},
 * {@code SINGLE_AGENT}, and {@code MULTI_AGENT}. Uses deterministic structural rules first, falling
 * back to optional {@code INTENT_ROUTING} LLM classification only for ambiguous inputs, and strictly
 * preserving the active mode across mid-task waiting/approval resumes.
 */
@Service
public class TaskRouter {
    private static final Pattern MODE_FIELD = Pattern.compile("\"mode\"\\s*:\\s*\"([A-Z_]+)\"", Pattern.CASE_INSENSITIVE);

    @FunctionalInterface
    public interface IntentClassifier {
        String classify(String prompt) throws Exception;
    }

    public record RouteDecision(
            ExecutionMode requestedMode,
            ExecutionMode resolvedMode,
            String routeSource,
            String taskCategory,
            String reason,
            Set<String> scopedTools,
            long elapsedMs
    ) {
        public static RouteDecision of(ExecutionMode requested, ExecutionMode resolved, String source,
                                       String category, String reason, Set<String> scopedTools, long startedNanos) {
            long ms = Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
            return new RouteDecision(requested, resolved, source, category, reason, scopedTools, ms);
        }
    }

    public RouteDecision route(
            String question,
            Long knowledgeId,
            ExecutionMode requestedMode,
            ExecutionMode activeWaitingMode,
            boolean kbAvailable,
            boolean mcpAvailable,
            IntentClassifier intentClassifier
    ) {
        long started = System.nanoTime();
        ExecutionMode effectiveRequested = requestedMode == null ? ExecutionMode.AUTO : requestedMode;

        // Rule 0: Mid-task continuation lock (WAITING_USER_INPUT / WAITING_APPROVAL resume)
        if (activeWaitingMode != null) {
            return RouteDecision.of(effectiveRequested, activeWaitingMode, "CONTINUATION", "ACTIVE_TASK",
                    "延续当前待补充信息或待审批任务，保持原执行模式 " + activeWaitingMode.name(), null, started);
        }

        // Explicit user-selected non-AUTO modes
        if (requestedMode != null && requestedMode != ExecutionMode.AUTO) {
            return RouteDecision.of(effectiveRequested, requestedMode, "EXPLICIT", requestedMode.name(),
                    "用户显式指定执行模式：" + requestedMode.name(), null, started);
        }
        if (requestedMode == null && knowledgeId != null) {
            return RouteDecision.of(ExecutionMode.KNOWLEDGE_RAG, ExecutionMode.KNOWLEDGE_RAG, "EXPLICIT",
                    "ENTERPRISE_KB", "显式指定知识库ID，使用纯RAG模式", null, started);
        }

        String text = question == null ? "" : question.strip();
        TaskRequirements req = TaskRequirements.analyze(text, null);

        // Rule 1: Multi-domain or cross-agent task -> MULTI_AGENT
        int requestedAgentTypes = req.requiredAgents().size();
        boolean complexDiagnosis = req.requiresDiagnosis() && req.diagnosticDomainCount() >= 2 && mcpAvailable;
        if (requestedAgentTypes >= 2 || complexDiagnosis) {
            String category = requestedAgentTypes >= 2 ? "CROSS_AGENT_COMPLEX" : "COMPLEX_DIAGNOSIS";
            return RouteDecision.of(ExecutionMode.AUTO, ExecutionMode.MULTI_AGENT, "RULE", category,
                    "检测到跨领域或复杂故障排查需求，路由至 Multi-Agent 主管协同", null, started);
        }

        // Rule 2: Simple ticket read -> SINGLE_AGENT with read-only ticket tools
        if (req.requiresTicketRead() && !req.requiresTicketWrite() && !req.requiresDiagnosis() && !req.requiresKnowledge()) {
            return RouteDecision.of(ExecutionMode.AUTO, ExecutionMode.SINGLE_AGENT, "RULE", "SIMPLE_TICKET",
                    "检测到简单工单查询请求，路由至单智能体低开销路径",
                    Set.of("get_ticket", "list_tickets"), started);
        }

        // Rule 3: Single ticket mutation/approval -> SINGLE_AGENT with ticket toolset
        if (req.requiresTicketWrite() && !req.requiresDiagnosis() && !req.requiresKnowledge()) {
            return RouteDecision.of(ExecutionMode.AUTO, ExecutionMode.SINGLE_AGENT, "RULE", "TICKET_ACTION",
                    "检测到单领域工单提交或变更请求，路由至单智能体工单路径",
                    Set.of("get_ticket", "list_tickets", "create_ticket", "update_ticket", "request_user_input"), started);
        }

        // Rule 4: Single-domain diagnostic check -> SINGLE_AGENT with scoped MCP tools
        if (req.requiresDiagnosis() && !req.requiresKnowledge() && !req.requiresTicketWrite() && !req.requiresTicketRead()) {
            Set<String> scoped = req.scopedDiagnosticTools(false);
            return RouteDecision.of(ExecutionMode.AUTO, ExecutionMode.SINGLE_AGENT, "RULE", "SINGLE_DIAGNOSIS",
                    "检测到单一设备或服务诊断请求，路由至单智能体并裁剪工具集合",
                    scoped, started);
        }

        // Rule 5: Enterprise knowledge handbook / FAQ Q&A -> KNOWLEDGE_RAG (zero agent loops)
        if (kbAvailable && !req.requiresDiagnosis() && !req.requiresTicketRead() && !req.requiresTicketWrite()
                && (req.requiresKnowledge() || req.looksLikeEnterpriseItFaq(text))) {
            return RouteDecision.of(ExecutionMode.AUTO, ExecutionMode.KNOWLEDGE_RAG, "RULE", "ENTERPRISE_KB",
                    "检测到企业IT知识问答或操作手册检索需求，直接路由至 RAG 知识库问答", null, started);
        }

        // Rule 6: Casual greetings / general chat -> DIRECT_CHAT (zero tools, zero RAG)
        if (req.looksLikeCasualChat(text) && !req.requiresDiagnosis() && !req.requiresTicketRead()
                && !req.requiresTicketWrite() && !req.requiresKnowledge()) {
            return RouteDecision.of(ExecutionMode.AUTO, ExecutionMode.DIRECT_CHAT, "RULE", "CASUAL_CHAT",
                    "检测到普通闲聊或通用基础问答，路由至 Direct Chat 低成本直答路径", null, started);
        }

        // Rule 7: Optional lightweight INTENT_ROUTING LLM classification only for ambiguous prompts
        if (intentClassifier != null) {
            try {
                String raw = intentClassifier.classify("""
                        判断以下IT服务台用户请求应使用的执行模式，只输出严格JSON（不要解释）：
                        - DIRECT_CHAT: 普通闲聊或非企业内部的通用基础问答
                        - KNOWLEDGE_RAG: 需要查询企业IT知识库/操作手册/故障指南%s
                        - SINGLE_AGENT: 仅需单一领域工具（查单、建单、单点设备或网络查询）
                        - MULTI_AGENT: 需要故障排查+查手册/建工单的多步协同任务
                        格式：{"mode":"DIRECT_CHAT|KNOWLEDGE_RAG|SINGLE_AGENT|MULTI_AGENT","reason":"简短中文依据"}
                        请求：%s
                        """.formatted(kbAvailable ? "" : "（当前无可用知识库，勿选KNOWLEDGE_RAG）", text));
                ExecutionMode parsed = parseMode(raw, kbAvailable);
                if (parsed != null) {
                    return RouteDecision.of(ExecutionMode.AUTO, parsed, "MODEL_INTENT", "AMBIGUOUS_INTENT",
                            "通过意图识别模型判定路由至 " + parsed.name(), null, started);
                }
            } catch (Exception ignored) {
                // Fall back deterministically if intent model call is unavailable or invalid.
            }
        }

        ExecutionMode safeDefault = kbAvailable && text.length() > 16
                ? ExecutionMode.KNOWLEDGE_RAG : ExecutionMode.DIRECT_CHAT;
        return RouteDecision.of(ExecutionMode.AUTO, safeDefault, "FALLBACK", "DEFAULT_SAFE",
                "未命中复杂工具模式，采用低成本安全默认路由 " + safeDefault.name(), null, started);
    }

    static ExecutionMode parseMode(String raw, boolean kbAvailable) {
        if (raw == null || raw.isBlank()) return null;
        Matcher m = MODE_FIELD.matcher(raw);
        if (!m.find()) return null;
        String candidate = m.group(1).toUpperCase(Locale.ROOT);
        return switch (candidate) {
            case "DIRECT_CHAT" -> ExecutionMode.DIRECT_CHAT;
            case "KNOWLEDGE_RAG" -> kbAvailable ? ExecutionMode.KNOWLEDGE_RAG : ExecutionMode.DIRECT_CHAT;
            case "SINGLE_AGENT" -> ExecutionMode.SINGLE_AGENT;
            case "MULTI_AGENT" -> ExecutionMode.MULTI_AGENT;
            default -> null;
        };
    }
}
