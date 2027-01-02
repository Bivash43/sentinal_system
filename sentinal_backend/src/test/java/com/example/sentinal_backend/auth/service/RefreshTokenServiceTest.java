package com.example.sentinal_backend.auth.service;

import com.example.sentinal_backend.auth.exception.RefreshTokenException;
import com.example.sentinal_backend.auth.model.IssuedRefreshToken;
import com.example.sentinal_backend.auth.model.RefreshToken;
import com.example.sentinal_backend.auth.repository.RefreshTokenRepository;
import com.example.sentinal_backend.user.model.AppUser;
import com.example.sentinal_backend.user.model.UserRole;
import com.example.sentinal_backend.user.repository.AppUserRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RefreshTokenServiceTest {

    @Mock
    private RefreshTokenRepository refreshTokenRepository;

    @Mock
    private AppUserRepository userRepository;

    private RefreshTokenService refreshTokenService;

    @BeforeEach
    void setUp() {
        refreshTokenService = new RefreshTokenService(refreshTokenRepository, userRepository, 604_800_000L);
    }

    @Test
    void shouldStoreOnlySha256HashAndReturnRawTokenOnce() {
        AppUser user = buildUser("analyst", true);
        when(userRepository.findByUsername("analyst")).thenReturn(Optional.of(user));
        when(refreshTokenRepository.save(any(RefreshToken.class))).thenAnswer(inv -> inv.getArgument(0));

        IssuedRefreshToken issued = refreshTokenService.createRefreshToken("analyst");

        ArgumentCaptor<RefreshToken> captor = ArgumentCaptor.forClass(RefreshToken.class);
        verify(refreshTokenRepository).save(captor.capture());
        RefreshToken saved = captor.getValue();

        assertNotNull(issued.rawToken());
        assertNotEquals(issued.rawToken(), saved.getTokenHash(),
                "Plaintext refresh token must never be persisted in the database");
        assertEquals(64, saved.getTokenHash().length(), "SHA-256 hex digest must be 64 characters");
        assertEquals(RefreshTokenService.hashToken(issued.rawToken()), saved.getTokenHash());
    }

    @Test
    void shouldRejectCreateRefreshTokenForDisabledUser() {
        AppUser disabled = buildUser("disabled-user", false);
        when(userRepository.findByUsername("disabled-user")).thenReturn(Optional.of(disabled));

        RefreshTokenException ex = assertThrows(RefreshTokenException.class,
                () -> refreshTokenService.createRefreshToken("disabled-user"));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
    }

    @Test
    void shouldRejectUnknownRefreshTokenWith401() {
        String raw = "unknown-raw-token";
        when(refreshTokenRepository.findByTokenHashForUpdate(RefreshTokenService.hashToken(raw)))
                .thenReturn(Optional.empty());

        RefreshTokenException ex = assertThrows(RefreshTokenException.class,
                () -> refreshTokenService.rotateRefreshToken(raw));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
    }

    @Test
    void shouldDeleteExpiredRefreshTokenAndThrow401() {
        AppUser user = buildUser("analyst", true);
        String raw = "expired-raw-token";
        RefreshToken expired = new RefreshToken();
        expired.setUser(user);
        expired.setTokenHash(RefreshTokenService.hashToken(raw));
        expired.setExpiryDate(Instant.now().minusSeconds(60));

        when(refreshTokenRepository.findByTokenHashForUpdate(expired.getTokenHash()))
                .thenReturn(Optional.of(expired));

        RefreshTokenException ex = assertThrows(RefreshTokenException.class,
                () -> refreshTokenService.rotateRefreshToken(raw));

        assertEquals(HttpStatus.UNAUTHORIZED, ex.getStatus());
        verify(refreshTokenRepository).delete(expired);
        verify(refreshTokenRepository).flush();
    }

    @Test
    void shouldRevokeAllTokensAndThrow403WhenRotatingForDisabledUser() {
        AppUser disabled = buildUser("blocked", false);
        String raw = "valid-raw-token";
        RefreshToken existing = new RefreshToken();
        existing.setUser(disabled);
        existing.setTokenHash(RefreshTokenService.hashToken(raw));
        existing.setExpiryDate(Instant.now().plusSeconds(3600));

        when(refreshTokenRepository.findByTokenHashForUpdate(existing.getTokenHash()))
                .thenReturn(Optional.of(existing));

        RefreshTokenException ex = assertThrows(RefreshTokenException.class,
                () -> refreshTokenService.rotateRefreshToken(raw));

        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
        verify(refreshTokenRepository).deleteByUser(disabled);
        verify(refreshTokenRepository).flush();
    }

    @Test
    void shouldRotateValidTokenByDeletingOldAndSavingNewHash() {
        AppUser active = buildUser("analyst", true);
        String oldRaw = "old-raw-token";
        RefreshToken existing = new RefreshToken();
        existing.setUser(active);
        existing.setTokenHash(RefreshTokenService.hashToken(oldRaw));
        existing.setExpiryDate(Instant.now().plusSeconds(3600));

        when(refreshTokenRepository.findByTokenHashForUpdate(existing.getTokenHash()))
                .thenReturn(Optional.of(existing));
        when(refreshTokenRepository.save(any(RefreshToken.class))).thenAnswer(inv -> inv.getArgument(0));

        IssuedRefreshToken rotated = refreshTokenService.rotateRefreshToken(oldRaw);

        verify(refreshTokenRepository).delete(existing);
        verify(refreshTokenRepository).flush();

        ArgumentCaptor<RefreshToken> savedCaptor = ArgumentCaptor.forClass(RefreshToken.class);
        verify(refreshTokenRepository).save(savedCaptor.capture());

        assertNotEquals(oldRaw, rotated.rawToken());
        assertEquals(RefreshTokenService.hashToken(rotated.rawToken()), savedCaptor.getValue().getTokenHash());
        assertEquals("analyst", rotated.user().getUsername());
    }

    @Test
    void shouldRecordCleanedMetricWhenScheduledCleanupDeletesExpiredTokens() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        when(refreshTokenRepository.deleteByExpiryDateBefore(any(Instant.class))).thenReturn(7);

        RefreshTokenCleanupScheduler scheduler = new RefreshTokenCleanupScheduler(refreshTokenService, meterRegistry);
        scheduler.cleanupExpiredRefreshTokens();

        assertEquals(7.0, meterRegistry.counter("sentinal.auth.refresh.tokens.cleaned").count());
    }

    private static AppUser buildUser(String username, boolean enabled) {
        AppUser user = new AppUser();
        user.setUsername(username);
        user.setPasswordHash("hashed");
        user.setRole(UserRole.ANALYST);
        user.setEnabled(enabled);
        return user;
    }
}
