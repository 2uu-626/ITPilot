package com.itpilot.prompt;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

@Component
public final class SupportPrompt {
    private final String system;

    public SupportPrompt(@Value("classpath:prompts/it-support.txt") Resource resource) {
        try (var input = resource.getInputStream()) {
            system = new String(input.readAllBytes(), StandardCharsets.UTF_8).strip();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    public String system() {
        return system;
    }
}
