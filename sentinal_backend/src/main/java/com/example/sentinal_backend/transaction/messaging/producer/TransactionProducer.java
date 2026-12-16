package com.example.sentinal_backend.transaction.messaging.producer;

import com.example.sentinal_backend.transaction.model.Transaction;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Service
@Slf4j
@RequiredArgsConstructor
public class TransactionProducer {

    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final Tracer tracer;

    @Value("${app.kafka.topic.transactions}")
    private String topic;

    @Value("${app.outbox.kafka-send-timeout-seconds:5}")
    private long sendTimeoutSeconds;

    public void sendForAnalysis(Transaction transaction) {
        log.info("Attempting to send transaction {} to Kafka", transaction.getId());

        ProducerRecord<String, Object> record = new ProducerRecord<>(topic, transaction.getCardNumber(), transaction);

        Span currentSpan = tracer.currentSpan();
        if (currentSpan != null) {
            String traceId = currentSpan.context().traceId();
            String spanId = currentSpan.context().spanId();
            String traceparent = String.format("00-%s-%s-01", traceId, spanId);
            record.headers().add("traceparent", traceparent.getBytes(StandardCharsets.UTF_8));
            log.debug("Embedded traceparent header for distributed trace linkage: {}", traceparent);
        }

        try {
            SendResult<String, Object> result = kafkaTemplate.send(record)
                    .get(sendTimeoutSeconds, TimeUnit.SECONDS);

            log.info("Kafka ACK: Message sent to topic {} partition {} at offset {}",
                    result.getRecordMetadata().topic(),
                    result.getRecordMetadata().partition(),
                    result.getRecordMetadata().offset());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while sending transaction " + transaction.getId() + " to Kafka", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            throw new IllegalStateException("Kafka broker rejected transaction " + transaction.getId() + ": " + cause.getMessage(), cause);
        } catch (TimeoutException ex) {
            throw new IllegalStateException("Timed out after " + sendTimeoutSeconds + "s waiting for Kafka ACK for transaction " + transaction.getId(), ex);
        }
    }
}
