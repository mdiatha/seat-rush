package com.seatrush.hold;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Atomic conditional update: check and claim in ONE statement.
 *
 * <p>Postgres takes a row lock while it updates the seat. If two transactions race,
 * the second one waits for the first to commit, then re-checks the WHERE clause
 * against the new row version (under READ COMMITTED). The seat is no longer
 * claimable, so the second UPDATE matches zero rows. No double booking, no retry
 * loop, and only one round trip to the database.
 */
@Component
class AtomicSeatHolder implements SeatHolder {

    private static final String CLAIM = "UPDATE seats " + SeatSql.SET_HELD
            + " WHERE id = :id AND " + SeatSql.CLAIMABLE
            + " RETURNING hold_expires_at";

    private final JdbcClient jdbc;

    AtomicSeatHolder(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public HoldStrategy strategy() {
        return HoldStrategy.ATOMIC;
    }

    @Override
    public HoldResult hold(long seatId, String holderId, Duration ttl) {
        Optional<Instant> expiresAt = jdbc.sql(CLAIM)
                .param("holder", holderId)
                .param("ttlSeconds", SeatSql.seconds(ttl))
                .param("id", seatId)
                .query(SeatSql::expiresAt)
                .optional();

        if (expiresAt.isPresent()) {
            return HoldResult.held(seatId, holderId, expiresAt.get(), 1);
        }
        // Only on failure: one extra query to tell "taken" apart from "doesn't exist".
        boolean exists = Boolean.TRUE.equals(
                jdbc.sql(SeatSql.EXISTS).param("id", seatId).query(Boolean.class).single());
        return exists
                ? HoldResult.unavailable(seatId, holderId, 1)
                : HoldResult.notFound(seatId, holderId, 1);
    }
}
