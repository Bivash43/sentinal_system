package com.example.sentinal_backend.auth.service;

import com.example.sentinal_backend.auth.exception.RefreshTokenException;
import com.example.sentinal_backend.auth.model.IssuedRefreshToken;
import com.example.sentinal_backend.auth.model.RefreshToken;
import com.example.sentinal_backend.auth.repository.RefreshTokenRepository;
import com.example.sentinal_backend.user.model.AppUser;
import com.example.sentinal_backend.user.repository.AppUserRepository;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.Hibernate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;

@Service
@Slf4j
public class RefreshTokenService {

    private static final int TOKEN_BYTE_LENGTH = 32;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Base64.Encoder BASE64_URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final HexFormat HEX_FORMAT = HexFormat.of();

    private final RefreshTokenRepository refreshTokenRepository;
    private final AppUserRepository userRepository;
    private final long refreshTokenDurationMs;

    public RefreshTokenService(
            RefreshTokenRepository refreshTokenRepository,
            AppUserRepository userRepository,
            @Value("${app.security.jwt.refresh-expiration-ms}") long refreshTokenDurationMs
    ) {
        if (refreshTokenDurationMs <= 0) {
            throw new IllegalArgumentException(
                    "app.security.jwt.refresh-expiration-ms must be > 0, got: " + refreshTokenDurationMs);
        }
        this.refreshTokenRepository = refreshTokenRepository;
        this.userRepository = userRepository;
        this.refreshTokenDurationMs = refreshTokenDurationMs;
    }

    @Transactional
    public IssuedRefreshToken createRefreshToken(String username) {
        AppUser user = userRepository.findByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException("User not found: " + username));
        if (!user.isEnabled()) {
            throw RefreshTokenException.forbidden("User account is disabled.");
        }
        return issueTokenForUser(user);
    }

    @Transactional(noRollbackFor = RefreshTokenException.class)
    public IssuedRefreshToken rotateRefreshToken(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            throw RefreshTokenException.unauthorized("Invalid or expired refresh token.");
        }

        String tokenHash = hashToken(rawToken);
        RefreshToken existing = refreshTokenRepository.findByTokenHashForUpdate(tokenHash)
                .orElseThrow(() -> RefreshTokenException.unauthorized("Invalid or expired refresh token."));

        if (existing.getExpiryDate().isBefore(Instant.now())) {
            refreshTokenRepository.delete(existing);
            refreshTokenRepository.flush();
            throw RefreshTokenException.unauthorized("Refresh token was expired. Please make a new signin request.");
        }

        AppUser user = (AppUser) Hibernate.unproxy(existing.getUser());
        if (!user.isEnabled()) {
            refreshTokenRepository.deleteByUser(user);
            refreshTokenRepository.flush();
            log.warn("Rejected refresh token for disabled account and revoked active tokens: username={}",
                    user.getUsername());
            throw RefreshTokenException.forbidden("User account is disabled.");
        }

        refreshTokenRepository.delete(existing);
        refreshTokenRepository.flush();
        return issueTokenForUser(user);
    }

    @Transactional
    public int deleteByUserUsername(String username) {
        return refreshTokenRepository.deleteByUserUsername(username);
    }

    @Transactional
    public int deleteExpiredTokens() {
        return refreshTokenRepository.deleteByExpiryDateBefore(Instant.now());
    }

    public static String hashToken(String rawToken) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = digest.digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return HEX_FORMAT.formatHex(hashBytes);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 MessageDigest algorithm unavailable", ex);
        }
    }

    private IssuedRefreshToken issueTokenForUser(AppUser user) {
        String rawToken = generateRawToken();
        Instant expiryDate = Instant.now().plusMillis(refreshTokenDurationMs);

        RefreshToken refreshToken = new RefreshToken();
        refreshToken.setUser(user);
        refreshToken.setTokenHash(hashToken(rawToken));
        refreshToken.setExpiryDate(expiryDate);
        refreshTokenRepository.save(refreshToken);

        return new IssuedRefreshToken(rawToken, user, expiryDate);
    }

    private static String generateRawToken() {
        byte[] bytes = new byte[TOKEN_BYTE_LENGTH];
        SECURE_RANDOM.nextBytes(bytes);
        return BASE64_URL_ENCODER.encodeToString(bytes);
    }
}
