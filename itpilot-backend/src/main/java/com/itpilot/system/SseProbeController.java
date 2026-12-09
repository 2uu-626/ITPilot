package com.itpilot.system;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@ConditionalOnProperty(name = "itpilot.health.sse.enabled", havingValue = "true")
public class SseProbeController {
    @GetMapping(value = "/api/health/sse", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter probe() throws IOException {
        SseEmitter emitter = new SseEmitter(10_000L);
        emitter.send(SseEmitter.event().name("ready").data("ready"));
        CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS).execute(() -> {
            try {
                emitter.send(SseEmitter.event().name("complete").data("complete"));
                emitter.complete();
            } catch (IOException | IllegalStateException ignored) {
                // The servlet request may already have closed if the client disconnected.
            }
        });
        return emitter;
    }
}
