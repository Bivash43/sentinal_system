package com.example.sentinal_backend.core.outbox.service;

import com.example.sentinal_backend.core.outbox.model.OutboxEvent;
import com.example.sentinal_backend.core.outbox.model.OutboxStatus;
import com.example.sentinal_backend.core.outbox.repository.OutboxEventRepository;
import com.example.sentinal_backend.transaction.messaging.producer.TransactionProducer;
import com.example.sentinal_backend.transaction.model.Transaction;
import com.example.sentinal_backend.transaction.repository.TransactionRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Slf4j
public class OutboxScheduler {

    private static final int MAX_ERROR_LENGTH = 500;

    private final OutboxEventRepository outboxEventRepository;
    private final TransactionRepository transactionRepository;
    private final TransactionProducer transactionProducer;
    private final ObservationRegistry observationRegistry;
    private final MeterRegistry meterRegistry;

    @Value("${app.outbox.batch-size:50}")
    private int batchSize;

    @Value("${app.outbox.max-retries:5}")
    private int maxRetries;

    @Value("${app.outbox.retention-days:7}")
    private long retentionDays;

    // Poll every 2 seconds for bounded batches of pending outbox events
    @Scheduled(fixedDelay = 2000)
    @SchedulerLock(name = "processOutboxEventsLock",
                   lockAtMostFor = "${app.scheduler.lock.outbox.at-most-for}",
                   lockAtLeastFor = "${app.scheduler.lock.outbox.at-least-for}")
    public void processOutboxEvents() {
        Observation.createNotStarted("outbox.process", observationRegistry).observe(() -> {
            List<OutboxEvent> pendingEvents = outboxEventRepository.findByStatusOrderByCreatedAtAsc(
                    OutboxStatus.PENDING,
                    PageRequest.of(0, batchSize)
            );

            for (OutboxEvent event : pendingEvents) {
                processSingleEvent(event);
            }
        });
    }

    private void processSingleEvent(OutboxEvent event) {
        try {
            Optional<Transaction> txOpt = transactionRepository.findById(event.getTransactionId());
            if (txOpt.isEmpty()) {
                String error = "Transaction not found for OutboxEvent: " + event.getId();
                log.error("{}. Marking event as FAILED.", error);
                event.setStatus(OutboxStatus.FAILED);
                event.setLastError(truncateError(error));
                event.setProcessedAt(LocalDateTime.now());
                outboxEventRepository.save(event);
                meterRegistry.counter("sentinal.outbox.events.failed", "reason", "missing_transaction").increment();
                return;
            }

            transactionProducer.sendForAnalysis(txOpt.get());

            // Only mark PROCESSED after Kafka broker ACK succeeds
            event.setStatus(OutboxStatus.PROCESSED);
            event.setProcessedAt(LocalDateTime.now());
            event.setLastError(null);
            outboxEventRepository.save(event);
            meterRegistry.counter("sentinal.outbox.events.processed").increment();
            log.debug("Successfully published OutboxEvent for Transaction ID: {}", event.getTransactionId());
        } catch (Exception e) {
            int nextRetry = event.getRetryCount() + 1;
            event.setRetryCount(nextRetry);
            event.setLastError(truncateError(e.getMessage()));

            if (nextRetry >= maxRetries) {
                event.setStatus(OutboxStatus.FAILED);
                event.setProcessedAt(LocalDateTime.now());
                meterRegistry.counter("sentinal.outbox.events.failed", "reason", "max_retries_exceeded").increment();
                log.error("OutboxEvent {} for Transaction {} exceeded max retries ({}). Marked as FAILED.",
                        event.getId(), event.getTransactionId(), maxRetries, e);
            } else {
                log.warn("Failed to publish OutboxEvent {} for Transaction {} (attempt {}/{}). Will retry.",
                        event.getId(), event.getTransactionId(), nextRetry, maxRetries, e);
            }

            outboxEventRepository.save(event);
        }
    }

    @Scheduled(cron = "${app.outbox.cleanup-cron:0 0 * * * *}")
    @SchedulerLock(name = "cleanupProcessedOutboxEventsLock",
                   lockAtMostFor = "${app.scheduler.lock.outbox-cleanup.at-most-for:10m}",
                   lockAtLeastFor = "${app.scheduler.lock.outbox-cleanup.at-least-for:30s}")
    @Transactional
    public void cleanupProcessedOutboxEvents() {
        LocalDateTime cutoff = LocalDateTime.now().minusDays(retentionDays);
        int deleted = outboxEventRepository.deleteByStatusAndProcessedAtBefore(OutboxStatus.PROCESSED, cutoff);
        if (deleted > 0) {
            log.info("Cleaned up {} PROCESSED outbox events older than {} days (cutoff: {})",
                    deleted, retentionDays, cutoff);
        }
    }

    private String truncateError(String message) {
        if (message == null || message.isBlank()) {
            return "Unknown outbox publishing error";
        }
        return message.length() <= MAX_ERROR_LENGTH
                ? message
                : message.substring(0, MAX_ERROR_LENGTH);
    }
}
