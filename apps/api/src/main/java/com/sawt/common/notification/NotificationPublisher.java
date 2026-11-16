package com.sawt.common.notification;

/**
 * Outbound port for publishing notification events to the message broker.
 */
public interface NotificationPublisher {

    void publish(NotificationRequested event);
}
