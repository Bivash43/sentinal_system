package com.example.sentinal_backend.auth.service;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

@Component
@Slf4j
public class RedisAuthRateLimitCounter {

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> RATE_LIMIT_SCRIPT = createRateLimitScript();

    private final StringRedisTemplate redisTemplate;

    public RedisAuthRateLimitCounter(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @CircuitBreaker(name = "redis-auth-rate-limit", fallbackMethod = "fallbackIncrement")
    public Optional<RateLimitCount> incrementAndGet(String key, long windowSeconds) {
        List<?> result = redisTemplate.execute(
                RATE_LIMIT_SCRIPT,
                List.of(key),
                String.valueOf(windowSeconds)
        );
        if (result == null || result.size() < 2 || result.get(0) == null || result.get(1) == null) {
            log.warn("Redis auth rate-limit Lua script returned unexpected result; bypassing limit check.");
            return Optional.empty();
        }
        long count = ((Number) result.get(0)).longValue();
        long ttlSeconds = Math.max(1L, ((Number) result.get(1)).longValue());
        return Optional.of(new RateLimitCount(count, ttlSeconds));
    }

    Optional<RateLimitCount> fallbackIncrement(String key, long windowSeconds, Throwable throwable) {
        if (throwable instanceof CallNotPermittedException) {
            log.warn("Redis auth rate-limit Circuit Breaker OPEN! Bypassing Redis rate-limit counter.");
        } else {
            log.warn("Redis auth rate-limit counter failed: {}", throwable.getMessage());
        }
        return Optional.empty();
    }

    @SuppressWarnings("rawtypes")
    private static DefaultRedisScript<List> createRateLimitScript() {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("scripts/auth-rate-limit.lua"));
        script.setResultType(List.class);
        script.getSha1();
        return script;
    }

    public record RateLimitCount(long count, long ttlSeconds) {
    }
}
