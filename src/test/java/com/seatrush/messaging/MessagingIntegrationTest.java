package com.seatrush.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.seatrush.TestEvents;
import com.seatrush.WebTestBase;
import com.seatrush.event.EventService;
import com.seatrush.hold.HoldStrategy;
import com.seatrush.hold.SeatHoldService;
import com.seatrush.mockprovider.MockProviderBehavior;
import com.seatrush.mockprovider.MockProviderBehavior.Mode;
import com.seatrush.outbox.OutboxRelay;
import com.seatrush.payment.PaymentReconciler;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Outbox -> RabbitMQ -> workers, end to end against a real broker.
 * The invariants: every confirmed order gets exactly one email and one receipt; a refund
 * is issued exactly once; and a message that keeps failing ends up in a dead-letter queue
 * instead of being lost or retried forever.
 */
class MessagingIntegrationTest extends WebTestBase {

    private static final Duration WAIT = Duration.ofSeconds(10);

    @Autowired TestRestTemplate http;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient jdbc;
    @Autowired EventService events;
    @Autowired SeatHoldService holds;
    @Autowired MockProviderBehavior provider;
    @Autowired PaymentReconciler reconciler;
    @Autowired OutboxRelay relay;
    @Autowired RabbitTemplate rabbit;
    @Autowired WorkerSettings workers;
    @Autowired MeterRegistry meters;

    @AfterEach
    void reset() {
        provider.reset();
        workers.setEmailFailureRate(0);
    }

    @Test
    void confirmedOrderGetsExactlyOneEmailAndOneReceipt() throws Exception {
        long orderId = confirmedOrder("alice");

        relay.publishPending();

        await().atMost(WAIT).until(() -> emails(orderId, "order-confirmed") == 1 && receipts(orderId) == 1);
    }

    @Test
    void redeliveredMessageIsRecognisedAndSkipped() throws Exception {
        long orderId = confirmedOrder("bob");
        relay.publishPending();
        await().atMost(WAIT).until(() -> emails(orderId, "order-confirmed") == 1);

        // Simulate the relay crashing after publishing but before marking the row:
        // the same event (same messageId) goes out a second time.
        double duplicatesBefore = workerCount(NotificationWorker.CONSUMER, "duplicate");
        republish(orderId, "OrderConfirmed");

        await().atMost(WAIT).until(() ->
                workerCount(NotificationWorker.CONSUMER, "duplicate") > duplicatesBefore);
        assertThat(emails(orderId, "order-confirmed")).isEqualTo(1);
        assertThat(receipts(orderId)).isEqualTo(1);
    }

    @Test
    void messageThatKeepsFailingIsDeadLettered() throws Exception {
        workers.setEmailFailureRate(1.0); // the "email provider" is down
        long orderId = confirmedOrder("carol");

        relay.publishPending();

        // 3 attempts with backoff, then rejected into the DLQ: nothing lost, nothing looping.
        Message dead = awaitDeadLetter(Messaging.NOTIFICATIONS_DLQ, orderId);
        assertThat(dead.getMessageProperties().getType()).isEqualTo("OrderConfirmed");
        assertThat(emails(orderId, "order-confirmed")).isZero();
        assertThat(processedCount("outbox-" + outboxId(orderId, "OrderConfirmed"))).isZero();
    }

    @Test
    void lostSeatIsRefundedExactlyOnceAndTheBuyerIsEmailed() throws Exception {
        long orderId = refundRequiredOrder("ivy", "jack");

        relay.publishPending(); // RefundRequired -> refund worker + notification worker
        await().atMost(WAIT).until(() -> orderStatus(orderId).equals("REFUNDED"));
        assertThat(refunds(orderId)).isEqualTo(1);

        relay.publishPending(); // OrderRefunded -> "refund issued" email
        await().atMost(WAIT).until(() -> emails(orderId, "refund-issued") == 1);
        assertThat(emails(orderId, "seat-lost-refund-coming")).isEqualTo(1);

        // Redelivery of the RefundRequired event must not refund twice.
        double duplicatesBefore = workerCount(RefundWorker.CONSUMER, "duplicate");
        republish(orderId, "RefundRequired");
        await().atMost(WAIT).until(() -> workerCount(RefundWorker.CONSUMER, "duplicate") > duplicatesBefore);
        assertThat(refunds(orderId)).isEqualTo(1);
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private long confirmedOrder(String holder) throws Exception {
        long seat = TestEvents.eventWithSeats(events, jdbc, 1).get(0);
        assertThat(holds.hold(seat, holder, HoldStrategy.ATOMIC).isHeld()).isTrue();
        ResponseEntity<String> response = checkout(seat, holder);
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        return json.readTree(response.getBody()).get("orderId").asLong();
    }

    /** Same scenario as CheckoutIntegrationTest: payment succeeds after the seat was re-held. */
    private long refundRequiredOrder(String buyer, String otherBuyer) throws Exception {
        long seat = TestEvents.eventWithSeats(events, jdbc, 1).get(0);
        assertThat(holds.hold(seat, buyer, HoldStrategy.ATOMIC).isHeld()).isTrue();
        provider.setWebhooksEnabled(false);
        provider.forceNext(Mode.SUCCEED_THEN_SLOW_RESPONSE);
        ResponseEntity<String> response = checkout(seat, buyer);
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        long orderId = json.readTree(response.getBody()).get("orderId").asLong();

        jdbc.sql("UPDATE seats SET hold_expires_at = now() - interval '1 second' WHERE id = :id")
                .param("id", seat).update();
        assertThat(holds.hold(seat, otherBuyer, HoldStrategy.ATOMIC).isHeld()).isTrue();
        jdbc.sql("UPDATE orders SET created_at = now() - interval '1 hour' WHERE id = :id")
                .param("id", orderId).update();
        reconciler.reconcile();
        assertThat(orderStatus(orderId)).isEqualTo("REFUND_REQUIRED");
        return orderId;
    }

    private ResponseEntity<String> checkout(long seatId, String holder) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        return http.postForEntity("/api/checkout",
                new HttpEntity<>(Map.of("seatId", seatId, "holderId", holder), headers), String.class);
    }

    /** Marks an already-published outbox event as unpublished, so the relay sends it again. */
    private void republish(long orderId, String eventType) {
        jdbc.sql("UPDATE outbox_events SET published_at = NULL WHERE aggregate_id = :id AND event_type = :type")
                .param("id", String.valueOf(orderId)).param("type", eventType).update();
        relay.publishPending();
    }

    private Message awaitDeadLetter(String dlq, long orderId) {
        String expectedId = "outbox-" + outboxId(orderId, "OrderConfirmed");
        Message[] found = new Message[1];
        await().atMost(WAIT).until(() -> {
            Message m = rabbit.receive(dlq, 500);
            if (m != null && expectedId.equals(m.getMessageProperties().getMessageId())) {
                found[0] = m;
                return true;
            }
            return false;
        });
        return found[0];
    }

    private double workerCount(String consumer, String result) {
        var counter = meters.find("seatrush.worker.messages").tag("consumer", consumer).tag("result", result).counter();
        return counter == null ? 0 : counter.count();
    }

    private long outboxId(long orderId, String type) {
        return jdbc.sql("SELECT id FROM outbox_events WHERE aggregate_id = :id AND event_type = :type")
                .param("id", String.valueOf(orderId)).param("type", type).query(Long.class).single();
    }

    private int emails(long orderId, String template) {
        return jdbc.sql("SELECT count(*) FROM sent_emails WHERE order_id = :id AND template = :t")
                .param("id", orderId).param("t", template).query(Integer.class).single();
    }

    private int receipts(long orderId) {
        return jdbc.sql("SELECT count(*) FROM receipts WHERE order_id = :id")
                .param("id", orderId).query(Integer.class).single();
    }

    private int refunds(long orderId) {
        return jdbc.sql("SELECT count(*) FROM mock_provider_refunds WHERE idempotency_key = :key")
                .param("key", "refund-order-" + orderId).query(Integer.class).single();
    }

    private int processedCount(String messageId) {
        return jdbc.sql("SELECT count(*) FROM processed_messages WHERE message_id = :id")
                .param("id", messageId).query(Integer.class).single();
    }

    private String orderStatus(long orderId) {
        return jdbc.sql("SELECT status FROM orders WHERE id = :id").param("id", orderId).query(String.class).single();
    }
}
