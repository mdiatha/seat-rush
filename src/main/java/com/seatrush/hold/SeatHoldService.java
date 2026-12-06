package com.seatrush.hold;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Entry point for holds: routes to the chosen strategy and records metrics.
 *
 * <p>Metrics (all tagged with {@code strategy}):
 * <ul>
 *   <li>{@code seatrush.hold} timer, also tagged with {@code outcome}: latency and counts</li>
 *   <li>{@code seatrush.hold.attempts}: database attempts per request (optimistic retries)</li>
 * </ul>
 */
@Service
public class SeatHoldService {

    private static final String RELEASE = """
            UPDATE seats
               SET status = 'AVAILABLE', held_by = NULL, hold_expires_at = NULL,
                   version = version + 1, updated_at = now()
             WHERE id = :id AND status = 'HELD' AND held_by = :holder
            """;

    private final Map<HoldStrategy, SeatHolder> holders = new EnumMap<>(HoldStrategy.class);
    private final HoldProperties properties;
    private final JdbcClient jdbc;
    private final MeterRegistry meters;

    public SeatHoldService(List<SeatHolder> holderBeans, HoldProperties properties,
                           JdbcClient jdbc, MeterRegistry meters) {
        holderBeans.forEach(h -> holders.put(h.strategy(), h));
        for (HoldStrategy s : HoldStrategy.values()) {
            if (!holders.containsKey(s)) {
                throw new IllegalStateException("No SeatHolder registered for " + s);
            }
        }
        this.properties = properties;
        this.jdbc = jdbc;
        this.meters = meters;
    }

    public HoldResult hold(long seatId, String holderId, HoldStrategy strategy) {
        Timer.Sample sample = Timer.start(meters);
        String outcome = "ERROR";
        try {
            HoldResult result = holders.get(strategy).hold(seatId, holderId, properties.ttl());
            outcome = result.outcome().name();
            DistributionSummary.builder("seatrush.hold.attempts")
                    .tag("strategy", strategy.name())
                    .register(meters)
                    .record(result.attempts());
            return result;
        } finally {
            sample.stop(Timer.builder("seatrush.hold")
                    .description("Time to attempt a seat hold")
                    .tag("strategy", strategy.name())
                    .tag("outcome", outcome)
                    .register(meters));
        }
    }

    /** Releases a hold early. Only the current holder can release it. */
    public boolean release(long seatId, String holderId) {
        return jdbc.sql(RELEASE).param("id", seatId).param("holder", holderId).update() == 1;
    }
}
