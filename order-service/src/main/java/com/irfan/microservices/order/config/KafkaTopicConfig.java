package com.irfan.microservices.order.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
public class KafkaTopicConfig {

    int partitionCount = 3;
    int replicaCount = 1; // no replica, equal to #broker

    @Bean
    public NewTopic orderCreatedTopic() {
        return TopicBuilder.name("OrderCreatedTopic")
                .partitions(partitionCount)
                .replicas(replicaCount)
                .build();
    }

    @Bean
    public NewTopic inventoryReservedTopic() {
        return TopicBuilder.name("InventoryReservedTopic")
                .partitions(partitionCount)
                .replicas(replicaCount)
                .build();
    }

    @Bean
    public NewTopic inventoryFailedTopic() {
        return TopicBuilder.name("InventoryFailedTopic")
                .partitions(partitionCount)
                .replicas(replicaCount)
                .build();
    }

    @Bean
    public NewTopic orderCompletedTopic() {
        return TopicBuilder.name("OrderCompletedTopic")
                .partitions(partitionCount)
                .replicas(replicaCount)
                .build();
    }

    @Bean
    public NewTopic orderCancelledTopic() {
        return TopicBuilder.name("OrderCancelledTopic")
                .partitions(partitionCount)
                .replicas(replicaCount)
                .build();
    }
}
