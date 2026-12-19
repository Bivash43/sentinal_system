package com.example.sentinal_backend.transaction.messaging.consumer;

import com.example.sentinal_backend.transaction.dto.event.FraudResultEvent;
import com.example.sentinal_backend.transaction.model.Transaction;
import com.example.sentinal_backend.transaction.model.TransactionStatus;
import com.example.sentinal_backend.transaction.repository.TransactionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FraudResultConsumerTest {

    @Mock
    private TransactionRepository transactionRepository;

    private MeterRegistry meterRegistry;
    private FraudResultConsumer consumer;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        consumer = new FraudResultConsumer(transactionRepository, meterRegistry);
    }

    @Test
    void shouldApprovePendingTransactionAndIncrementMetric() {
        Transaction tx = new Transaction();
        tx.setId("tx-approved");
        tx.setStatus(TransactionStatus.PENDING);

        when(transactionRepository.findById("tx-approved")).thenReturn(Optional.of(tx));

        consumer.handleFraudResult(new FraudResultEvent("tx-approved", 0, 0.985));

        assertEquals(TransactionStatus.APPROVED, tx.getStatus());
        assertNull(tx.getFailureReason());
        verify(transactionRepository).saveAndFlush(tx);
        assertEquals(1.0, meterRegistry.counter("sentinal.transactions.processed", "status", "approved").count());
        assertEquals(0.0, meterRegistry.counter("sentinal.transactions.processed", "status", "fraud").count());
    }

    @Test
    void shouldFlagFraudTransactionWithFailureReasonAndIncrementMetric() {
        Transaction tx = new Transaction();
        tx.setId("tx-fraud");
        tx.setStatus(TransactionStatus.PENDING);

        when(transactionRepository.findById("tx-fraud")).thenReturn(Optional.of(tx));

        consumer.handleFraudResult(new FraudResultEvent("tx-fraud", 1, 0.9921));

        assertEquals(TransactionStatus.FRAUD_FLAGGED, tx.getStatus());
        assertEquals("AI Model: High fraud probability (0.9921)", tx.getFailureReason());
        verify(transactionRepository).saveAndFlush(tx);
        assertEquals(1.0, meterRegistry.counter("sentinal.transactions.processed", "status", "fraud").count());
    }

    @Test
    void shouldSkipAlreadyProcessedTransactionForIdempotency() {
        Transaction tx = new Transaction();
        tx.setId("tx-dup");
        tx.setStatus(TransactionStatus.APPROVED);

        when(transactionRepository.findById("tx-dup")).thenReturn(Optional.of(tx));

        consumer.handleFraudResult(new FraudResultEvent("tx-dup", 1, 0.95));

        assertEquals(TransactionStatus.APPROVED, tx.getStatus());
        verify(transactionRepository, never()).saveAndFlush(any());
        assertEquals(0.0, meterRegistry.counter("sentinal.transactions.processed", "status", "fraud").count());
        assertEquals(0.0, meterRegistry.counter("sentinal.transactions.processed", "status", "approved").count());
    }

    @Test
    void shouldIgnoreMissingTransactionGracefully() {
        when(transactionRepository.findById("tx-missing")).thenReturn(Optional.empty());

        consumer.handleFraudResult(new FraudResultEvent("tx-missing", 0, 0.9));

        verify(transactionRepository, never()).saveAndFlush(any());
        assertEquals(0.0, meterRegistry.counter("sentinal.transactions.processed", "status", "approved").count());
    }

    @Test
    void shouldRejectInvalidPayloadsWithIllegalArgumentException() {
        assertThrows(IllegalArgumentException.class, () -> consumer.handleFraudResult(null));
        assertThrows(IllegalArgumentException.class, () -> consumer.handleFraudResult(new FraudResultEvent(null, 0, 0.9)));
        assertThrows(IllegalArgumentException.class, () -> consumer.handleFraudResult(new FraudResultEvent("   ", 0, 0.9)));
        assertThrows(IllegalArgumentException.class, () -> consumer.handleFraudResult(new FraudResultEvent("tx-1", null, 0.9)));
        assertThrows(IllegalArgumentException.class, () -> consumer.handleFraudResult(new FraudResultEvent("tx-1", 2, 0.9)));
        assertThrows(IllegalArgumentException.class, () -> consumer.handleFraudResult(new FraudResultEvent("tx-1", 0, null)));
        assertThrows(IllegalArgumentException.class, () -> consumer.handleFraudResult(new FraudResultEvent("tx-1", 0, -0.1)));
        assertThrows(IllegalArgumentException.class, () -> consumer.handleFraudResult(new FraudResultEvent("tx-1", 0, 1.1)));
        assertThrows(IllegalArgumentException.class, () -> consumer.handleFraudResult(new FraudResultEvent("tx-1", 0, Double.NaN)));
        assertThrows(IllegalArgumentException.class, () -> consumer.handleFraudResult(new FraudResultEvent("tx-1", 0, Double.POSITIVE_INFINITY)));

        verifyNoInteractions(transactionRepository);
    }

    @Test
    void shouldNotIncrementMetricWhenOptimisticLockConflictOccurs() {
        Transaction tx = new Transaction();
        tx.setId("tx-race");
        tx.setStatus(TransactionStatus.PENDING);

        when(transactionRepository.findById("tx-race")).thenReturn(Optional.of(tx));
        when(transactionRepository.saveAndFlush(tx))
                .thenThrow(new ObjectOptimisticLockingFailureException(Transaction.class, "tx-race"));

        assertThrows(ObjectOptimisticLockingFailureException.class,
                () -> consumer.handleFraudResult(new FraudResultEvent("tx-race", 0, 0.88)));

        assertEquals(0.0, meterRegistry.counter("sentinal.transactions.processed", "status", "approved").count());
    }

    @Test
    void shouldDeserializePythonWireContractIntoFraudResultEvent() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();

        FraudResultEvent fraudEvent = objectMapper.readValue(
                "{\"transactionId\":\"tx-wire-1\",\"is_fraud\":1,\"confidence\":0.97,\"model_version\":\"v2\"}",
                FraudResultEvent.class
        );
        assertEquals("tx-wire-1", fraudEvent.getTransactionId());
        assertEquals(1, fraudEvent.getIsFraud());
        assertEquals(0.97, fraudEvent.getConfidence());

        FraudResultEvent intConfidenceEvent = objectMapper.readValue(
                "{\"transactionId\":\"tx-wire-2\",\"is_fraud\":0,\"confidence\":1}",
                FraudResultEvent.class
        );
        assertEquals("tx-wire-2", intConfidenceEvent.getTransactionId());
        assertEquals(0, intConfidenceEvent.getIsFraud());
        assertEquals(1.0, intConfidenceEvent.getConfidence());
    }
}
