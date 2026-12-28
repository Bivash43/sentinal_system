package com.example.sentinal_backend.transaction.messaging.consumer;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

@Component
@Slf4j
@RequiredArgsConstructor
public class DeadLetterConsumer {

    private static final int MAX_PAYLOAD_LOG_LENGTH = 500;
    private static final String UNKNOWN = "unknown";

    private final MeterRegistry meterRegistry;

    @KafkaListener(
            topics = {"${app.kafka.topic.results}.DLT", "${app.kafka.topic.transactions}.DLT"},
            groupId = "dlq-consumer-group",
            containerFactory = "dltKafkaListenerContainerFactory"
    )
    public void processDeadLetter(ConsumerRecord<String, byte[]> record) {
        String originalTopic = extractStringHeader(record, KafkaHeaders.DLT_ORIGINAL_TOPIC);
        String exceptionFqcn = extractStringHeader(record, KafkaHeaders.DLT_EXCEPTION_FQCN);
        String exceptionType = extractSimpleClassName(exceptionFqcn);
        String exceptionMessage = extractStringHeader(record, KafkaHeaders.DLT_EXCEPTION_MESSAGE);
        String payloadPreview = formatPayload(record.value());

        meterRegistry.counter(
                "sentinal.kafka.dlt.messages",
                "original_topic", originalTopic,
                "exception", exceptionType
        ).increment();

        log.error(
                "🚨 Received message in DLQ [dltTopic={}, partition={}, offset={}, originalTopic={}, exception={}, message={}]: {}",
                record.topic(),
                record.partition(),
                record.offset(),
                originalTopic,
                exceptionType,
                exceptionMessage,
                payloadPreview
        );

        record.headers().forEach(header -> {
            if (header.key().startsWith("kafka_dlt")) {
                log.error("🚨 DLQ Header {}: {}", header.key(), decodeHeaderValue(header));
            }
        });
    }

    private String extractStringHeader(ConsumerRecord<?, ?> record, String headerName) {
        Header header = record.headers().lastHeader(headerName);
        if (header == null || header.value() == null || header.value().length == 0) {
            return UNKNOWN;
        }
        String value = new String(header.value(), StandardCharsets.UTF_8).trim();
        return value.isEmpty() ? UNKNOWN : value;
    }

    private String extractSimpleClassName(String fqcn) {
        if (fqcn == null || fqcn.isBlank() || UNKNOWN.equals(fqcn)) {
            return UNKNOWN;
        }
        int lastDot = fqcn.lastIndexOf('.');
        String simpleName = (lastDot >= 0 && lastDot < fqcn.length() - 1)
                ? fqcn.substring(lastDot + 1)
                : fqcn;
        return simpleName.isBlank() ? UNKNOWN : simpleName;
    }

    private String decodeHeaderValue(Header header) {
        byte[] value = header.value();
        if (value == null) {
            return "<null>";
        }
        if (KafkaHeaders.DLT_ORIGINAL_PARTITION.equals(header.key())
                && value.length == Integer.BYTES
                && !isAsciiDigits(value)) {
            return Integer.toString(ByteBuffer.wrap(value).getInt());
        }
        if ((KafkaHeaders.DLT_ORIGINAL_OFFSET.equals(header.key())
                || KafkaHeaders.DLT_ORIGINAL_TIMESTAMP.equals(header.key()))
                && value.length == Long.BYTES
                && !isAsciiDigits(value)) {
            return Long.toString(ByteBuffer.wrap(value).getLong());
        }
        return new String(value, StandardCharsets.UTF_8);
    }

    private boolean isAsciiDigits(byte[] value) {
        if (value.length == 0) {
            return false;
        }
        for (byte b : value) {
            if (b < '0' || b > '9') {
                return false;
            }
        }
        return true;
    }

    private String formatPayload(byte[] payload) {
        if (payload == null) {
            return "<null>";
        }
        String decoded = new String(payload, StandardCharsets.UTF_8);
        if (decoded.length() > MAX_PAYLOAD_LOG_LENGTH) {
            return decoded.substring(0, MAX_PAYLOAD_LOG_LENGTH) + "...(truncated)";
        }
        return decoded;
    }
}
