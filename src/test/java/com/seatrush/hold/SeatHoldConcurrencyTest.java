package com.seatrush.hold;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.seatrush.PostgresTestBase;
import com.seatrush.TestEvents;
import com.seatrush.event.EventService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The core guarantee of the whole project: a seat is never held by two buyers at once,
 * whichever locking strategy is used. Every strategy must pass every test here.
 */
class SeatHoldConcurrencyTest extends PostgresTestBase {

    private static final int THREADS = 64;

    @Autowired
    SeatHoldService holds;

    @Autowired
    EventService events;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    HoldExpirySweeper sweeper;

    @ParameterizedTest
    @EnumSource(HoldStrategy.class)
    void exactlyOneBuyerWinsWhenEveryoneWantsTheSameSeat(HoldStrategy strategy) throws Exception {
        long seatId = TestEvents.eventWithSeats(events, jdbc, 1).get(0);
        int buyers = 300;

        List<HoldResult> results = race(buyers, i -> holds.hold(seatId, "buyer-" + i, strategy));

        List<HoldResult> winners = results.stream().filter(HoldResult::isHeld).toList();
        assertThat(winners).hasSize(1);
        assertThat(results).filteredOn(r -> r.outcome() == HoldResult.Outcome.UNAVAILABLE)
                .hasSize(buyers - 1);
        // The database agrees with what the winner was told.
        assertThat(TestEvents.heldBy(jdbc, seatId)).isEqualTo(winners.get(0).holderId());
    }

    @ParameterizedTest
    @EnumSource(HoldStrategy.class)
    void noSeatIsEverHeldTwiceWhenBuyersSpreadAcrossManySeats(HoldStrategy strategy) throws Exception {
        List<Long> seatIds = TestEvents.eventWithSeats(events, jdbc, 100);
        int attempts = 2_000;
        Random random = new Random(42);
        long[] targets = new long[attempts];
        for (int i = 0; i < attempts; i++) {
            targets[i] = seatIds.get(random.nextInt(seatIds.size()));
        }

        List<HoldResult> results = race(attempts, i -> holds.hold(targets[i], "buyer-" + i, strategy));

        Map<Long, String> winnerBySeat = new HashMap<>();
        for (HoldResult r : results) {
            if (r.isHeld()) {
                String previous = winnerBySeat.put(r.seatId(), r.holderId());
                assertThat(previous)
                        .as("seat %d was reported held to two buyers", r.seatId())
                        .isNull();
            }
        }
        // Every seat that anyone targeted got exactly one winner...
        long targetedSeats = java.util.Arrays.stream(targets).distinct().count();
        assertThat(winnerBySeat).hasSize((int) targetedSeats);
        // ...and the database records the same winner the API reported.
        winnerBySeat.forEach((seatId, holder) ->
                assertThat(TestEvents.heldBy(jdbc, seatId)).isEqualTo(holder));
    }

    @ParameterizedTest
    @EnumSource(HoldStrategy.class)
    void anExpiredHoldCanBeClaimedBySomeoneElse(HoldStrategy strategy) {
        long seatId = TestEvents.eventWithSeats(events, jdbc, 1).get(0);
        assertThat(holds.hold(seatId, "first", strategy).isHeld()).isTrue();
        assertThat(holds.hold(seatId, "second", strategy).outcome())
                .isEqualTo(HoldResult.Outcome.UNAVAILABLE);

        expireHold(seatId);

        assertThat(holds.hold(seatId, "second", strategy).isHeld()).isTrue();
        assertThat(TestEvents.heldBy(jdbc, seatId)).isEqualTo("second");
    }

    @ParameterizedTest
    @EnumSource(HoldStrategy.class)
    void unknownSeatIsReportedAsNotFound(HoldStrategy strategy) {
        assertThat(holds.hold(Long.MAX_VALUE, "buyer", strategy).outcome())
                .isEqualTo(HoldResult.Outcome.NOT_FOUND);
    }

    @Test
    void onlyTheHolderCanReleaseAHold() {
        long seatId = TestEvents.eventWithSeats(events, jdbc, 1).get(0);
        holds.hold(seatId, "owner", HoldStrategy.ATOMIC);

        assertThat(holds.release(seatId, "someone-else")).isFalse();
        assertThat(TestEvents.heldBy(jdbc, seatId)).isEqualTo("owner");

        assertThat(holds.release(seatId, "owner")).isTrue();
        assertThat(TestEvents.heldBy(jdbc, seatId)).isNull();
    }

    @Test
    void sweeperReleasesOnlyExpiredHolds() {
        List<Long> seats = TestEvents.eventWithSeats(events, jdbc, 2);
        holds.hold(seats.get(0), "expired", HoldStrategy.ATOMIC);
        holds.hold(seats.get(1), "active", HoldStrategy.ATOMIC);
        expireHold(seats.get(0));

        sweeper.releaseExpiredHolds();

        assertThat(TestEvents.heldBy(jdbc, seats.get(0))).isNull();
        assertThat(TestEvents.heldBy(jdbc, seats.get(1))).isEqualTo("active");
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    /** Backdates a hold so it counts as expired, instead of sleeping in the test. */
    private void expireHold(long seatId) {
        jdbc.sql("UPDATE seats SET hold_expires_at = now() - interval '1 second' WHERE id = :id")
                .param("id", seatId)
                .update();
    }

    interface Attempt {
        HoldResult run(int index);
    }

    /**
     * Runs {@code count} attempts on {@link #THREADS} threads, all released by the same
     * start signal so they really collide, and returns every result.
     */
    private static List<HoldResult> race(int count, Attempt attempt) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<HoldResult>> futures = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                final int index = i;
                Callable<HoldResult> task = () -> {
                    start.await();
                    return attempt.run(index);
                };
                futures.add(pool.submit(task));
            }
            start.countDown();
            List<HoldResult> results = new ArrayList<>(count);
            for (Future<HoldResult> f : futures) {
                results.add(f.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
