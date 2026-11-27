package com.webapps.redisdemo;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/redis")
public class RedisPatternsController {
    private final RedisPatternsService redisPatterns;

    public RedisPatternsController(RedisPatternsService redisPatterns) {
        this.redisPatterns = redisPatterns;
    }

    @PostMapping("/kv/{key}")
    public Map<String, Object> setValue(@PathVariable String key, @RequestParam String value,
                                        @RequestParam(defaultValue = "60") long ttlSeconds) {
        return redisPatterns.setValue(key, value, ttlSeconds);
    }

    @GetMapping("/kv/{key}")
    public Map<String, Object> getValue(@PathVariable String key) {
        return redisPatterns.getValue(key);
    }

    @GetMapping("/cache/{id}")
    public Map<String, Object> cacheAside(@PathVariable String id,
                                          @RequestParam(defaultValue = "300") long ttlSeconds) {
        return redisPatterns.cacheAside(id, ttlSeconds);
    }

    @PostMapping("/idempotency/{requestId}")
    public Map<String, Object> idempotency(@PathVariable String requestId,
                                           @RequestParam(defaultValue = "3600") long ttlSeconds) {
        return redisPatterns.idempotency(requestId, ttlSeconds);
    }

    @PostMapping("/rate-limit/{subject}")
    public Map<String, Object> rateLimit(@PathVariable String subject,
                                         @RequestParam(defaultValue = "5") long limit,
                                         @RequestParam(defaultValue = "60") long windowSeconds) {
        return redisPatterns.rateLimit(subject, limit, windowSeconds);
    }

    @PostMapping("/lock/{name}")
    public Map<String, Object> lock(@PathVariable String name,
                                    @RequestParam(defaultValue = "5000") long leaseMs,
                                    @RequestParam(defaultValue = "0") long holdMs) throws InterruptedException {
        return redisPatterns.lock(name, leaseMs, holdMs);
    }
}
