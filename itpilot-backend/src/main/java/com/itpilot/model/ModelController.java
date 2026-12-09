package com.itpilot.model;

import com.itpilot.common.ApiResponse;
import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/ai/model")
public class ModelController {
    private final ModelSettings settings;
    private final ModelClient model;
    private final ChatModelRegistry registry;

    public ModelController(ModelSettings settings, ModelClient model, ChatModelRegistry registry) {
        this.settings = settings;
        this.model = model;
        this.registry = registry;
    }

    @GetMapping
    public ApiResponse<ModelSettings.View> settings() {
        return ApiResponse.ok(settings.view());
    }

    @PutMapping
    public ApiResponse<ModelSettings.View> save(@Valid @RequestBody ModelSettings.Input input) {
        ModelSettings.View saved = settings.save(input);
        registry.syncFromLegacySettings();
        return ApiResponse.ok(saved);
    }

    @PostMapping("/test")
    public ApiResponse<Map<String, Boolean>> test() {
        model.test();
        return ApiResponse.ok(Map.of("connected", true));
    }
}
