package com.seatrush.hold;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Optimistic locking: read without locking, then write only if nothing changed.
 *
 * <p>The UPDATE includes {@code AND version = :version}. If another buyer changed
 * the seat in between, the version no longer matches and zero rows are updated:
 * we lost the race, so re-read and try again (up to the configured retries).
 * No locks are held between the read and the write. That's cheap when contention
 * is low, and wasteful when many buyers fight over the same seat.
 */
@Component
class OptimisticSeatHolder implements SeatHolder {

    private static final String READ = """
            SELECT version, (status = 'AVAILABLE' OR (status = 'HELD' AND hold_expires_at < now())) AS claimable
              FROM seats
             WHERE id = :id
            """;

    private static final String CLAIM = "UPDATE seats " + SeatSql.SET_HELD
            + " WHERE id = :id AND version = :version RETURNING hold_expires_at";

    private record Snapshot(long version, boolean claimable) {
    }

    private final JdbcClient jdbc;
    private final HoldProperties properties;

    OptimisticSeatHolder(JdbcClient jdbc, HoldProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    @Override
    public HoldStrategy strategy() {
        return HoldStrategy.OPTIMISTIC;
    }

    @Override
    public HoldResult hold(long seatId, String holderId, Duration ttl) {
        int maxAttempts = 1 + properties.optimisticMaxRetries();

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            Optional<Snapshot> snapshot = jdbc.sql(READ)
                    .param("id", seatId)
                    .query((rs, n) -> new Snapshot(rs.getLong("version"), rs.getBoolean("claimable")))
                    .optional();

            if (snapshot.isEmpty()) {
                return HoldResult.notFound(seatId, holderId, attempt);
            }
            if (!snapshot.get().claimable()) {
                return HoldResult.unavailable(seatId, holderId, attempt);
            }

            Optional<Instant> expiresAt = jdbc.sql(CLAIM)
                    .param("holder", holderId)
                    .param("ttlSeconds", SeatSql.seconds(ttl))
                    .param("id", seatId)
                    .param("version", snapshot.get().version())
                    .query(SeatSql::expiresAt)
                    .optional();

            if (expiresAt.isPresent()) {
                return HoldResult.held(seatId, holderId, expiresAt.get(), attempt);
            }
            // Version changed under us: someone else wrote first. Loop and re-read.
        }
        return HoldResult.unavailable(seatId, holderId, maxAttempts);
    }
}
