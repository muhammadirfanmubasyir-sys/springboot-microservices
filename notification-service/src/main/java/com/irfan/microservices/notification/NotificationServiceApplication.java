package com.irfan.microservices.notification;

import io.micrometer.observation.annotation.Observed;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.kafka.annotation.BackOff;
import org.springframework.kafka.annotation.DltHandler;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.annotation.RetryableTopic;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.handler.annotation.Header;


@SpringBootApplication
@Slf4j
public class NotificationServiceApplication {
    public static void main(String[] args) {
        SpringApplication.run(NotificationServiceApplication.class, args);
    }

    @RetryableTopic(
            attempts = "4", // 1 initial attempt + 3 retries
            backOff =  @BackOff(delay = 1000, multiplier = 2.0),  // 1s, 2s, 4s
            exclude = {IllegalArgumentException.class} // Skip retries for fatal errors
    )
    @KafkaListener(topics = "OrderCreatedTopic", groupId = "notification-group")
    @Observed(name = "message.count")
    public void handleOrderCreated(OrderCreatedEvent event) {
        log.info("================================================================");
        log.info("ORDER CREATED - Order Number: {}", event.getOrderNumber());
        log.info("================================================================");
    }

    @DltHandler
    public void handleDlt(String message, @Header(KafkaHeaders.RECEIVED_TOPIC) String topic) {
        log.error("Message exhausted all retries and landed in DLT [{}]: {}", topic, message);
        // Save to database, alert monitoring, or trigger manual recovery
    }

    @KafkaListener(topics = "OrderCompletedTopic", groupId = "notification-group")
    @Observed(name = "message.count")
    public void handleOrderCompleted(OrderCompletedEvent event) {
        log.info("================================================================");
        log.info("ORDER COMPLETED - Order Number: {}", event.getOrderNumber());
        log.info("================================================================");
    }

    @KafkaListener(topics = "OrderCancelledTopic", groupId = "notification-group")
    @Observed(name = "message.count")
    public void handleOrderCancelled(OrderCancelledEvent event) {
        log.info("================================================================");
        log.info("ORDER CANCELLED - Order Number: {}, Reason: {}",
                event.getOrderNumber(), event.getReason());
        log.info("================================================================");
    }
}
