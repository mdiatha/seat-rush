package com.seatrush.outbox;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Publishes committed outbox events.
 *
 * <p>{@code FOR UPDATE SKIP LOCKED} lets several app instances run this relay at once:
 * each grabs a different batch instead of waiting on, or double-sending, the same rows.
 *
 * <p>Delivery is <b>at-least-once</b>, not exactly-once. If publishing succeeds but this
 * transaction fails to commit (crash, lost connection), the same events go out again next
 * time. That is unavoidable when two systems can't share a transaction, so consumers
 * must be idempotent (milestone 3).
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private static final String CLAIM_BATCH = """
            SELECT id, aggregate_type, aggregate_id, event_type, CAST(payload AS text) AS payload
              FROM outbox_events
             WHERE published_at IS NULL AND next_attempt_at <= now()
             ORDER BY id
             LIMIT :limit
               FOR UPDATE SKIP LOCKED
            """;

    private static final String MARK_PUBLISHED =
            "UPDATE outbox_events SET published_at = now(), attempts = attempts + 1 WHERE id = :id";

    /** Exponential backoff: 2, 4, 8 ... seconds, capped at 5 minutes. */
    private static final String MARK_FAILED = """
            UPDATE outbox_events
               SET attempts = attempts + 1,
                   last_error = :error,
                   next_attempt_at = now() + make_interval(secs => LEAST(300, power(2, attempts + 1)))
             WHERE id = :id
            """;

    private final JdbcClient jdbc;
    private final OutboxPublisher publisher;
    private final OutboxProperties properties;

    public OutboxRelay(JdbcClient jdbc, OutboxPublisher publisher, OutboxProperties properties) {
        this.jdbc = jdbc;
        this.publisher = publisher;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${seatrush.outbox.relay-interval:PT1S}")
    @Transactional
    public void publishPending() {
        List<OutboxEvent> batch = jdbc.sql(CLAIM_BATCH)
                .param("limit", properties.batchSize())
                .query((rs, n) -> new OutboxEvent(
                        rs.getLong("id"),
                        rs.getString("aggregate_type"),
                        rs.getString("aggregate_id"),
                        rs.getString("event_type"),
                        rs.getString("payload")))
                .list();

        for (OutboxEvent event : batch) {
            try {
                publisher.publish(event);
                jdbc.sql(MARK_PUBLISHED).param("id", event.id()).update();
            } catch (RuntimeException e) {
                log.warn("outbox.publish_failed id={} error={}", event.id(), e.getMessage());
                jdbc.sql(MARK_FAILED)
                        .param("id", event.id())
                        .param("error", String.valueOf(e.getMessage()))
                        .update();
            }
        }
    }
}
