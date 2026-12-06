package com.seatrush.mockprovider;

import java.util.Optional;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * A fake payment provider (think Stripe) served from this same app under /mock-provider.
 * It is deliberately unreliable (see MockProviderBehavior) but honours idempotency keys
 * the way real providers do: the same key never creates a second charge.
 *
 * <p>Everything about it is "external": the application only reaches it over HTTP and
 * never reads its table directly.
 */
@RestController
@RequestMapping("/mock-provider")
class MockProviderController {

    record ChargeRequest(long orderId, int amountCents) {
    }

    record Charge(String chargeId, String status, String reason) {
    }

    private static final String FIND = """
            SELECT id, status FROM mock_provider_charges WHERE idempotency_key = :key
            """;

    private static final String INSERT = """
            INSERT INTO mock_provider_charges (id, idempotency_key, order_id, amount_cents, status)
            VALUES (:id, :key, :orderId, :amountCents, :status)
            ON CONFLICT (idempotency_key) DO NOTHING
            """;

    private final JdbcClient jdbc;
    private final MockProviderBehavior behavior;
    private final MockProviderProperties properties;
    private final MockWebhookSender webhooks;

    MockProviderController(JdbcClient jdbc, MockProviderBehavior behavior,
                           MockProviderProperties properties, MockWebhookSender webhooks) {
        this.jdbc = jdbc;
        this.behavior = behavior;
        this.properties = properties;
        this.webhooks = webhooks;
    }

    @PostMapping("/charges")
    ResponseEntity<Charge> charge(@RequestHeader("Idempotency-Key") String key,
                                  @RequestBody ChargeRequest request) throws InterruptedException {
        // Seen this key before? Return the original result: no new charge, no new webhook.
        Optional<Charge> existing = find(key);
        if (existing.isPresent()) {
            return respond(existing.get());
        }

        MockProviderBehavior.Mode mode = behavior.nextMode();
        String status = mode == MockProviderBehavior.Mode.DECLINE ? "DECLINED" : "SUCCEEDED";
        String chargeId = "ch_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);

        int inserted = jdbc.sql(INSERT)
                .param("id", chargeId)
                .param("key", key)
                .param("orderId", request.orderId())
                .param("amountCents", request.amountCents())
                .param("status", status)
                .update();
        if (inserted == 0) {
            // A concurrent request with the same key won the insert: return its charge.
            return respond(find(key).orElseThrow());
        }

        Charge charge = toCharge(chargeId, status);
        webhooks.schedule(status.equals("SUCCEEDED") ? "charge.succeeded" : "charge.declined",
                request.orderId(), chargeId, charge.reason());

        if (mode == MockProviderBehavior.Mode.SUCCEED_THEN_SLOW_RESPONSE) {
            // The money has moved; now make the caller's request time out.
            Thread.sleep(properties.slowResponse().toMillis());
        }
        return respond(charge);
    }

    /** GET /mock-provider/charges?idempotencyKey=order-42: what reconciliation asks. */
    @GetMapping("/charges")
    ResponseEntity<Charge> lookup(@RequestParam String idempotencyKey) {
        return find(idempotencyKey)
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    record RefundRequest(String chargeId, int amountCents) {
    }

    record Refund(String refundId, String chargeId, int amountCents) {
    }

    private static final String FIND_REFUND = """
            SELECT id, charge_id, amount_cents FROM mock_provider_refunds WHERE idempotency_key = :key
            """;

    private static final String INSERT_REFUND = """
            INSERT INTO mock_provider_refunds (id, idempotency_key, charge_id, amount_cents)
            VALUES (:id, :key, :chargeId, :amountCents)
            ON CONFLICT (idempotency_key) DO NOTHING
            """;

    /** POST /mock-provider/refunds: refunds a succeeded charge, at most once per Idempotency-Key. */
    @PostMapping("/refunds")
    ResponseEntity<?> refund(@RequestHeader("Idempotency-Key") String key, @RequestBody RefundRequest request) {
        Optional<Refund> existing = findRefund(key);
        if (existing.isPresent()) {
            return ResponseEntity.ok(existing.get());
        }
        boolean refundable = Boolean.TRUE.equals(jdbc.sql(
                        "SELECT EXISTS (SELECT 1 FROM mock_provider_charges WHERE id = :id AND status = 'SUCCEEDED')")
                .param("id", request.chargeId())
                .query(Boolean.class)
                .single());
        if (!refundable) {
            return ResponseEntity.unprocessableEntity().body(java.util.Map.of("error", "charge_not_refundable"));
        }
        jdbc.sql(INSERT_REFUND)
                .param("id", "re_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20))
                .param("key", key)
                .param("chargeId", request.chargeId())
                .param("amountCents", request.amountCents())
                .update();
        return ResponseEntity.ok(findRefund(key).orElseThrow());
    }

    private Optional<Refund> findRefund(String key) {
        return jdbc.sql(FIND_REFUND)
                .param("key", key)
                .query((rs, n) -> new Refund(rs.getString("id"), rs.getString("charge_id"), rs.getInt("amount_cents")))
                .optional();
    }

    private Optional<Charge> find(String key) {
        return jdbc.sql(FIND)
                .param("key", key)
                .query((rs, n) -> toCharge(rs.getString("id"), rs.getString("status")))
                .optional();
    }

    private static Charge toCharge(String chargeId, String status) {
        return new Charge(chargeId, status, "DECLINED".equals(status) ? "card_declined" : null);
    }

    private static ResponseEntity<Charge> respond(Charge charge) {
        return "DECLINED".equals(charge.status())
                ? ResponseEntity.status(402).body(charge)
                : ResponseEntity.ok(charge);
    }
}
