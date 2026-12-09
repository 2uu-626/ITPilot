package com.itpilot.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okio.Buffer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.openai.OpenAiChatOptions;
import tools.jackson.databind.json.JsonMapper;

class ModelClientTest {
    private static final String SILICONFLOW_CHAT = "https://api.siliconflow.cn/v1/chat/completions";
    private static final String STREAM_PAYLOAD = """
            {"stream":true,"stream_options":{"include_usage":false},
             "model":"Qwen/Qwen3.5-4B","tools":[{"type":"function","function":{"name":"get_ticket"}}]}
            """;

    private final JsonMapper json = JsonMapper.builder().build();
    private final ModelSettings settings = mock(ModelSettings.class);
    private final ModelClient client = new ModelClient(settings, new ModelCancellation(), json);

    @Test
    void omitsDisabledUsageForSiliconFlowWithoutChangingOtherFields() throws IOException {
        Request adapted = client.adaptStreamUsage(request(SILICONFLOW_CHAT, STREAM_PAYLOAD), false);
        var buffer = new Buffer();
        adapted.body().writeTo(buffer);
        var payload = json.readTree(buffer.readByteArray());

        assertEquals(json.readTree("""
                {"stream":true,"model":"Qwen/Qwen3.5-4B",
                 "tools":[{"type":"function","function":{"name":"get_ticket"}}]}
                """), payload);
        assertFalse(payload.has("enable_thinking"));
    }

    @Test
    void leavesOtherRequestsUnchanged() throws IOException {
        var usageEnabled = request(SILICONFLOW_CHAT, STREAM_PAYLOAD);
        var otherProvider = request("https://api.openai.com/v1/chat/completions", STREAM_PAYLOAD);
        var synchronous = request(SILICONFLOW_CHAT, STREAM_PAYLOAD.replace("\"stream\":true", "\"stream\":false"));

        assertSame(usageEnabled, client.adaptStreamUsage(usageEnabled, true));
        assertSame(otherProvider, client.adaptStreamUsage(otherProvider, false));
        assertSame(synchronous, client.adaptStreamUsage(synchronous, false));
    }

    @Test
    void disablesThinkingOnlyForLowLatencySiliconFlowQwenRequests() {
        when(settings.connection()).thenReturn(new ModelSettings.Connection(
                "https://api.siliconflow.cn/v1", "Qwen/Qwen3.5-4B", "test-key", 0.3, 4096, false));
        var diagnostic = client.session(true);
        assertEquals(false, diagnostic.options(OpenAiChatOptions.builder()).build().getExtraBody().get("enable_thinking"));
        assertFalse(client.session(false).disableThinking());

        when(settings.connection()).thenReturn(new ModelSettings.Connection(
                "https://api.openai.com/v1", "Qwen/Qwen3.5-4B", "test-key", 0.3, 4096, false));
        assertFalse(client.session(true).disableThinking());
    }

    private static Request request(String url, String content) {
        return new Request.Builder().url(url)
                .post(RequestBody.create(content, MediaType.get("application/json"))).build();
    }
}
