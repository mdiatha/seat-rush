package com.seatrush.messaging;

import java.io.IOException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Sends buyer emails and issues receipts for order events.
 *
 * <p>Email is simulated: a row in {@code sent_emails} stands in for calling an email API,
 * and {@code seatrush.workers.email-failure-rate} makes that "API" flaky. A failure throws,
 * so the message is retried (3 attempts with backoff); if every attempt fails, it lands
 * in {@code seatrush.notifications.dlq} instead of being lost or retried forever.
 */
@Component
class NotificationWorker {

    static final String CONSUMER = "notification-worker";

    private static final Logger log = LoggerFactory.getLogger(NotificationWorker.class);

    private final ProcessedMessages processed;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final WorkerSettings settings;
    private final MeterRegistry meters;

    NotificationWorker(ProcessedMessages processed, JdbcClient jdbc, ObjectMapper json,
                       WorkerSettings settings, MeterRegistry meters) {
        this.processed = processed;
        this.jdbc = jdbc;
        this.json = json;
        this.settings = settings;
        this.meters = meters;
    }

    @RabbitListener(queues = Messaging.NOTIFICATIONS_QUEUE)
    @Transactional
    public void onOrderEvent(Message message) throws IOException {
        String messageId = message.getMessageProperties().getMessageId();
        String type = message.getMessageProperties().getType();

        if (!processed.firstTime(CONSUMER, messageId)) {
            meters.counter("seatrush.worker.messages", "consumer", CONSUMER, "result", "duplicate").increment();
            log.info("notification.duplicate message={} — already handled, acking", messageId);
            return;
        }

        JsonNode event = json.readTree(message.getBody());
        long orderId = event.get("orderId").asLong();
        String holderId = event.get("holderId").asText();

        if (settings.emailProviderFailsNow()) {
            meters.counter("seatrush.worker.messages", "consumer", CONSUMER, "result", "failed").increment();
            // Rolls back the processed_messages row too, so the retry runs for real.
            throw new IllegalStateException("Simulated email provider outage");
        }

        switch (type) {
            case "OrderConfirmed" -> {
                sendEmail(orderId, holderId, "order-confirmed");
                jdbc.sql("""
                        INSERT INTO receipts (order_id, holder_id, amount_cents, charge_id)
                        VALUES (:orderId, :holderId, :amount, :chargeId)
                        ON CONFLICT (order_id) DO NOTHING
                        """)
                        .param("orderId", orderId)
                        .param("holderId", holderId)
                        .param("amount", event.get("amountCents").asInt())
                        .param("chargeId", event.get("chargeId").asText())
                        .update();
            }
            case "PaymentFailed" -> sendEmail(orderId, holderId, "payment-failed");
            case "RefundRequired" -> sendEmail(orderId, holderId, "seat-lost-refund-coming");
            case "OrderRefunded" -> sendEmail(orderId, holderId, "refund-issued");
            default -> log.warn("notification.unknown_type type={} message={}", type, messageId);
        }
        meters.counter("seatrush.worker.messages", "consumer", CONSUMER, "result", "processed").increment();
    }

    private void sendEmail(long orderId, String recipient, String template) {
        jdbc.sql("""
                INSERT INTO sent_emails (order_id, recipient, template)
                VALUES (:orderId, :recipient, :template)
                ON CONFLICT ON CONSTRAINT sent_emails_once DO NOTHING
                """)
                .param("orderId", orderId)
                .param("recipient", recipient)
                .param("template", template)
                .update();
        log.info("email.sent order={} to={} template={}", orderId, recipient, template);
    }
}
