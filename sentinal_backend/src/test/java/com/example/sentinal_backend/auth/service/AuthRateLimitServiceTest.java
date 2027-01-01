package com.example.sentinal_backend.auth.service;

import com.example.sentinal_backend.auth.exception.RateLimitExceededException;
import com.example.sentinal_backend.auth.exception.RateLimitUnavailableException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthRateLimitServiceTest {

    @Mock
    private RedisAuthRateLimitCounter counter;

    private SimpleMeterRegistry meterRegistry;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
    }

    @Test
    void shouldIgnoreSpoofedXForwardedForWhenTrustDisabled() {
        AuthRateLimitService service = createService(false, false);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("198.51.100.10");
        request.addHeader("X-Forwarded-For", "203.0.113.99, 10.0.0.1");

        assertEquals("198.51.100.10", service.resolveClientIp(request));
    }

    @Test
    void shouldUseFirstXForwardedForIpWhenTrustEnabled() {
        AuthRateLimitService service = createService(true, false);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("10.0.0.1");
        request.addHeader("X-Forwarded-For", "203.0.113.99, 10.0.0.2");

        assertEquals("203.0.113.99", service.resolveClientIp(request));
    }

    @Test
    void shouldBlockLoginWhenIpLimitExceededWithoutBurningUsernameBucket() {
        AuthRateLimitService service = createService(false, false);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("198.51.100.25");

        when(counter.incrementAndGet("ratelimit:auth:login:ip:198.51.100.25", 60L))
                .thenReturn(Optional.of(new RedisAuthRateLimitCounter.RateLimitCount(11L, 45L)));

        RateLimitExceededException ex = assertThrows(RateLimitExceededException.class,
                () -> service.enforceLoginLimit(request, "admin"));

        assertEquals(45L, ex.getRetryAfterSeconds());
        verify(counter, times(1)).incrementAndGet(anyString(), anyLong());
        assertEquals(1.0, meterRegistry.counter("sentinal.auth.rate_limit.checks",
                "endpoint", "login", "outcome", "blocked").count());
    }

    @Test
    void shouldBlockLoginWhenUsernameBucketExceededAcrossDifferentIps() {
        AuthRateLimitService service = createService(false, false);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("198.51.100.26");

        String expectedUserKey = "ratelimit:auth:login:user:" + RefreshTokenService.hashToken("admin");
        when(counter.incrementAndGet("ratelimit:auth:login:ip:198.51.100.26", 60L))
                .thenReturn(Optional.of(new RedisAuthRateLimitCounter.RateLimitCount(1L, 60L)));
        when(counter.incrementAndGet(expectedUserKey, 60L))
                .thenReturn(Optional.of(new RedisAuthRateLimitCounter.RateLimitCount(21L, 33L)));

        RateLimitExceededException ex = assertThrows(RateLimitExceededException.class,
                () -> service.enforceLoginLimit(request, "  ADMIN "));

        assertEquals(33L, ex.getRetryAfterSeconds());
        assertEquals(1.0, meterRegistry.counter("sentinal.auth.rate_limit.checks",
                "endpoint", "login", "outcome", "blocked").count());
    }

    @Test
    void shouldFailOpenAndRecordBypassedMetricByDefaultWhenRedisUnavailable() {
        AuthRateLimitService service = createService(false, false);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("198.51.100.27");

        when(counter.incrementAndGet(eq("ratelimit:auth:refresh:ip:198.51.100.27"), eq(60L)))
                .thenReturn(Optional.empty());

        assertDoesNotThrow(() -> service.enforceRefreshLimit(request));
        assertEquals(1.0, meterRegistry.counter("sentinal.auth.rate_limit.checks",
                "endpoint", "refresh", "outcome", "bypassed").count());
    }

    @Test
    void shouldFailClosedWith503ExceptionWhenConfiguredAndRedisUnavailable() {
        AuthRateLimitService service = createService(false, true);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("198.51.100.28");

        when(counter.incrementAndGet(eq("ratelimit:auth:login:ip:198.51.100.28"), eq(60L)))
                .thenReturn(Optional.empty());

        assertThrows(RateLimitUnavailableException.class,
                () -> service.enforceLoginLimit(request, "admin"));
        assertEquals(1.0, meterRegistry.counter("sentinal.auth.rate_limit.checks",
                "endpoint", "login", "outcome", "bypassed").count());
    }

    private AuthRateLimitService createService(boolean trustForwardedFor, boolean failClosed) {
        return new AuthRateLimitService(
                counter,
                meterRegistry,
                true,
                10,
                20,
                60L,
                20,
                60L,
                trustForwardedFor,
                failClosed
        );
    }
}
