package com.itpilot.model;

import com.itpilot.agent.FailureKind;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Resilience4j circuit breaker governance, retry backoff policy, and strict actual-vs-estimated
 * model call observability backed by {@code ai_model_call_log}.
 */
@Service
public class ModelResilienceService {
    private static final Logger log = LoggerFactory.getLogger(ModelResilienceService.class);

    public record CallLogEntry(
            String traceId,
            Long conversationId,
            Long messageId,
            java.util.UUID agentRunId,
            String executionMode,
            String agentName,
            ModelTaskRole taskRole,
            String modelId,
            String modelName,
            String provider,
            String status,
            FailureKind failureKind,
            String errorMessage,
            Integer httpStatus,
            long latencyMs,
            Long firstTokenMs,
            Integer actualPromptTokens,
            Integer actualCompletionTokens,
            Integer actualTotalTokens,
            Integer estimatedInputTokens,
            int retryAttempt,
            boolean isFallback,
            String fallbackFromModelId,
            String circuitState
    ) {}

    public record ModelHealthMetrics(
            String modelId,
            String name,
            String provider,
            String modelName,
            boolean enabled,
            boolean isDefault,
            int priority,
            String circuitState,
            String healthStatus,
            long callCount,
            long successCount,
            long failureCount,
            long avgLatencyMs,
            Long avgFirstTokenMs,
            Long actualPromptTokens,
            Long actualCompletionTokens,
            Long actualTotalTokens,
            long estimatedInputTokens,
            long retryCount,
            long circuitBreaks,
            long fallbackCount,
            String lastError,
            OffsetDateTime lastFailureAt
    ) {}

    public record CallLogView(
            long id,
            String traceId,
            Long conversationId,
            Long messageId,
            String executionMode,
            String agentName,
            String taskRole,
            String modelId,
            String modelName,
            String provider,
            String status,
            String failureKind,
            String errorMessage,
            Integer httpStatus,
            long latencyMs,
            Long firstTokenMs,
            Integer actualPromptTokens,
            Integer actualCompletionTokens,
            Integer actualTotalTokens,
            Integer estimatedInputTokens,
            int retryAttempt,
            boolean isFallback,
            String fallbackFromModelId,
            String circuitState,
            OffsetDateTime createdAt
    ) {}

    public record SummaryMetrics(
            long totalCalls,
            long successCalls,
            long failedCalls,
            long retryCount,
            long circuitBreaks,
            long fallbackCount,
            long avgLatencyMs,
            Long avgFirstTokenMs,
            Long actualTotalTokens,
            long estimatedInputTokens
    ) {}

    public record ObservabilityReport(
            SummaryMetrics summary,
            List<ModelHealthMetrics> models,
            List<CallLogView> recentFailures,
            List<CallLogView> recentCalls
    ) {}

    private record AggregateRow(
            String modelId,
            long callCount,
            long successCount,
            long failureCount,
            long avgLatencyMs,
            Long avgFirstTokenMs,
            Long actualPromptTokens,
            Long actualCompletionTokens,
            Long actualTotalTokens,
            long estimatedInputTokens,
            long retryCount,
            long circuitBreaks,
            long fallbackCount
    ) {}

    private record LastErrorState(String error, OffsetDateTime at) {}

    private final JdbcTemplate jdbc;
    private final CircuitBreakerRegistry registry;
    private final int maxRetries;
    private final long retryBaseDelayMs;
    private final Map<String, LastErrorState> recentErrors = new ConcurrentHashMap<>();

    @Autowired
    public ModelResilienceService(JdbcTemplate jdbc, Environment env) {
        this(
                jdbc,
                readInt(env, "ITPILOT_CB_FAILURE_RATE_THRESHOLD", 50, 10, 100),
                readInt(env, "ITPILOT_CB_MIN_CALLS", 3, 2, 50),
                readInt(env, "ITPILOT_CB_SLIDING_WINDOW_SIZE", 6, 2, 100),
                readLong(env, "ITPILOT_CB_WAIT_OPEN_MS", 30_000L, 300L, 300_000L),
                readInt(env, "ITPILOT_CB_HALF_OPEN_CALLS", 2, 1, 20),
                readInt(env, "ITPILOT_MODEL_MAX_RETRIES", 2, 0, 4),
                readLong(env, "ITPILOT_MODEL_RETRY_BASE_DELAY_MS", 500L, 50L, 3000L)
        );
    }

    public ModelResilienceService(
            JdbcTemplate jdbc,
            int failureRateThreshold,
            int minimumNumberOfCalls,
            int slidingWindowSize,
            long waitOpenMs,
            int halfOpenCalls,
            int maxRetries,
            long retryBaseDelayMs
    ) {
        this.jdbc = jdbc;
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .failureRateThreshold(failureRateThreshold)
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(Math.max(minimumNumberOfCalls, slidingWindowSize))
                .minimumNumberOfCalls(minimumNumberOfCalls)
                .waitDurationInOpenState(Duration.ofMillis(waitOpenMs))
                .permittedNumberOfCallsInHalfOpenState(halfOpenCalls)
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .build();
        this.registry = CircuitBreakerRegistry.of(config);
        this.maxRetries = maxRetries;
        this.retryBaseDelayMs = retryBaseDelayMs;
    }

    public CircuitBreaker breaker(String modelId) {
        return registry.circuitBreaker(modelId == null || modelId.isBlank() ? ChatModelRegistry.DEFAULT_ID : modelId);
    }

    public String circuitState(String modelId) {
        return breaker(modelId).getState().name();
    }

    public void resetCircuit(String modelId) {
        breaker(modelId).reset();
        recentErrors.remove(modelId);
    }

    public int maxRetries() {
        return maxRetries;
    }

    public long backoffMs(int attempt) {
        return Math.min(4_000L, retryBaseDelayMs * (1L << Math.min(4, Math.max(0, attempt))));
    }

    public boolean shouldRecordCircuitError(FailureKind kind) {
        if (kind == null) return false;
        return switch (kind) {
            case MODEL_CONNECT_TIMEOUT, MODEL_STREAM_TIMEOUT, MODEL_RATE_LIMITED,
                    MODEL_SERVICE_ERROR, MODEL_UNAVAILABLE -> true;
            default -> false;
        };
    }

    public String healthStatus(String modelId, boolean configured) {
        if (!configured) return "UNCONFIGURED";
        return switch (breaker(modelId).getState()) {
            case OPEN, FORCED_OPEN -> "UNHEALTHY";
            case HALF_OPEN -> "DEGRADED";
            default -> "HEALTHY";
        };
    }

    public void recordCall(CallLogEntry entry) {
        if ("FAILED".equals(entry.status()) || "CIRCUIT_OPEN".equals(entry.status())) {
            String err = entry.errorMessage() != null ? entry.errorMessage()
                    : (entry.failureKind() != null ? entry.failureKind().displayName() : "调用失败");
            recentErrors.put(entry.modelId(), new LastErrorState(clip(err, 220), OffsetDateTime.now()));
        }
        if (jdbc == null) return;
        try {
            jdbc.update("""
                    INSERT INTO ai_model_call_log (
                        trace_id, conversation_id, message_id, agent_run_id,
                        execution_mode, agent_name, task_role,
                        model_id, model_name, provider,
                        status, failure_kind, error_message, http_status,
                        latency_ms, first_token_ms,
                        actual_prompt_tokens, actual_completion_tokens, actual_total_tokens, estimated_input_tokens,
                        retry_attempt, is_fallback, fallback_from_model_id, circuit_state
                    ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,
                    entry.traceId(),
                    entry.conversationId(),
                    entry.messageId(),
                    entry.agentRunId(),
                    entry.executionMode(),
                    entry.agentName(),
                    entry.taskRole().name(),
                    entry.modelId(),
                    entry.modelName(),
                    entry.provider(),
                    entry.status(),
                    entry.failureKind() == null ? null : entry.failureKind().name(),
                    clip(entry.errorMessage(), 480),
                    entry.httpStatus(),
                    entry.latencyMs(),
                    entry.firstTokenMs(),
                    entry.actualPromptTokens(),
                    entry.actualCompletionTokens(),
                    entry.actualTotalTokens(),
                    entry.estimatedInputTokens(),
                    entry.retryAttempt(),
                    entry.isFallback(),
                    entry.fallbackFromModelId(),
                    entry.circuitState());
        } catch (RuntimeException error) {
            log.warn("Could not persist model call log for model {} ({})", entry.modelId(), error.getClass().getSimpleName());
        }
    }

    public ObservabilityReport observability(List<ChatModelRegistry.ModelView> models, int recentLimit) {
        int limit = Math.max(5, Math.min(100, recentLimit));
        Map<String, AggregateRow> byModel = queryAggregates().stream()
                .collect(Collectors.toMap(AggregateRow::modelId, Function.identity(), (a, b) -> a));

        List<CallLogView> recentFailures = jdbc == null ? List.of() : jdbc.query("""
                SELECT * FROM ai_model_call_log
                WHERE status IN ('FAILED', 'CIRCUIT_OPEN') OR is_fallback = true OR retry_attempt > 0
                ORDER BY id DESC LIMIT ?
                """, this::mapCallLog, limit);

        List<CallLogView> recentCalls = jdbc == null ? List.of() : jdbc.query("""
                SELECT * FROM ai_model_call_log ORDER BY id DESC LIMIT ?
                """, this::mapCallLog, limit);

        Map<String, CallLogView> lastFailByModel = recentFailures.stream()
                .filter(c -> "FAILED".equals(c.status()) || "CIRCUIT_OPEN".equals(c.status()))
                .collect(Collectors.toMap(CallLogView::modelId, Function.identity(), (a, b) -> a, LinkedHashMap::new));

        List<ModelHealthMetrics> modelMetrics = models.stream().map(m -> {
            AggregateRow agg = byModel.get(m.id());
            CallLogView lastDbFail = lastFailByModel.get(m.id());
            LastErrorState memFail = recentErrors.get(m.id());
            String lastErr = memFail != null ? memFail.error()
                    : (lastDbFail != null ? lastDbFail.errorMessage() : null);
            OffsetDateTime lastAt = memFail != null ? memFail.at()
                    : (lastDbFail != null ? lastDbFail.createdAt() : null);
            return new ModelHealthMetrics(
                    m.id(), m.name(), m.provider(), m.modelName(), m.enabled(), m.isDefault(), m.priority(),
                    circuitState(m.id()), healthStatus(m.id(), m.configured()),
                    agg == null ? 0 : agg.callCount(),
                    agg == null ? 0 : agg.successCount(),
                    agg == null ? 0 : agg.failureCount(),
                    agg == null ? 0 : agg.avgLatencyMs(),
                    agg == null ? null : agg.avgFirstTokenMs(),
                    agg == null ? null : agg.actualPromptTokens(),
                    agg == null ? null : agg.actualCompletionTokens(),
                    agg == null ? null : agg.actualTotalTokens(),
                    agg == null ? 0 : agg.estimatedInputTokens(),
                    agg == null ? 0 : agg.retryCount(),
                    agg == null ? 0 : agg.circuitBreaks(),
                    agg == null ? 0 : agg.fallbackCount(),
                    lastErr, lastAt);
        }).toList();

        SummaryMetrics summary = querySummary();
        return new ObservabilityReport(summary, modelMetrics, recentFailures, recentCalls);
    }

    private List<AggregateRow> queryAggregates() {
        if (jdbc == null) return List.of();
        return jdbc.query("""
                SELECT model_id,
                       count(*) AS call_count,
                       count(*) FILTER (WHERE status='SUCCESS') AS success_count,
                       count(*) FILTER (WHERE status IN ('FAILED','CIRCUIT_OPEN')) AS failure_count,
                       coalesce(round(avg(latency_ms))::bigint, 0) AS avg_latency_ms,
                       round(avg(first_token_ms))::bigint AS avg_first_token_ms,
                       sum(actual_prompt_tokens)::bigint AS actual_prompt_tokens,
                       sum(actual_completion_tokens)::bigint AS actual_completion_tokens,
                       sum(actual_total_tokens)::bigint AS actual_total_tokens,
                       coalesce(sum(estimated_input_tokens), 0)::bigint AS estimated_input_tokens,
                       count(*) FILTER (WHERE retry_attempt > 0) AS retry_count,
                       count(*) FILTER (WHERE status='CIRCUIT_OPEN') AS circuit_breaks,
                       count(*) FILTER (WHERE is_fallback=true AND retry_attempt=0) AS fallback_count
                FROM ai_model_call_log
                GROUP BY model_id
                """, (rs, i) -> new AggregateRow(
                rs.getString("model_id"),
                rs.getLong("call_count"),
                rs.getLong("success_count"),
                rs.getLong("failure_count"),
                rs.getLong("avg_latency_ms"),
                rs.getObject("avg_first_token_ms", Long.class),
                rs.getObject("actual_prompt_tokens", Long.class),
                rs.getObject("actual_completion_tokens", Long.class),
                rs.getObject("actual_total_tokens", Long.class),
                rs.getLong("estimated_input_tokens"),
                rs.getLong("retry_count"),
                rs.getLong("circuit_breaks"),
                rs.getLong("fallback_count")));
    }

    private SummaryMetrics querySummary() {
        if (jdbc == null) {
            return new SummaryMetrics(0, 0, 0, 0, 0, 0, 0, null, null, 0);
        }
        return jdbc.queryForObject("""
                SELECT count(*) AS total_calls,
                       count(*) FILTER (WHERE status='SUCCESS') AS success_calls,
                       count(*) FILTER (WHERE status IN ('FAILED','CIRCUIT_OPEN')) AS failed_calls,
                       count(*) FILTER (WHERE retry_attempt > 0) AS retry_count,
                       count(*) FILTER (WHERE status='CIRCUIT_OPEN') AS circuit_breaks,
                       count(*) FILTER (WHERE is_fallback=true AND retry_attempt=0) AS fallback_count,
                       coalesce(round(avg(latency_ms))::bigint, 0) AS avg_latency_ms,
                       round(avg(first_token_ms))::bigint AS avg_first_token_ms,
                       sum(actual_total_tokens)::bigint AS actual_total_tokens,
                       coalesce(sum(estimated_input_tokens), 0)::bigint AS estimated_input_tokens
                FROM ai_model_call_log
                """, (rs, i) -> new SummaryMetrics(
                rs.getLong("total_calls"),
                rs.getLong("success_calls"),
                rs.getLong("failed_calls"),
                rs.getLong("retry_count"),
                rs.getLong("circuit_breaks"),
                rs.getLong("fallback_count"),
                rs.getLong("avg_latency_ms"),
                rs.getObject("avg_first_token_ms", Long.class),
                rs.getObject("actual_total_tokens", Long.class),
                rs.getLong("estimated_input_tokens")));
    }

    private CallLogView mapCallLog(ResultSet rs, int ignored) throws SQLException {
        return new CallLogView(
                rs.getLong("id"),
                rs.getString("trace_id"),
                rs.getObject("conversation_id", Long.class),
                rs.getObject("message_id", Long.class),
                rs.getString("execution_mode"),
                rs.getString("agent_name"),
                rs.getString("task_role"),
                rs.getString("model_id"),
                rs.getString("model_name"),
                rs.getString("provider"),
                rs.getString("status"),
                rs.getString("failure_kind"),
                rs.getString("error_message"),
                rs.getObject("http_status", Integer.class),
                rs.getLong("latency_ms"),
                rs.getObject("first_token_ms", Long.class),
                rs.getObject("actual_prompt_tokens", Integer.class),
                rs.getObject("actual_completion_tokens", Integer.class),
                rs.getObject("actual_total_tokens", Integer.class),
                rs.getObject("estimated_input_tokens", Integer.class),
                rs.getInt("retry_attempt"),
                rs.getBoolean("is_fallback"),
                rs.getString("fallback_from_model_id"),
                rs.getString("circuit_state"),
                rs.getObject("created_at", OffsetDateTime.class));
    }

    private static String clip(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static int readInt(Environment env, String key, int fallback, int min, int max) {
        if (env == null) return fallback;
        Integer value = env.getProperty(key, Integer.class);
        return value == null ? fallback : Math.max(min, Math.min(max, value));
    }

    private static long readLong(Environment env, String key, long fallback, long min, long max) {
        if (env == null) return fallback;
        Long value = env.getProperty(key, Long.class);
        return value == null ? fallback : Math.max(min, Math.min(max, value));
    }
}
