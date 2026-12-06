package com.seatrush.order;

import java.util.Map;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.seatrush.payment.ChargeOutcome;
import com.seatrush.payment.PaymentClient;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Checkout: turn a held seat into a paid order, safely under retries and failures.
 *
 * <pre>
 *  1. claim the Idempotency-Key           (a retry replays the stored response)
 *  2. start the order: check + extend hold, insert PENDING_PAYMENT order  [transaction]
 *  3. charge the provider with key order-&lt;id&gt;   (NOT inside a DB transaction: never
 *                                                hold locks while waiting on the network)
 *  4. apply the result via OrderFinalizer     [transaction, + outbox event]
 *  5. store the response on the Idempotency-Key
 * </pre>
 *
 * If step 3 times out, the order stays PENDING_PAYMENT and the client gets 202. A webhook
 * or the reconciliation job settles it later; the client polls GET /api/orders/{id}.
 */
@Service
public class CheckoutService {

    /** What the controller sends back: HTTP status + JSON body. */
    public record Reply(int status, String body, boolean replayed) {
    }

    public record OrderResponse(long orderId, long seatId, String holderId, String status,
                                int amountCents, String chargeId, String failureReason) {

        static OrderResponse of(Order o) {
            return new OrderResponse(o.id(), o.seatId(), o.holderId(), o.status().name(),
                    o.amountCents(), o.providerChargeId(), o.failureReason());
        }
    }

    private final IdempotencyService idempotency;
    private final OrderService orders;
    private final OrderFinalizer finalizer;
    private final PaymentClient payments;
    private final ObjectMapper json;

    public CheckoutService(IdempotencyService idempotency, OrderService orders, OrderFinalizer finalizer,
                           PaymentClient payments, ObjectMapper json) {
        this.idempotency = idempotency;
        this.orders = orders;
        this.finalizer = finalizer;
        this.payments = payments;
        this.json = json;
    }

    public Reply checkout(String holderId, String idempotencyKey, long seatId) {
        String requestHash = IdempotencyService.hash("checkout|" + seatId + "|" + holderId);

        switch (idempotency.claim(holderId, idempotencyKey, requestHash)) {
            case IdempotencyService.Claim.Replay replay -> {
                return new Reply(replay.status(), replay.body(), true);
            }
            case IdempotencyService.Claim.InProgress ignored -> {
                return new Reply(409, error("IDEMPOTENCY_KEY_IN_PROGRESS",
                        "A request with this Idempotency-Key is still running. Retry shortly."), false);
            }
            case IdempotencyService.Claim.Mismatch ignored -> {
                return new Reply(422, error("IDEMPOTENCY_KEY_REUSED",
                        "This Idempotency-Key was already used for a different request."), false);
            }
            case IdempotencyService.Claim.Proceed ignored -> {
                // fall through to run checkout
            }
        }

        Reply reply;
        try {
            reply = run(holderId, seatId);
        } catch (RuntimeException e) {
            // Unexpected failure: free the key so the client's retry runs again instead of
            // waiting out the lock. Safe, because every step below is itself idempotent.
            idempotency.release(holderId, idempotencyKey);
            throw e;
        }
        idempotency.complete(holderId, idempotencyKey, reply.status(), reply.body());
        return reply;
    }

    private Reply run(String holderId, long seatId) {
        OrderService.Start start;
        try {
            start = orders.start(seatId, holderId);
        } catch (DuplicateKeyException e) {
            return new Reply(409, error("SEAT_PAYMENT_IN_PROGRESS",
                    "Another buyer is completing payment for this seat."), false);
        }

        Order order = switch (start) {
            case OrderService.Start.HoldInvalid ignored -> null;
            case OrderService.Start.Created created -> created.order();
            case OrderService.Start.Existing existing -> existing.order();
        };
        if (order == null) {
            return new Reply(409, error("HOLD_NOT_VALID",
                    "You don't hold this seat, or your hold expired. Hold it again first."), false);
        }

        if (order.status() == Order.Status.PENDING_PAYMENT) {
            // Same provider key every time, so even a resumed or retried order is charged at most once.
            ChargeOutcome outcome = payments.charge(order.id(), order.amountCents());
            order = switch (outcome) {
                case ChargeOutcome.Succeeded s -> finalizer.markPaid(order.id(), s.chargeId());
                case ChargeOutcome.Declined d -> finalizer.markFailed(order.id(), d.chargeId(), d.reason());
                // Unknown: don't guess. Re-read: a webhook may already have settled it meanwhile.
                case ChargeOutcome.Unknown u -> orders.find(order.id()).orElseThrow();
            };
        }
        return reply(order);
    }

    private Reply reply(Order order) {
        int status = switch (order.status()) {
            case CONFIRMED -> 201;
            case PENDING_PAYMENT -> 202;       // accepted, outcome not known yet
            case FAILED -> 402;                // payment required: card declined
            case REFUND_REQUIRED, REFUNDED -> 409; // paid, but the seat was lost; refund flagged/issued
        };
        return new Reply(status, write(OrderResponse.of(order)), false);
    }

    private String error(String code, String message) {
        return write(Map.of("error", code, "message", message));
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
