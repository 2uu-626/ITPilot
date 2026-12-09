package com.itpilot.multiagent;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.itpilot.agent.AgentState;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared structured task state exchanged among Supervisor and specialist agents.
 * Serialized with Jackson 3 for persistence and passed as plain JSON inside Spring AI Alibaba OverAllState.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record MultiAgentState(
        ExecutionMode executionMode,
        String originalRequest,
        String currentGoal,
        String currentAgent,
        List<TaskRecord> completedTasks,
        List<String> pendingTasks,
        List<String> requiredAgents,
        Map<String, Object> deviceInfo,
        RagEvidence ragEvidence,
        List<McpResult> mcpResults,
        DiagnosisReport diagnosis,
        TicketInfo ticketInfo,
        ApprovalInfo approvalStatus,
        List<HandoffRecord> handoffs,
        SupervisorDecision lastDecision,
        int dispatchCount,
        Map<String, Integer> agentDispatchCounts,
        List<String> recentDispatchSignatures,
        String lastAgentId,
        String lastAgentAnswer,
        AgentState runState,
        String failureKind,
        String failureMessage,
        String finalAnswer,
        String pendingQuestion,
        List<String> supplementalInputs
) {
    public MultiAgentState {
        completedTasks = completedTasks == null ? List.of() : List.copyOf(completedTasks);
        pendingTasks = pendingTasks == null ? List.of() : List.copyOf(pendingTasks);
        requiredAgents = requiredAgents == null ? List.of() : List.copyOf(requiredAgents);
        deviceInfo = deviceInfo == null ? Map.of() : Map.copyOf(deviceInfo);
        ragEvidence = ragEvidence == null ? RagEvidence.empty() : ragEvidence;
        mcpResults = mcpResults == null ? List.of() : List.copyOf(mcpResults);
        handoffs = handoffs == null ? List.of() : List.copyOf(handoffs);
        agentDispatchCounts = agentDispatchCounts == null ? Map.of() : Map.copyOf(agentDispatchCounts);
        recentDispatchSignatures = recentDispatchSignatures == null ? List.of() : List.copyOf(recentDispatchSignatures);
        supplementalInputs = supplementalInputs == null ? List.of() : List.copyOf(supplementalInputs);
    }

    public record TaskRecord(int step, String agentId, String agentName, String goal, String status,
                             String summary, long elapsedMs, List<String> toolsUsed) {}

    public record Citation(String reference, long chunkId, long documentId, String documentName, int ordinal,
                           Integer page, String heading, String excerpt, double rankScore, Double rerankScore) {}

    public record RagEvidence(List<String> queries, String ranking, List<String> warnings, List<Citation> citations) {
        public static RagEvidence empty() {
            return new RagEvidence(List.of(), "NONE", List.of(), List.of());
        }
    }

    public record McpResult(String tool, Map<String, Object> arguments, String state, String dataset,
                            Map<String, Object> data, String error, String failureKind, long elapsedMs) {}

    public record DiagnosisReport(String symptom, List<String> checksPerformed, List<String> evidence,
                                  List<String> probableCauses, List<String> recommendations,
                                  List<String> unresolvedIssues, boolean needsHumanIntervention,
                                  String simulatedDataNotice, String summary) {}

    public record TicketInfo(Long ticketId, String ticketNumber, String title, String description,
                             String priority, String status, String statusLabel,
                             String linkedDiagnosisSummary, String action) {}

    public record ApprovalInfo(String approvalId, String toolName, String state, String label,
                               Long ticketId, String ticketNumber) {}

    public record HandoffRecord(int step, String fromAgent, String toAgent, String goal, String reason,
                                Map<String, Object> parameters, String resultSummary, long elapsedMs) {}

    public record SupervisorDecision(String complexity, String intent, String nextNode, String goal,
                                     Map<String, Object> parameters, String stopCondition, String reason,
                                     boolean useLastAgentAnswer, String question) {}

    public static MultiAgentState initial(ExecutionMode mode, String originalRequest) {
        String req = originalRequest == null ? "" : originalRequest;
        List<String> required = TaskRequirements.analyze(req, List.of()).requiredAgents();
        return new MultiAgentState(
                mode == null ? ExecutionMode.MULTI_AGENT : mode,
                req,
                req,
                "supervisor",
                List.of(),
                required,
                required,
                Map.of(),
                RagEvidence.empty(),
                List.of(),
                null,
                null,
                null,
                List.of(),
                null,
                0,
                Map.of(),
                List.of(),
                null,
                null,
                AgentState.RUNNING,
                null,
                null,
                null,
                null,
                List.of()
        );
    }

    public MultiAgentState withDecision(SupervisorDecision decision, String signature, boolean countDispatch) {
        int nextDispatch = countDispatch ? dispatchCount + 1 : dispatchCount;
        var counts = new LinkedHashMap<String, Integer>(agentDispatchCounts == null ? Map.of() : agentDispatchCounts);
        if (countDispatch && decision != null && decision.nextNode() != null) {
            counts.merge(decision.nextNode(), 1, Integer::sum);
        }
        var sigs = new ArrayList<String>(recentDispatchSignatures == null ? List.of() : recentDispatchSignatures);
        if (countDispatch && signature != null && !signature.isBlank()) {
            sigs.add(signature);
        }
        String nextAgent = decision != null && decision.nextNode() != null ? decision.nextNode() : currentAgent;
        String nextGoal = decision != null && decision.goal() != null && !decision.goal().isBlank()
                ? decision.goal() : currentGoal;
        return new MultiAgentState(
                executionMode, originalRequest, nextGoal, nextAgent,
                completedTasks, pendingTasks, requiredAgents, deviceInfo, ragEvidence, mcpResults,
                diagnosis, ticketInfo, approvalStatus, handoffs, decision,
                nextDispatch, counts, sigs,
                lastAgentId, lastAgentAnswer, runState, failureKind, failureMessage,
                finalAnswer, pendingQuestion, supplementalInputs
        );
    }

    public MultiAgentState withRunControl(String currentAgent, AgentState runState,
                                          String failureKind, String failureMessage,
                                          String pendingQuestion, String finalAnswer) {
        return new MultiAgentState(
                executionMode, originalRequest, currentGoal, currentAgent,
                completedTasks, pendingTasks, requiredAgents, deviceInfo, ragEvidence, mcpResults,
                diagnosis, ticketInfo, approvalStatus, handoffs, lastDecision,
                dispatchCount, agentDispatchCounts, recentDispatchSignatures,
                lastAgentId, lastAgentAnswer, runState, failureKind, failureMessage,
                finalAnswer, pendingQuestion, supplementalInputs
        );
    }

    public MultiAgentState withPendingTasks(List<String> updatedPending) {
        return new MultiAgentState(
                executionMode, originalRequest, currentGoal, currentAgent,
                completedTasks, updatedPending, requiredAgents, deviceInfo, ragEvidence, mcpResults,
                diagnosis, ticketInfo, approvalStatus, handoffs, lastDecision,
                dispatchCount, agentDispatchCounts, recentDispatchSignatures,
                lastAgentId, lastAgentAnswer, runState, failureKind, failureMessage,
                finalAnswer, pendingQuestion, supplementalInputs
        );
    }

    public MultiAgentState withResumedApproval(ApprovalInfo approval, TicketInfo ticket, String note) {
        var tasks = new ArrayList<TaskRecord>(completedTasks == null ? List.of() : completedTasks);
        if (ticket != null) {
            tasks.add(new TaskRecord(tasks.size() + 1, "ticket_agent", "工单管理专家",
                    "人工审批确认并执行工单操作", "EXECUTED", note, 0L,
                    approval != null && approval.toolName() != null ? List.of(approval.toolName()) : List.of()));
        }
        return new MultiAgentState(
                executionMode, originalRequest, currentGoal, "supervisor",
                tasks, List.of(), requiredAgents, deviceInfo, ragEvidence, mcpResults,
                diagnosis, ticket != null ? ticket : ticketInfo,
                approval != null ? approval : approvalStatus,
                handoffs, lastDecision, dispatchCount, agentDispatchCounts, List.of(),
                "ticket_agent", lastAgentAnswer, AgentState.RUNNING, null, null,
                finalAnswer, null, supplementalInputs
        );
    }

    public MultiAgentState withSupplementalInput(String input) {
        var inputs = new ArrayList<String>(supplementalInputs == null ? List.of() : supplementalInputs);
        if (input != null && !input.isBlank()) {
            inputs.add(input.strip());
        }
        List<String> refreshedRequired = TaskRequirements.analyze(originalRequest, inputs).requiredAgents();
        // 收到用户补充信息后允许重新调度同一专业智能体。
        return new MultiAgentState(
                executionMode, originalRequest, currentGoal, "supervisor",
                completedTasks, refreshedRequired, refreshedRequired, deviceInfo, ragEvidence, mcpResults,
                diagnosis, ticketInfo, approvalStatus, handoffs, lastDecision,
                dispatchCount, Map.of(), List.of(),
                null, lastAgentAnswer, AgentState.RUNNING, null, null,
                finalAnswer, null, inputs
        );
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    public static final class Builder {
        private ExecutionMode executionMode;
        private String originalRequest;
        private String currentGoal;
        private String currentAgent;
        private List<TaskRecord> completedTasks;
        private List<String> pendingTasks;
        private List<String> requiredAgents;
        private Map<String, Object> deviceInfo;
        private RagEvidence ragEvidence;
        private List<McpResult> mcpResults;
        private DiagnosisReport diagnosis;
        private TicketInfo ticketInfo;
        private ApprovalInfo approvalStatus;
        private List<HandoffRecord> handoffs;
        private SupervisorDecision lastDecision;
        private int dispatchCount;
        private Map<String, Integer> agentDispatchCounts;
        private List<String> recentDispatchSignatures;
        private String lastAgentId;
        private String lastAgentAnswer;
        private AgentState runState;
        private String failureKind;
        private String failureMessage;
        private String finalAnswer;
        private String pendingQuestion;
        private List<String> supplementalInputs;

        private Builder(MultiAgentState s) {
            this.executionMode = s.executionMode;
            this.originalRequest = s.originalRequest;
            this.currentGoal = s.currentGoal;
            this.currentAgent = s.currentAgent;
            this.completedTasks = new ArrayList<>(s.completedTasks == null ? List.of() : s.completedTasks);
            this.pendingTasks = new ArrayList<>(s.pendingTasks == null ? List.of() : s.pendingTasks);
            this.requiredAgents = new ArrayList<>(s.requiredAgents == null ? List.of() : s.requiredAgents);
            this.deviceInfo = new LinkedHashMap<>(s.deviceInfo == null ? Map.of() : s.deviceInfo);
            this.ragEvidence = s.ragEvidence == null ? RagEvidence.empty() : s.ragEvidence;
            this.mcpResults = new ArrayList<>(s.mcpResults == null ? List.of() : s.mcpResults);
            this.diagnosis = s.diagnosis;
            this.ticketInfo = s.ticketInfo;
            this.approvalStatus = s.approvalStatus;
            this.handoffs = new ArrayList<>(s.handoffs == null ? List.of() : s.handoffs);
            this.lastDecision = s.lastDecision;
            this.dispatchCount = s.dispatchCount;
            this.agentDispatchCounts = new LinkedHashMap<>(s.agentDispatchCounts == null ? Map.of() : s.agentDispatchCounts);
            this.recentDispatchSignatures = new ArrayList<>(s.recentDispatchSignatures == null ? List.of() : s.recentDispatchSignatures);
            this.lastAgentId = s.lastAgentId;
            this.lastAgentAnswer = s.lastAgentAnswer;
            this.runState = s.runState;
            this.failureKind = s.failureKind;
            this.failureMessage = s.failureMessage;
            this.finalAnswer = s.finalAnswer;
            this.pendingQuestion = s.pendingQuestion;
            this.supplementalInputs = new ArrayList<>(s.supplementalInputs == null ? List.of() : s.supplementalInputs);
        }

        public Builder currentGoal(String v) { this.currentGoal = v; return this; }
        public Builder currentAgent(String v) { this.currentAgent = v; return this; }
        public Builder addCompletedTask(TaskRecord v) { this.completedTasks.add(v); return this; }
        public Builder pendingTasks(List<String> v) { this.pendingTasks = new ArrayList<>(v); return this; }
        public Builder putDeviceInfo(Map<String, Object> v) { this.deviceInfo.putAll(v); return this; }
        public Builder ragEvidence(RagEvidence v) { this.ragEvidence = v; return this; }
        public Builder addMcpResults(List<McpResult> v) { this.mcpResults.addAll(v); return this; }
        public Builder diagnosis(DiagnosisReport v) { this.diagnosis = v; return this; }
        public Builder ticketInfo(TicketInfo v) { this.ticketInfo = v; return this; }
        public Builder approvalStatus(ApprovalInfo v) { this.approvalStatus = v; return this; }
        public Builder addHandoff(HandoffRecord v) { this.handoffs.add(v); return this; }
        public Builder lastDecision(SupervisorDecision v) { this.lastDecision = v; return this; }
        public Builder lastAgentId(String v) { this.lastAgentId = v; return this; }
        public Builder lastAgentAnswer(String v) { this.lastAgentAnswer = v; return this; }
        public Builder runState(AgentState v) { this.runState = v; return this; }
        public Builder failureKind(String v) { this.failureKind = v; return this; }
        public Builder failureMessage(String v) { this.failureMessage = v; return this; }
        public Builder finalAnswer(String v) { this.finalAnswer = v; return this; }
        public Builder pendingQuestion(String v) { this.pendingQuestion = v; return this; }

        public MultiAgentState build() {
            return new MultiAgentState(
                    executionMode, originalRequest, currentGoal, currentAgent,
                    completedTasks, pendingTasks, requiredAgents, deviceInfo,
                    ragEvidence, mcpResults, diagnosis, ticketInfo, approvalStatus,
                    handoffs, lastDecision, dispatchCount,
                    agentDispatchCounts, recentDispatchSignatures,
                    lastAgentId, lastAgentAnswer, runState, failureKind, failureMessage,
                    finalAnswer, pendingQuestion, supplementalInputs
            );
        }
    }
}
