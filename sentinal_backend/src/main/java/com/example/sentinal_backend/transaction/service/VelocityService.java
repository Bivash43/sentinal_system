package com.example.sentinal_backend.transaction.service;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@Slf4j
public class VelocityService {

    private static final String KEY_PREFIX = "velocity:";
    private static final String METRIC_NAME = "sentinal.velocity.checks";
    private static final DefaultRedisScript<Long> VELOCITY_CHECK_SCRIPT = createVelocityCheckScript();

    private final StringRedisTemplate redisTemplate;
    private final MeterRegistry meterRegistry;
    private final int limit;
    private final long windowSeconds;

    public VelocityService(
            StringRedisTemplate redisTemplate,
            MeterRegistry meterRegistry,
            @Value("${velocity.limit.transaction:5}") int limit,
            @Value("${velocity.limit.window.seconds:60}") long windowSeconds
    ) {
        if (limit <= 0) {
            throw new IllegalArgumentException("velocity.limit.transaction must be > 0, got: " + limit);
        }
        if (windowSeconds <= 0) {
            throw new IllegalArgumentException("velocity.limit.window.seconds must be > 0, got: " + windowSeconds);
        }
        this.redisTemplate = redisTemplate;
        this.meterRegistry = meterRegistry;
        this.limit = limit;
        this.windowSeconds = windowSeconds;
    }

    @CircuitBreaker(name = "redis-velocity-check", fallbackMethod = "bypassVelocityCheck")
    public boolean isVelocityExceeded(String cardNumber) {
        String key = KEY_PREFIX + cardNumber;

        Long currentCount = redisTemplate.execute(
                VELOCITY_CHECK_SCRIPT,
                List.of(key),
                String.valueOf(windowSeconds)
        );

        if (currentCount == null) {
            log.warn("Redis velocity Lua script returned null for card {}; allowing transaction through.",
                    maskCard(cardNumber));
            meterRegistry.counter(METRIC_NAME, "outcome", "bypassed").increment();
            return false;
        }

        boolean exceeded = currentCount > limit;
        meterRegistry.counter(METRIC_NAME, "outcome", exceeded ? "exceeded" : "allowed").increment();
        return exceeded;
    }

    boolean bypassVelocityCheck(String cardNumber, Throwable throwable) {
        meterRegistry.counter(METRIC_NAME, "outcome", "bypassed").increment();
        if (throwable instanceof CallNotPermittedException) {
            log.warn("Redis Circuit Breaker OPEN! Bypassing velocity check for card {}.", maskCard(cardNumber));
        } else {
            log.warn("Redis velocity check failed for card {}; falling back to ML scoring. Error: {}",
                    maskCard(cardNumber), throwable.getMessage());
        }
        return false;
    }

    private static DefaultRedisScript<Long> createVelocityCheckScript() {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("scripts/velocity-check.lua"));
        script.setResultType(Long.class);
        script.getSha1();
        return script;
    }

    private static String maskCard(String cardNumber) {
        if (cardNumber == null || cardNumber.length() < 4) {
            return "****";
        }
        return "****" + cardNumber.substring(cardNumber.length() - 4);
    }
}
