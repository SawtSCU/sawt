package com.sawt.common.notification;

/**
 * Outbound port for publishing notification integration events to the message broker.
 */
public interface NotificationPublisher {

    /**
     * Publishes a notification event to the message broker, blocking until publisher confirmation
     * is received or throwing an exception if transmission fails.
     *
     * @param event integration event to publish
     * @throws org.springframework.amqp.AmqpException if transmission or broker confirmation fails
     */
    void publish(NotificationRequested event);
}
