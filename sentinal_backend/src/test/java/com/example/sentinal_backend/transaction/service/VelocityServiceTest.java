package com.example.sentinal_backend.transaction.service;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VelocityServiceTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    private SimpleMeterRegistry meterRegistry;
    private VelocityService velocityService;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        velocityService = new VelocityService(redisTemplate, meterRegistry, 5, 60L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldReturnFalseWhenCountIsBelowOrEqualToLimit() {
        String cardNumber = "4111111111111111";
        String key = "velocity:" + cardNumber;

        when(redisTemplate.execute(any(RedisScript.class), eq(List.of(key)), eq("60")))
                .thenReturn(1L, 5L);

        assertFalse(velocityService.isVelocityExceeded(cardNumber));
        assertFalse(velocityService.isVelocityExceeded(cardNumber));

        assertEquals(2.0, meterRegistry.counter("sentinal.velocity.checks", "outcome", "allowed").count());
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldReturnTrueWhenIncrementedValueExceedsLimit() {
        String cardNumber = "4111111111111111";
        String key = "velocity:" + cardNumber;

        when(redisTemplate.execute(any(RedisScript.class), eq(List.of(key)), eq("60")))
                .thenReturn(6L);

        boolean result = velocityService.isVelocityExceeded(cardNumber);

        assertTrue(result);
        verify(redisTemplate).execute(any(RedisScript.class), eq(List.of(key)), eq("60"));
        assertEquals(1.0, meterRegistry.counter("sentinal.velocity.checks", "outcome", "exceeded").count());
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldFailOpenWhenScriptReturnsNull() {
        String cardNumber = "4111111111111111";
        String key = "velocity:" + cardNumber;

        when(redisTemplate.execute(any(RedisScript.class), eq(List.of(key)), eq("60")))
                .thenReturn(null);

        assertFalse(velocityService.isVelocityExceeded(cardNumber));
        assertEquals(1.0, meterRegistry.counter("sentinal.velocity.checks", "outcome", "bypassed").count());
    }

    @Test
    void shouldBypassVelocityCheckOnRedisFailureAndOpenCircuit() {
        CircuitBreaker circuitBreaker = CircuitBreaker.ofDefaults("redis-velocity-check");
        CallNotPermittedException openException = CallNotPermittedException.createCallNotPermittedException(circuitBreaker);

        assertFalse(velocityService.bypassVelocityCheck("4111111111111111", openException));
        assertFalse(velocityService.bypassVelocityCheck("4111111111111111", new RedisConnectionFailureException("Redis down")));
        assertFalse(velocityService.bypassVelocityCheck("12", new RuntimeException("Short card edge case")));

        assertEquals(3.0, meterRegistry.counter("sentinal.velocity.checks", "outcome", "bypassed").count());
    }

    @Test
    void shouldRejectNonPositiveLimitOrWindow() {
        assertThrows(IllegalArgumentException.class,
                () -> new VelocityService(redisTemplate, meterRegistry, 0, 60L));
        assertThrows(IllegalArgumentException.class,
                () -> new VelocityService(redisTemplate, meterRegistry, 5, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> new VelocityService(redisTemplate, meterRegistry, -1, 60L));
        assertThrows(IllegalArgumentException.class,
                () -> new VelocityService(redisTemplate, meterRegistry, 5, -10L));
    }
}
