package com.seatrush.messaging;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Declares the RabbitMQ setup. Spring creates these on the broker at startup.
 *
 * <pre>
 *  outbox relay ──► seatrush.events (topic)
 *                     ├─ order.*               ──► seatrush.notifications ──► NotificationWorker
 *                     └─ order.RefundRequired  ──► seatrush.refunds       ──► RefundWorker
 *
 *  a message that fails all retries ──► seatrush.dlx ──► seatrush.&lt;queue&gt;.dlq   (kept for inspection)
 * </pre>
 *
 * Queues are durable and messages persistent, so they survive a broker restart.
 */
@Configuration
class RabbitTopology {

    @Bean
    TopicExchange eventsExchange() {
        return new TopicExchange(Messaging.EVENTS_EXCHANGE, true, false);
    }

    @Bean
    DirectExchange deadLetterExchange() {
        return new DirectExchange(Messaging.DEAD_LETTER_EXCHANGE, true, false);
    }

    @Bean
    Queue notificationsQueue() {
        return QueueBuilder.durable(Messaging.NOTIFICATIONS_QUEUE)
                .deadLetterExchange(Messaging.DEAD_LETTER_EXCHANGE)
                .deadLetterRoutingKey(Messaging.NOTIFICATIONS_DLQ)
                .build();
    }

    @Bean
    Queue notificationsDlq() {
        return QueueBuilder.durable(Messaging.NOTIFICATIONS_DLQ).build();
    }

    @Bean
    Queue refundsQueue() {
        return QueueBuilder.durable(Messaging.REFUNDS_QUEUE)
                .deadLetterExchange(Messaging.DEAD_LETTER_EXCHANGE)
                .deadLetterRoutingKey(Messaging.REFUNDS_DLQ)
                .build();
    }

    @Bean
    Queue refundsDlq() {
        return QueueBuilder.durable(Messaging.REFUNDS_DLQ).build();
    }

    @Bean
    Binding notificationsBinding() {
        return BindingBuilder.bind(notificationsQueue()).to(eventsExchange()).with("order.*");
    }

    @Bean
    Binding refundsBinding() {
        return BindingBuilder.bind(refundsQueue()).to(eventsExchange())
                .with(Messaging.routingKey("RefundRequired"));
    }

    @Bean
    Binding notificationsDlqBinding() {
        return BindingBuilder.bind(notificationsDlq()).to(deadLetterExchange()).with(Messaging.NOTIFICATIONS_DLQ);
    }

    @Bean
    Binding refundsDlqBinding() {
        return BindingBuilder.bind(refundsDlq()).to(deadLetterExchange()).with(Messaging.REFUNDS_DLQ);
    }
}
