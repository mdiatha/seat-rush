package com.seatrush.hold;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;

/** SQL shared by the hold strategies, kept in one place so they stay comparable. */
final class SeatSql {

    private SeatSql() {
    }

    /**
     * A seat can be claimed when it's AVAILABLE, or HELD by a hold that already expired.
     * Expired holds count as free even before the sweeper gets to them.
     */
    static final String CLAIMABLE =
            "(status = 'AVAILABLE' OR (status = 'HELD' AND hold_expires_at < now()))";

    /** Fields every successful claim sets. Expiry uses the database clock. */
    static final String SET_HELD = """
            SET status = 'HELD',
                held_by = :holder,
                hold_expires_at = now() + make_interval(secs => CAST(:ttlSeconds AS double precision)),
                version = version + 1,
                updated_at = now()
            """;

    static final String EXISTS = "SELECT EXISTS (SELECT 1 FROM seats WHERE id = :id)";

    static Instant expiresAt(ResultSet rs, int rowNum) throws SQLException {
        return rs.getObject("hold_expires_at", OffsetDateTime.class).toInstant();
    }

    static double seconds(java.time.Duration ttl) {
        return ttl.toMillis() / 1000.0;
    }
}
