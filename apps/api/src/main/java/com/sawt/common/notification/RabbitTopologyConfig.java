package com.sawt.common.notification;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.support.converter.DefaultJacksonJavaTypeMapper;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring configuration declaring the RabbitMQ messaging topology for the notification subsystem.
 * <p>
 * Defines durable topic exchanges, worker queues with dead-letter exchange (DLX) forwarding,
 * routing key bindings, and Jackson JSON message conversion with explicit package trust boundaries.
 */
@Configuration
public class RabbitTopologyConfig {

    /** Primary topic exchange for publishing notification integration events. */
    public static final String EXCHANGE = "sawt.notifications";

    /** Durable queue consumed by email delivery workers. */
    public static final String EMAIL_QUEUE = "notifications.email";

    /** Dead letter exchange (fanout) to receive permanently rejected or unhandled messages. */
    public static final String DLX = "sawt.notifications.dlx";

    /** Dead letter queue capturing failed email notification messages for administrative inspection. */
    public static final String EMAIL_DLQ = "notifications.email.dlq";

    /**
     * Declares the main durable topic exchange.
     */
    @Bean
    TopicExchange notificationsExchange() {
        return new TopicExchange(EXCHANGE, true, false);
    }

    /**
     * Declares the dead-letter fanout exchange.
     */
    @Bean
    FanoutExchange deadLetterExchange() {
        return new FanoutExchange(DLX, true, false);
    }

    /**
     * Declares the email worker queue, configuring automatic routing to DLX on message rejection.
     */
    @Bean
    Queue emailQueue() {
        return QueueBuilder.durable(EMAIL_QUEUE)
                .deadLetterExchange(DLX)
                .build();
    }

    /**
     * Declares the durable dead-letter queue for rejected email messages.
     */
    @Bean
    Queue emailDlq() {
        return QueueBuilder.durable(EMAIL_DLQ).build();
    }

    /**
     * Binds the email queue to the topic exchange using the {@code email.*} routing key pattern.
     */
    @Bean
    Binding emailBinding(Queue emailQueue, TopicExchange notificationsExchange) {
        return BindingBuilder.bind(emailQueue).to(notificationsExchange).with("email.*");
    }

    /**
     * Binds the email DLQ to the dead-letter fanout exchange.
     */
    @Bean
    Binding dlqBinding(Queue emailDlq, FanoutExchange deadLetterExchange) {
        return BindingBuilder.bind(emailDlq).to(deadLetterExchange);
    }

    /**
     * Configures Jackson JSON serialization for AMQP messages with trusted package restrictions.
     * Restricting trusted packages prevents arbitrary remote code execution via unsafe class deserialization.
     */
    @Bean
    MessageConverter amqpJsonMessageConverter(JsonMapper jsonMapper) {
        JacksonJsonMessageConverter converter = new JacksonJsonMessageConverter(jsonMapper);
        DefaultJacksonJavaTypeMapper typeMapper = new DefaultJacksonJavaTypeMapper();
        typeMapper.setTrustedPackages("com.sawt.common.notification");
        converter.setJavaTypeMapper(typeMapper);
        return converter;
    }
}
