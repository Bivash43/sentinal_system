package com.example.sentinal_backend.transaction.messaging.producer;

import com.example.sentinal_backend.transaction.model.Transaction;
import io.micrometer.tracing.Tracer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TransactionProducerTest {

    @Mock
    private KafkaTemplate<String, Object> kafkaTemplate;

    @Mock
    private Tracer tracer;

    private TransactionProducer producer;

    @BeforeEach
    void setUp() {
        producer = new TransactionProducer(kafkaTemplate, tracer);
        ReflectionTestUtils.setField(producer, "topic", "transactions");
        ReflectionTestUtils.setField(producer, "sendTimeoutSeconds", 1L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldSucceedWhenKafkaAcknowledgesSend() {
        Transaction tx = new Transaction();
        tx.setId("tx-ack");
        tx.setCardNumber("4111111111111111");

        ProducerRecord<String, Object> record = new ProducerRecord<>("transactions", tx.getCardNumber(), tx);
        RecordMetadata metadata = new RecordMetadata(new TopicPartition("transactions", 0), 0L, 42, 0L, 0, 0);
        SendResult<String, Object> sendResult = new SendResult<>(record, metadata);

        when(tracer.currentSpan()).thenReturn(null);
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(sendResult));

        assertDoesNotThrow(() -> producer.sendForAnalysis(tx));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldThrowWhenKafkaRejectsSend() {
        Transaction tx = new Transaction();
        tx.setId("tx-fail");
        tx.setCardNumber("4111111111111111");

        CompletableFuture<SendResult<String, Object>> failedFuture = new CompletableFuture<>();
        failedFuture.completeExceptionally(new RuntimeException("Broker down"));

        when(tracer.currentSpan()).thenReturn(null);
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(failedFuture);

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> producer.sendForAnalysis(tx));
        assertTrue(ex.getMessage().contains("Broker down"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldThrowWhenKafkaAckTimesOut() {
        Transaction tx = new Transaction();
        tx.setId("tx-timeout");
        tx.setCardNumber("4111111111111111");

        CompletableFuture<SendResult<String, Object>> hangingFuture = new CompletableFuture<>();

        when(tracer.currentSpan()).thenReturn(null);
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(hangingFuture);

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> producer.sendForAnalysis(tx));
        assertTrue(ex.getMessage().contains("Timed out"));
    }
}
