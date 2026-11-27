package com.sawt.common.mail;

import com.sawt.common.notification.NotificationRequested;
import com.sawt.common.notification.NotificationType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@SpringBootTest
class EmailNotificationDeduplicationIT {

    @Autowired
    private ProcessedEmailEventRepository repository;

    @Autowired
    private ProcessedEmailEventCleanupJob cleanupJob;

    @Autowired
    private MailTemplateRenderer templateRenderer;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @BeforeEach
    void setUp() {
        repository.deleteAll();
    }

    @Test
    void deduplicatesAcrossMultipleConsumerInstancesSharingDatabase() {
        MailSender sender = mock(MailSender.class);
        EmailNotificationConsumer instanceA = new EmailNotificationConsumer(templateRenderer, sender, repository);
        EmailNotificationConsumer instanceB = new EmailNotificationConsumer(templateRenderer, sender, repository);

        NotificationRequested event = NotificationRequested.of(
                NotificationType.EMAIL_VERIFICATION, "user@example.com", "en", Map.of("token", "tok-multi-1"));

        instanceA.handle(event);
        instanceB.handle(event);

        verify(sender, times(1)).send(any(MailMessage.class));
        assertThat(repository.findById(event.eventId())).isPresent();
    }

    @Test
    void allowsOnlyOneWinnerUnderConcurrentDeliveryAcrossInstances() throws Exception {
        AtomicInteger sentCount = new AtomicInteger();
        MailSender sender = message -> sentCount.incrementAndGet();
        EmailNotificationConsumer instanceA = new EmailNotificationConsumer(templateRenderer, sender, repository);
        EmailNotificationConsumer instanceB = new EmailNotificationConsumer(templateRenderer, sender, repository);

        NotificationRequested event = NotificationRequested.of(
                NotificationType.EMAIL_VERIFICATION, "race@example.com", "en", Map.of("token", "tok-race"));

        CountDownLatch startGate = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> f1 = pool.submit(() -> {
                await(startGate);
                instanceA.handle(event);
            });
            Future<?> f2 = pool.submit(() -> {
                await(startGate);
                instanceB.handle(event);
            });
            startGate.countDown();
            f1.get(10, TimeUnit.SECONDS);
            f2.get(10, TimeUnit.SECONDS);
        }

        assertThat(sentCount.get()).isEqualTo(1);
    }

    @Test
    void releasesClaimOnRetryableFailureSoAnotherInstanceCanDeliver() {
        MailSender failingSender = mock(MailSender.class);
        doThrow(new MailDeliveryException("smtp timeout", null, true)).when(failingSender).send(any());
        MailSender healthySender = mock(MailSender.class);

        EmailNotificationConsumer instanceA = new EmailNotificationConsumer(templateRenderer, failingSender, repository);
        EmailNotificationConsumer instanceB = new EmailNotificationConsumer(templateRenderer, healthySender, repository);

        NotificationRequested event = NotificationRequested.of(
                NotificationType.PASSWORD_RESET, "retry@example.com", "en", Map.of("token", "tok-retry"));

        assertThatThrownBy(() -> instanceA.handle(event))
                .isInstanceOf(MailDeliveryException.class);
        assertThat(repository.findById(event.eventId())).isEmpty();

        instanceB.handle(event);
        verify(healthySender, times(1)).send(any(MailMessage.class));
        assertThat(repository.findById(event.eventId())).isPresent();
    }

    @Test
    void cleanupJobPurgesEntriesOlderThanCutoff() {
        UUID oldId = UUID.randomUUID();
        UUID recentId = UUID.randomUUID();
        Instant now = Instant.now();

        repository.claim(oldId, now.minus(10, ChronoUnit.DAYS));
        repository.claim(recentId, now.minus(1, ChronoUnit.DAYS));

        Instant cutoff = now.minus(7, ChronoUnit.DAYS);
        Integer purged = transactionTemplate.execute(status -> cleanupJob.purgeBefore(cutoff));

        assertThat(purged).isEqualTo(1);
        assertThat(repository.findById(oldId)).isEmpty();
        assertThat(repository.findById(recentId)).isPresent();
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}
