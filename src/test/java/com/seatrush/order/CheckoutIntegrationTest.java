package com.seatrush.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.fasterxml.jackson.databind.JsonNode;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * End-to-end checkout over real HTTP, with the mock provider failing on purpose.
 * The invariant behind every test: a buyer is never charged twice, and a seat is
 * never confirmed without a successful charge.
 */
class CheckoutIntegrationTest extends WebTestBase {

    @Autowired TestRestTemplate http;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient jdbc;
    @Autowired EventService events;
    @Autowired SeatHoldService holds;
    @Autowired MockProviderBehavior provider;
    @Autowired PaymentReconciler reconciler;
    @Autowired OutboxRelay outboxRelay;

    @AfterEach
    void resetProvider() {
        provider.reset();
    }

    @Test
    void successfulCheckoutConfirmsOrderSellsSeatAndRecordsEvent() throws Exception {
        long seat = heldSeat("alice");

        ResponseEntity<String> response = checkout(seat, "alice", newKey());

        assertThat(response.getStatusCode().value()).isEqualTo(201);
        long orderId = body(response).get("orderId").asLong();
        assertThat(body(response).get("status").asText()).isEqualTo("CONFIRMED");
        assertThat(seatStatus(seat)).isEqualTo("SOLD");
        assertThat(chargesFor(orderId)).isEqualTo(1);
        assertThat(outboxEvents(orderId, "OrderConfirmed")).isEqualTo(1);

        outboxRelay.publishPending();
        assertThat(unpublishedEvents(orderId)).isZero();
    }

    @Test
    void concurrentRetriesWithTheSameKeyChargeExactlyOnce() throws Exception {
        long seat = heldSeat("bob");
        String key = newKey();

        List<ResponseEntity<String>> responses = parallel(10, () -> checkout(seat, "bob", key));

        // Each copy either ran checkout, replayed its result, or was told "in progress".
        assertThat(responses).allSatisfy(r -> assertThat(r.getStatusCode().value()).isIn(201, 409));
        Set<Long> orderIds = new java.util.HashSet<>();
        for (ResponseEntity<String> r : responses) {
            if (r.getStatusCode().value() == 201) {
                orderIds.add(body(r).get("orderId").asLong());
            }
        }
        assertThat(orderIds).hasSize(1);

        // A later retry replays the stored response.
        ResponseEntity<String> retry = checkout(seat, "bob", key);
        assertThat(retry.getStatusCode().value()).isEqualTo(201);
        assertThat(retry.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");

        long orderId = orderIds.iterator().next();
        assertThat(ordersForSeat(seat)).isEqualTo(1);
        assertThat(chargesFor(orderId)).isEqualTo(1);
    }

    @Test
    void reusingAKeyForADifferentRequestIsRejected() throws Exception {
        long seat1 = heldSeat("carol");
        long seat2 = heldSeat("carol");
        String key = newKey();

        assertThat(checkout(seat1, "carol", key).getStatusCode().value()).isEqualTo(201);
        ResponseEntity<String> reused = checkout(seat2, "carol", key);

        assertThat(reused.getStatusCode().value()).isEqualTo(422);
        assertThat(seatStatus(seat2)).isEqualTo("HELD");
    }

    @Test
    void declinedPaymentFailsTheOrderAndTheBuyerCanRetryWithANewKey() throws Exception {
        long seat = heldSeat("dave");
        provider.forceNext(Mode.DECLINE);

        ResponseEntity<String> declined = checkout(seat, "dave", newKey());

        assertThat(declined.getStatusCode().value()).isEqualTo(402);
        long failedOrder = body(declined).get("orderId").asLong();
        assertThat(orderStatus(failedOrder)).isEqualTo("FAILED");
        assertThat(outboxEvents(failedOrder, "PaymentFailed")).isEqualTo(1);
        assertThat(TestEvents.heldBy(jdbc, seat)).isEqualTo("dave"); // still theirs to retry

        ResponseEntity<String> retry = checkout(seat, "dave", newKey());
        assertThat(retry.getStatusCode().value()).isEqualTo(201);
        assertThat(seatStatus(seat)).isEqualTo("SOLD");
    }

    @Test
    void timeoutAfterChargingIsSettledByTheWebhook() throws Exception {
        long seat = heldSeat("erin");
        provider.forceNext(Mode.SUCCEED_THEN_SLOW_RESPONSE);

        ResponseEntity<String> response = checkout(seat, "erin", newKey());

        // We timed out waiting for the provider. Depending on whether the webhook landed
        // first, the client sees "confirmed" or "pending", never "failed".
        assertThat(response.getStatusCode().value()).isIn(201, 202);
        long orderId = body(response).get("orderId").asLong();
        await().atMost(Duration.ofSeconds(5)).until(() -> orderStatus(orderId).equals("CONFIRMED"));
        assertThat(chargesFor(orderId)).isEqualTo(1);
        assertThat(outboxEvents(orderId, "OrderConfirmed")).isEqualTo(1);
    }

    @Test
    void lostWebhookIsCaughtByReconciliation() throws Exception {
        long seat = heldSeat("frank");
        provider.setWebhooksEnabled(false);
        provider.forceNext(Mode.SUCCEED_THEN_SLOW_RESPONSE);

        ResponseEntity<String> response = checkout(seat, "frank", newKey());

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        long orderId = body(response).get("orderId").asLong();
        assertThat(orderStatus(orderId)).isEqualTo("PENDING_PAYMENT");

        makeOrderOld(orderId);
        reconciler.reconcile();

        assertThat(orderStatus(orderId)).isEqualTo("CONFIRMED");
        assertThat(seatStatus(seat)).isEqualTo("SOLD");
        assertThat(chargesFor(orderId)).isEqualTo(1);
    }

    @Test
    void duplicateWebhookIsAppliedOnce() throws Exception {
        long orderId = pendingOrderWithoutWebhooks("gina");
        String chargeId = providerChargeId(orderId);
        Map<String, Object> event = webhook("evt_dup_" + orderId, "charge.succeeded", orderId, chargeId);

        JsonNode first = postWebhook(event);
        JsonNode second = postWebhook(event);

        assertThat(first.get("duplicate").asBoolean()).isFalse();
        assertThat(second.get("duplicate").asBoolean()).isTrue();
        assertThat(orderStatus(orderId)).isEqualTo("CONFIRMED");
        assertThat(outboxEvents(orderId, "OrderConfirmed")).isEqualTo(1);
    }

    @Test
    void staleDeclineArrivingAfterSuccessIsIgnored() throws Exception {
        long orderId = pendingOrderWithoutWebhooks("hank");
        String chargeId = providerChargeId(orderId);

        postWebhook(webhook("evt_ok_" + orderId, "charge.succeeded", orderId, chargeId));
        postWebhook(webhook("evt_late_" + orderId, "charge.declined", orderId, chargeId));

        assertThat(orderStatus(orderId)).isEqualTo("CONFIRMED");
        assertThat(outboxEvents(orderId, "PaymentFailed")).isZero();
    }

    @Test
    void paymentThatSucceedsAfterTheSeatWasLostIsFlaggedForRefund() throws Exception {
        long orderId = pendingOrderWithoutWebhooks("ivy");
        long seat = seatOf(orderId);

        // Ivy's hold expires while her payment is stuck, and Jack grabs the seat.
        jdbc.sql("UPDATE seats SET hold_expires_at = now() - interval '1 second' WHERE id = :id")
                .param("id", seat).update();
        assertThat(holds.hold(seat, "jack", HoldStrategy.ATOMIC).isHeld()).isTrue();

        // Jack can't start paying while Ivy's order is still live (partial unique index).
        ResponseEntity<String> jack = checkout(seat, "jack", newKey());
        assertThat(jack.getStatusCode().value()).isEqualTo(409);
        assertThat(body(jack).get("error").asText()).isEqualTo("SEAT_PAYMENT_IN_PROGRESS");

        // Ivy's charge turns out to have succeeded.
        makeOrderOld(orderId);
        reconciler.reconcile();

        assertThat(orderStatus(orderId)).isEqualTo("REFUND_REQUIRED");
        assertThat(outboxEvents(orderId, "RefundRequired")).isEqualTo(1);
        assertThat(TestEvents.heldBy(jdbc, seat)).isEqualTo("jack");
        assertThat(seatStatus(seat)).isEqualTo("HELD");
    }

    @Test
    void checkoutWithoutAValidHoldIsRejected() throws Exception {
        long seat = TestEvents.eventWithSeats(events, jdbc, 1).get(0);

        ResponseEntity<String> response = checkout(seat, "nobody", newKey());

        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(body(response).get("error").asText()).isEqualTo("HOLD_NOT_VALID");
        assertThat(ordersForSeat(seat)).isZero();
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private long heldSeat(String holder) {
        long seat = TestEvents.eventWithSeats(events, jdbc, 1).get(0);
        assertThat(holds.hold(seat, holder, HoldStrategy.ATOMIC).isHeld()).isTrue();
        return seat;
    }

    /** A PENDING order whose charge succeeded at the provider, but nobody has heard yet. */
    private long pendingOrderWithoutWebhooks(String holder) throws Exception {
        long seat = heldSeat(holder);
        provider.setWebhooksEnabled(false);
        provider.forceNext(Mode.SUCCEED_THEN_SLOW_RESPONSE);
        ResponseEntity<String> response = checkout(seat, holder, newKey());
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        return body(response).get("orderId").asLong();
    }

    private ResponseEntity<String> checkout(long seatId, String holder, String key) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Idempotency-Key", key);
        return http.postForEntity("/api/checkout",
                new HttpEntity<>(Map.of("seatId", seatId, "holderId", holder), headers), String.class);
    }

    private JsonNode postWebhook(Map<String, Object> event) throws Exception {
        ResponseEntity<String> r = http.postForEntity("/api/webhooks/payments", event, String.class);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        return json.readTree(r.getBody());
    }

    private static Map<String, Object> webhook(String eventId, String type, long orderId, String chargeId) {
        return Map.of("eventId", eventId, "type", type, "orderId", orderId, "chargeId", chargeId);
    }

    private JsonNode body(ResponseEntity<String> response) throws Exception {
        return json.readTree(response.getBody());
    }

    private static String newKey() {
        return UUID.randomUUID().toString();
    }

    private void makeOrderOld(long orderId) {
        jdbc.sql("UPDATE orders SET created_at = now() - interval '1 hour' WHERE id = :id")
                .param("id", orderId).update();
    }

    private String seatStatus(long seatId) {
        return jdbc.sql("SELECT status FROM seats WHERE id = :id").param("id", seatId).query(String.class).single();
    }

    private long seatOf(long orderId) {
        return jdbc.sql("SELECT seat_id FROM orders WHERE id = :id").param("id", orderId).query(Long.class).single();
    }

    private String orderStatus(long orderId) {
        return jdbc.sql("SELECT status FROM orders WHERE id = :id").param("id", orderId).query(String.class).single();
    }

    private int ordersForSeat(long seatId) {
        return jdbc.sql("SELECT count(*) FROM orders WHERE seat_id = :id")
                .param("id", seatId).query(Integer.class).single();
    }

    private int chargesFor(long orderId) {
        return jdbc.sql("SELECT count(*) FROM mock_provider_charges WHERE order_id = :id")
                .param("id", orderId).query(Integer.class).single();
    }

    private String providerChargeId(long orderId) {
        return jdbc.sql("SELECT id FROM mock_provider_charges WHERE order_id = :id")
                .param("id", orderId).query(String.class).single();
    }

    private int outboxEvents(long orderId, String type) {
        return jdbc.sql("SELECT count(*) FROM outbox_events WHERE aggregate_id = :id AND event_type = :type")
                .param("id", String.valueOf(orderId)).param("type", type).query(Integer.class).single();
    }

    private int unpublishedEvents(long orderId) {
        return jdbc.sql("SELECT count(*) FROM outbox_events WHERE aggregate_id = :id AND published_at IS NULL")
                .param("id", String.valueOf(orderId)).query(Integer.class).single();
    }

    private static <T> List<T> parallel(int copies, java.util.concurrent.Callable<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(copies);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < copies; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
