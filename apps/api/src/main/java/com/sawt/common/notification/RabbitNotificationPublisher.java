package com.sawt.common.notification;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * RabbitMQ implementation of {@link NotificationPublisher}.
 * <p>
 * Publishes persistent messages to the notification topic exchange and enforces
 * publisher confirms,
 * blocking synchronously until the broker positively acknowledges (ACKs)
 * receipt of the message
 * or until the timeout expires.
 */
@Component
@ConditionalOnProperty(name = "sawt.notification.broker-enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class RabbitNotificationPublisher implements NotificationPublisher {

    /**
     * Maximum wait duration for RabbitMQ broker publisher confirmation before
     * timing out.
     */
    private static final long CONFIRM_TIMEOUT_SECONDS = 5L;

    private final RabbitTemplate rabbitTemplate;

    /**
     * Publishes a {@link NotificationRequested} event to RabbitMQ with persistent
     * delivery and awaits publisher confirm.
     *
     * @param event integration event to publish
     * @throws AmqpException if the broker NACKs the message, times out, or
     *                       encounters a transport error
     */
    @Override
    public void publish(NotificationRequested event) {
        String routingKey = event.type().routingKey();
        CorrelationData correlationData = new CorrelationData(event.eventId().toString());

        // Configure message persistence and correlation ID to support broker
        // survivability and consumer deduplication
        rabbitTemplate.convertAndSend(RabbitTopologyConfig.EXCHANGE, routingKey, event, message -> {
            message.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            message.getMessageProperties().setMessageId(event.eventId().toString());
            return message;
        }, correlationData);

        try {
            CorrelationData.Confirm confirm = correlationData.getFuture().get(CONFIRM_TIMEOUT_SECONDS,
                    TimeUnit.SECONDS);
            if (!confirm.ack()) {
                throw new AmqpException("Broker nack for event " + event.eventId() + ": " + confirm.reason());
            }
        } catch (AmqpException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new AmqpException("Failed awaiting broker confirm for event " + event.eventId(), ex);
        }
    }
}
