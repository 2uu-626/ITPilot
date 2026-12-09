package com.itpilot.multiagent;

import com.itpilot.agent.AgentFailureException;
import com.itpilot.agent.ExecutionGuard;
import com.itpilot.agent.FailureKind;
import com.itpilot.agent.TimeoutPolicy;
import com.itpilot.chat.TicketStatusText;
import com.itpilot.model.ModelTaskRole;
import com.itpilot.multiagent.MultiAgentState.SupervisorDecision;
import com.itpilot.tool.ToolData;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Central Supervisor coordinating specialist agents via structured routing decisions
 * and synthesizing grounded final answers from shared {@link MultiAgentState}.
 */
@Service
public class SupervisorAgent {
    private static final Pattern THINK_BLOCK = Pattern.compile("(?is)<think>.*?</think>");
    private static final Set<String> VALID_ACTIONS = Set.of("synthesize", "wait_user_input");

    private final AgentRegistry registry;
    private final TimeoutPolicy timeouts;
    private final ObjectMapper json;

    public SupervisorAgent(AgentRegistry registry, TimeoutPolicy timeouts, ObjectMapper json) {
        this.registry = registry;
        this.timeouts = timeouts == null ? TimeoutPolicy.defaults() : timeouts;
        this.json = json;
    }

    public record RoutingResult(SupervisorDecision decision, String signature, long elapsedMs) {}

    public RoutingResult decide(MultiAgentState state, MultiAgentRuntime runtime) throws Exception {
        runtime.checkCancellation();
        ExecutionGuard.requireTaskRemaining(runtime.deadline());
        long started = System.nanoTime();

        String systemPrompt = """
                你是ITPilot企业IT智能服务台的主管智能体（Supervisor），负责理解意图、任务拆解与动态路由，不直接执行业务工具。
                已注册的专业智能体如下：
                %s

                可用调度节点（nextNode）：
                - 专业智能体 ID：knowledge_agent、diagnostic_agent、ticket_agent
                - 终止与补充节点：synthesize（结束调度并汇总答复）、wait_user_input（缺少关键事实无法推进时向用户提问）

                动态调度原则（严禁死板固定顺序）：
                1. 纯IT知识/规章/操作手册问答（如查询VPN验证码有效期、软件安装规定）：仅调度 knowledge_agent。
                2. 纯工单查询、工单列表或工单状态变更（如查询工单 IT-00007）：仅调度 ticket_agent。
                3. 单纯设备/网络/VPN/DNS故障诊断：优先调度 diagnostic_agent；若同时要求参考公司手册再调度 knowledge_agent。
                4. 复杂协同任务（如“排查设备/网络/VPN状态，查公司手册，若不能解决则创建工单”）：先调度 diagnostic_agent 采集MCP诊断数据 -> 如需手册依据再调度 knowledge_agent -> 若诊断显示服务端降级/异常或问题未解决且用户请求建单，再调度 ticket_agent 生成待确认工单。
                5. 若工单审批已执行完毕（approvalStatus.state == EXECUTED），严禁再调度 ticket_agent，应选择 synthesize 汇报结果。
                6. 若已具备足够证据回答用户请求，立即选择 synthesize；若只有一个专业智能体即可完成且其已给出完整准确的回答，设 useLastAgentAnswer=true。
                7. 严禁重复调度已经完成相同任务的专业智能体。
                8. 只输出严格合法的JSON对象，不要包含Markdown代码块外的说明，reason 字段仅写简明的公开路由依据。

                输出JSON格式：
                {"complexity":"SIMPLE|MEDIUM|COMPLEX","intent":"任务意图","nextNode":"节点名","goal":"给下游的明确子目标","parameters":{},"stopCondition":"完成判据","reason":"公开路由依据","useLastAgentAnswer":false,"question":null}
                """.formatted(registry.supervisorPromptCatalog());

        String userPayload = buildStateContext(state, runtime);
        List<Message> messages = new ArrayList<>();
        messages.add(new SystemMessage(systemPrompt));
        messages.add(new UserMessage("请根据当前共享任务状态给出下一步结构化调度决策（仅输出JSON）：\n" + userPayload));

        SupervisorDecision decision = requestDecision(messages, runtime);
        if (decision == null) {
            if (state.completedTasks() != null && !state.completedTasks().isEmpty()) {
                decision = new SupervisorDecision("MEDIUM", "路由降级汇总", "synthesize",
                        "汇总已完成智能体的输出", Map.of(), "输出完整结果",
                        "调度决策格式异常，基于已有证据直接汇总", false, null);
            } else {
                throw new AgentFailureException(FailureKind.UNKNOWN, "主管智能体未能生成有效的任务调度决策");
            }
        }

        String normalizedNode = normalizeNode(decision.nextNode());
        List<String> missingRequired = TaskRequirements.missingRequiredAgents(state);
        String overriddenGoal = decision.goal();
        String overriddenReason = decision.reason();
        boolean useLast = decision.useLastAgentAnswer();

        // Enforce mandatory user-requested subtasks so e.g. company handbook lookup is never skipped after MCP finds an incident.
        if ("synthesize".equals(normalizedNode) && !missingRequired.isEmpty()) {
            normalizedNode = missingRequired.getFirst();
            overriddenGoal = defaultGoalFor(normalizedNode, state);
            overriddenReason = "用户明确要求的必需子任务尚未完成（待补全：" + normalizedNode + "），继续按要求调度";
            useLast = false;
        } else if (TicketAgent.ID.equals(normalizedNode)
                && (missingRequired.contains(DiagnosticAgent.ID) || missingRequired.contains(KnowledgeAgent.ID))) {
            normalizedNode = missingRequired.contains(DiagnosticAgent.ID) ? DiagnosticAgent.ID : KnowledgeAgent.ID;
            overriddenGoal = defaultGoalFor(normalizedNode, state);
            overriddenReason = "提交或处理工单前，先完成用户要求的"
                    + (DiagnosticAgent.ID.equals(normalizedNode) ? "故障诊断" : "公司处理手册检索");
            useLast = false;
        }

        decision = new SupervisorDecision(
                nonBlank(decision.complexity(), "MEDIUM"),
                nonBlank(decision.intent(), "IT服务协同处理"),
                normalizedNode,
                nonBlank(overriddenGoal, state.originalRequest()),
                decision.parameters() == null ? Map.of() : decision.parameters(),
                nonBlank(decision.stopCondition(), "完成当前子任务并返回结构化结果"),
                nonBlank(overriddenReason, "根据当前任务状态进行调度"),
                useLast && missingRequired.size() <= 1,
                decision.question());

        String signature = null;
        if (registry.find(normalizedNode).isPresent()) {
            if (state.dispatchCount() >= timeouts.maxDispatches()) {
                throw new AgentFailureException(FailureKind.MAX_DISPATCHES_EXCEEDED,
                        "超出最大智能体调度次数（上限 " + timeouts.maxDispatches() + " 次）");
            }
            signature = normalizedNode + ":" + normalizeGoal(decision.goal());
            boolean exactRepeat = state.recentDispatchSignatures() != null
                    && state.recentDispatchSignatures().contains(signature);
            boolean consecutiveSame = normalizedNode.equals(state.lastAgentId());
            int sameCount = state.agentDispatchCounts() == null ? 0
                    : state.agentDispatchCounts().getOrDefault(normalizedNode, 0);
            if (exactRepeat || consecutiveSame || sameCount >= 2) {
                throw new AgentFailureException(FailureKind.AGENT_LOOP_DETECTED,
                        "检测到智能体重复调度（" + normalizedNode + "），已拦截并终止循环");
            }
        }

        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        return new RoutingResult(decision, signature, elapsedMs);
    }

    public String synthesize(MultiAgentState state, MultiAgentRuntime runtime) throws Exception {
        runtime.checkCancellation();
        ExecutionGuard.requireTaskRemaining(runtime.deadline());

        boolean canFastPath = state.completedTasks() != null
                && state.completedTasks().size() == 1
                && (state.lastDecision() == null || state.lastDecision().useLastAgentAnswer())
                && (state.approvalStatus() == null || !"EXECUTED".equals(state.approvalStatus().state()))
                && state.lastAgentAnswer() != null && !state.lastAgentAnswer().isBlank();

        if (canFastPath) {
            String answer = state.lastAgentAnswer();
            if (state.mcpResults() != null && !state.mcpResults().isEmpty() && !answer.contains("模拟")) {
                answer = answer + "\n\n> 注：" + DiagnosticAgent.SIMULATED_NOTICE + "。";
            }
            runtime.appendDelta(answer);
            return answer;
        }

        String systemPrompt = """
                你是ITPilot企业IT智能服务台的主管智能体，请根据已完成各专业智能体的真实执行结果与结构化共享状态，生成清晰、准确、简洁的最终中文答复。
                严禁规则：
                1. 只依据共享状态中的真实工具结果、诊断结论、知识库检索片段与工单状态作答，严禁编造未出现的工单号、设备信息或文档内容。
                2. 若共享状态中包含 mcpResults（设备/网络/VPN/DNS查询结果），必须在回答中明确标注相关状态来自“模拟企业环境数据（SIMULATED_COMPANY）”。
                3. 严格区分工单业务状态与审批状态：工单 status=PENDING 表示“待处理”（绝不能写成待确认）；审批 approvalState=PENDING 表示“待确认”，EXECUTED 表示“已执行”。
                4. 如果审批已执行（approvalStatus.state=EXECUTED），明确给出工单编号与业务状态，不要再次要求用户确认。
                5. 文档引用卡片由系统界面自动生成，正文中不要手写 [S1] 或参考文献列表。
                6. 使用结构清晰的 Markdown。
                """;

        String payload = buildSynthesisContext(state);
        List<Message> messages = List.of(
                new SystemMessage(systemPrompt),
                new UserMessage("请基于以下结构化多智能体共享状态汇总最终回答：\n" + payload));

        boolean hasApprovedTicket = state.approvalStatus() != null && "EXECUTED".equals(state.approvalStatus().state());
        var filter = new TicketStatusText(hasApprovedTicket);
        var response = runtime.callModel(ModelTaskRole.FINAL_SYNTHESIS, "supervisor",
                messages, List.of(), true, false, chunk -> runtime.appendDelta(filter.append(chunk)));
        runtime.appendDelta(filter.finish());

        if (hasApprovedTicket && state.ticketInfo() != null && state.ticketInfo().ticketNumber() != null) {
            String current = runtime.streamedText();
            String ticketNo = state.ticketInfo().ticketNumber();
            String statusLabel = state.ticketInfo().statusLabel() != null ? state.ticketInfo().statusLabel() : "待处理";
            String statusCode = state.ticketInfo().status() != null ? state.ticketInfo().status() : "PENDING";
            if (!current.contains(ticketNo) || !current.contains(statusLabel)) {
                runtime.appendDelta("\n\n审批已执行。工单 %s 的业务状态为%s（%s）。"
                        .formatted(ticketNo, statusLabel, statusCode));
            }
        }
        String finalText = runtime.streamedText();
        if (finalText.isBlank() && response != null && response.getResult() != null) {
            String fallback = response.getResult().getOutput().getText();
            if (fallback != null && !fallback.isBlank()) {
                runtime.appendDelta(fallback);
                finalText = fallback;
            }
        }
        if (finalText.isBlank()) {
            throw new AgentFailureException(FailureKind.UNKNOWN, "主管智能体未能生成最终答复");
        }
        return finalText;
    }

    private SupervisorDecision requestDecision(List<Message> messages, MultiAgentRuntime runtime) throws Exception {
        for (int attempt = 0; attempt < 2; attempt++) {
            var response = runtime.callModel(ModelTaskRole.SUPERVISOR, "supervisor",
                    messages, List.of(), false, true, t -> {});
            String raw = response != null && response.getResult() != null
                    ? response.getResult().getOutput().getText()
                    : "";
            SupervisorDecision parsed = parseDecision(raw);
            if (parsed != null && isValidNode(parsed.nextNode())) {
                return parsed;
            }
            if (attempt == 0) {
                messages = new ArrayList<>(messages);
                messages.add(new UserMessage("上一次输出不是有效的调度JSON，请严格只输出一个包含 complexity/intent/nextNode/goal/parameters/stopCondition/reason/useLastAgentAnswer/question 的JSON对象，nextNode 必须是 knowledge_agent、diagnostic_agent、ticket_agent、synthesize 或 wait_user_input 之一。"));
            }
        }
        return null;
    }

    SupervisorDecision parseDecision(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String cleaned = THINK_BLOCK.matcher(raw).replaceAll("").strip();
        if (cleaned.startsWith("```")) {
            cleaned = cleaned.replaceFirst("^```[a-zA-Z]*\\s*", "").replaceFirst("\\s*```$", "").strip();
        }
        int start = cleaned.indexOf('{');
        int end = cleaned.lastIndexOf('}');
        if (start >= 0 && end > start) {
            cleaned = cleaned.substring(start, end + 1);
        }
        try {
            return json.readValue(cleaned, SupervisorDecision.class);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private boolean isValidNode(String node) {
        if (node == null || node.isBlank()) return false;
        String normalized = normalizeNode(node);
        return VALID_ACTIONS.contains(normalized) || registry.find(normalized).isPresent();
    }

    private static String normalizeNode(String node) {
        if (node == null) return "synthesize";
        String key = node.strip().toLowerCase(Locale.ROOT).replace('-', '_');
        return switch (key) {
            case "knowledge", "knowledgeagent", "knowledge_agent" -> KnowledgeAgent.ID;
            case "diagnostic", "diagnosticagent", "diagnostic_agent", "diagnose", "diagnose_agent" -> DiagnosticAgent.ID;
            case "ticket", "ticketagent", "ticket_agent" -> TicketAgent.ID;
            case "finish", "end", "done", "final", "synthesize", "synthesize_node" -> "synthesize";
            case "wait", "ask", "wait_user_input", "request_user_input" -> "wait_user_input";
            default -> key;
        };
    }

    private String buildStateContext(MultiAgentState state, MultiAgentRuntime runtime) {
        var map = new LinkedHashMap<String, Object>();
        map.put("originalRequest", state.originalRequest());
        if (!state.supplementalInputs().isEmpty()) map.put("supplementalInputs", state.supplementalInputs());
        if (!runtime.memorySummary().isBlank()) map.put("conversationMemory", runtime.memorySummary());
        map.put("dispatchCount", state.dispatchCount());
        map.put("maxDispatches", timeouts.maxDispatches());
        map.put("completedTasks", state.completedTasks());
        if (!state.deviceInfo().isEmpty()) map.put("deviceInfo", state.deviceInfo());
        if (state.diagnosis() != null) {
            map.put("diagnosis", Map.of(
                    "summary", state.diagnosis().summary(),
                    "needsHumanIntervention", state.diagnosis().needsHumanIntervention(),
                    "unresolvedIssues", state.diagnosis().unresolvedIssues()));
        }
        List<String> missing = TaskRequirements.missingRequiredAgents(state);
        if (!missing.isEmpty()) map.put("missingRequiredAgents", missing);
        if (state.mcpResults() != null && !state.mcpResults().isEmpty()) {
            map.put("mcpResults", state.mcpResults().stream().map(m -> Map.of(
                    "tool", m.tool(), "state", m.state(),
                    "error", m.error() == null ? "" : m.error(),
                    "failureKind", m.failureKind() == null ? "" : m.failureKind())).toList());
        }
        if (state.ragEvidence() != null && !state.ragEvidence().citations().isEmpty()) {
            map.put("ragSummary", Map.of(
                    "queries", state.ragEvidence().queries(),
                    "ranking", state.ragEvidence().ranking(),
                    "hitCount", state.ragEvidence().citations().size(),
                    "documents", state.ragEvidence().citations().stream()
                            .map(MultiAgentState.Citation::documentName).distinct().toList()));
        }
        if (state.ticketInfo() != null) map.put("ticketInfo", state.ticketInfo());
        if (state.approvalStatus() != null) map.put("approvalStatus", state.approvalStatus());
        return json.writeValueAsString(ToolData.redact(json.valueToTree(map)));
    }

    private String buildSynthesisContext(MultiAgentState state) {
        var map = new LinkedHashMap<String, Object>();
        map.put("originalRequest", state.originalRequest());
        if (!state.supplementalInputs().isEmpty()) map.put("supplementalInputs", state.supplementalInputs());
        map.put("completedTasks", state.completedTasks());
        if (!state.deviceInfo().isEmpty()) map.put("deviceInfo", state.deviceInfo());
        if (state.mcpResults() != null && !state.mcpResults().isEmpty()) {
            map.put("mcpResults", state.mcpResults().stream().map(m -> Map.of(
                    "tool", m.tool(),
                    "state", m.state(),
                    "dataset", m.dataset() == null ? "SIMULATED_COMPANY" : m.dataset(),
                    "error", m.error() == null ? "" : m.error())).toList());
        }
        if (state.diagnosis() != null) map.put("diagnosis", state.diagnosis());
        if (state.ragEvidence() != null && !state.ragEvidence().citations().isEmpty()) {
            map.put("ragEvidence", Map.of(
                    "queries", state.ragEvidence().queries(),
                    "ranking", state.ragEvidence().ranking(),
                    "warnings", state.ragEvidence().warnings(),
                    "citations", state.ragEvidence().citations().stream().limit(4).map(c -> Map.of(
                            "documentName", c.documentName(),
                            "heading", c.heading() == null ? "" : c.heading(),
                            "page", c.page() == null ? 0 : c.page(),
                            "excerpt", c.excerpt().substring(0, Math.min(320, c.excerpt().length())))).toList()));
        }
        if (state.ticketInfo() != null) map.put("ticketInfo", state.ticketInfo());
        if (state.approvalStatus() != null) map.put("approvalStatus", state.approvalStatus());
        return json.writeValueAsString(ToolData.redact(json.valueToTree(map)));
    }

    private static String defaultGoalFor(String agentId, MultiAgentState state) {
        return switch (agentId) {
            case KnowledgeAgent.ID -> "检索公司IT知识库与处理手册以回应请求：" + state.originalRequest();
            case DiagnosticAgent.ID -> "使用MCP工具排查用户请求中的设备、网络与VPN状态";
            case TicketAgent.ID -> "根据用户请求和已收集证据核查或创建工单";
            default -> state.originalRequest();
        };
    }

    private static String normalizeGoal(String goal) {
        return goal == null ? "" : goal.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static String nonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }
}
