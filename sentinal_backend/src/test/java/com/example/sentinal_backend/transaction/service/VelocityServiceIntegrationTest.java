package com.example.sentinal_backend.transaction.service;

import com.example.sentinal_backend.AbstractIntegrationTest;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VelocityServiceIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private VelocityService velocityService;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private ApplicationContext applicationContext;

    @AfterEach
    void resetCircuitBreaker() {
        circuitBreakerRegistry.circuitBreaker("redis-velocity-check").reset();
    }

    @Test
    void shouldAtomicallyIncrementSetTtlAndFlagAfterLimitOnRealRedis() {
        String card = "41110000" + UUID.randomUUID().toString().substring(0, 8);
        String key = "velocity:" + card;

        try {
            assertFalse(velocityService.isVelocityExceeded(card));

            Long ttlAfterFirst = redisTemplate.getExpire(key, TimeUnit.SECONDS);
            assertNotNull(ttlAfterFirst);
            assertTrue(ttlAfterFirst > 0 && ttlAfterFirst <= 60,
                    "Expected positive TTL <= 60s after first call, got: " + ttlAfterFirst);

            for (int i = 2; i <= 5; i++) {
                assertFalse(velocityService.isVelocityExceeded(card), "Call " + i + " should be allowed");
            }

            assertTrue(velocityService.isVelocityExceeded(card), "Call 6 should exceed velocity limit");
            assertEquals("6", redisTemplate.opsForValue().get(key));

            Long ttlAfterExceed = redisTemplate.getExpire(key, TimeUnit.SECONDS);
            assertNotNull(ttlAfterExceed);
            assertTrue(ttlAfterExceed > 0 && ttlAfterExceed <= 60,
                    "Expected bounded TTL <= 60s after exceed, got: " + ttlAfterExceed);
        } finally {
            redisTemplate.delete(key);
        }
    }

    @Test
    void shouldSelfHealOrphanedKeyMissingTtl() {
        String card = "42220000" + UUID.randomUUID().toString().substring(0, 8);
        String key = "velocity:" + card;

        try {
            // Simulate a legacy or crash-orphaned key with no expiration (TTL = -1)
            redisTemplate.opsForValue().set(key, "2");
            assertEquals(-1L, redisTemplate.getExpire(key, TimeUnit.SECONDS));

            assertFalse(velocityService.isVelocityExceeded(card));
            assertEquals("3", redisTemplate.opsForValue().get(key));

            Long repairedTtl = redisTemplate.getExpire(key, TimeUnit.SECONDS);
            assertNotNull(repairedTtl);
            assertTrue(repairedTtl > 0 && repairedTtl <= 60,
                    "Expected orphaned key TTL to be repaired to (0, 60], got: " + repairedTtl);
        } finally {
            redisTemplate.delete(key);
        }
    }

    @Test
    void shouldWireResilience4jSpringBoot4AspectMetricsHealthAndOpenFallback() {
        assertTrue(AopUtils.isAopProxy(velocityService),
                "VelocityService must be wrapped in a Spring AOP proxy for @CircuitBreaker");

        CircuitBreaker circuitBreaker = circuitBreakerRegistry.circuitBreaker("redis-velocity-check");
        assertEquals(10, circuitBreaker.getCircuitBreakerConfig().getSlidingWindowSize());
        assertEquals(50.0f, circuitBreaker.getCircuitBreakerConfig().getFailureRateThreshold());
        assertEquals(3, circuitBreaker.getCircuitBreakerConfig().getPermittedNumberOfCallsInHalfOpenState());

        // Verify Resilience4j Spring Boot 4 auto-configuration registered health indicator & Micrometer metrics
        assertTrue(applicationContext.containsBean("circuitBreakersHealthIndicator"),
                "Expected Resilience4j Spring Boot 4 circuitBreakersHealthIndicator bean to be registered");
        assertNotNull(
                meterRegistry.find("resilience4j.circuitbreaker.state")
                        .tag("name", "redis-velocity-check")
                        .gauge(),
                "Expected Resilience4j Micrometer circuit breaker state gauge to be registered"
        );

        String card = "43330000" + UUID.randomUUID().toString().substring(0, 8);
        String key = "velocity:" + card;

        try {
            circuitBreaker.transitionToOpenState();
            assertFalse(velocityService.isVelocityExceeded(card),
                    "OPEN circuit breaker should fail open via bypassVelocityCheck");
            assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(key)),
                    "OPEN circuit breaker must short-circuit without hitting Redis");
        } finally {
            redisTemplate.delete(key);
        }
    }
}
