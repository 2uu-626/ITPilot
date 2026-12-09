package com.itpilot.system;

import com.itpilot.common.ApiResponse;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ReadinessController {
    private static final Logger log = LoggerFactory.getLogger(ReadinessController.class);
    private final JdbcTemplate database;
    private final StringRedisTemplate redis;

    public ReadinessController(JdbcTemplate database, StringRedisTemplate redis) {
        this.database = database;
        this.redis = redis;
    }

    @GetMapping("/api/health/readiness")
    public ResponseEntity<ApiResponse<Map<String, Boolean>>> readiness() {
        boolean postgres = probe("PostgreSQL", () -> Integer.valueOf(1).equals(database.queryForObject("SELECT 1", Integer.class)));
        boolean vector = postgres && probe("pgvector", () -> Boolean.TRUE.equals(database.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM pg_extension WHERE extname = 'vector')", Boolean.class)));
        boolean cache = probe("Redis", () -> "PONG".equals(redis.execute(connection -> connection.ping(), true)));
        boolean ready = postgres && vector && cache;
        var data = Map.of("postgres", postgres, "pgvector", vector, "redis", cache);
        return ResponseEntity.status(ready ? 200 : 503)
                .body(new ApiResponse<>(ready, ready ? "OK" : "基础设施未就绪", data));
    }

    private boolean probe(String name, java.util.function.BooleanSupplier check) {
        try {
            return check.getAsBoolean();
        } catch (RuntimeException error) {
            log.debug("{}就绪检查失败", name, error);
            return false;
        }
    }
}
