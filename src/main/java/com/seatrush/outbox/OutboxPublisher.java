package com.seatrush.outbox;

/**
 * Sends an outbox event to the outside world: RabbitMQ by default ({@code RabbitOutboxPublisher}),
 * or just a log line with {@code seatrush.outbox.publisher=log}.
 * Throwing an exception means "not delivered, try again later".
 */
public interface OutboxPublisher {

    void publish(OutboxEvent event);
}
