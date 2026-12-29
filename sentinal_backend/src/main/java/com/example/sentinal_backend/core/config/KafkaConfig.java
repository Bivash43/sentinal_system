package com.example.sentinal_backend.core.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

import java.util.HashMap;
import java.util.Map;

@Configuration
public class KafkaConfig {

    @Value("${app.kafka.topic.transactions}")
    private String transactionsTopic;

    @Value("${app.kafka.topic.results}")
    private String resultsTopic;

    @Bean
    public DefaultErrorHandler errorHandler(KafkaOperations<Object, Object> template) {
        // Spring Kafka 4 changed the default DLT suffix from ".DLT" to "-dlt"; pin explicitly to "<topic>.DLT"
        // preserving the original partition to match our 32-partition DLT topics and DeadLetterConsumer subscription.
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                template,
                (record, ex) -> new TopicPartition(record.topic() + ".DLT", record.partition())
        );

        // Configure retry: 3 attempts with a 1-second delay between them for transient errors
        FixedBackOff backOff = new FixedBackOff(1000L, 3L);

        DefaultErrorHandler errorHandler = new DefaultErrorHandler(recoverer, backOff);
        // Invalid payloads will never succeed on retry; route straight to DLT
        errorHandler.addNotRetryableExceptions(IllegalArgumentException.class);
        return errorHandler;
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, byte[]> dltKafkaListenerContainerFactory(
            ConsumerFactory<Object, Object> defaultConsumerFactory) {
        Map<String, Object> props = new HashMap<>(defaultConsumerFactory.getConfigurationProperties());
        props.entrySet().removeIf(entry ->
                entry.getKey().startsWith("spring.json.")
                        || entry.getKey().startsWith("spring.deserializer."));
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);

        DefaultKafkaConsumerFactory<String, byte[]> dltConsumerFactory = new DefaultKafkaConsumerFactory<>(props);
        ConcurrentKafkaListenerContainerFactory<String, byte[]> factory =
                new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(dltConsumerFactory);
        // Never bounce failed DLT records into a recursive .DLT.DLT topic
        factory.setCommonErrorHandler(new DefaultErrorHandler(new FixedBackOff(0L, 0L)));
        return factory;
    }

    @Bean
    public NewTopic transactionsTopicBean() {
        return TopicBuilder.name(transactionsTopic)
                .partitions(32)
                .replicas(1)
                .build();
    }

    @Bean
    public NewTopic transactionsDltTopicBean() {
        return TopicBuilder.name(transactionsTopic + ".DLT")
                .partitions(32)
                .replicas(1)
                .build();
    }

    @Bean
    public NewTopic resultsTopicBean() {
        return TopicBuilder.name(resultsTopic)
                .partitions(32)
                .replicas(1)
                .build();
    }

    @Bean
    public NewTopic resultsDltTopicBean() {
        return TopicBuilder.name(resultsTopic + ".DLT")
                .partitions(32)
                .replicas(1)
                .build();
    }
}
