package com.itpilot.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ModelSettings {
    public record Input(@NotBlank @Size(max = 512) String baseUrl,
                        @NotBlank @Size(max = 160) String model,
                        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) @Size(max = 4096) String apiKey,
                        @NotNull @DecimalMin("0") @DecimalMax("2") Double temperature,
                        @NotNull @Min(16) @Max(32768) Integer maxTokens,
                        @NotNull Boolean streamUsage) {
        @Override public String toString() { return "Model settings input"; }
    }

    public record View(String baseUrl, String model, double temperature, int maxTokens, boolean streamUsage,
                       boolean keyConfigured, boolean keyStorageEnabled, boolean configured) {}

    record Connection(String baseUrl, String model, String key, double temperature, int maxTokens, boolean streamUsage) {
        @Override public String toString() { return "Model connection"; }
    }

    private record Stored(String baseUrl, String model, double temperature, int maxTokens,
                          boolean streamUsage, String encryptedKey) {
        @Override public String toString() { return "Stored model settings"; }
    }

    private final JdbcTemplate jdbc;
    private final ModelKeyCipher cipher;
    private final Stored defaults;
    private final URI defaultUri;
    private final String environmentKey;
    private final Set<String> allowedHosts;
    private final boolean localHttp;

    ModelSettings(JdbcTemplate jdbc, ModelKeyCipher cipher, Environment env) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        defaultUri = parse(env.getProperty("ITPILOT_AI_BASE_URL", "https://api.openai.com/v1"));
        environmentKey = env.getProperty("ITPILOT_AI_API_KEY", "").strip();
        localHttp = env.getProperty("ITPILOT_AI_ALLOW_HTTP", Boolean.class, false);
        allowedHosts = Arrays.stream(env.getProperty("ITPILOT_AI_ALLOWED_HOSTS", "").split(","))
                .map(String::strip).map(host -> host.toLowerCase(Locale.ROOT))
                .filter(host -> !host.isEmpty()).collect(Collectors.toUnmodifiableSet());
        defaults = new Stored(defaultUri.toASCIIString(), env.getProperty("ITPILOT_AI_MODEL", "").strip(),
                env.getProperty("ITPILOT_AI_TEMPERATURE", Double.class, 0.3),
                env.getProperty("ITPILOT_AI_MAX_TOKENS", Integer.class, 1024),
                env.getProperty("ITPILOT_AI_STREAM_USAGE", Boolean.class, true), null);
        validateOptions(defaults.temperature(), defaults.maxTokens());
    }

    public View view() {
        return toView(read(false));
    }

    @Transactional
    public View save(Input request) {
        URI endpoint = parse(request.baseUrl());
        validateTarget(endpoint);
        validateOptions(request.temperature(), request.maxTokens());
        String base = endpoint.toASCIIString();
        Stored old = read(true);
        String key = request.apiKey() == null ? "" : request.apiKey().strip();
        String encrypted = old.encryptedKey();
        if (!base.equals(old.baseUrl())) {
            if (key.isEmpty() && hasKey(old) && !base.equals(defaults.baseUrl())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "更改API Base URL时，请为新地址提供API Key");
            }
            encrypted = null;
        }
        if (!key.isEmpty()) {
            encrypted = cipher.encrypt(key, base);
        }
        var saved = new Stored(base, request.model().strip(), request.temperature(),
                request.maxTokens(), request.streamUsage(), encrypted);
        jdbc.update("""
                INSERT INTO ai_model_settings(id,base_url,model_name,temperature,max_tokens,stream_usage,encrypted_key)
                VALUES (1,?,?,?,?,?,?)
                ON CONFLICT (id) DO UPDATE SET base_url=excluded.base_url,model_name=excluded.model_name,
                    temperature=excluded.temperature,max_tokens=excluded.max_tokens,stream_usage=excluded.stream_usage,
                    encrypted_key=excluded.encrypted_key,updated_at=now()
                """, saved.baseUrl(), saved.model(), saved.temperature(), saved.maxTokens(), saved.streamUsage(), encrypted);
        return toView(saved);
    }

    Connection connection() {
        Stored stored = read(false);
        validateTarget(parse(stored.baseUrl()));
        if (stored.model().isEmpty() || !hasKey(stored)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "请在模型配置中设置模型名称和API Key");
        }
        String key = stored.encryptedKey() == null ? environmentKey : cipher.decrypt(stored.encryptedKey(), stored.baseUrl());
        return new Connection(stored.baseUrl(), stored.model(), key, stored.temperature(), stored.maxTokens(), stored.streamUsage());
    }

    Connection optionalConnection() {
        Stored stored = read(false);
        validateTarget(parse(stored.baseUrl()));
        if (stored.model().isEmpty() || !hasKey(stored)) {
            return null;
        }
        String key = stored.encryptedKey() == null ? environmentKey : cipher.decrypt(stored.encryptedKey(), stored.baseUrl());
        return new Connection(stored.baseUrl(), stored.model(), key, stored.temperature(), stored.maxTokens(), stored.streamUsage());
    }

    String environmentKey() {
        return environmentKey;
    }

    String defaultBaseUrl() {
        return defaults.baseUrl();
    }

    boolean localHttpAllowed() {
        return localHttp;
    }

    void validateEndpoint(URI endpoint) {
        validateTarget(endpoint, defaultUri);
    }

    private Stored read(boolean lock) {
        return jdbc.query("""
                SELECT base_url,model_name,temperature,max_tokens,stream_usage,encrypted_key
                FROM ai_model_settings WHERE id=1
                """ + (lock ? " FOR UPDATE" : ""), (rs, i) -> new Stored(rs.getString(1), rs.getString(2),
                rs.getDouble(3), rs.getInt(4), rs.getBoolean(5), rs.getString(6))).stream().findFirst().orElse(defaults);
    }

    private boolean hasKey(Stored stored) {
        return stored.encryptedKey() != null || stored.baseUrl().equals(defaults.baseUrl()) && !environmentKey.isEmpty();
    }

    private View toView(Stored stored) {
        boolean keyConfigured = hasKey(stored);
        return new View(stored.baseUrl(), stored.model(), stored.temperature(), stored.maxTokens(), stored.streamUsage(),
                keyConfigured, cipher.available(), !stored.model().isEmpty() && keyConfigured
                        && (stored.encryptedKey() == null || cipher.available()));
    }

    static URI parse(String text) {
        try {
            var uri = URI.create(text.strip().replaceAll("/+$", ""));
            if (uri.getHost() != null && uri.getUserInfo() == null && uri.getRawQuery() == null
                    && uri.getRawFragment() == null && ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))) {
                return uri;
            }
        } catch (IllegalArgumentException ignored) {
            // Use the same public error for invalid URL syntax and unsupported components.
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入有效的API Base URL，地址中不能包含凭据、查询参数或片段");
    }

    private void validateTarget(URI endpoint) {
        validateTarget(endpoint, defaultUri);
    }

    void validateTarget(URI endpoint, URI deploymentTarget) {
        boolean environmentTarget = endpoint.getScheme().equals(deploymentTarget.getScheme())
                && endpoint.getHost().equalsIgnoreCase(deploymentTarget.getHost())
                && endpoint.getPort() == deploymentTarget.getPort();
        String host = endpoint.getHost().toLowerCase(Locale.ROOT);
        boolean allowedLoopbackHttp = localHttp && allowedHosts.contains(host)
                && ("127.0.0.1".equals(host) || "localhost".equals(host) || "::1".equals(host) || "[::1]".equals(host));
        if ("http".equals(endpoint.getScheme()) && !(localHttp && (environmentTarget || allowedLoopbackHttp))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "模型地址需要HTTPS，本地HTTP端点必须由服务端显式配置");
        }
        if (!environmentTarget && !allowedLoopbackHttp && (!allowedHosts.contains(host) || endpoint.getPort() != -1 && endpoint.getPort() != 443)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "该模型主机未获允许，请配置ITPILOT_AI_BASE_URL或ITPILOT_AI_ALLOWED_HOSTS");
        }
    }

    private static void validateOptions(double temperature, int maxTokens) {
        if (!Double.isFinite(temperature) || temperature < 0 || temperature > 2 || maxTokens < 16 || maxTokens > 32768) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "模型参数超出范围");
        }
    }
}
