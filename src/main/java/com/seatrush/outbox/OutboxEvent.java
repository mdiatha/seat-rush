package com.seatrush.outbox;

/** An event read from the outbox table, ready to publish. {@code payload} is JSON. */
public record OutboxEvent(long id, String aggregateType, String aggregateId, String eventType, String payload) {
}
