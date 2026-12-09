package com.itpilot.multiagent;

import com.itpilot.agent.AgentState;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Zero-cost deterministic task requirement extractor used by {@link TaskRouter},
 * {@link SupervisorAgent}, and specialist tool pruning to guarantee required subtasks
 * (such as user-requested handbook lookups) are neither omitted nor bloated with unused tools.
 */
public record TaskRequirements(
        boolean requiresKnowledge,
        boolean requiresDiagnosis,
        boolean requiresTicketRead,
        boolean requiresTicketWrite,
        boolean conditionalTicketWrite,
        boolean negatedTicketWrite,
        boolean needsDevice,
        boolean needsUserDevices,
        boolean needsNetwork,
        boolean needsVpn,
        boolean needsDns,
        boolean needsFaultHistory,
        boolean needsServiceStatus,
        boolean hasExplicitDeviceId
) {
    private static final Pattern DEVICE_ID_PATTERN = Pattern.compile("\\bDEV-\\d+\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern USER_ID_PATTERN = Pattern.compile("\\bUSR-\\d+\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern TICKET_ID_PATTERN = Pattern.compile("\\bIT-\\d+\\b", Pattern.CASE_INSENSITIVE);

    private static final Pattern KNOWLEDGE_PATTERN = Pattern.compile(
            "(?is)(手册|操作指南|处理指南|知识库|规章|规范|规定|制度|政策|faq|文档|验证码.{0,12}(有效期|多久|多少秒)|有效期.{0,12}(多少|多久)|核查.{0,10}手册|检索.{0,10}(手册|知识|文档|资料)|查一下.{0,10}(手册|规定|资料))");

    private static final Pattern TICKET_READ_PATTERN = Pattern.compile(
            "(?is)((查询|查看|查一下|核查|获取|列出|汇总).{0,16}工单|工单.{0,16}(状态|详情|列表|处理情况|业务状态)|最近\\s*\\d+\\s*条工单|\\bIT-\\d+\\b|编号\\s*\\d{1,8})");

    private static final Pattern NEGATED_TICKET_WRITE = Pattern.compile(
            "(?is)((不用|无需|不要|不需要|别|勿).{0,8}(创建|建立|新建|提交|生成|开立?|修改|更新).{0,8}工单|不用建单|无需建单|不做建单)");

    private static final Pattern TICKET_WRITE_PATTERN = Pattern.compile(
            "(?is)((创建|新建|建立|提交|生成|开立|升级|修改|更新|关闭).{0,14}工单|(高优先级|普通优先级|低优先级).{0,6}工单)");

    private static final Pattern DIAGNOSIS_PATTERN = Pattern.compile(
            "(?is)(\\bDEV-\\d+\\b|\\bUSR-\\d+\\b|(检查|排查|查询|核查|检测).{0,14}(设备|电脑|办公网|网络|vpn|dns|服务状态|历史故障|故障)|"
                    + "(设备|电脑|办公网|网络|vpn|dns).{0,10}(状态|故障|异常|连不上|无法连接|断网|间歇失败|打不开|失联)|"
                    + "我的电脑.{0,10}(连不上|故障|异常|问题))");

    public static TaskRequirements analyze(String originalRequest, List<String> supplementalInputs) {
        var sb = new StringBuilder(originalRequest == null ? "" : originalRequest);
        if (supplementalInputs != null && !supplementalInputs.isEmpty()) {
            for (String extra : supplementalInputs) {
                if (extra != null && !extra.isBlank()) sb.append(' ').append(extra);
            }
        }
        String text = sb.toString().strip();
        String low = text.toLowerCase(Locale.ROOT);

        boolean explicitDeviceId = DEVICE_ID_PATTERN.matcher(text).find();
        boolean explicitUserId = USER_ID_PATTERN.matcher(text).find();

        boolean reqKnowledge = KNOWLEDGE_PATTERN.matcher(text).find();
        boolean negatedWrite = NEGATED_TICKET_WRITE.matcher(text).find();
        boolean reqTicketWrite = !negatedWrite && TICKET_WRITE_PATTERN.matcher(text).find();
        boolean condTicketWrite = reqTicketWrite
                && (text.contains("如果不能解决") || text.contains("若不能解决") || text.contains("无法解决")
                || text.contains("如需升级") || text.contains("如果存在异常"));
        boolean reqTicketRead = TICKET_READ_PATTERN.matcher(text).find() && !reqTicketWrite;
        if (!reqTicketRead && TICKET_ID_PATTERN.matcher(text).find()) {
            reqTicketRead = !reqTicketWrite;
        }

        boolean explicitNoDiag = text.contains("不需要做设备诊断") || text.contains("不用设备诊断") || text.contains("无需诊断");
        boolean reqDiagnosis = !explicitNoDiag && DIAGNOSIS_PATTERN.matcher(text).find();

        boolean needsDevice = reqDiagnosis && (explicitDeviceId || containsAny(low, "设备", "电脑", "主机", "终端"));
        boolean needsUserDevices = reqDiagnosis && (explicitUserId || containsAny(text, "名下设备", "用户设备", "所有设备"));
        boolean needsNetwork = reqDiagnosis && containsAny(low, "网络", "办公网", "断网", "内网连通");
        boolean needsVpn = reqDiagnosis && low.contains("vpn");
        boolean needsDns = reqDiagnosis && containsAny(low, "dns", "域名解析", "解析失败");
        boolean needsFaultHistory = reqDiagnosis && containsAny(text, "历史故障", "过往故障", "类似故障", "故障记录", "故障历史");
        boolean needsServiceStatus = reqDiagnosis && containsAny(low, "email", "邮件服务", "sso", "单点登录", "it服务目录", "所有服务", "各服务状态");

        return new TaskRequirements(
                reqKnowledge, reqDiagnosis, reqTicketRead, reqTicketWrite, condTicketWrite, negatedWrite,
                needsDevice, needsUserDevices, needsNetwork, needsVpn, needsDns, needsFaultHistory,
                needsServiceStatus, explicitDeviceId);
    }

    public int diagnosticDomainCount() {
        int domains = 0;
        if (needsDevice) domains++;
        if (needsUserDevices) domains++;
        if (needsNetwork) domains++;
        if (needsVpn) domains++;
        if (needsDns) domains++;
        if (needsFaultHistory) domains++;
        if (needsServiceStatus) domains++;
        return domains;
    }

    public List<String> requiredAgents() {
        var list = new ArrayList<String>(3);
        if (requiresDiagnosis) list.add(DiagnosticAgent.ID);
        if (requiresKnowledge) list.add(KnowledgeAgent.ID);
        if (requiresTicketRead || requiresTicketWrite) list.add(TicketAgent.ID);
        return List.copyOf(list);
    }

    public Set<String> scopedDiagnosticTools(boolean deviceKnownInState) {
        var allowed = new LinkedHashSet<String>();
        if (needsDevice) allowed.add("mcp__get_device_info");
        if (needsUserDevices) allowed.add("mcp__list_user_devices");
        if (needsNetwork || (needsVpn && !needsDns && !needsServiceStatus && !needsUserDevices && !needsFaultHistory)) {
            // Standard VPN + office network checks keep cross-agent VPN diagnosis fast and complete.
            if (needsNetwork || needsDevice) allowed.add("mcp__check_network_status");
        }
        if (needsVpn) allowed.add("mcp__check_vpn_status");
        if (needsDns) allowed.add("mcp__check_dns_status");
        if (needsFaultHistory) allowed.add("mcp__search_fault_history");
        if (needsServiceStatus) allowed.add("mcp__get_service_status");

        if (allowed.isEmpty()) {
            allowed.add("mcp__get_device_info");
            allowed.add("mcp__check_network_status");
            allowed.add("mcp__check_vpn_status");
        }
        if (!hasExplicitDeviceId && !deviceKnownInState && !needsVpn && !needsNetwork && !needsDns) {
            allowed.add("request_user_input");
        } else if (needsDevice && !hasExplicitDeviceId && !deviceKnownInState) {
            allowed.add("request_user_input");
        }
        return Set.copyOf(allowed);
    }

    public static List<String> missingRequiredAgents(MultiAgentState state) {
        if (state == null) return List.of();
        TaskRequirements req = analyze(state.originalRequest(), state.supplementalInputs());
        List<String> declared = (state.requiredAgents() != null && !state.requiredAgents().isEmpty())
                ? state.requiredAgents()
                : req.requiredAgents();
        if (declared.isEmpty()) return List.of();

        Set<String> completed = new LinkedHashSet<>();
        if (state.completedTasks() != null) {
            for (var task : state.completedTasks()) {
                if (!AgentState.WAITING_USER_INPUT.name().equals(task.status())) {
                    completed.add(task.agentId());
                }
            }
        }

        var missing = new ArrayList<String>();
        for (String agentId : declared) {
            if (completed.contains(agentId)) continue;
            if (TicketAgent.ID.equals(agentId) && state.approvalStatus() != null) {
                continue;
            }
            if (TicketAgent.ID.equals(agentId) && req.conditionalTicketWrite() && !req.requiresTicketRead()
                    && state.diagnosis() != null
                    && !state.diagnosis().needsHumanIntervention()
                    && (state.diagnosis().unresolvedIssues() == null || state.diagnosis().unresolvedIssues().isEmpty())
                    && state.mcpResults() != null && !state.mcpResults().isEmpty()
                    && state.mcpResults().stream().allMatch(m -> "EXECUTED".equals(m.state()))) {
                continue;
            }
            missing.add(agentId);
        }
        return List.copyOf(missing);
    }

    public boolean looksLikeEnterpriseItFaq(String raw) {
        if (raw == null || raw.isBlank()) return false;
        String low = raw.toLowerCase(Locale.ROOT);
        return containsAny(low, "公司", "企业", "vpn", "打印机", "内网", "邮箱", "wifi", "门禁", "密码策略",
                "软件安装", "多因素", "mfa", "验证码", "工单流程", "报修");
    }

    public boolean looksLikeCasualChat(String raw) {
        if (raw == null) return true;
        String t = raw.strip().toLowerCase(Locale.ROOT);
        if (t.length() <= 16 && containsAny(t, "你好", "您好", "hello", "hi", "hey", "谢谢", "再见", "拜拜",
                "你是谁", "你能做什么", "早上好", "下午好", "晚上好", "ok", "好的")) {
            return true;
        }
        return containsAny(t, "写一首", "讲个笑话", "什么是", "解释一下", "帮我润色", "翻译一下")
                && !looksLikeEnterpriseItFaq(raw);
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String needle : needles) {
            if (haystack.contains(needle)) return true;
        }
        return false;
    }
}
