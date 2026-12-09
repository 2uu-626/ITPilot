package com.itpilot.multiagent;

import com.itpilot.agent.AgentExecutor;
import com.itpilot.agent.AgentState;
import com.itpilot.agent.TimeoutPolicy;
import com.itpilot.mcp.McpClient;
import com.itpilot.model.ModelTaskRole;
import com.itpilot.multiagent.MultiAgentState.DiagnosisReport;
import com.itpilot.multiagent.MultiAgentState.McpResult;
import com.itpilot.tool.TicketTools;
import com.itpilot.tool.ToolData;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Specialist agent responsible for dynamic IT fault diagnosis across device, network, VPN, DNS,
 * service catalog, and incident history using read-only MCP diagnostic tools.
 */
@Component
public class DiagnosticAgent extends AbstractSpecialistAgent {
    public static final String ID = "diagnostic_agent";
    public static final String SIMULATED_NOTICE = "当前设备、网络与IT服务状态均来自模拟企业环境数据（SIMULATED_COMPANY）";
    private static final String SYSTEM_PROMPT = """
            你是ITPilot企业IT服务台的【故障诊断专家】，负责排查电脑、网络、VPN、DNS和企业IT服务故障。
            工具参数规范：
            - `mcp__get_device_info` 传 `{"deviceId":"DEV-0001"}`
            - `mcp__list_user_devices` 传 `{"userId":"USR-0001"}`
            - `mcp__search_fault_history` 必传关键词 `{"keyword":"VPN"}`
            - `mcp__get_service_status` 必传服务枚举 `{"service":"VPN|NETWORK|DNS|EMAIL|SSO"}`
            - `mcp__check_network_status`、`mcp__check_vpn_status`、`mcp__check_dns_status` 传 `{}`

            执行与停止规范：
            1. 仅调用用户问题明确涉及的 mcp__* 只读诊断工具；除非用户明确询问历史故障、用户设备列表、DNS或其它服务，否则禁止额外调用 mcp__search_fault_history、mcp__list_user_devices、mcp__check_dns_status 或 mcp__get_service_status。涉及设备、网络和VPN时，尽量在第一轮并行发起。
            2. 当用户请求的设备、办公网、VPN状态检查均已返回结果，或任何可选工具返回Schema错误/重复调用提示时，立即停止继续调用工具，直接输出最终诊断结论。
            3. 所有MCP诊断数据均为模拟企业环境数据（SIMULATED_COMPANY），最终诊断说明中必须明确标明“模拟企业数据”。
            4. 如果关键字段缺失（如需要设备编号但未知且无法通过其它信息排查）才调用 request_user_input，不得索取密码、验证码或密钥。
            5. 你没有创建或修改工单的权限；如工具不可用或发现服务端异常（如DEGRADED/OFFLINE），如实记录在未解决问题中并标注需要人工介入。
            6. 输出清晰的诊断结论，务必包含以下小节标题：
               - 故障现象：
               - 已执行检查：
               - 相关证据：
               - 可能原因：
               - 处理建议：
               - 未解决问题：
               - 是否需要人工介入：是 或 否
            """;

    private static final Map<String, String> MCP_LABELS = Map.of(
            "mcp__get_device_info", "查询设备信息",
            "mcp__list_user_devices", "查询用户设备列表",
            "mcp__check_network_status", "检查办公网状态",
            "mcp__check_vpn_status", "检查VPN服务状态",
            "mcp__check_dns_status", "检查DNS服务状态",
            "mcp__search_fault_history", "检索历史故障记录",
            "mcp__get_service_status", "查询IT服务状态");

    private final ObjectMapper json;

    public DiagnosticAgent(AgentExecutor executor, TimeoutPolicy timeouts, ObjectMapper json) {
        super(executor, timeouts);
        this.json = json;
    }

    @Override
    public AgentDescriptor descriptor() {
        return new AgentDescriptor(
                ID,
                "故障诊断专家",
                "设备、网络、VPN、DNS及服务故障排查专家",
                SYSTEM_PROMPT.strip(),
                "分析用户故障描述，调用MCP工具查询设备、网络、VPN、DNS及历史故障，动态排查并输出含现象、检查、证据、原因、建议、未决问题的诊断报告",
                Set.of("mcp__*", "request_user_input"),
                new AgentLimits(6, 10, false, true));
    }

    @Override
    public AgentOutput execute(MultiAgentState state, String goal, Map<String, Object> parameters,
                               MultiAgentRuntime runtime) throws Exception {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("originalRequest", state.originalRequest());
        payload.put("goal", goal);
        if (parameters != null && !parameters.isEmpty()) payload.put("parameters", parameters);
        if (!state.deviceInfo().isEmpty()) payload.put("knownDeviceInfo", state.deviceInfo());
        if (!state.supplementalInputs().isEmpty()) payload.put("supplementalInputs", state.supplementalInputs());
        if (!runtime.memorySummary().isBlank()) payload.put("conversationMemory", runtime.memorySummary());

        List<Message> messages = List.of(
                new SystemMessage(descriptor().systemPrompt()),
                new UserMessage("请根据以下信息开展故障排查，并按规范输出结构化诊断结论：\n"
                        + json.writeValueAsString(ToolData.redact(json.valueToTree(payload)))));

        Set<String> scopedTools = scopedToolsFor(state, goal);
        ReActResult run = runReAct(messages, runtime, scopedTools, ModelTaskRole.DIAGNOSTIC_AGENT);
        var outcome = run.outcome();
        if (outcome.state() == AgentState.WAITING_USER_INPUT) {
            return new AgentOutput(ID, descriptor().name(), AgentState.WAITING_USER_INPUT,
                    "需要用户补充故障排查信息", "", Map.of(), null, outcome.userQuestion(),
                    outcome.toolCalls(), run.elapsedMs(), outcome.lastToolFailureKind());
        }

        var mcpResults = new ArrayList<McpResult>();
        var deviceInfo = new LinkedHashMap<String, Object>(state.deviceInfo() == null ? Map.of() : state.deviceInfo());
        var checks = new LinkedHashSet<String>();
        var evidence = new ArrayList<String>();
        boolean serviceDegraded = false;
        boolean mcpFailed = false;

        for (TicketTools.Call call : outcome.toolCalls()) {
            if (!call.name().startsWith(McpClient.PREFIX)) continue;
            checks.add(MCP_LABELS.getOrDefault(call.name(), call.name()));
            Map<String, Object> argsMap = toMap(call.arguments());
            Map<String, Object> dataMap = toMap(call.result());
            String dataset = call.result() == null ? null : call.result().path("dataset").asText(null);
            String error = "FAILED".equals(call.state())
                    ? call.result().path("message").asText("MCP调用失败") : null;
            String failureKind = "FAILED".equals(call.state())
                    ? call.result().path("failureKind").asText(null) : null;
            mcpResults.add(new McpResult(call.name(), argsMap, call.state(), dataset, dataMap, error, failureKind, 0L));

            if ("FAILED".equals(call.state())) {
                mcpFailed = true;
                evidence.add(MCP_LABELS.getOrDefault(call.name(), call.name()) + "失败：" + error);
                continue;
            }
            if (call.result() != null) {
                JsonNode serviceStatus = call.result().path("serviceStatus");
                if (serviceStatus.isObject()) {
                    String svc = serviceStatus.path("service").asText();
                    String st = serviceStatus.path("status").asText();
                    String sum = serviceStatus.path("summary").asText();
                    String inc = serviceStatus.path("incidentId").asText("");
                    if (!"OPERATIONAL".equalsIgnoreCase(st)) serviceDegraded = true;
                    evidence.add("[模拟] %s 服务状态=%s%s：%s".formatted(
                            svc, st, inc.isBlank() ? "" : "（" + inc + "）", sum));
                }
                JsonNode devices = call.result().path("devices");
                if (devices.isArray() && !devices.isEmpty()) {
                    JsonNode first = devices.get(0);
                    deviceInfo.putAll(toMap(first));
                    String devId = first.path("deviceId").asText();
                    String devStatus = first.path("status").asText();
                    if ("OFFLINE".equalsIgnoreCase(devStatus)) serviceDegraded = true;
                    evidence.add("[模拟] 设备 %s（%s，%s，%s）".formatted(
                            devId, first.path("os").asText(), devStatus, first.path("site").asText()));
                }
                JsonNode incidents = call.result().path("incidents");
                if (incidents.isArray()) {
                    for (JsonNode inc : incidents) {
                        evidence.add("[模拟] 历史故障 %s：%s - %s".formatted(
                                inc.path("incidentId").asText(), inc.path("title").asText(), inc.path("summary").asText()));
                    }
                }
            }
        }

        DiagnosisReport report = buildReport(state.originalRequest(), run.answerText(),
                List.copyOf(checks), List.copyOf(evidence), serviceDegraded, mcpFailed);
        var structured = new LinkedHashMap<String, Object>();
        structured.put("mcpResults", List.copyOf(mcpResults));
        structured.put("deviceInfo", Map.copyOf(deviceInfo));
        structured.put("diagnosis", report);

        return reqMap(structured, run, outcome, report);
    }

    static Set<String> scopedToolsFor(MultiAgentState state, String goal) {
        if (state.executionMode() == ExecutionMode.FIXED_WORKFLOW) {
            return Set.of("mcp__*", "request_user_input");
        }
        String combined = (state.originalRequest() == null ? "" : state.originalRequest())
                + (goal == null || goal.isBlank() ? "" : " " + goal);
        TaskRequirements req = TaskRequirements.analyze(combined, state.supplementalInputs());
        boolean deviceKnown = state.deviceInfo() != null && !state.deviceInfo().isEmpty();
        return req.scopedDiagnosticTools(deviceKnown);
    }

    private AgentOutput reqMap(LinkedHashMap<String, Object> structured, ReActResult run,
                               AgentExecutor.ExecutionOutcome outcome, DiagnosisReport report) {
        return new AgentOutput(
                ID,
                descriptor().name(),
                outcome.state(),
                report.summary(),
                run.answerText(),
                Map.copyOf(structured),
                null,
                null,
                outcome.toolCalls(),
                run.elapsedMs(),
                outcome.lastToolFailureKind());
    }

    private DiagnosisReport buildReport(String request, String answerText, List<String> checks,
                                        List<String> evidence, boolean serviceDegraded, boolean mcpFailed) {
        List<String> causes = extractBullets(answerText, "可能原因");
        List<String> recommendations = extractBullets(answerText, "处理建议");
        List<String> unresolved = extractBullets(answerText, "未解决问题");
        String symptom = firstSectionLine(answerText, "故障现象");
        if (symptom.isBlank()) symptom = request;

        boolean needsHuman = serviceDegraded || mcpFailed
                || answerText.contains("需要人工介入：是")
                || answerText.contains("需要人工介入: 是")
                || answerText.contains("创建工单")
                || answerText.contains("网络管理员");

        if (unresolved.isEmpty() && serviceDegraded) {
            unresolved = List.of("服务端存在降级或异常（见模拟诊断证据），需进一步人工排查或提交工单");
        }
        if (causes.isEmpty() && !evidence.isEmpty()) {
            causes = evidence.stream().limit(2).toList();
        }
        String summary = checks.isEmpty()
                ? "已完成故障分析（" + (needsHuman ? "建议人工介入" : "给出排查建议") + "）"
                : "已执行 %d 项模拟环境检查（%s），%s".formatted(
                        checks.size(), String.join("、", checks),
                        serviceDegraded ? "发现异常并建议人工介入" : mcpFailed ? "部分诊断工具失败" : "诊断完成");
        return new DiagnosisReport(
                symptom,
                checks,
                evidence,
                causes,
                recommendations,
                unresolved,
                needsHuman,
                SIMULATED_NOTICE,
                summary);
    }

    private static String firstSectionLine(String text, String heading) {
        List<String> lines = extractBullets(text, heading);
        return lines.isEmpty() ? "" : lines.getFirst();
    }

    private static List<String> extractBullets(String text, String heading) {
        if (text == null || text.isBlank()) return List.of();
        var items = new ArrayList<String>();
        boolean active = false;
        for (String rawLine : text.split("\\r?\\n")) {
            String line = rawLine.strip();
            if (line.isEmpty()) continue;
            String normalized = line.replaceAll("^[#*\\-\\s]+", "");
            if (normalized.startsWith(heading)) {
                active = true;
                int colon = normalized.indexOf('：');
                if (colon < 0) colon = normalized.indexOf(':');
                if (colon >= 0 && colon + 1 < normalized.length()) {
                    String rest = normalized.substring(colon + 1).strip();
                    if (!rest.isEmpty() && !rest.equals("无")) items.add(rest);
                }
                continue;
            }
            if (active && isSectionHeader(normalized)) {
                break;
            }
            if (active) {
                String clean = line.replaceFirst("^[-*•\\d.、]+\\s*", "").strip();
                if (!clean.isEmpty() && !clean.equals("无")) items.add(clean);
            }
        }
        return items.stream().limit(5).toList();
    }

    private static boolean isSectionHeader(String line) {
        for (String title : List.of("故障现象", "已执行检查", "相关证据", "可能原因", "处理建议", "未解决问题", "是否需要人工介入")) {
            if (line.startsWith(title)) return true;
        }
        return false;
    }

    private Map<String, Object> toMap(JsonNode node) {
        if (node == null || !node.isObject()) return Map.of();
        return json.convertValue(node, new TypeReference<>() {});
    }
}
