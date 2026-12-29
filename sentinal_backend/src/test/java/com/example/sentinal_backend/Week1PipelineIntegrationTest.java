package com.example.sentinal_backend;

import com.example.sentinal_backend.core.outbox.model.OutboxEvent;
import com.example.sentinal_backend.core.outbox.model.OutboxStatus;
import com.example.sentinal_backend.core.outbox.repository.OutboxEventRepository;
import com.example.sentinal_backend.core.outbox.service.OutboxScheduler;
import com.example.sentinal_backend.transaction.dto.request.TransactionRequest;
import com.example.sentinal_backend.transaction.model.Transaction;
import com.example.sentinal_backend.transaction.model.TransactionStatus;
import com.example.sentinal_backend.transaction.repository.TransactionRepository;
import com.example.sentinal_backend.transaction.service.TransactionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.KafkaHeaders;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Week1PipelineIntegrationTest extends AbstractIntegrationTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Autowired
    private TransactionService transactionService;

    @Autowired
    private TransactionRepository transactionRepository;

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @Autowired
    private OutboxScheduler outboxScheduler;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private KafkaListenerEndpointRegistry kafkaListenerEndpointRegistry;

    @Value("${spring.kafka.bootstrap-servers}")
    private String bootstrapServers;

    @Value("${app.security.bootstrap-admin.username}")
    private String bootstrapAdminUsername;

    @BeforeEach
    void waitForKafkaListenersToReceivePartitions() {
        awaitCondition(Duration.ofSeconds(15), () -> {
            if (kafkaListenerEndpointRegistry.getListenerContainers().isEmpty()) {
                return false;
            }
            for (MessageListenerContainer container : kafkaListenerEndpointRegistry.getListenerContainers()) {
                if (container.getAssignedPartitions() == null || container.getAssignedPartitions().isEmpty()) {
                    return false;
                }
            }
            return true;
        });
    }

    @Test
    void shouldProvisionAllPipelineAndDltTopicsWith32Partitions() throws Exception {
        Map<String, Object> adminProps = Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        try (AdminClient admin = AdminClient.create(adminProps)) {
            List<String> expectedTopics = List.of(
                    "transactions",
                    "transactions.DLT",
                    "fraud_results",
                    "fraud_results.DLT"
            );
            Map<String, TopicDescription> descriptions = admin.describeTopics(expectedTopics)
                    .allTopicNames()
                    .get(10, TimeUnit.SECONDS);

            for (String topic : expectedTopics) {
                TopicDescription description = descriptions.get(topic);
                assertNotNull(description, "Missing expected Kafka topic: " + topic);
                assertEquals(32, description.partitions().size(),
                        "Expected 32 partitions for topic " + topic);
            }
        }
    }

    @Test
    void shouldCompleteEndToEndOutboxKafkaInferenceContractAndIdempotentResultFlow() throws Exception {
        String card = "41112222" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String redisKey = "velocity:" + card;

        try {
            double fraudCountBefore = meterRegistry.counter("sentinal.transactions.processed", "status", "fraud").count();

            // 1. Ingest transaction -> Redis velocity check passes, Postgres stores Transaction + OutboxEvent
            Transaction saved = transactionService.processAndAnalyze(buildRequest(card, 499.95), bootstrapAdminUsername);
            assertEquals(TransactionStatus.PENDING, saved.getStatus());
            assertNotNull(saved.getId());
            assertEquals(0L, saved.getVersion());

            Long ttl = redisTemplate.getExpire(redisKey, TimeUnit.SECONDS);
            assertNotNull(ttl);
            assertTrue(ttl > 0 && ttl <= 60, "Expected positive Redis velocity TTL <= 60s, got " + ttl);

            OutboxEvent pendingOutbox = outboxEventRepository.findAll().stream()
                    .filter(e -> saved.getId().equals(e.getTransactionId()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Expected OutboxEvent for transaction " + saved.getId()));
            assertEquals(OutboxStatus.PENDING, pendingOutbox.getStatus());

            // 2. Relay outbox event to real Kafka 'transactions' topic with broker ACK
            outboxScheduler.processOutboxEvents();

            OutboxEvent processedOutbox = outboxEventRepository.findById(pendingOutbox.getId()).orElseThrow();
            assertEquals(OutboxStatus.PROCESSED, processedOutbox.getStatus());
            assertNotNull(processedOutbox.getProcessedAt());
            assertNull(processedOutbox.getLastError());

            // 3. Consume raw bytes from 'transactions' and verify exact wire contract expected by sentinal_ml
            ConsumerRecord<String, byte[]> txRecord = consumeMatchingTransactionRecord(saved.getId(), Duration.ofSeconds(10));
            assertNotNull(txRecord, "Expected published transaction record on Kafka topic 'transactions'");
            assertEquals(card, txRecord.key(), "Kafka record key must match cardNumber for partition ordering");

            JsonNode txPayload = OBJECT_MAPPER.readTree(txRecord.value());
            assertEquals(saved.getId(), txPayload.get("id").asText());
            assertTrue(txPayload.get("features").isArray());
            assertEquals(30, txPayload.get("features").size());

            // 4. Publish exact JSON payload produced by sentinal_ml (no Spring type headers) to 'fraud_results'
            String mlResultJson = String.format(
                    "{\"transactionId\":\"%s\",\"is_fraud\":1,\"confidence\":0.94}",
                    saved.getId()
            );
            sendRawRecord("fraud_results", card, mlResultJson.getBytes(StandardCharsets.UTF_8), Map.of());

            // 5. Verify FraudResultConsumer updates Postgres with @Version bump and increments metric once
            awaitCondition(Duration.ofSeconds(15), () ->
                    transactionRepository.findById(saved.getId())
                            .map(tx -> tx.getStatus() == TransactionStatus.FRAUD_FLAGGED)
                            .orElse(false)
            );

            Transaction updated = transactionRepository.findById(saved.getId()).orElseThrow();
            assertEquals(TransactionStatus.FRAUD_FLAGGED, updated.getStatus());
            assertTrue(updated.getFailureReason().contains("0.9400"));
            assertTrue(updated.getVersion() >= 1L, "Expected JPA @Version increment after FraudResultConsumer update");

            awaitCondition(Duration.ofSeconds(5), () ->
                    meterRegistry.counter("sentinal.transactions.processed", "status", "fraud").count()
                            == fraudCountBefore + 1.0
            );

            // 6. Redeliver the exact same result to prove idempotency
            sendRawRecord("fraud_results", card, mlResultJson.getBytes(StandardCharsets.UTF_8), Map.of());
            Thread.sleep(750L);

            assertEquals(
                    fraudCountBefore + 1.0,
                    meterRegistry.counter("sentinal.transactions.processed", "status", "fraud").count(),
                    "Duplicate fraud_results delivery must not double-count processed transactions"
            );
        } finally {
            redisTemplate.delete(redisKey);
        }
    }

    @Test
    void shouldShortCircuitVelocityExceededWithoutCreatingOutboxEvent() {
        String card = "51113333" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String redisKey = "velocity:" + card;

        try {
            for (int i = 1; i <= 5; i++) {
                Transaction allowed = transactionService.processAndAnalyze(buildRequest(card, 25.0 + i), bootstrapAdminUsername);
                assertEquals(TransactionStatus.PENDING, allowed.getStatus(), "Call " + i + " should be queued");
            }

            Transaction blocked = transactionService.processAndAnalyze(buildRequest(card, 99.0), bootstrapAdminUsername);
            assertEquals(TransactionStatus.FRAUD_FLAGGED, blocked.getStatus());
            assertEquals("Velocity limit exceeded: suspicious activity", blocked.getFailureReason());

            boolean hasOutboxEvent = outboxEventRepository.findAll().stream()
                    .anyMatch(event -> blocked.getId().equals(event.getTransactionId()));
            assertFalse(hasOutboxEvent, "Velocity-blocked transaction must not enqueue an outbox event");
        } finally {
            redisTemplate.delete(redisKey);
        }
    }

    @Test
    void shouldRoutePoisonPillsAndAuditBothFraudResultsDltAndTransactionsDlt() throws Exception {
        double fraudDltBefore = meterRegistry.counter(
                "sentinal.kafka.dlt.messages",
                "original_topic", "fraud_results",
                "exception", "DeserializationException"
        ).count();
        double txDltBefore = meterRegistry.counter(
                "sentinal.kafka.dlt.messages",
                "original_topic", "transactions",
                "exception", "MessageValidationError"
        ).count();

        // 1. Corrupt bytes on fraud_results -> ErrorHandlingDeserializer -> fraud_results.DLT -> DeadLetterConsumer
        sendRawRecord("fraud_results", "bad-result-key", "{corrupt-json".getBytes(StandardCharsets.UTF_8), Map.of());

        awaitCondition(Duration.ofSeconds(15), () ->
                meterRegistry.counter(
                        "sentinal.kafka.dlt.messages",
                        "original_topic", "fraud_results",
                        "exception", "DeserializationException"
                ).count() >= fraudDltBefore + 1.0
        );

        // 2. Python ML worker DLT record on transactions.DLT -> DeadLetterConsumer
        Map<String, byte[]> pythonDltHeaders = Map.of(
                KafkaHeaders.DLT_ORIGINAL_TOPIC, "transactions".getBytes(StandardCharsets.UTF_8),
                KafkaHeaders.DLT_ORIGINAL_PARTITION, "3".getBytes(StandardCharsets.UTF_8),
                KafkaHeaders.DLT_ORIGINAL_OFFSET, "10000000".getBytes(StandardCharsets.UTF_8),
                KafkaHeaders.DLT_EXCEPTION_FQCN, "src.services.kafka_consumer.MessageValidationError".getBytes(StandardCharsets.UTF_8),
                KafkaHeaders.DLT_EXCEPTION_MESSAGE, "Expected 30 features, got 2".getBytes(StandardCharsets.UTF_8),
                "sentinal-dlt-reason", "invalid_schema".getBytes(StandardCharsets.UTF_8)
        );
        sendRawRecord(
                "transactions.DLT",
                "bad-tx-key",
                "{\"id\":\"tx-bad\",\"features\":[1.0,2.0]}".getBytes(StandardCharsets.UTF_8),
                pythonDltHeaders
        );

        awaitCondition(Duration.ofSeconds(15), () ->
                meterRegistry.counter(
                        "sentinal.kafka.dlt.messages",
                        "original_topic", "transactions",
                        "exception", "MessageValidationError"
                ).count() >= txDltBefore + 1.0
        );
    }

    private TransactionRequest buildRequest(String cardNumber, double amount) {
        TransactionRequest request = new TransactionRequest();
        request.setAmount(amount);
        request.setCardNumber(cardNumber);
        request.setCurrency("USD");
        request.setMerchantId("M_WEEK1");
        request.setFeatures(Collections.nCopies(30, 0.25));
        return request;
    }

    private ConsumerRecord<String, byte[]> consumeMatchingTransactionRecord(String transactionId, Duration timeout) {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "week1-verify-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());

        long deadline = System.nanoTime() + timeout.toNanos();
        try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of("transactions"));
            while (System.nanoTime() < deadline) {
                ConsumerRecords<String, byte[]> records = consumer.poll(Duration.ofMillis(250));
                for (ConsumerRecord<String, byte[]> record : records) {
                    if (record.value() == null) {
                        continue;
                    }
                    String body = new String(record.value(), StandardCharsets.UTF_8);
                    if (body.contains(transactionId)) {
                        return record;
                    }
                }
            }
        }
        return null;
    }

    private void sendRawRecord(String topic, String key, byte[] value, Map<String, byte[]> headers) throws Exception {
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());

        try (KafkaProducer<String, byte[]> producer = new KafkaProducer<>(props)) {
            ProducerRecord<String, byte[]> record = new ProducerRecord<>(topic, key, value);
            headers.forEach((headerKey, headerValue) -> record.headers().add(headerKey, headerValue));
            producer.send(record).get(10, TimeUnit.SECONDS);
        }
    }

    private void awaitCondition(Duration timeout, BooleanSupplier condition) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(100L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while awaiting condition", ex);
            }
        }
        assertTrue(condition.getAsBoolean(), "Timed out after " + timeout + " awaiting expected pipeline state");
    }
}
