package com.example.sentinal_backend.auth;

import com.example.sentinal_backend.AbstractIntegrationTest;
import com.example.sentinal_backend.auth.dto.request.LoginRequest;
import com.example.sentinal_backend.auth.dto.request.TokenRefreshRequest;
import com.example.sentinal_backend.auth.exception.RefreshTokenException;
import com.example.sentinal_backend.auth.model.IssuedRefreshToken;
import com.example.sentinal_backend.auth.model.RefreshToken;
import com.example.sentinal_backend.auth.repository.RefreshTokenRepository;
import com.example.sentinal_backend.auth.service.RedisAuthRateLimitCounter;
import com.example.sentinal_backend.auth.service.RefreshTokenCleanupScheduler;
import com.example.sentinal_backend.auth.service.RefreshTokenService;
import com.example.sentinal_backend.user.dto.request.UserUpdateRequest;
import com.example.sentinal_backend.user.model.AppUser;
import com.example.sentinal_backend.user.model.UserRole;
import com.example.sentinal_backend.user.repository.AppUserRepository;
import com.example.sentinal_backend.user.service.UserService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AuthLifecycleIntegrationTest extends AbstractIntegrationTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private AppUserRepository appUserRepository;

    @Autowired
    private RefreshTokenRepository refreshTokenRepository;

    @Autowired
    private RefreshTokenService refreshTokenService;

    @Autowired
    private RefreshTokenCleanupScheduler refreshTokenCleanupScheduler;

    @Autowired
    private UserService userService;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private RedisAuthRateLimitCounter redisAuthRateLimitCounter;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    private MockMvc mockMvc;

    private final List<String> createdUsernames = new ArrayList<>();
    private final List<String> createdRedisKeys = new ArrayList<>();

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(this.context)
                .apply(springSecurity())
                .build();
    }

    @AfterEach
    void tearDown() {
        circuitBreakerRegistry.circuitBreaker("redis-auth-rate-limit").reset();
        for (String key : createdRedisKeys) {
            redisTemplate.delete(key);
        }
        createdRedisKeys.clear();

        for (String username : createdUsernames) {
            appUserRepository.findByUsername(username).ifPresent(user -> {
                refreshTokenService.deleteByUserUsername(username);
                appUserRepository.delete(user);
            });
        }
        createdUsernames.clear();
    }

    @Test
    void shouldStoreSha256RefreshTokenHashRotateAtomicallyAndRejectReplay() throws Exception {
        String username = "auth_hash_" + shortId();
        String password = "StrongPassword123!";
        String clientIp = uniqueIp(10);
        createActiveUser(username, password, UserRole.ANALYST);

        JsonNode loginJson = performLogin(username, password, clientIp);
        String jwt = loginJson.get("token").asText();
        String rawRefreshToken = loginJson.get("refreshToken").asText();

        // Plaintext token must NOT exist in DB; SHA-256 hex digest MUST exist
        assertTrue(refreshTokenRepository.findByTokenHash(rawRefreshToken).isEmpty(),
                "Plaintext refresh token must never be stored in refresh_tokens");
        String expectedHash = RefreshTokenService.hashToken(rawRefreshToken);
        assertEquals(64, expectedHash.length());
        assertTrue(refreshTokenRepository.findByTokenHash(expectedHash).isPresent(),
                "SHA-256 hash of refresh token must be persisted");

        // Active user JWT works on protected endpoint
        mockMvc.perform(get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value(username));

        // Rotate refresh token
        TokenRefreshRequest refreshRequest = new TokenRefreshRequest();
        refreshRequest.setRefreshToken(rawRefreshToken);

        MvcResult refreshResult = mockMvc.perform(post("/api/auth/refresh")
                        .with(req -> {
                            req.setRemoteAddr(clientIp);
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(OBJECT_MAPPER.writeValueAsString(refreshRequest)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.refreshToken").isNotEmpty())
                .andReturn();
        trackRefreshIpKey(clientIp);

        JsonNode refreshJson = OBJECT_MAPPER.readTree(refreshResult.getResponse().getContentAsString());
        String rotatedRawToken = refreshJson.get("refreshToken").asText();
        assertNotEquals(rawRefreshToken, rotatedRawToken);

        assertTrue(refreshTokenRepository.findByTokenHash(expectedHash).isEmpty(),
                "Old refresh token hash must be deleted after rotation");
        assertTrue(refreshTokenRepository.findByTokenHash(RefreshTokenService.hashToken(rotatedRawToken)).isPresent(),
                "Rotated refresh token hash must be persisted");

        // Replaying old refresh token must fail with 401
        mockMvc.perform(post("/api/auth/refresh")
                        .with(req -> {
                            req.setRemoteAddr(clientIp);
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(OBJECT_MAPPER.writeValueAsString(refreshRequest)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void shouldImmediatelyBlockDisabledUserJwtAndRevokeRefreshTokens() throws Exception {
        String username = "auth_disabled_" + shortId();
        String password = "StrongPassword123!";
        String clientIp = uniqueIp(20);
        AppUser user = createActiveUser(username, password, UserRole.ANALYST);

        JsonNode loginJson = performLogin(username, password, clientIp);
        String jwt = loginJson.get("token").asText();
        String rawRefreshToken = loginJson.get("refreshToken").asText();
        String tokenHash = RefreshTokenService.hashToken(rawRefreshToken);

        // Disable directly in DB (tests defense-in-depth in JwtAuthenticationFilter & RefreshTokenService)
        user.setEnabled(false);
        appUserRepository.save(user);

        // Existing valid JWT must immediately fail with 401
        mockMvc.perform(get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt))
                .andExpect(status().isUnauthorized());

        // Existing refresh token must fail with 403 AND commit revocation in PostgreSQL
        TokenRefreshRequest refreshRequest = new TokenRefreshRequest();
        refreshRequest.setRefreshToken(rawRefreshToken);

        mockMvc.perform(post("/api/auth/refresh")
                        .with(req -> {
                            req.setRemoteAddr(clientIp);
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(OBJECT_MAPPER.writeValueAsString(refreshRequest)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.message").value("User account is disabled."));
        trackRefreshIpKey(clientIp);

        assertTrue(refreshTokenRepository.findByTokenHash(tokenHash).isEmpty(),
                "Disabled user's refresh token revocation must commit despite 403 exception");

        // Disabled user login must fail with 401
        LoginRequest loginRequest = new LoginRequest();
        loginRequest.setUsername(username);
        loginRequest.setPassword(password);
        mockMvc.perform(post("/api/auth/login")
                        .with(req -> {
                            req.setRemoteAddr(clientIp);
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(OBJECT_MAPPER.writeValueAsString(loginRequest)))
                .andExpect(status().isUnauthorized());

        // Re-enable, issue token, then disable via UserService.update() and verify immediate revocation
        user.setEnabled(true);
        appUserRepository.save(user);
        IssuedRefreshToken newIssued = refreshTokenService.createRefreshToken(username);
        String newHash = RefreshTokenService.hashToken(newIssued.rawToken());
        assertTrue(refreshTokenRepository.findByTokenHash(newHash).isPresent());

        UserUpdateRequest disableRequest = new UserUpdateRequest();
        disableRequest.setEnabled(false);
        userService.update(user.getId(), disableRequest);

        assertTrue(refreshTokenRepository.findByTokenHash(newHash).isEmpty(),
                "Disabling a user via UserService must immediately revoke their refresh tokens");
    }

    @Test
    void shouldReturn401Not500WhenJwtBelongsToDeletedUser() throws Exception {
        String username = "auth_deleted_" + shortId();
        String password = "StrongPassword123!";
        String clientIp = uniqueIp(30);
        AppUser user = createActiveUser(username, password, UserRole.ANALYST);

        JsonNode loginJson = performLogin(username, password, clientIp);
        String jwt = loginJson.get("token").asText();

        refreshTokenService.deleteByUserUsername(username);
        appUserRepository.delete(user);
        createdUsernames.remove(username);

        mockMvc.perform(get("/api/users/me")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    void shouldReturn401CommitExpiredTokenDeletionAndRunScheduledCleanup() throws Exception {
        String username = "auth_expired_" + shortId();
        String clientIp = uniqueIp(40);
        AppUser user = createActiveUser(username, "StrongPassword123!", UserRole.ANALYST);

        String expiredRaw = "expired-token-" + UUID.randomUUID();
        String expiredHash = RefreshTokenService.hashToken(expiredRaw);
        RefreshToken expiredEntity = new RefreshToken();
        expiredEntity.setUser(user);
        expiredEntity.setTokenHash(expiredHash);
        expiredEntity.setExpiryDate(Instant.now().minusSeconds(120));
        refreshTokenRepository.save(expiredEntity);

        TokenRefreshRequest refreshRequest = new TokenRefreshRequest();
        refreshRequest.setRefreshToken(expiredRaw);

        mockMvc.perform(post("/api/auth/refresh")
                        .with(req -> {
                            req.setRemoteAddr(clientIp);
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(OBJECT_MAPPER.writeValueAsString(refreshRequest)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
        trackRefreshIpKey(clientIp);

        assertTrue(refreshTokenRepository.findByTokenHash(expiredHash).isEmpty(),
                "Expired refresh token deletion must commit even when returning 401");

        // Verify scheduled cleanup removes only expired rows
        RefreshToken stale1 = new RefreshToken();
        stale1.setUser(user);
        stale1.setTokenHash(RefreshTokenService.hashToken("stale-1-" + UUID.randomUUID()));
        stale1.setExpiryDate(Instant.now().minusSeconds(300));
        refreshTokenRepository.save(stale1);

        RefreshToken stale2 = new RefreshToken();
        stale2.setUser(user);
        stale2.setTokenHash(RefreshTokenService.hashToken("stale-2-" + UUID.randomUUID()));
        stale2.setExpiryDate(Instant.now().minusSeconds(60));
        refreshTokenRepository.save(stale2);

        IssuedRefreshToken active = refreshTokenService.createRefreshToken(username);
        String activeHash = RefreshTokenService.hashToken(active.rawToken());

        refreshTokenCleanupScheduler.cleanupExpiredRefreshTokens();

        assertTrue(refreshTokenRepository.findByTokenHash(stale1.getTokenHash()).isEmpty());
        assertTrue(refreshTokenRepository.findByTokenHash(stale2.getTokenHash()).isEmpty());
        assertTrue(refreshTokenRepository.findByTokenHash(activeHash).isPresent(),
                "Active unexpired refresh token must not be deleted by cleanup");
    }

    @Test
    void shouldAllowOnlyOneWinnerOnConcurrentRefreshRotation() throws Exception {
        String username = "auth_race_" + shortId();
        createActiveUser(username, "StrongPassword123!", UserRole.ANALYST);
        IssuedRefreshToken issued = refreshTokenService.createRefreshToken(username);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger(0);
        AtomicInteger unauthorizedFailures = new AtomicInteger(0);

        Callable<Void> task = () -> {
            ready.countDown();
            assertTrue(start.await(5, TimeUnit.SECONDS));
            try {
                refreshTokenService.rotateRefreshToken(issued.rawToken());
                successes.incrementAndGet();
            } catch (RefreshTokenException ex) {
                if (ex.getStatus() == HttpStatus.UNAUTHORIZED) {
                    unauthorizedFailures.incrementAndGet();
                } else {
                    throw ex;
                }
            }
            return null;
        };

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Void> f1 = pool.submit(task);
            Future<Void> f2 = pool.submit(task);
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            f1.get(10, TimeUnit.SECONDS);
            f2.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, successes.get(), "Exactly one concurrent refresh rotation should succeed");
        assertEquals(1, unauthorizedFailures.get(), "The losing concurrent refresh rotation should fail with 401");
    }

    @Test
    void shouldEnforceRedisRateLimitSelfHealTtlAndNeverTripBreakerOn429() throws Exception {
        assertTrue(AopUtils.isAopProxy(redisAuthRateLimitCounter),
                "RedisAuthRateLimitCounter must be wrapped in a Spring AOP proxy for @CircuitBreaker");

        CircuitBreaker breaker = circuitBreakerRegistry.circuitBreaker("redis-auth-rate-limit");
        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState());

        // 1) Self-heal orphaned Redis rate-limit key missing TTL (TTL = -1)
        String orphanKey = "ratelimit:auth:test:orphan:" + UUID.randomUUID();
        createdRedisKeys.add(orphanKey);
        redisTemplate.opsForValue().set(orphanKey, "3");
        assertEquals(-1L, redisTemplate.getExpire(orphanKey, TimeUnit.SECONDS));

        Optional<RedisAuthRateLimitCounter.RateLimitCount> repaired =
                redisAuthRateLimitCounter.incrementAndGet(orphanKey, 60L);
        assertTrue(repaired.isPresent());
        assertEquals(4L, repaired.get().count());
        assertTrue(repaired.get().ttlSeconds() > 0 && repaired.get().ttlSeconds() <= 60);
        Long redisTtl = redisTemplate.getExpire(orphanKey, TimeUnit.SECONDS);
        assertNotNull(redisTtl);
        assertTrue(redisTtl > 0 && redisTtl <= 60, "Orphaned rate-limit key TTL must be self-healed");

        // 2) Login per-IP rate limiting (default 10/60s) + verify 15 consecutive 429s never trip circuit breaker
        String loginIp = uniqueIp(50);
        trackLoginIpKey(loginIp);
        for (int i = 1; i <= 10; i++) {
            String targetUser = "nonexistent_" + shortId();
            trackLoginUserKey(targetUser);
            LoginRequest reqBody = new LoginRequest();
            reqBody.setUsername(targetUser);
            reqBody.setPassword("wrong-password");

            mockMvc.perform(post("/api/auth/login")
                            .with(req -> {
                                req.setRemoteAddr(loginIp);
                                return req;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(OBJECT_MAPPER.writeValueAsString(reqBody)))
                    .andExpect(status().isUnauthorized());
        }

        for (int i = 1; i <= 15; i++) {
            LoginRequest reqBody = new LoginRequest();
            reqBody.setUsername("blocked_user_" + i);
            reqBody.setPassword("wrong-password");

            MvcResult blockedResult = mockMvc.perform(post("/api/auth/login")
                            .with(req -> {
                                req.setRemoteAddr(loginIp);
                                return req;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(OBJECT_MAPPER.writeValueAsString(reqBody)))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                    .andExpect(jsonPath("$.status").value(429))
                    .andReturn();

            long retryAfter = Long.parseLong(blockedResult.getResponse().getHeader(HttpHeaders.RETRY_AFTER));
            assertTrue(retryAfter >= 1 && retryAfter <= 60,
                    "Retry-After header must be bounded in [1, 60], got: " + retryAfter);
        }

        assertEquals(CircuitBreaker.State.CLOSED, breaker.getState(),
                "Repeated 429 rate-limit rejections must NEVER open the Resilience4j circuit breaker");

        // 3) Refresh per-IP rate limiting (default 20/60s)
        String refreshIp = uniqueIp(60);
        trackRefreshIpKey(refreshIp);
        TokenRefreshRequest refreshBody = new TokenRefreshRequest();
        refreshBody.setRefreshToken("nonexistent-refresh-token");

        for (int i = 1; i <= 20; i++) {
            mockMvc.perform(post("/api/auth/refresh")
                            .with(req -> {
                                req.setRemoteAddr(refreshIp);
                                return req;
                            })
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(OBJECT_MAPPER.writeValueAsString(refreshBody)))
                    .andExpect(status().isUnauthorized());
        }

        mockMvc.perform(post("/api/auth/refresh")
                        .with(req -> {
                            req.setRemoteAddr(refreshIp);
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(OBJECT_MAPPER.writeValueAsString(refreshBody)))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER));

        // 4) OPEN circuit breaker fails open cleanly without touching Redis
        String bypassIp = uniqueIp(70);
        String bypassKey = "ratelimit:auth:refresh:ip:" + bypassIp;
        createdRedisKeys.add(bypassKey);
        breaker.transitionToOpenState();

        mockMvc.perform(post("/api/auth/refresh")
                        .with(req -> {
                            req.setRemoteAddr(bypassIp);
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(OBJECT_MAPPER.writeValueAsString(refreshBody)))
                .andExpect(status().isUnauthorized());

        assertFalse(Boolean.TRUE.equals(redisTemplate.hasKey(bypassKey)),
                "OPEN circuit breaker must short-circuit without calling Redis");
    }

    private AppUser createActiveUser(String username, String rawPassword, UserRole role) {
        AppUser user = new AppUser();
        user.setUsername(username);
        user.setPasswordHash(passwordEncoder.encode(rawPassword));
        user.setRole(role);
        user.setEnabled(true);
        AppUser saved = appUserRepository.save(user);
        createdUsernames.add(username);
        return saved;
    }

    private JsonNode performLogin(String username, String password, String clientIp) throws Exception {
        LoginRequest loginRequest = new LoginRequest();
        loginRequest.setUsername(username);
        loginRequest.setPassword(password);

        trackLoginIpKey(clientIp);
        trackLoginUserKey(username);

        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .with(req -> {
                            req.setRemoteAddr(clientIp);
                            return req;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(OBJECT_MAPPER.writeValueAsString(loginRequest)))
                .andExpect(status().isOk())
                .andReturn();

        return OBJECT_MAPPER.readTree(result.getResponse().getContentAsString());
    }

    private void trackLoginIpKey(String ip) {
        createdRedisKeys.add("ratelimit:auth:login:ip:" + ip);
    }

    private void trackLoginUserKey(String username) {
        createdRedisKeys.add("ratelimit:auth:login:user:"
                + RefreshTokenService.hashToken(username.trim().toLowerCase()));
    }

    private void trackRefreshIpKey(String ip) {
        createdRedisKeys.add("ratelimit:auth:refresh:ip:" + ip);
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static String uniqueIp(int thirdOctet) {
        int fourthOctet = Math.abs(UUID.randomUUID().hashCode() % 200) + 10;
        return "198.51." + thirdOctet + "." + fourthOctet;
    }
}
