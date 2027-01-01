package com.example.sentinal_backend.auth.service;

import com.example.sentinal_backend.auth.exception.RateLimitExceededException;
import com.example.sentinal_backend.auth.exception.RateLimitUnavailableException;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.Optional;

@Service
@Slf4j
public class AuthRateLimitService {

    private static final String KEY_PREFIX = "ratelimit:auth:";
    private static final String METRIC_NAME = "sentinal.auth.rate_limit.checks";
    private static final String ENDPOINT_LOGIN = "login";
    private static final String ENDPOINT_REFRESH = "refresh";
    private static final String TOO_MANY_REQUESTS_MSG =
            "Too many authentication attempts. Please try again later.";
    private static final String RATE_LIMIT_UNAVAILABLE_MSG =
            "Authentication rate limiting service is temporarily unavailable. Please try again later.";

    private final RedisAuthRateLimitCounter rateLimitCounter;
    private final MeterRegistry meterRegistry;
    private final boolean enabled;
    private final int loginMaxAttempts;
    private final int loginUsernameMaxAttempts;
    private final long loginWindowSeconds;
    private final int refreshMaxAttempts;
    private final long refreshWindowSeconds;
    private final boolean trustForwardedFor;
    private final boolean failClosed;

    public AuthRateLimitService(
            RedisAuthRateLimitCounter rateLimitCounter,
            MeterRegistry meterRegistry,
            @Value("${app.security.rate-limit.enabled:true}") boolean enabled,
            @Value("${app.security.rate-limit.login.max-attempts:10}") int loginMaxAttempts,
            @Value("${app.security.rate-limit.login.username-max-attempts:20}") int loginUsernameMaxAttempts,
            @Value("${app.security.rate-limit.login.window-seconds:60}") long loginWindowSeconds,
            @Value("${app.security.rate-limit.refresh.max-attempts:20}") int refreshMaxAttempts,
            @Value("${app.security.rate-limit.refresh.window-seconds:60}") long refreshWindowSeconds,
            @Value("${app.security.rate-limit.trust-forwarded-for:false}") boolean trustForwardedFor,
            @Value("${app.security.rate-limit.fail-closed:false}") boolean failClosed
    ) {
        validatePositive("app.security.rate-limit.login.max-attempts", loginMaxAttempts);
        validatePositive("app.security.rate-limit.login.username-max-attempts", loginUsernameMaxAttempts);
        validatePositive("app.security.rate-limit.login.window-seconds", loginWindowSeconds);
        validatePositive("app.security.rate-limit.refresh.max-attempts", refreshMaxAttempts);
        validatePositive("app.security.rate-limit.refresh.window-seconds", refreshWindowSeconds);

        this.rateLimitCounter = rateLimitCounter;
        this.meterRegistry = meterRegistry;
        this.enabled = enabled;
        this.loginMaxAttempts = loginMaxAttempts;
        this.loginUsernameMaxAttempts = loginUsernameMaxAttempts;
        this.loginWindowSeconds = loginWindowSeconds;
        this.refreshMaxAttempts = refreshMaxAttempts;
        this.refreshWindowSeconds = refreshWindowSeconds;
        this.trustForwardedFor = trustForwardedFor;
        this.failClosed = failClosed;
    }

    public void enforceLoginLimit(HttpServletRequest request, String username) {
        if (!enabled) {
            return;
        }

        String clientIp = resolveClientIp(request);
        String ipKey = KEY_PREFIX + "login:ip:" + clientIp;
        Optional<RedisAuthRateLimitCounter.RateLimitCount> ipResult =
                rateLimitCounter.incrementAndGet(ipKey, loginWindowSeconds);

        if (ipResult.isEmpty()) {
            handleBypass(ENDPOINT_LOGIN);
            return;
        }
        if (ipResult.get().count() > loginMaxAttempts) {
            recordOutcome(ENDPOINT_LOGIN, "blocked");
            log.warn("Rate limit exceeded on login endpoint for clientIp={} retryAfter={}s",
                    clientIp, ipResult.get().ttlSeconds());
            throw new RateLimitExceededException(ipResult.get().ttlSeconds(), TOO_MANY_REQUESTS_MSG);
        }

        if (username != null && !username.isBlank()) {
            String normalizedUserHash = RefreshTokenService.hashToken(username.trim().toLowerCase(Locale.ROOT));
            String userKey = KEY_PREFIX + "login:user:" + normalizedUserHash;
            Optional<RedisAuthRateLimitCounter.RateLimitCount> userResult =
                    rateLimitCounter.incrementAndGet(userKey, loginWindowSeconds);

            if (userResult.isEmpty()) {
                handleBypass(ENDPOINT_LOGIN);
                return;
            }
            if (userResult.get().count() > loginUsernameMaxAttempts) {
                recordOutcome(ENDPOINT_LOGIN, "blocked");
                log.warn("Per-account rate limit exceeded on login endpoint from clientIp={} retryAfter={}s",
                        clientIp, userResult.get().ttlSeconds());
                throw new RateLimitExceededException(userResult.get().ttlSeconds(), TOO_MANY_REQUESTS_MSG);
            }
        }

        recordOutcome(ENDPOINT_LOGIN, "allowed");
    }

    public void enforceRefreshLimit(HttpServletRequest request) {
        if (!enabled) {
            return;
        }

        String clientIp = resolveClientIp(request);
        String ipKey = KEY_PREFIX + "refresh:ip:" + clientIp;
        Optional<RedisAuthRateLimitCounter.RateLimitCount> ipResult =
                rateLimitCounter.incrementAndGet(ipKey, refreshWindowSeconds);

        if (ipResult.isEmpty()) {
            handleBypass(ENDPOINT_REFRESH);
            return;
        }
        if (ipResult.get().count() > refreshMaxAttempts) {
            recordOutcome(ENDPOINT_REFRESH, "blocked");
            log.warn("Rate limit exceeded on refresh endpoint for clientIp={} retryAfter={}s",
                    clientIp, ipResult.get().ttlSeconds());
            throw new RateLimitExceededException(ipResult.get().ttlSeconds(), TOO_MANY_REQUESTS_MSG);
        }

        recordOutcome(ENDPOINT_REFRESH, "allowed");
    }

    String resolveClientIp(HttpServletRequest request) {
        String candidate = null;
        if (trustForwardedFor) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                int commaIdx = forwarded.indexOf(',');
                candidate = (commaIdx >= 0 ? forwarded.substring(0, commaIdx) : forwarded).trim();
            }
        }
        if (candidate == null || candidate.isBlank()) {
            candidate = request.getRemoteAddr();
        }
        if (candidate == null || candidate.isBlank()) {
            return "unknown";
        }
        String sanitized = candidate.replaceAll("[\\r\\n\\s]", "");
        return sanitized.isEmpty() ? "unknown" : sanitized;
    }

    private void handleBypass(String endpoint) {
        recordOutcome(endpoint, "bypassed");
        if (failClosed) {
            throw new RateLimitUnavailableException(RATE_LIMIT_UNAVAILABLE_MSG);
        }
    }

    private void recordOutcome(String endpoint, String outcome) {
        meterRegistry.counter(METRIC_NAME, "endpoint", endpoint, "outcome", outcome).increment();
    }

    private static void validatePositive(String property, long value) {
        if (value <= 0) {
            throw new IllegalArgumentException(property + " must be > 0, got: " + value);
        }
    }
}
