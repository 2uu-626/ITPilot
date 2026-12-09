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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * Multi-model registry backed by {@code ai_chat_model} and {@code ai_model_routing_rule},
 * reusing {@link ModelKeyCipher} and {@link ModelSettings} endpoint validation.
 */
@Service
public class ChatModelRegistry {
    public static final String DEFAULT_ID = "default-chat";

    public record ModelInput(
            @Size(max = 64) String id,
            @NotBlank @Size(max = 120) String name,
            @NotBlank @Size(max = 80) String provider,
            @NotBlank @Size(max = 512) String baseUrl,
            @NotBlank @Size(max = 160) String modelName,
            @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) @Size(max = 4096) String apiKey,
            @NotNull @DecimalMin("0") @DecimalMax("2") Double temperature,
            @NotNull @Min(16) @Max(32768) Integer maxTokens,
            @Min(4096) @Max(262144) Integer contextWindow,
            @NotNull Boolean streamUsage,
            @NotNull Boolean supportsFunctionCalling,
            @NotNull Boolean supportsSse,
            @NotNull Boolean supportsStructuredOutput,
            @NotNull @Min(1) @Max(1000) Integer priority,
            @NotNull Boolean enabled,
            Boolean isDefault
    ) {
        @Override
        public String toString() {
            return "ModelInput[name=" + name + ", provider=" + provider + ", model=" + modelName + "]";
        }
    }

    public record ModelView(
            String id,
            String name,
            String provider,
            String baseUrl,
            String modelName,
            double temperature,
            int maxTokens,
            int contextWindow,
            boolean streamUsage,
            boolean supportsFunctionCalling,
            boolean supportsSse,
            boolean supportsStructuredOutput,
            int priority,
            boolean enabled,
            boolean isDefault,
            boolean keyConfigured,
            boolean keyStorageEnabled,
            boolean configured,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {}

    public record ResolvedModel(
            String id,
            String name,
            String provider,
            String baseUrl,
            String modelName,
            String key,
            double temperature,
            int maxTokens,
            int contextWindow,
            boolean streamUsage,
            boolean supportsFunctionCalling,
            boolean supportsSse,
            boolean supportsStructuredOutput,
            int priority,
            boolean enabled,
            boolean isDefault
    ) {
        public boolean matchesCapabilities(boolean needsTools, boolean needsSse, boolean needsStructured) {
            return (!needsTools || supportsFunctionCalling)
                    && (!needsSse || supportsSse)
                    && (!needsStructured || supportsStructuredOutput);
        }

        public ModelSettings.Connection toConnection() {
            return new ModelSettings.Connection(baseUrl, modelName, key, temperature, maxTokens, streamUsage);
        }

        @Override
        public String toString() {
            return "ResolvedModel[id=" + id + ", provider=" + provider + ", modelName=" + modelName + "]";
        }
    }

    public record RoutingRuleView(
            String role,
            String roleLabel,
            boolean requiresTools,
            boolean requiresSse,
            boolean requiresStructuredOutput,
            String primaryModelId,
            String fallbackModelId
    ) {}

    public record RoutingRuleInput(
            @NotBlank String role,
            String primaryModelId,
            String fallbackModelId
    ) {}

    private record Stored(
            String id,
            String name,
            String provider,
            String baseUrl,
            String modelName,
            String encryptedKey,
            double temperature,
            int maxTokens,
            int contextWindow,
            boolean streamUsage,
            boolean supportsFunctionCalling,
            boolean supportsSse,
            boolean supportsStructuredOutput,
            int priority,
            boolean enabled,
            boolean isDefault,
            OffsetDateTime createdAt,
            OffsetDateTime updatedAt
    ) {
        @Override
        public String toString() {
            return "StoredModel[id=" + id + ", model=" + modelName + "]";
        }
    }

    private final JdbcTemplate jdbc;
    private final ModelKeyCipher cipher;
    private final ModelSettings legacySettings;

    public ChatModelRegistry(JdbcTemplate jdbc, ModelKeyCipher cipher, ModelSettings legacySettings) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.legacySettings = legacySettings;
    }

    public List<ModelView> listViews() {
        return loadStoredOrVirtual().stream().map(this::toView).toList();
    }

    public List<ResolvedModel> listResolvedEnabled() {
        var resolved = new ArrayList<ResolvedModel>();
        for (Stored s : loadStoredOrVirtual()) {
            if (!s.enabled()) continue;
            if (!isConfigured(s)) continue;
            try {
                legacySettings.validateEndpoint(ModelSettings.parse(s.baseUrl()));
                resolved.add(decrypt(s));
            } catch (RuntimeException ignored) {
                // Skip misconfigured or disallowed endpoints during automatic resolution.
            }
        }
        return List.copyOf(resolved);
    }

    public ResolvedModel resolveById(String modelId) {
        Stored stored = findStored(modelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "模型配置不存在: " + modelId));
        if (!stored.enabled()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "模型当前已禁用: " + stored.name());
        }
        return validateAndDecrypt(stored);
    }

    public ResolvedModel resolveForTest(String modelId) {
        Stored stored = findStored(modelId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "模型配置不存在: " + modelId));
        return validateAndDecrypt(stored);
    }

    private ResolvedModel validateAndDecrypt(Stored stored) {
        if (!isConfigured(stored)) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "请先为模型 " + stored.name() + " 配置API Key");
        }
        legacySettings.validateEndpoint(ModelSettings.parse(stored.baseUrl()));
        return decrypt(stored);
    }

    public ResolvedModel resolveDefault() {
        return resolveById(findDefaultStored().map(Stored::id).orElse(DEFAULT_ID));
    }

    @Transactional
    public ModelView create(ModelInput input) {
        Integer existingCount = jdbc.queryForObject("SELECT count(*) FROM ai_chat_model", Integer.class);
        if (existingCount == null || existingCount == 0) {
            syncFromLegacySettings();
        }
        URI endpoint = ModelSettings.parse(input.baseUrl());
        legacySettings.validateEndpoint(endpoint);
        String base = endpoint.toASCIIString();
        String id = normalizeNewId(input.id());
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM ai_chat_model WHERE id=?)",
                Boolean.class, id))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "模型ID已存在: " + id);
        }
        String key = input.apiKey() == null ? "" : input.apiKey().strip();
        if (key.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "新增模型必须提供API Key");
        }
        String encrypted = cipher.encrypt(key, base);
        boolean setDefault = Boolean.TRUE.equals(input.isDefault());
        boolean enabled = setDefault || Boolean.TRUE.equals(input.enabled());
        if (setDefault) {
            jdbc.update("UPDATE ai_chat_model SET is_default=false, updated_at=now() WHERE is_default=true");
        }
        int contextWindow = input.contextWindow() != null ? input.contextWindow() : 16384;
        jdbc.update("""
                INSERT INTO ai_chat_model (
                    id, name, provider, base_url, model_name, encrypted_key,
                    temperature, max_tokens, context_window, stream_usage,
                    supports_function_calling, supports_sse, supports_structured_output,
                    priority, enabled, is_default
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                id, input.name().strip(), input.provider().strip(), base, input.modelName().strip(), encrypted,
                input.temperature(), input.maxTokens(), contextWindow, input.streamUsage(),
                input.supportsFunctionCalling(), input.supportsSse(), input.supportsStructuredOutput(),
                input.priority(), enabled, setDefault);
        Stored saved = findStoredInDb(id).orElseThrow();
        if (setDefault) {
            syncToLegacyTable(saved);
        }
        ensurePrimaryRuleIfNull(id);
        return toView(saved);
    }

    @Transactional
    public ModelView update(String id, ModelInput input) {
        Stored existing = findStoredInDb(id).orElse(null);
        if (existing == null) {
            if (DEFAULT_ID.equals(id)) {
                syncFromLegacySettings();
                existing = findStoredInDb(id).orElse(null);
            }
            if (existing == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "模型配置不存在: " + id);
            }
        }
        URI endpoint = ModelSettings.parse(input.baseUrl());
        legacySettings.validateEndpoint(endpoint);
        String base = endpoint.toASCIIString();
        String rawKey = input.apiKey() == null ? "" : input.apiKey().strip();
        String encrypted = existing.encryptedKey();
        if (!base.equals(existing.baseUrl())) {
            if (rawKey.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "更改API Base URL时，请为新地址提供API Key");
            }
            encrypted = cipher.encrypt(rawKey, base);
        } else if (!rawKey.isEmpty()) {
            encrypted = cipher.encrypt(rawKey, base);
        }

        boolean setDefault = input.isDefault() != null ? input.isDefault() : existing.isDefault();
        boolean enabled = setDefault || Boolean.TRUE.equals(input.enabled());
        if (!enabled && countEnabledInDbExcluding(id) == 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "至少需要保留一个启用的Chat模型");
        }
        if (existing.isDefault() && !setDefault) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请先将其他模型设为默认模型，不能直接取消当前默认模型");
        }
        if (setDefault && !existing.isDefault()) {
            jdbc.update("UPDATE ai_chat_model SET is_default=false, updated_at=now() WHERE is_default=true AND id<>?", id);
        }
        int contextWindow = input.contextWindow() != null ? input.contextWindow() : existing.contextWindow();
        jdbc.update("""
                UPDATE ai_chat_model SET
                    name=?, provider=?, base_url=?, model_name=?, encrypted_key=?,
                    temperature=?, max_tokens=?, context_window=?, stream_usage=?,
                    supports_function_calling=?, supports_sse=?, supports_structured_output=?,
                    priority=?, enabled=?, is_default=?, updated_at=now()
                WHERE id=?
                """,
                input.name().strip(), input.provider().strip(), base, input.modelName().strip(), encrypted,
                input.temperature(), input.maxTokens(), contextWindow, input.streamUsage(),
                input.supportsFunctionCalling(), input.supportsSse(), input.supportsStructuredOutput(),
                input.priority(), enabled, setDefault, id);
        Stored saved = findStoredInDb(id).orElseThrow();
        if (saved.isDefault()) {
            syncToLegacyTable(saved);
        }
        return toView(saved);
    }

    @Transactional
    public void delete(String id) {
        Stored existing = findStoredInDb(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "模型配置不存在: " + id));
        if (existing.isDefault() || DEFAULT_ID.equals(existing.id())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "默认主模型不能删除");
        }
        if (existing.enabled() && countEnabledInDbExcluding(id) == 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "至少需要保留一个启用的Chat模型");
        }
        jdbc.update("DELETE FROM ai_chat_model WHERE id=?", id);
        String fallbackDefault = findDefaultStored().map(Stored::id).orElse(null);
        if (fallbackDefault != null) {
            jdbc.update("UPDATE ai_model_routing_rule SET primary_model_id=?, updated_at=now() WHERE primary_model_id IS NULL",
                    fallbackDefault);
        }
    }

    @Transactional
    public void syncFromLegacySettings() {
        ModelSettings.View view = legacySettings.view();
        if (view.baseUrl() == null || view.baseUrl().isBlank() || view.model() == null || view.model().isBlank()) {
            return;
        }
        String encrypted = jdbc.query("SELECT encrypted_key FROM ai_model_settings WHERE id=1",
                (rs, i) -> rs.getString(1)).stream().findFirst().orElse(null);
        String targetId = findDefaultStored().map(Stored::id).orElse(DEFAULT_ID);
        String provider = inferProvider(view.baseUrl());
        jdbc.update("""
                INSERT INTO ai_chat_model (
                    id, name, provider, base_url, model_name, encrypted_key,
                    temperature, max_tokens, context_window, stream_usage,
                    supports_function_calling, supports_sse, supports_structured_output,
                    priority, enabled, is_default
                ) VALUES (?, '默认对话模型', ?, ?, ?, ?, ?, ?, 16384, ?, true, true, true, 1, true, true)
                ON CONFLICT (id) DO UPDATE SET
                    provider=excluded.provider,
                    base_url=excluded.base_url,
                    model_name=excluded.model_name,
                    encrypted_key=COALESCE(excluded.encrypted_key, ai_chat_model.encrypted_key),
                    temperature=excluded.temperature,
                    max_tokens=excluded.max_tokens,
                    stream_usage=excluded.stream_usage,
                    enabled=true,
                    is_default=true,
                    updated_at=now()
                """, targetId, provider, view.baseUrl(), view.model(), encrypted,
                view.temperature(), view.maxTokens(), view.streamUsage());
        ensurePrimaryRuleIfNull(targetId);
    }

    public List<RoutingRuleView> routingRules() {
        Map<String, Stored> models = loadStoredOrVirtual().stream()
                .collect(Collectors.toMap(Stored::id, Function.identity(), (a, b) -> a));
        String defaultId = models.values().stream().filter(Stored::isDefault).map(Stored::id).findFirst()
                .orElse(models.keySet().stream().findFirst().orElse(DEFAULT_ID));
        Map<String, RoutingRuleRow> rows = jdbc.query(
                "SELECT role, primary_model_id, fallback_model_id FROM ai_model_routing_rule",
                (rs, i) -> new RoutingRuleRow(rs.getString(1), rs.getString(2), rs.getString(3)))
                .stream().collect(Collectors.toMap(RoutingRuleRow::role, Function.identity(), (a, b) -> a));

        var views = new ArrayList<RoutingRuleView>();
        for (ModelTaskRole role : ModelTaskRole.values()) {
            RoutingRuleRow row = rows.get(role.name());
            String primary = row != null && row.primaryModelId() != null && models.containsKey(row.primaryModelId())
                    ? row.primaryModelId() : defaultId;
            String fallback = row != null && row.fallbackModelId() != null && models.containsKey(row.fallbackModelId())
                    && !row.fallbackModelId().equals(primary) ? row.fallbackModelId() : null;
            views.add(new RoutingRuleView(
                    role.name(), role.displayName(),
                    role.defaultRequiresTools(), role.defaultRequiresSse(), role.defaultRequiresStructuredOutput(),
                    primary, fallback));
        }
        return List.copyOf(views);
    }

    @Transactional
    public List<RoutingRuleView> saveRoutingRules(List<RoutingRuleInput> inputs) {
        if (inputs == null) {
            return routingRules();
        }
        Map<String, Stored> models = loadStoredOrVirtual().stream()
                .collect(Collectors.toMap(Stored::id, Function.identity(), (a, b) -> a));
        for (RoutingRuleInput item : inputs) {
            ModelTaskRole role;
            try {
                role = ModelTaskRole.fromName(item.role());
            } catch (IllegalArgumentException error) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "未知的任务路由角色: " + item.role());
            }
            String primary = blankToNull(item.primaryModelId());
            String fallback = blankToNull(item.fallbackModelId());
            if (primary != null) {
                Stored pm = models.get(primary);
                if (pm == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "主模型不存在: " + primary);
                validateRoleCompatibility(role, pm, "主模型");
            }
            if (fallback != null) {
                if (fallback.equals(primary)) {
                    fallback = null;
                } else {
                    Stored fm = models.get(fallback);
                    if (fm == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "备用模型不存在: " + fallback);
                    validateRoleCompatibility(role, fm, "备用模型");
                }
            }
            // Ensure referenced model IDs exist in DB if virtual default was materialized.
            if ((primary != null && findStoredInDb(primary).isEmpty())
                    || (fallback != null && findStoredInDb(fallback).isEmpty())) {
                syncFromLegacySettings();
            }
            jdbc.update("""
                    INSERT INTO ai_model_routing_rule (role, primary_model_id, fallback_model_id, updated_at)
                    VALUES (?, ?, ?, now())
                    ON CONFLICT (role) DO UPDATE SET
                        primary_model_id=excluded.primary_model_id,
                        fallback_model_id=excluded.fallback_model_id,
                        updated_at=now()
                    """, role.name(), primary, fallback);
        }
        return routingRules();
    }

    public RoutingRuleView ruleFor(ModelTaskRole role) {
        return routingRules().stream().filter(r -> r.role().equals(role.name())).findFirst()
                .orElse(new RoutingRuleView(role.name(), role.displayName(),
                        role.defaultRequiresTools(), role.defaultRequiresSse(),
                        role.defaultRequiresStructuredOutput(), DEFAULT_ID, null));
    }

    private void syncToLegacyTable(Stored saved) {
        jdbc.update("""
                INSERT INTO ai_model_settings(id,base_url,model_name,temperature,max_tokens,stream_usage,encrypted_key)
                VALUES (1,?,?,?,?,?,?)
                ON CONFLICT (id) DO UPDATE SET base_url=excluded.base_url,model_name=excluded.model_name,
                    temperature=excluded.temperature,max_tokens=excluded.max_tokens,stream_usage=excluded.stream_usage,
                    encrypted_key=excluded.encrypted_key,updated_at=now()
                """, saved.baseUrl(), saved.modelName(), saved.temperature(), saved.maxTokens(),
                saved.streamUsage(), saved.encryptedKey());
    }

    private void ensurePrimaryRuleIfNull(String modelId) {
        jdbc.update("UPDATE ai_model_routing_rule SET primary_model_id=?, updated_at=now() WHERE primary_model_id IS NULL",
                modelId);
    }

    private List<Stored> loadStoredOrVirtual() {
        List<Stored> rows = jdbc.query(
                "SELECT * FROM ai_chat_model ORDER BY is_default DESC, priority ASC, created_at ASC, id ASC",
                this::mapStored);
        if (!rows.isEmpty()) {
            return rows;
        }
        ModelSettings.Connection legacy = null;
        try {
            legacy = legacySettings.optionalConnection();
        } catch (RuntimeException ignored) {
            // Fall back to view metadata even if encryption key or model name is incomplete.
        }
        ModelSettings.View view = legacySettings.view();
        if (view.baseUrl() == null || view.baseUrl().isBlank()) {
            return List.of();
        }
        return List.of(new Stored(
                DEFAULT_ID,
                "默认对话模型",
                inferProvider(view.baseUrl()),
                view.baseUrl(),
                view.model() == null ? "" : view.model(),
                null,
                view.temperature(),
                view.maxTokens(),
                16384,
                view.streamUsage(),
                true, true, true, 1, true, true,
                null, null));
    }

    private Optional<Stored> findStored(String id) {
        return loadStoredOrVirtual().stream().filter(s -> s.id().equals(id)).findFirst();
    }

    private Optional<Stored> findStoredInDb(String id) {
        return jdbc.query("SELECT * FROM ai_chat_model WHERE id=?", this::mapStored, id).stream().findFirst();
    }

    private Optional<Stored> findDefaultStored() {
        return loadStoredOrVirtual().stream().filter(Stored::isDefault).findFirst()
                .or(() -> loadStoredOrVirtual().stream().findFirst());
    }

    private int countEnabledInDbExcluding(String excludedId) {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM ai_chat_model WHERE enabled=true AND id<>?",
                Integer.class, excludedId);
        return count == null ? 0 : count;
    }

    private boolean isConfigured(Stored s) {
        if (s.modelName() == null || s.modelName().isBlank()) return false;
        if (s.encryptedKey() != null && !s.encryptedKey().isBlank()) return cipher.available();
        return s.id().equals(DEFAULT_ID)
                && s.baseUrl().equals(legacySettings.defaultBaseUrl())
                && !legacySettings.environmentKey().isEmpty();
    }

    private ResolvedModel decrypt(Stored s) {
        String key = s.encryptedKey() != null && !s.encryptedKey().isBlank()
                ? cipher.decrypt(s.encryptedKey(), s.baseUrl())
                : legacySettings.environmentKey();
        return new ResolvedModel(
                s.id(), s.name(), s.provider(), s.baseUrl(), s.modelName(), key,
                s.temperature(), s.maxTokens(), s.contextWindow(), s.streamUsage(),
                s.supportsFunctionCalling(), s.supportsSse(), s.supportsStructuredOutput(),
                s.priority(), s.enabled(), s.isDefault());
    }

    private ModelView toView(Stored s) {
        boolean hasKey = (s.encryptedKey() != null && !s.encryptedKey().isBlank())
                || (s.id().equals(DEFAULT_ID) && s.baseUrl().equals(legacySettings.defaultBaseUrl())
                        && !legacySettings.environmentKey().isEmpty());
        return new ModelView(
                s.id(), s.name(), s.provider(), s.baseUrl(), s.modelName(),
                s.temperature(), s.maxTokens(), s.contextWindow(), s.streamUsage(),
                s.supportsFunctionCalling(), s.supportsSse(), s.supportsStructuredOutput(),
                s.priority(), s.enabled(), s.isDefault(),
                hasKey, cipher.available(), isConfigured(s),
                s.createdAt(), s.updatedAt());
    }

    private Stored mapStored(ResultSet rs, int ignored) throws SQLException {
        return new Stored(
                rs.getString("id"),
                rs.getString("name"),
                rs.getString("provider"),
                rs.getString("base_url"),
                rs.getString("model_name"),
                rs.getString("encrypted_key"),
                rs.getDouble("temperature"),
                rs.getInt("max_tokens"),
                rs.getInt("context_window"),
                rs.getBoolean("stream_usage"),
                rs.getBoolean("supports_function_calling"),
                rs.getBoolean("supports_sse"),
                rs.getBoolean("supports_structured_output"),
                rs.getInt("priority"),
                rs.getBoolean("enabled"),
                rs.getBoolean("is_default"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }

    private static void validateRoleCompatibility(ModelTaskRole role, Stored model, String label) {
        if (role.defaultRequiresTools() && !model.supportsFunctionCalling()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "%s %s 未启用 Function Calling，无法分配给 %s".formatted(label, model.name(), role.displayName()));
        }
        if (role.defaultRequiresSse() && !model.supportsSse()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "%s %s 未启用 SSE 流式输出，无法分配给 %s".formatted(label, model.name(), role.displayName()));
        }
        if (role.defaultRequiresStructuredOutput() && !model.supportsStructuredOutput()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "%s %s 未启用结构化输出，无法分配给 %s".formatted(label, model.name(), role.displayName()));
        }
    }

    private static String normalizeNewId(String raw) {
        if (raw == null || raw.isBlank()) {
            return "model-" + UUID.randomUUID().toString().substring(0, 8);
        }
        String clean = raw.strip();
        if (!clean.matches("[a-zA-Z0-9_-]{2,64}")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "模型ID只能包含字母、数字、连字符和下划线（2~64位）");
        }
        return clean;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static String inferProvider(String baseUrl) {
        String low = baseUrl == null ? "" : baseUrl.toLowerCase(Locale.ROOT);
        if (low.contains("siliconflow")) return "SiliconFlow";
        if (low.contains("openai")) return "OpenAI";
        if (low.contains("127.0.0.1") || low.contains("localhost")) return "Local-Fixture";
        return "OpenAI-Compatible";
    }

    private record RoutingRuleRow(String role, String primaryModelId, String fallbackModelId) {}
}
