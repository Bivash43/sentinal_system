package com.example.sentinal_backend.transaction.messaging.consumer;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.support.KafkaHeaders;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

class DeadLetterConsumerTest {

    private MeterRegistry meterRegistry;
    private DeadLetterConsumer deadLetterConsumer;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        deadLetterConsumer = new DeadLetterConsumer(meterRegistry);
    }

    @Test
    void shouldIncrementDltMetricForMalformedPoisonPillPayload() {
        byte[] poisonPill = "{not-valid-json".getBytes(StandardCharsets.UTF_8);
        ConsumerRecord<String, byte[]> record = new ConsumerRecord<>("fraud_results.DLT", 3, 42L, "tx-bad", poisonPill);
        record.headers().add(KafkaHeaders.DLT_ORIGINAL_TOPIC, "fraud_results".getBytes(StandardCharsets.UTF_8));
        record.headers().add(
                KafkaHeaders.DLT_EXCEPTION_FQCN,
                "org.springframework.kafka.support.serializer.DeserializationException".getBytes(StandardCharsets.UTF_8)
        );
        record.headers().add(KafkaHeaders.DLT_EXCEPTION_MESSAGE, "Failed to deserialize".getBytes(StandardCharsets.UTF_8));
        record.headers().add(KafkaHeaders.DLT_ORIGINAL_PARTITION, ByteBuffer.allocate(Integer.BYTES).putInt(3).array());
        record.headers().add(KafkaHeaders.DLT_ORIGINAL_OFFSET, ByteBuffer.allocate(Long.BYTES).putLong(99L).array());

        assertDoesNotThrow(() -> deadLetterConsumer.processDeadLetter(record));

        assertEquals(1.0, meterRegistry.counter(
                "sentinal.kafka.dlt.messages",
                "original_topic", "fraud_results",
                "exception", "DeserializationException"
        ).count());
    }

    @Test
    void shouldFallbackToUnknownTagsWhenDltHeadersAreMissingAndHandleNullPayload() {
        ConsumerRecord<String, byte[]> record = new ConsumerRecord<>("fraud_results.DLT", 0, 1L, null, null);

        assertDoesNotThrow(() -> deadLetterConsumer.processDeadLetter(record));

        assertEquals(1.0, meterRegistry.counter(
                "sentinal.kafka.dlt.messages",
                "original_topic", "unknown",
                "exception", "unknown"
        ).count());
    }

    @Test
    void shouldHandleOversizedPayloadWithoutThrowing() {
        byte[] oversized = "x".repeat(2000).getBytes(StandardCharsets.UTF_8);
        ConsumerRecord<String, byte[]> record = new ConsumerRecord<>("fraud_results.DLT", 1, 7L, "key", oversized);
        record.headers().add(KafkaHeaders.DLT_ORIGINAL_TOPIC, "fraud_results".getBytes(StandardCharsets.UTF_8));
        record.headers().add(KafkaHeaders.DLT_EXCEPTION_FQCN, "java.lang.IllegalArgumentException".getBytes(StandardCharsets.UTF_8));

        assertDoesNotThrow(() -> deadLetterConsumer.processDeadLetter(record));

        assertEquals(1.0, meterRegistry.counter(
                "sentinal.kafka.dlt.messages",
                "original_topic", "fraud_results",
                "exception", "IllegalArgumentException"
        ).count());
    }
}
