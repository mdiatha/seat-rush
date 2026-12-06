package com.seatrush.payment;

import com.seatrush.order.OrderFinalizer;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class WebhookService {

    private static final Logger log = LoggerFactory.getLogger(WebhookService.class);

    private static final String REMEMBER = """
            INSERT INTO processed_webhooks (provider_event_id, event_type)
            VALUES (:eventId, :type)
            ON CONFLICT DO NOTHING
            """;

    private final JdbcClient jdbc;
    private final OrderFinalizer finalizer;
    private final MeterRegistry meters;

    public WebhookService(JdbcClient jdbc, OrderFinalizer finalizer, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.finalizer = finalizer;
        this.meters = meters;
    }

    /**
     * Records the event id and applies it in ONE transaction. If applying fails, the
     * event-id row rolls back too, so the provider's retry is processed instead of being
     * mistaken for a duplicate.
     *
     * @return false if this event id was already processed
     */
    @Transactional
    public boolean handle(String eventId, String type, long orderId, String chargeId, String reason) {
        int fresh = jdbc.sql(REMEMBER).param("eventId", eventId).param("type", type).update();
        if (fresh == 0) {
            meters.counter("seatrush.webhooks", "result", "duplicate").increment();
            log.info("webhook.duplicate event={} order={}", eventId, orderId);
            return false;
        }
        switch (type) {
            case "charge.succeeded" -> finalizer.markPaid(orderId, chargeId);
            case "charge.declined" -> finalizer.markFailed(orderId, chargeId, reason);
            default -> log.warn("webhook.unknown_type event={} type={}", eventId, type);
        }
        meters.counter("seatrush.webhooks", "result", "applied").increment();
        return true;
    }
}
