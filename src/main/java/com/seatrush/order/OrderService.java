package com.seatrush.order;

import java.util.List;
import java.util.Optional;

import com.seatrush.payment.PaymentProperties;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Creates orders and reads them back. Payment results are applied by {@link OrderFinalizer}. */
@Service
public class OrderService {

    /** Result of trying to start checkout for a seat. */
    public sealed interface Start {
        /** A new PENDING_PAYMENT order was created. */
        record Created(Order order) implements Start {
        }

        /** This buyer already has a live order for the seat (e.g. a retry with a new key). */
        record Existing(Order order) implements Start {
        }

        /** The buyer has no live hold on this seat (never held, expired, or someone else's). */
        record HoldInvalid() implements Start {
        }
    }

    /**
     * The buyer's hold must still be live. It's extended to cover the payment window,
     * so the seat can't expire out from under a buyer who's mid-payment.
     */
    private static final String EXTEND_HOLD = """
            UPDATE seats
               SET hold_expires_at = GREATEST(hold_expires_at,
                       now() + make_interval(secs => CAST(:windowSeconds AS double precision))),
                   version = version + 1,
                   updated_at = now()
             WHERE id = :seatId AND status = 'HELD' AND held_by = :holderId AND hold_expires_at > now()
            RETURNING price_cents
            """;

    private static final String LIVE_ORDER_FOR_BUYER = "SELECT " + Order.COLUMNS
            + " FROM orders WHERE seat_id = :seatId AND holder_id = :holderId"
            + " AND status IN ('PENDING_PAYMENT', 'CONFIRMED')";

    private static final String INSERT = """
            INSERT INTO orders (seat_id, holder_id, amount_cents, status)
            VALUES (:seatId, :holderId, :amountCents, 'PENDING_PAYMENT')
            RETURNING %s
            """.formatted(Order.COLUMNS);

    private final JdbcClient jdbc;
    private final PaymentProperties payments;

    public OrderService(JdbcClient jdbc, PaymentProperties payments) {
        this.jdbc = jdbc;
        this.payments = payments;
    }

    /**
     * Starts checkout in one transaction: verify and extend the hold, then insert the order.
     *
     * @throws org.springframework.dao.DuplicateKeyException if another buyer still has a
     *         live order for this seat (the partial unique index on orders rejects it)
     */
    @Transactional
    public Start start(long seatId, String holderId) {
        Optional<Integer> price = jdbc.sql(EXTEND_HOLD)
                .param("windowSeconds", payments.paymentWindow().toMillis() / 1000.0)
                .param("seatId", seatId)
                .param("holderId", holderId)
                .query(Integer.class)
                .optional();

        Optional<Order> existing = jdbc.sql(LIVE_ORDER_FOR_BUYER)
                .param("seatId", seatId)
                .param("holderId", holderId)
                .query(Order::map)
                .optional();
        if (existing.isPresent()) {
            return new Start.Existing(existing.get());
        }
        if (price.isEmpty()) {
            return new Start.HoldInvalid();
        }

        Order created = jdbc.sql(INSERT)
                .param("seatId", seatId)
                .param("holderId", holderId)
                .param("amountCents", price.get())
                .query(Order::map)
                .single();
        return new Start.Created(created);
    }

    public Optional<Order> find(long orderId) {
        return jdbc.sql("SELECT " + Order.COLUMNS + " FROM orders WHERE id = :id")
                .param("id", orderId)
                .query(Order::map)
                .optional();
    }

    /** Pending orders old enough that we should ask the provider what happened. */
    public List<Order> pendingOlderThan(double seconds, int limit) {
        return jdbc.sql("SELECT " + Order.COLUMNS + " FROM orders"
                        + " WHERE status = 'PENDING_PAYMENT'"
                        + " AND created_at < now() - make_interval(secs => CAST(:seconds AS double precision))"
                        + " ORDER BY created_at LIMIT :limit")
                .param("seconds", seconds)
                .param("limit", limit)
                .query(Order::map)
                .list();
    }
}
