package com.webapps.redisdemo;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class RedisPatternsService {
    private static final DefaultRedisScript<Long> INCREMENT_WITH_TTL = script("""
            local current = redis.call('INCR', KEYS[1])
            if current == 1 then redis.call('EXPIRE', KEYS[1], ARGV[1]) end
            return current
            """);
    private static final DefaultRedisScript<Long> UNLOCK_IF_OWNER = script("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
            return 0
            """);

    private final StringRedisTemplate redis;
    private final AtomicInteger simulatedSourceReads = new AtomicInteger();

    public RedisPatternsService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public Map<String, Object> setValue(String key, String value, long ttlSeconds) {
        redis.opsForValue().set(key("kv", key), value, Duration.ofSeconds(positive(ttlSeconds, "ttlSeconds")));
        return Map.of("key", key, "value", value, "ttlSeconds", ttlSeconds);
    }

    public Map<String, Object> getValue(String key) {
        String value = redis.opsForValue().get(key("kv", key));
        if (value == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Key not found or expired");
        return Map.of("key", key, "value", value);
    }

    public Map<String, Object> cacheAside(String id, long ttlSeconds) {
        String cacheKey = key("cache", id);
        String value = redis.opsForValue().get(cacheKey);
        if (value != null) return Map.of("id", id, "value", value, "source", "cache");

        value = "source-value-" + simulatedSourceReads.incrementAndGet();
        redis.opsForValue().set(cacheKey, value, Duration.ofSeconds(positive(ttlSeconds, "ttlSeconds")));
        return Map.of("id", id, "value", value, "source", "simulated-database");
    }

    public Map<String, Object> idempotency(String requestId, long ttlSeconds) {
        Boolean firstRequest = redis.opsForValue().setIfAbsent(
                key("idempotency", requestId), "processed", Duration.ofSeconds(positive(ttlSeconds, "ttlSeconds")));
        return Map.of("requestId", requestId, "status", Boolean.TRUE.equals(firstRequest) ? "PROCESSED" : "DUPLICATE");
    }

    public Map<String, Object> rateLimit(String subject, long limit, long windowSeconds) {
        positive(limit, "limit");
        String rateKey = key("rate", subject);
        Long requests = redis.execute(INCREMENT_WITH_TTL, List.of(rateKey), Long.toString(positive(windowSeconds, "windowSeconds")));
        long requestCount = requests == null ? 0 : requests;
        Long ttl = redis.getExpire(rateKey);
        return Map.of("subject", subject, "requests", requestCount, "limit", limit,
                "allowed", requestCount <= limit, "windowSecondsRemaining", ttl == null ? -1 : ttl);
    }

    public Map<String, Object> lock(String name, long leaseMs, long holdMs) throws InterruptedException {
        if (leaseMs < 1 || holdMs < 0 || holdMs > leaseMs) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "leaseMs must be positive and holdMs must be between zero and leaseMs");
        }
        String lockKey = key("lock", name);
        String token = UUID.randomUUID().toString();
        Boolean acquired = redis.opsForValue().setIfAbsent(lockKey, token, Duration.ofMillis(leaseMs));
        if (!Boolean.TRUE.equals(acquired)) return Map.of("name", name, "acquired", false);

        try {
            if (holdMs > 0) Thread.sleep(holdMs);
            return Map.of("name", name, "acquired", true, "leaseMs", leaseMs);
        } finally {
            redis.execute(UNLOCK_IF_OWNER, List.of(lockKey), token);
        }
    }

    private static DefaultRedisScript<Long> script(String text) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptText(text);
        script.setResultType(Long.class);
        return script;
    }

    private static long positive(long value, String name) {
        if (value < 1) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, name + " must be positive");
        return value;
    }

    private static String key(String pattern, String value) {
        return "demo:" + pattern + ":" + value;
    }
}
