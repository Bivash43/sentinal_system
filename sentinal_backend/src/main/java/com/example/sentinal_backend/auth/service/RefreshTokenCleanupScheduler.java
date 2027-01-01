package com.example.sentinal_backend.auth.service;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class RefreshTokenCleanupScheduler {

    private static final String METRIC_CLEANED = "sentinal.auth.refresh.tokens.cleaned";

    private final RefreshTokenService refreshTokenService;
    private final MeterRegistry meterRegistry;

    @Scheduled(cron = "${app.security.jwt.refresh-cleanup-cron:0 30 * * * *}")
    @SchedulerLock(
            name = "cleanupExpiredRefreshTokensLock",
            lockAtMostFor = "${app.scheduler.lock.refresh-token-cleanup.at-most-for:10m}",
            lockAtLeastFor = "${app.scheduler.lock.refresh-token-cleanup.at-least-for:30s}"
    )
    public void cleanupExpiredRefreshTokens() {
        int deleted = refreshTokenService.deleteExpiredTokens();
        if (deleted > 0) {
            meterRegistry.counter(METRIC_CLEANED).increment(deleted);
            log.info("Cleaned up {} expired refresh tokens", deleted);
        }
    }
}
