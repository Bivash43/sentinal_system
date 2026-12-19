package com.example.sentinal_backend.transaction.messaging.consumer;

import com.example.sentinal_backend.transaction.dto.event.FraudResultEvent;
import com.example.sentinal_backend.transaction.model.TransactionStatus;
import com.example.sentinal_backend.transaction.repository.TransactionRepository;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;

@Service
@Slf4j
@RequiredArgsConstructor
public class FraudResultConsumer {

    private final TransactionRepository repository;
    private final MeterRegistry meterRegistry;

    @KafkaListener(topics = "${app.kafka.topic.results}")
    @Transactional
    public void handleFraudResult(FraudResultEvent result) {
        validateEvent(result);

        String id = result.getTransactionId();
        boolean isFraud = result.getIsFraud() == 1;
        double confidence = result.getConfidence();

        log.info("📩 Processing AI result for Transaction: {} (Confidence: {}%)",
                id, String.format(Locale.ROOT, "%.2f", confidence * 100.0));

        repository.findById(id).ifPresentOrElse(transaction -> {

            // IDEMPOTENCY CHECK (backed by @Version optimistic locking on saveAndFlush)
            if (transaction.getStatus() != TransactionStatus.PENDING) {
                log.warn("🔄 Duplicate result detected for Transaction: {}. Already processed with status {}.",
                        id, transaction.getStatus());
                return;
            }

            if (isFraud) {
                log.error("🚨 ALERT: Fraud detected for Transaction: {}", id);
                transaction.setStatus(TransactionStatus.FRAUD_FLAGGED);
                transaction.setFailureReason(String.format(Locale.ROOT,
                        "AI Model: High fraud probability (%.4f)", confidence));
            } else {
                log.info("✅ CLEAN: Transaction {} verified as safe.", id);
                transaction.setStatus(TransactionStatus.APPROVED);
            }

            repository.saveAndFlush(transaction);

            String statusLabel = isFraud ? "fraud" : "approved";
            meterRegistry.counter("sentinal.transactions.processed", "status", statusLabel).increment();
            log.info("💾 Database updated for transaction {}", id);

        }, () -> log.warn("⚠️ Data Mismatch: AI returned result for ID {} but it's missing from DB", id));
    }

    private void validateEvent(FraudResultEvent result) {
        if (result == null) {
            throw new IllegalArgumentException("Fraud result event must not be null");
        }
        if (result.getTransactionId() == null || result.getTransactionId().isBlank()) {
            throw new IllegalArgumentException("Fraud result event is missing transactionId");
        }
        if (result.getIsFraud() == null || (result.getIsFraud() != 0 && result.getIsFraud() != 1)) {
            throw new IllegalArgumentException("Fraud result event has invalid is_fraud value: " + result.getIsFraud());
        }
        Double confidence = result.getConfidence();
        if (confidence == null || Double.isNaN(confidence) || Double.isInfinite(confidence)
                || confidence < 0.0 || confidence > 1.0) {
            throw new IllegalArgumentException("Fraud result event has invalid confidence value: " + confidence);
        }
    }
}