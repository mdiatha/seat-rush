package com.seatrush.messaging;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The idempotent-consumer pattern. RabbitMQ guarantees at-least-once delivery, so the
 * same message can arrive twice (broker redelivery, or the outbox relay re-publishing).
 *
 * <p>{@link #firstTime} inserts (consumer, messageId). Call it inside the SAME transaction
 * as the worker's side effect: if the work fails and rolls back, the record disappears too,
 * so the retry is processed instead of being skipped as a "duplicate".
 */
@Component
public class ProcessedMessages {

    private static final String RECORD = """
            INSERT INTO processed_messages (consumer, message_id)
            VALUES (:consumer, :messageId)
            ON CONFLICT DO NOTHING
            """;

    private final JdbcClient jdbc;

    public ProcessedMessages(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @return true the first time this consumer sees this message id; false for a duplicate */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean firstTime(String consumer, String messageId) {
        return jdbc.sql(RECORD).param("consumer", consumer).param("messageId", messageId).update() == 1;
    }
}
