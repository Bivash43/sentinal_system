package com.example.sentinal_backend.core.outbox.service;

import com.example.sentinal_backend.core.outbox.model.OutboxEvent;
import com.example.sentinal_backend.core.outbox.model.OutboxStatus;
import com.example.sentinal_backend.core.outbox.repository.OutboxEventRepository;
import com.example.sentinal_backend.transaction.messaging.producer.TransactionProducer;
import com.example.sentinal_backend.transaction.model.Transaction;
import com.example.sentinal_backend.transaction.repository.TransactionRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OutboxSchedulerTest {

    @Mock
    private OutboxEventRepository outboxEventRepository;

    @Mock
    private TransactionRepository transactionRepository;

    @Mock
    private TransactionProducer transactionProducer;

    private MeterRegistry meterRegistry;
    private OutboxScheduler outboxScheduler;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        outboxScheduler = new OutboxScheduler(
                outboxEventRepository,
                transactionRepository,
                transactionProducer,
                ObservationRegistry.NOOP,
                meterRegistry
        );
        ReflectionTestUtils.setField(outboxScheduler, "batchSize", 50);
        ReflectionTestUtils.setField(outboxScheduler, "maxRetries", 3);
        ReflectionTestUtils.setField(outboxScheduler, "retentionDays", 7L);
    }

    @Test
    void shouldMarkEventProcessedAfterConfirmedKafkaAck() {
        OutboxEvent event = new OutboxEvent();
        event.setTransactionId("tx-1");
        event.setLastError("previous transient error");

        Transaction tx = new Transaction();
        tx.setId("tx-1");

        when(outboxEventRepository.findByStatusOrderByCreatedAtAsc(eq(OutboxStatus.PENDING), eq(PageRequest.of(0, 50))))
                .thenReturn(List.of(event));
        when(transactionRepository.findById("tx-1")).thenReturn(Optional.of(tx));

        outboxScheduler.processOutboxEvents();

        verify(transactionProducer).sendForAnalysis(tx);
        verify(outboxEventRepository).save(event);
        assertEquals(OutboxStatus.PROCESSED, event.getStatus());
        assertNotNull(event.getProcessedAt());
        assertNull(event.getLastError());
        assertEquals(1.0, meterRegistry.counter("sentinal.outbox.events.processed").count());
    }

    @Test
    void shouldKeepEventPendingAndIncrementRetryCountWhenKafkaFails() {
        OutboxEvent event = new OutboxEvent();
        event.setTransactionId("tx-2");
        event.setRetryCount(0);

        Transaction tx = new Transaction();
        tx.setId("tx-2");

        when(outboxEventRepository.findByStatusOrderByCreatedAtAsc(eq(OutboxStatus.PENDING), any(Pageable.class)))
                .thenReturn(List.of(event));
        when(transactionRepository.findById("tx-2")).thenReturn(Optional.of(tx));
        doThrow(new IllegalStateException("Kafka broker unavailable"))
                .when(transactionProducer).sendForAnalysis(tx);

        outboxScheduler.processOutboxEvents();

        verify(outboxEventRepository).save(event);
        assertEquals(OutboxStatus.PENDING, event.getStatus());
        assertEquals(1, event.getRetryCount());
        assertEquals("Kafka broker unavailable", event.getLastError());
        assertNull(event.getProcessedAt());
        assertEquals(0.0, meterRegistry.counter("sentinal.outbox.events.failed", "reason", "max_retries_exceeded").count());
    }

    @Test
    void shouldMarkEventFailedAndIncrementMetricWhenMaxRetriesExceeded() {
        OutboxEvent event = new OutboxEvent();
        event.setTransactionId("tx-3");
        event.setRetryCount(2);

        Transaction tx = new Transaction();
        tx.setId("tx-3");

        when(outboxEventRepository.findByStatusOrderByCreatedAtAsc(eq(OutboxStatus.PENDING), any(Pageable.class)))
                .thenReturn(List.of(event));
        when(transactionRepository.findById("tx-3")).thenReturn(Optional.of(tx));
        doThrow(new IllegalStateException("Serialization failure"))
                .when(transactionProducer).sendForAnalysis(tx);

        outboxScheduler.processOutboxEvents();

        verify(outboxEventRepository).save(event);
        assertEquals(OutboxStatus.FAILED, event.getStatus());
        assertEquals(3, event.getRetryCount());
        assertEquals("Serialization failure", event.getLastError());
        assertNotNull(event.getProcessedAt());
        assertEquals(1.0, meterRegistry.counter("sentinal.outbox.events.failed", "reason", "max_retries_exceeded").count());
    }

    @Test
    void shouldMarkEventFailedWhenTransactionIsMissing() {
        OutboxEvent event = new OutboxEvent();
        event.setTransactionId("missing-tx");

        when(outboxEventRepository.findByStatusOrderByCreatedAtAsc(eq(OutboxStatus.PENDING), any(Pageable.class)))
                .thenReturn(List.of(event));
        when(transactionRepository.findById("missing-tx")).thenReturn(Optional.empty());

        outboxScheduler.processOutboxEvents();

        verifyNoInteractions(transactionProducer);
        verify(outboxEventRepository).save(event);
        assertEquals(OutboxStatus.FAILED, event.getStatus());
        assertNotNull(event.getProcessedAt());
        assertTrue(event.getLastError().contains("Transaction not found"));
        assertEquals(1.0, meterRegistry.counter("sentinal.outbox.events.failed", "reason", "missing_transaction").count());
    }

    @Test
    void shouldDeleteOldProcessedEventsDuringCleanup() {
        when(outboxEventRepository.deleteByStatusAndProcessedAtBefore(eq(OutboxStatus.PROCESSED), any(LocalDateTime.class)))
                .thenReturn(12);

        LocalDateTime beforeCall = LocalDateTime.now().minusDays(7);
        outboxScheduler.cleanupProcessedOutboxEvents();
        LocalDateTime afterCall = LocalDateTime.now().minusDays(7);

        ArgumentCaptor<LocalDateTime> cutoffCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(outboxEventRepository).deleteByStatusAndProcessedAtBefore(eq(OutboxStatus.PROCESSED), cutoffCaptor.capture());

        LocalDateTime capturedCutoff = cutoffCaptor.getValue();
        assertFalse(capturedCutoff.isBefore(beforeCall.minusSeconds(1)));
        assertFalse(capturedCutoff.isAfter(afterCall.plusSeconds(1)));
    }
}
