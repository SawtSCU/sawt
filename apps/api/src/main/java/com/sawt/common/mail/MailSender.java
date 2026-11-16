package com.sawt.common.mail;

/**
 * Outbound port for dispatching rendered email messages to external mail transfer agents.
 */
public interface MailSender {

    /**
     * Sends the specified email message to its intended recipient.
     *
     * @param message rendered email payload including recipient, subject, and body parts
     * @throws MailDeliveryException if email dispatch fails, indicating whether retry is viable
     */
    void send(MailMessage message) throws MailDeliveryException;
}
