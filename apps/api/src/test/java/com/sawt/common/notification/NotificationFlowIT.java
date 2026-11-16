package com.sawt.common.notification;

import com.sawt.common.mail.MailDeliveryException;
import com.sawt.common.mail.MailMessage;
import com.sawt.common.mail.MailSender;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.rabbitmq.RabbitMQContainer;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
@TestPropertySource(properties = {
        "sawt.notification.broker-enabled=true",
        "sawt.notification.consumer-enabled=true",
        "sawt.notification.relay-enabled=false",
        "spring.rabbitmq.listener.simple.auto-startup=true"
})
class NotificationFlowIT {

    @Container
    @ServiceConnection
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:4-management-alpine");

    @Autowired
    private ApplicationEventPublisher eventPublisher;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private OutboxRelay outboxRelay;

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @MockitoBean
    private MailSender mailSender;

    @Test
    void deliversOutboxEventThroughRabbitMqToMailSender() {
        NotificationRequested event = NotificationRequested.of(
                NotificationType.EMAIL_VERIFICATION,
                "it-user@example.com",
                "ar",
                Map.of("token", "it-token-123")
        );

        transactionTemplate.executeWithoutResult(status -> eventPublisher.publishEvent(event));
        outboxRelay.drainOnce();

        verify(mailSender, timeout(10_000)).send(any(MailMessage.class));
    }

    @Test
    void routesPermanentMailFailureToDeadLetterQueue() throws Exception {
        doThrow(new MailDeliveryException("invalid credentials", null, false))
                .when(mailSender).send(any(MailMessage.class));

        NotificationRequested event = NotificationRequested.of(
                NotificationType.PASSWORD_RESET,
                "dlq-user@example.com",
                "en",
                Map.of("token", "dlq-token-456")
        );

        transactionTemplate.executeWithoutResult(status -> eventPublisher.publishEvent(event));
        outboxRelay.drainOnce();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Object dlqMessage = null;
        while (System.nanoTime() < deadline && dlqMessage == null) {
            dlqMessage = rabbitTemplate.receiveAndConvert(RabbitTopologyConfig.EMAIL_DLQ);
            if (dlqMessage == null) {
                Thread.sleep(Duration.ofMillis(100));
            }
        }
        assertThat(dlqMessage).isNotNull();
    }
}
