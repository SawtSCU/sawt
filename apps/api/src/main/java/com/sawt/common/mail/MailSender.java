package com.sawt.common.mail;

/**
 * Outbound port for sending rendered emails.
 */
public interface MailSender {

    void send(MailMessage message) throws MailDeliveryException;
}
