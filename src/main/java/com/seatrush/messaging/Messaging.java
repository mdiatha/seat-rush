package com.seatrush.messaging;

/** Names of the RabbitMQ exchanges, queues and routing keys, in one place. */
public final class Messaging {

    private Messaging() {
    }

    /** Topic exchange that every outbox event is published to, routing key "order.&lt;EventType&gt;". */
    public static final String EVENTS_EXCHANGE = "seatrush.events";

    /** Where queues send messages that failed every retry (or were rejected). */
    public static final String DEAD_LETTER_EXCHANGE = "seatrush.dlx";

    /** Emails and receipts: every order event. */
    public static final String NOTIFICATIONS_QUEUE = "seatrush.notifications";
    public static final String NOTIFICATIONS_DLQ = "seatrush.notifications.dlq";

    /** Refunds: only RefundRequired events. */
    public static final String REFUNDS_QUEUE = "seatrush.refunds";
    public static final String REFUNDS_DLQ = "seatrush.refunds.dlq";

    public static String routingKey(String eventType) {
        return "order." + eventType;
    }
}
