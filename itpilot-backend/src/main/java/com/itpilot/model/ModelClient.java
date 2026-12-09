package com.itpilot.model;

import com.itpilot.agent.AgentFailureException;
import com.itpilot.agent.FailureKind;
import com.itpilot.agent.TimeoutPolicy;
import com.openai.core.Timeout;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import okhttp3.Request;
import okhttp3.RequestBody;
import okio.Buffer;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
public class ModelClient {
    private static final String SILICONFLOW_HOST = "api.siliconflow.cn";
    private final ModelSettings settings;
    private final ModelCancellation cancellation;
    private final ObjectMapper json;
    private final TimeoutPolicy timeouts;
    private final ChatModelRegistry registry;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    private record Cached(ModelSettings.Connection connection, ChatClient client) {}

    public record Session(ChatClient client, boolean disableThinking, int maxTokens,
                          int contextWindow, String modelId, String modelName, String provider) {
        public Session(ChatClient client, boolean disableThinking, int maxTokens) {
            this(client, disableThinking, maxTokens, 16384, ChatModelRegistry.DEFAULT_ID, "", "");
        }

        public OpenAiChatOptions.Builder options(OpenAiChatOptions.Builder builder) {
            // 知识库回答基于已检索的出处，关闭 Qwen 的思考模式以减少长上下文生成延迟。
            return disableThinking ? builder.extraBody(Map.of("enable_thinking", false)) : builder;
        }
    }

    public record TestResult(boolean connected, String modelId, String modelName, String provider,
                             long latencyMs, String message) {}

    public ModelClient(ModelSettings settings, ModelCancellation cancellation, ObjectMapper json) {
        this(settings, cancellation, json, TimeoutPolicy.defaults(), null);
    }

    public ModelClient(ModelSettings settings, ModelCancellation cancellation, ObjectMapper json, TimeoutPolicy timeouts) {
        this(settings, cancellation, json, timeouts, null);
    }

    @Autowired
    public ModelClient(ModelSettings settings, ModelCancellation cancellation, ObjectMapper json,
                       TimeoutPolicy timeouts, ChatModelRegistry registry) {
        this.settings = settings;
        this.cancellation = cancellation;
        this.json = json;
        this.timeouts = timeouts == null ? TimeoutPolicy.defaults() : timeouts;
        this.registry = registry;
    }

    public ChatClient current() {
        return session(false).client();
    }

    public Session session(boolean lowLatency) {
        if (registry != null) {
            try {
                return session(registry.resolveDefault(), lowLatency);
            } catch (ResponseStatusException ignored) {
                // Fall back to direct legacy settings when no DB model entry is present (e.g., mocked tests).
            }
        }
        return sessionForConnection(ChatModelRegistry.DEFAULT_ID, "", "OpenAI-Compatible", 16384,
                settings.connection(), lowLatency);
    }

    public Session session(ChatModelRegistry.ResolvedModel model, boolean lowLatency) {
        return sessionForConnection(model.id(), model.name(), model.provider(),
                model.contextWindow(), model.toConnection(), lowLatency);
    }

    private Session sessionForConnection(String modelId, String displayName, String provider, int contextWindow,
                                         ModelSettings.Connection connection, boolean lowLatency) {
        String cacheKey = modelId == null || modelId.isBlank() ? ChatModelRegistry.DEFAULT_ID : modelId;
        Cached snapshot = cache.get(cacheKey);
        ChatClient client = snapshot != null && snapshot.connection().equals(connection)
                ? snapshot.client()
                : getOrCreate(cacheKey, connection);
        boolean disableThinking = lowLatency && connection.model().equals("Qwen/Qwen3.5-4B")
                && SILICONFLOW_HOST.equalsIgnoreCase(URI.create(connection.baseUrl()).getHost());
        return new Session(client, disableThinking, connection.maxTokens(), contextWindow,
                cacheKey, connection.model(), provider);
    }

    private ChatClient getOrCreate(String key, ModelSettings.Connection connection) {
        Cached updated = cache.compute(key, (ignored, existing) -> {
            if (existing != null && existing.connection().equals(connection)) {
                return existing;
            }
            return new Cached(connection, buildClient(connection));
        });
        return updated.client();
    }

    private ChatClient buildClient(ModelSettings.Connection connection) {
        var httpTimeout = Timeout.builder()
                .connect(Duration.ofMillis(timeouts.modelConnectMs()))
                .read(Duration.ofMillis(timeouts.modelReadMs()))
                .write(Duration.ofSeconds(15))
                .request(Duration.ofMillis(timeouts.modelCallMs()))
                .build();
        var options = OpenAiChatOptions.builder().apiKey(connection.key()).baseUrl(connection.baseUrl())
                .model(connection.model()).temperature(connection.temperature()).maxTokens(connection.maxTokens())
                .streamUsage(connection.streamUsage()).timeout(Duration.ofMillis(timeouts.modelCallMs())).maxRetries(0).build();
        var model = OpenAiChatModel.builder().options(options)
                .httpClientBuilderCustomizer(http -> http
                        .timeout(httpTimeout)
                        .interceptor(cancellation::intercept)
                        .interceptor(chain -> chain.proceed(adaptStreamUsage(chain.request(), connection.streamUsage()))))
                .build();
        return ChatClient.builder(model).build();
    }

    Request adaptStreamUsage(Request request, boolean streamUsage) throws IOException {
        RequestBody body = request.body();
        if (streamUsage || body == null || !request.method().equals("POST")
                || !request.url().host().equals(SILICONFLOW_HOST)
                || !request.url().encodedPath().equals("/v1/chat/completions")) {
            return request;
        }
        // Spring AI 会在流式请求中发送 include_usage:false，硅基流动关闭用量统计时需要省略整个字段。
        var buffer = new Buffer();
        body.writeTo(buffer);
        if (!(json.readTree(buffer.readByteArray()) instanceof ObjectNode payload)
                || !payload.path("stream").asBoolean(false) || payload.remove("stream_options") == null) {
            return request;
        }
        return request.newBuilder().post(RequestBody.create(json.writeValueAsBytes(payload), body.contentType())).build();
    }

    public void test() {
        Session session = session(true);
        try {
            String text = session.client().prompt().user("Reply with OK only.")
                    .options(session.options(OpenAiChatOptions.builder()).maxTokens(32)).call().content();
            if (text == null || text.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型连接成功但没有返回文本");
            }
        } catch (RuntimeException error) {
            if (error instanceof ResponseStatusException known) throw known;
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, publicError(error));
        }
    }

    public TestResult test(String modelId) {
        long started = System.nanoTime();
        Session session = registry != null
                ? session(registry.resolveForTest(modelId), true)
                : session(true);
        try {
            String text = session.client().prompt().user("Reply with OK only.")
                    .options(session.options(OpenAiChatOptions.builder()).maxTokens(32)).call().content();
            if (text == null || text.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型连接成功但没有返回文本");
            }
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            return new TestResult(true, session.modelId(), session.modelName(), session.provider(),
                    latencyMs, "模型已成功返回文本");
        } catch (RuntimeException error) {
            if (error instanceof ResponseStatusException known) throw known;
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, publicError(error));
        }
    }

    public static Integer extractHttpStatus(Throwable error) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = error; cause != null && visited.add(cause); cause = cause.getCause()) {
            if (cause instanceof OpenAIServiceException service) {
                return service.statusCode();
            }
        }
        return null;
    }

    public static boolean retryable(Throwable error) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = error; cause != null && visited.add(cause); cause = cause.getCause()) {
            if (cause instanceof AgentFailureException || cause instanceof CallNotPermittedException) return false;
            if (cause instanceof OpenAIServiceException service) {
                return service.statusCode() == 429 || service.statusCode() >= 500;
            }
            if (cause instanceof InterruptedIOException iio) {
                String msg = iio.getMessage() == null ? "" : iio.getMessage().toLowerCase(Locale.ROOT);
                return !msg.contains("stopped itpilot stream");
            }
            if (cause instanceof OpenAIIoException || cause instanceof TimeoutException) return true;
        }
        return false;
    }

    public static FailureKind classifyFailure(Throwable error) {
        if (error == null) return FailureKind.UNKNOWN;
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        FailureKind fallback = null;
        for (Throwable cause = error; cause != null && visited.add(cause); cause = cause.getCause()) {
            if (cause instanceof AgentFailureException failure) return failure.kind();
            if (cause instanceof CallNotPermittedException) return FailureKind.MODEL_CIRCUIT_OPEN;
            if (cause instanceof OpenAIServiceException service) {
                if (service.statusCode() == 429) return FailureKind.MODEL_RATE_LIMITED;
                if (service.statusCode() >= 500) return FailureKind.MODEL_SERVICE_ERROR;
            }
            if (cause instanceof SocketTimeoutException ste) {
                String msg = ste.getMessage() == null ? "" : ste.getMessage().toLowerCase(Locale.ROOT);
                return msg.contains("connect") ? FailureKind.MODEL_CONNECT_TIMEOUT : FailureKind.MODEL_STREAM_TIMEOUT;
            }
            if (cause instanceof ConnectException || cause instanceof UnknownHostException) {
                return FailureKind.MODEL_UNAVAILABLE;
            }
            if (cause instanceof TimeoutException) {
                return FailureKind.MODEL_STREAM_TIMEOUT;
            }
            if (cause instanceof InterruptedIOException iio) {
                String msg = iio.getMessage() == null ? "" : iio.getMessage().toLowerCase(Locale.ROOT);
                if (msg.contains("connect")) return FailureKind.MODEL_CONNECT_TIMEOUT;
                if (msg.contains("stopped itpilot stream")) return FailureKind.CANCELLED;
                return FailureKind.MODEL_STREAM_TIMEOUT;
            }
            if (cause instanceof IllegalStateException ise && ise.getMessage() != null
                    && ise.getMessage().startsWith("Timeout on blocking read")) {
                return FailureKind.MODEL_STREAM_TIMEOUT;
            }
            if (fallback == null && (cause instanceof OpenAIServiceException || cause instanceof OpenAIIoException)) {
                fallback = FailureKind.MODEL_UNAVAILABLE;
            }
        }
        return fallback != null ? fallback : FailureKind.UNKNOWN;
    }

    public static String publicError(Throwable error) {
        if (error == null) return "模型未能完成回答，请稍后再试";
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = error; cause != null && visited.add(cause); cause = cause.getCause()) {
            if (cause instanceof AgentFailureException failure && failure.getMessage() != null) {
                return failure.getMessage();
            }
            if (cause instanceof CallNotPermittedException) {
                return "模型已触发熔断保护，请稍后重试或切换备用模型";
            }
            if (cause instanceof OpenAIServiceException service) {
                return switch (service.statusCode()) {
                    case 401, 403 -> "模型服务拒绝认证，请检查API Key和模型权限";
                    case 404 -> "模型或API地址不存在，请检查Base URL和模型名称";
                    case 429 -> "模型服务请求受限（429），请检查额度或稍后再试";
                    case 400, 422 -> "模型服务拒绝了请求，请检查模型、参数及流式用量支持情况";
                    case 502, 503, 504 -> "模型上游服务暂时不可用（" + service.statusCode() + "），请稍后重试";
                    default -> "模型服务暂时不可用，请稍后再试";
                };
            }
        }
        return switch (classifyFailure(error)) {
            case MODEL_CONNECT_TIMEOUT -> "连接模型服务超时，请检查网络和API地址";
            case MODEL_STREAM_TIMEOUT -> "模型流式响应超时，请重试或缩短问题";
            case MODEL_RATE_LIMITED -> "模型服务请求受限（429），请稍后再试";
            case MODEL_SERVICE_ERROR -> "模型上游服务异常（5xx），请稍后再试";
            case MODEL_CIRCUIT_OPEN -> "模型已触发熔断保护，请稍后重试或切换备用模型";
            case MODEL_UNAVAILABLE -> "无法连接模型服务，请检查网络和API地址";
            case TASK_TIMEOUT -> "整体任务执行超时，请缩小问题范围或稍后重试";
            default -> "模型未能完成回答，请稍后再试";
        };
    }
}
