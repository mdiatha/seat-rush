package com.seatrush.hold;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically turns expired holds back into AVAILABLE seats.
 *
 * <p>Correctness doesn't depend on this job: the hold strategies already treat an
 * expired hold as claimable. The sweeper just keeps the data tidy and the counts honest.
 *
 * <p>Race worth understanding: a buyer may claim an expired seat at the same moment
 * the sweeper releases it. Both are UPDATEs on the same row, so Postgres serializes
 * them. Whichever runs second re-checks its WHERE clause against the committed row
 * and skips it if it no longer matches. Neither can overwrite the other.
 */
@Component
class HoldExpirySweeper {

    private static final Logger log = LoggerFactory.getLogger(HoldExpirySweeper.class);

    private static final String SWEEP = """
            UPDATE seats
               SET status = 'AVAILABLE', held_by = NULL, hold_expires_at = NULL,
                   version = version + 1, updated_at = now()
             WHERE status = 'HELD' AND hold_expires_at < now()
            """;

    private final JdbcClient jdbc;
    private final Counter released;

    HoldExpirySweeper(JdbcClient jdbc, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.released = Counter.builder("seatrush.hold.expired")
                .description("Holds released by the expiry sweeper")
                .register(meters);
    }

    @Scheduled(fixedDelayString = "${seatrush.hold.sweep-interval:PT5S}")
    public void releaseExpiredHolds() {
        int count = jdbc.sql(SWEEP).update();
        if (count > 0) {
            released.increment(count);
            log.debug("Released {} expired holds", count);
        }
    }
}
