package com.itpilot.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.itpilot.agent.AgentFailureException;
import com.itpilot.agent.FailureKind;
import com.openai.errors.OpenAIServiceException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.net.URI;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;

class ModelRouterResilienceTest {

    @Test
    void classifiesRateLimitServiceErrorsAndCircuitOpenDeterministically() {
        OpenAIServiceException e429 = mock(OpenAIServiceException.class);
        when(e429.statusCode()).thenReturn(429);
        assertEquals(FailureKind.MODEL_RATE_LIMITED, ModelClient.classifyFailure(e429));
        assertTrue(ModelClient.retryable(e429));
        assertTrue(ModelClient.publicError(e429).contains("429"));

        OpenAIServiceException e503 = mock(OpenAIServiceException.class);
        when(e503.statusCode()).thenReturn(503);
        assertEquals(FailureKind.MODEL_SERVICE_ERROR, ModelClient.classifyFailure(e503));
        assertTrue(ModelClient.retryable(e503));
        assertTrue(ModelClient.publicError(e503).contains("503"));

        OpenAIServiceException e401 = mock(OpenAIServiceException.class);
        when(e401.statusCode()).thenReturn(401);
        assertFalse(ModelClient.retryable(e401), "401 authentication failure must never be retried blindly");
    }

    @Test
    void transitionsCircuitBreakerClosedToOpenToHalfOpenToClosed() throws Exception {
        var resilience = new ModelResilienceService(null, 50, 2, 4, 120L, 1, 2, 100L);
        CircuitBreaker cb = resilience.breaker("primary");
        assertEquals(CircuitBreaker.State.CLOSED, cb.getState());

        assertTrue(cb.tryAcquirePermission());
        cb.onError(20, TimeUnit.MILLISECONDS, new RuntimeException("503"));
        assertTrue(cb.tryAcquirePermission());
        cb.onError(20, TimeUnit.MILLISECONDS, new RuntimeException("503"));

        assertEquals(CircuitBreaker.State.OPEN, cb.getState());
        assertFalse(cb.tryAcquirePermission());
        var cnp = assertThrows(CallNotPermittedException.class, cb::acquirePermission);
        assertEquals(FailureKind.MODEL_CIRCUIT_OPEN, ModelClient.classifyFailure(cnp));

        // Exponential backoff checks
        assertEquals(100L, resilience.backoffMs(0));
        assertEquals(200L, resilience.backoffMs(1));
        assertEquals(400L, resilience.backoffMs(2));

        // Wait past waitDurationInOpenState -> HALF_OPEN -> success -> CLOSED
        Thread.sleep(180L);
        assertTrue(cb.tryAcquirePermission());
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.getState());
        cb.onSuccess(10, TimeUnit.MILLISECONDS);
        assertEquals(CircuitBreaker.State.CLOSED, cb.getState());
    }

    @Test
    void routerFiltersCapabilitiesSkipsOpenCircuitsAndWorksSingleModel() {
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        var resilience = new ModelResilienceService(null, 50, 2, 4, 30_000L, 1, 2, 100L);
        var primary = new ChatModelRegistry.ResolvedModel(
                "primary", "主模型", "SiliconFlow", "https://api.siliconflow.cn/v1", "Qwen/Qwen3.5-4B",
                "k1", 0.3, 4096, 16384, false, true, true, true, 1, true, true);
        var noToolsBackup = new ChatModelRegistry.ResolvedModel(
                "no-tools", "纯文本备用", "OpenAI-Compatible", "https://example.com/v1", "chat-only",
                "k2", 0.3, 4096, 16384, false, false, true, false, 2, true, false);
        var capableBackup = new ChatModelRegistry.ResolvedModel(
                "backup", "全能备用", "OpenAI-Compatible", "https://example.com/v1", "qwen-backup",
                "k3", 0.3, 4096, 32768, true, true, true, true, 3, true, false);

        when(registry.listResolvedEnabled()).thenReturn(List.of(primary, noToolsBackup, capableBackup));
        when(registry.ruleFor(ModelTaskRole.DIAGNOSTIC_AGENT)).thenReturn(
                new ChatModelRegistry.RoutingRuleView("DIAGNOSTIC_AGENT", "Diagnostic Agent",
                        true, false, false, "primary", "no-tools"));

        ModelRouter router = new ModelRouter(registry, resilience);

        // Capability check skips no-tools backup when tools are required!
        var candidates = router.resolveCandidates(ModelTaskRole.DIAGNOSTIC_AGENT, true, false, false);
        assertEquals(List.of("primary", "backup"), candidates.stream().map(ChatModelRegistry.ResolvedModel::id).toList());

        // Trip primary circuit -> healthy backup automatically promoted ahead of OPEN primary
        CircuitBreaker primaryCb = resilience.breaker("primary");
        assertTrue(primaryCb.tryAcquirePermission());
        primaryCb.onError(10, TimeUnit.MILLISECONDS, new RuntimeException("502"));
        assertTrue(primaryCb.tryAcquirePermission());
        primaryCb.onError(10, TimeUnit.MILLISECONDS, new RuntimeException("502"));
        assertEquals(CircuitBreaker.State.OPEN, primaryCb.getState());

        var afterOpen = router.resolveCandidates(ModelTaskRole.DIAGNOSTIC_AGENT, true, false, false);
        assertEquals("backup", afterOpen.getFirst().id());

        // Single-model mode with no backup configured continues operating transparently
        when(registry.listResolvedEnabled()).thenReturn(List.of(noToolsBackup));
        when(registry.ruleFor(ModelTaskRole.DIRECT_CHAT)).thenReturn(
                new ChatModelRegistry.RoutingRuleView("DIRECT_CHAT", "普通问答",
                        false, true, false, "no-tools", null));
        assertThrows(AgentFailureException.class,
                () -> router.resolveCandidates(ModelTaskRole.DIAGNOSTIC_AGENT, true, false, false));
        assertEquals(List.of("no-tools"),
                router.resolveCandidates(ModelTaskRole.DIRECT_CHAT, false, true, false)
                        .stream().map(ChatModelRegistry.ResolvedModel::id).toList());
    }

    @Test
    void encryptsKeysWithAadAndAllowsLoopbackMultiPortOnlyWhenConfigured() {
        String keyB64 = Base64.getEncoder().encodeToString(new byte[32]);
        var env = new MockEnvironment()
                .withProperty("ITPILOT_AI_ENCRYPTION_KEY", keyB64)
                .withProperty("ITPILOT_AI_BASE_URL", "http://127.0.0.1:28581/v1")
                .withProperty("ITPILOT_AI_ALLOW_HTTP", "true")
                .withProperty("ITPILOT_AI_ALLOWED_HOSTS", "127.0.0.1");
        ModelKeyCipher cipher = new ModelKeyCipher(env);
        String ciphertext = cipher.encrypt("sk-secret-value-1234", "https://api.siliconflow.cn/v1");
        assertNotEquals("sk-secret-value-1234", ciphertext);
        assertFalse(ciphertext.contains("sk-secret-value"));
        assertEquals("sk-secret-value-1234", cipher.decrypt(ciphertext, "https://api.siliconflow.cn/v1"));
        assertThrows(ResponseStatusException.class,
                () -> cipher.decrypt(ciphertext, "https://attacker.example/v1"));

        ModelSettings settings = new ModelSettings(mock(JdbcTemplate.class), cipher, env);
        settings.validateEndpoint(URI.create("http://127.0.0.1:28684/v1"));
        assertThrows(ResponseStatusException.class,
                () -> settings.validateEndpoint(URI.create("http://evil.example:28684/v1")));
    }
}
