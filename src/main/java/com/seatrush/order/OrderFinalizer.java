package com.seatrush.order;

import java.util.Map;
import java.util.Optional;

import com.seatrush.outbox.OutboxWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The ONE place that applies payment results to orders. Three paths call it: the
 * checkout request itself, provider webhooks, and the reconciliation job. They can
 * race and repeat, so every method is idempotent:
 *
 * <ul>
 *   <li>the order row is locked ({@code FOR UPDATE}) so concurrent callers take turns</li>
 *   <li>each transition checks the current status first, so repeats are no-ops</li>
 *   <li>the state change and its outbox event commit in the same transaction</li>
 * </ul>
 */
@Service
public class OrderFinalizer {

    private static final Logger log = LoggerFactory.getLogger(OrderFinalizer.class);

    private static final String LOCK_ORDER = "SELECT " + Order.COLUMNS + " FROM orders WHERE id = :id FOR UPDATE";

    /** Sell the seat only if this buyer still holds it. Their hold may have expired and been re-sold. */
    private static final String SELL_SEAT = """
            UPDATE seats
               SET status = 'SOLD', hold_expires_at = NULL, version = version + 1, updated_at = now()
             WHERE id = :seatId AND status = 'HELD' AND held_by = :holderId
            """;

    private static final String OTHER_LIVE_ORDER = """
            SELECT EXISTS (SELECT 1 FROM orders
                            WHERE seat_id = :seatId AND id <> :orderId
                              AND status IN ('PENDING_PAYMENT', 'CONFIRMED'))
            """;

    private static final String SET_STATUS = """
            UPDATE orders
               SET status = :status, provider_charge_id = COALESCE(:chargeId, provider_charge_id),
                   failure_reason = :reason, updated_at = now()
             WHERE id = :id
            """;

    private final JdbcClient jdbc;
    private final OutboxWriter outbox;

    public OrderFinalizer(JdbcClient jdbc, OutboxWriter outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    /**
     * The provider says the money was taken. Confirm the order and sell the seat, or,
     * if the seat is no longer ours to sell, flag the order for a refund.
     * Also accepts FAILED orders: a success that arrives after a decline (out-of-order
     * webhooks) still means money moved, so it must be handled, not ignored.
     */
    @Transactional
    public Order markPaid(long orderId, String chargeId) {
        Order order = lock(orderId);
        if (order.status() == Order.Status.CONFIRMED || order.status() == Order.Status.REFUND_REQUIRED
                || order.status() == Order.Status.REFUNDED) {
            return order; // already settled: duplicate or late notification
        }

        boolean anotherLiveOrder = Boolean.TRUE.equals(jdbc.sql(OTHER_LIVE_ORDER)
                .param("seatId", order.seatId())
                .param("orderId", orderId)
                .query(Boolean.class)
                .single());
        int sold = anotherLiveOrder ? 0 : jdbc.sql(SELL_SEAT)
                .param("seatId", order.seatId())
                .param("holderId", order.holderId())
                .update();

        if (sold == 1) {
            setStatus(orderId, Order.Status.CONFIRMED, chargeId, null);
            outbox.append("order", orderId, "OrderConfirmed", Map.of(
                    "orderId", orderId, "seatId", order.seatId(), "holderId", order.holderId(),
                    "amountCents", order.amountCents(), "chargeId", chargeId));
        } else {
            log.warn("order.refund_required order={} seat={}: paid, but seat no longer held by buyer",
                    orderId, order.seatId());
            setStatus(orderId, Order.Status.REFUND_REQUIRED, chargeId, "SEAT_NO_LONGER_HELD");
            outbox.append("order", orderId, "RefundRequired", Map.of(
                    "orderId", orderId, "seatId", order.seatId(), "holderId", order.holderId(),
                    "amountCents", order.amountCents(), "chargeId", chargeId));
        }
        return lock(orderId);
    }

    /**
     * The provider declined, or no charge was ever made. Only a PENDING order can fail:
     * a decline that arrives after a success is stale and ignored. The buyer keeps
     * their hold until it expires, so they can retry with another card.
     */
    @Transactional
    public Order markFailed(long orderId, String chargeId, String reason) {
        Order order = lock(orderId);
        if (order.status() != Order.Status.PENDING_PAYMENT) {
            return order;
        }
        setStatus(orderId, Order.Status.FAILED, chargeId, reason);
        outbox.append("order", orderId, "PaymentFailed", Map.of(
                "orderId", orderId, "seatId", order.seatId(), "holderId", order.holderId(),
                "reason", String.valueOf(reason)));
        return lock(orderId);
    }

    private Order lock(long orderId) {
        Optional<Order> order = jdbc.sql(LOCK_ORDER).param("id", orderId).query(Order::map).optional();
        return order.orElseThrow(() -> new IllegalArgumentException("Order " + orderId + " not found"));
    }

    private void setStatus(long orderId, Order.Status status, String chargeId, String reason) {
        jdbc.sql(SET_STATUS)
                .param("id", orderId)
                .param("status", status.name())
                .param("chargeId", chargeId)
                .param("reason", reason)
                .update();
    }
}
