package com.seatrush.messaging;

import java.io.IOException;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.seatrush.outbox.OutboxWriter;
import com.seatrush.payment.PaymentClient;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Refunds buyers whose payment succeeded after they lost the seat (REFUND_REQUIRED orders).
 *
 * <p>The refund is an external call, so it can't share a database transaction. Ordering
 * makes it safe anyway:
 * <ol>
 *   <li>call the provider with idempotency key {@code refund-order-<id>}: repeating this after
 *       a crash or redelivery returns the original refund instead of refunding twice</li>
 *   <li>then, in ONE transaction: record the message as processed, mark the order REFUNDED,
 *       and write an OrderRefunded outbox event (which triggers the "refund issued" email)</li>
 * </ol>
 * A crash between 1 and 2 just means the message is redelivered and step 1 is a no-op.
 */
@Component
class RefundWorker {

    static final String CONSUMER = "refund-worker";

    private static final Logger log = LoggerFactory.getLogger(RefundWorker.class);

    private static final String ALREADY_PROCESSED = """
            SELECT EXISTS (SELECT 1 FROM processed_messages WHERE consumer = :consumer AND message_id = :messageId)
            """;

    private static final String MARK_REFUNDED = """
            UPDATE orders SET status = 'REFUNDED', updated_at = now()
             WHERE id = :id AND status = 'REFUND_REQUIRED'
            """;

    private final PaymentClient payments;
    private final ProcessedMessages processed;
    private final OutboxWriter outbox;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final MeterRegistry meters;

    RefundWorker(PaymentClient payments, ProcessedMessages processed, OutboxWriter outbox, JdbcClient jdbc,
                 TransactionTemplate tx, ObjectMapper json, MeterRegistry meters) {
        this.payments = payments;
        this.processed = processed;
        this.outbox = outbox;
        this.jdbc = jdbc;
        this.tx = tx;
        this.json = json;
        this.meters = meters;
    }

    @RabbitListener(queues = Messaging.REFUNDS_QUEUE)
    public void onRefundRequired(Message message) throws IOException {
        String messageId = message.getMessageProperties().getMessageId();
        boolean seen = Boolean.TRUE.equals(jdbc.sql(ALREADY_PROCESSED)
                .param("consumer", CONSUMER).param("messageId", messageId)
                .query(Boolean.class).single());
        if (seen) {
            meters.counter("seatrush.worker.messages", "consumer", CONSUMER, "result", "duplicate").increment();
            return;
        }

        JsonNode event = json.readTree(message.getBody());
        long orderId = event.get("orderId").asLong();
        String chargeId = event.get("chargeId").asText();
        int amount = event.get("amountCents").asInt();

        // 1. External call, outside any transaction. Throws on failure -> retry -> DLQ.
        String refundId = payments.refund(orderId, chargeId, amount);

        // 2. Local state + event, atomically.
        tx.executeWithoutResult(status -> {
            if (!processed.firstTime(CONSUMER, messageId)) {
                return; // a concurrent redelivery finished first
            }
            int updated = jdbc.sql(MARK_REFUNDED).param("id", orderId).update();
            if (updated == 1) {
                outbox.append("order", orderId, "OrderRefunded", Map.of(
                        "orderId", orderId, "holderId", event.get("holderId").asText(),
                        "amountCents", amount, "refundId", refundId));
            }
        });
        meters.counter("seatrush.worker.messages", "consumer", CONSUMER, "result", "processed").increment();
        log.info("refund.issued order={} refund={}", orderId, refundId);
    }
}
