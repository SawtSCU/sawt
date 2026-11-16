package com.sawt.common.notification;

import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(name = "sawt.notification.broker-enabled", havingValue = "true", matchIfMissing = true)
class RabbitNotificationPublisher implements NotificationPublisher {

    private static final long CONFIRM_TIMEOUT_SECONDS = 5L;

    private final RabbitTemplate rabbitTemplate;

    RabbitNotificationPublisher(RabbitTemplate rabbitTemplate) {
        this.rabbitTemplate = rabbitTemplate;
    }

    @Override
    public void publish(NotificationRequested event) {
        String routingKey = "email." + event.type().name().toLowerCase();
        CorrelationData correlationData = new CorrelationData(event.eventId().toString());
        rabbitTemplate.convertAndSend(RabbitTopologyConfig.EXCHANGE, routingKey, event, message -> {
            message.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            message.getMessageProperties().setMessageId(event.eventId().toString());
            return message;
        }, correlationData);

        try {
            CorrelationData.Confirm confirm = correlationData.getFuture().get(CONFIRM_TIMEOUT_SECONDS, TimeUnit.SECONDS);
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
