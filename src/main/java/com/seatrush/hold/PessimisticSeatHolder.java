package com.seatrush.hold;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Pessimistic locking: lock the row first, then decide.
 *
 * <p>{@code SELECT ... FOR UPDATE} makes every other buyer of this seat wait until
 * this transaction commits. Correct and easy to reason about, but under heavy
 * contention buyers queue on the lock while each holds a pooled connection, so
 * the connection pool can run dry. Watch for that in the benchmarks.
 */
@Component
class PessimisticSeatHolder implements SeatHolder {

    private static final String LOCK = """
            SELECT status, (status = 'AVAILABLE' OR (status = 'HELD' AND hold_expires_at < now())) AS claimable
              FROM seats
             WHERE id = :id
               FOR UPDATE
            """;

    private static final String CLAIM = "UPDATE seats " + SeatSql.SET_HELD
            + " WHERE id = :id RETURNING hold_expires_at";

    private final JdbcClient jdbc;

    PessimisticSeatHolder(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public HoldStrategy strategy() {
        return HoldStrategy.PESSIMISTIC;
    }

    @Override
    @Transactional
    public HoldResult hold(long seatId, String holderId, Duration ttl) {
        // Fail fast instead of waiting forever if the lock queue gets long.
        jdbc.sql("SET LOCAL lock_timeout = '5s'").update();

        Optional<Boolean> claimable = jdbc.sql(LOCK)
                .param("id", seatId)
                .query((rs, n) -> rs.getBoolean("claimable"))
                .optional();

        if (claimable.isEmpty()) {
            return HoldResult.notFound(seatId, holderId, 1);
        }
        if (!claimable.get()) {
            return HoldResult.unavailable(seatId, holderId, 1);
        }

        Instant expiresAt = jdbc.sql(CLAIM)
                .param("holder", holderId)
                .param("ttlSeconds", SeatSql.seconds(ttl))
                .param("id", seatId)
                .query(SeatSql::expiresAt)
                .single();
        return HoldResult.held(seatId, holderId, expiresAt, 1);
    }
}
