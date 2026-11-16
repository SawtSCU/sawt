package com.sawt.common.mail;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SmtpMailSenderTest {

    @Test
    void sendsMimeMessageWithConfiguredFromAddress() throws Exception {
        JavaMailSender javaMailSender = mock(JavaMailSender.class);
        MimeMessage mimeMessage = new MimeMessage(Session.getInstance(new Properties()));
        when(javaMailSender.createMimeMessage()).thenReturn(mimeMessage);

        SmtpMailSender sender = new SmtpMailSender(javaMailSender, new MailProperties("support@sawt.app"));
        sender.send(new MailMessage("user@example.com", "Subject", "<p>Hi</p>", "Hi"));

        verify(javaMailSender).send(mimeMessage);
        assertThat(mimeMessage.getFrom()[0].toString()).isEqualTo("support@sawt.app");
        assertThat(mimeMessage.getSubject()).isEqualTo("Subject");
    }

    @Test
    void mapsAuthenticationFailureToNonRetryableException() {
        JavaMailSender javaMailSender = mock(JavaMailSender.class);
        when(javaMailSender.createMimeMessage()).thenReturn(new MimeMessage(Session.getInstance(new Properties())));
        doThrow(new MailAuthenticationException("bad creds")).when(javaMailSender).send(any(MimeMessage.class));

        SmtpMailSender sender = new SmtpMailSender(javaMailSender, new MailProperties("noreply@sawt.app"));

        assertThatThrownBy(() -> sender.send(new MailMessage("u@example.com", "S", "<p>H</p>", "H")))
                .isInstanceOf(MailDeliveryException.class)
                .satisfies(ex -> assertThat(((MailDeliveryException) ex).isRetryable()).isFalse());
    }

    @Test
    void mapsMailSendFailureToRetryableException() {
        JavaMailSender javaMailSender = mock(JavaMailSender.class);
        when(javaMailSender.createMimeMessage()).thenReturn(new MimeMessage(Session.getInstance(new Properties())));
        doThrow(new MailSendException("SMTP timeout")).when(javaMailSender).send(any(MimeMessage.class));

        SmtpMailSender sender = new SmtpMailSender(javaMailSender, new MailProperties("noreply@sawt.app"));

        assertThatThrownBy(() -> sender.send(new MailMessage("u@example.com", "S", "<p>H</p>", "H")))
                .isInstanceOf(MailDeliveryException.class)
                .satisfies(ex -> assertThat(((MailDeliveryException) ex).isRetryable()).isTrue());
    }
}
