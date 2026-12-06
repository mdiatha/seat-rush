package com.seatrush.hold;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import com.seatrush.PostgresTestBase;
import com.seatrush.TestEvents;
import com.seatrush.event.EventService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Compares the three locking strategies under different levels of contention, calling
 * the service directly (no HTTP) so the numbers reflect the database work.
 *
 * <p>Not part of the normal test run. Run it with:
 * <pre>mvn test -Dgroups=benchmark -Dsurefire.excludedGroups=none</pre>
 * and paste the printed table into the README. Numbers depend on your machine:
 * report them as "on an M-series MacBook, Postgres in Docker", not as absolutes.
 */
@Tag("benchmark")
class HoldStrategyBenchmark extends PostgresTestBase {

    private static final int THREADS = 64;

    private record Scenario(String name, int seats, int attempts) {
    }

    private static final List<Scenario> SCENARIOS = List.of(
            new Scenario("hot seat (everyone wants 1 seat)", 1, 3_000),
            new Scenario("hot section (50 seats)", 50, 5_000),
            new Scenario("spread out (5,000 seats)", 5_000, 5_000));

    @Autowired
    SeatHoldService holds;

    @Autowired
    EventService events;

    @Autowired
    JdbcClient jdbc;

    @Test
    void compareStrategies() throws Exception {
        // Warm up the JIT, the connection pool and Postgres caches once before measuring.
        run(HoldStrategy.ATOMIC, new Scenario("warm-up", 500, 2_000));

        StringBuilder table = new StringBuilder("""

                | Scenario | Strategy | Throughput (attempts/s) | p50 ms | p95 ms | p99 ms | Held | Rejected | Errors | Avg attempts |
                |---|---|---|---|---|---|---|---|---|---|
                """);
        for (Scenario scenario : SCENARIOS) {
            for (HoldStrategy strategy : HoldStrategy.values()) {
                table.append(run(strategy, scenario).row()).append('\n');
            }
        }
        System.out.println(table);
    }

    private record Result(Scenario scenario, HoldStrategy strategy, double seconds, long[] latenciesNanos,
                          int held, int rejected, int errors, double avgAttempts) {

        String row() {
            long[] sorted = latenciesNanos.clone();
            Arrays.sort(sorted);
            return String.format("| %s | %s | %,.0f | %.2f | %.2f | %.2f | %d | %d | %d | %.2f |",
                    scenario.name(), strategy, sorted.length / seconds,
                    percentileMs(sorted, 50), percentileMs(sorted, 95), percentileMs(sorted, 99),
                    held, rejected, errors, avgAttempts);
        }

        private static double percentileMs(long[] sorted, double p) {
            if (sorted.length == 0) {
                return 0;
            }
            int index = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
            return sorted[Math.max(0, Math.min(index, sorted.length - 1))] / 1_000_000.0;
        }
    }

    private Result run(HoldStrategy strategy, Scenario scenario) throws Exception {
        List<Long> seatIds = TestEvents.eventWithSeats(events, jdbc, scenario.seats());
        Random random = new Random(7);
        long[] targets = new long[scenario.attempts()];
        for (int i = 0; i < targets.length; i++) {
            targets[i] = seatIds.get(random.nextInt(seatIds.size()));
        }

        long[] latencies = new long[targets.length];
        AtomicInteger held = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        AtomicInteger totalAttempts = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>(targets.length);
        for (int i = 0; i < targets.length; i++) {
            final int index = i;
            futures.add(pool.submit(() -> {
                start.await();
                long t0 = System.nanoTime();
                try {
                    HoldResult r = holds.hold(targets[index], "bench-" + index, strategy);
                    totalAttempts.addAndGet(r.attempts());
                    if (r.isHeld()) {
                        held.incrementAndGet();
                    } else {
                        rejected.incrementAndGet();
                    }
                } catch (RuntimeException e) {
                    // Lock timeouts, pool exhaustion: count them, don't stop the run.
                    errors.incrementAndGet();
                } finally {
                    latencies[index] = System.nanoTime() - t0;
                }
                return null;
            }));
        }

        long wallStart = System.nanoTime();
        start.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        double seconds = (System.nanoTime() - wallStart) / 1e9;
        pool.shutdownNow();

        int completed = held.get() + rejected.get();
        double avgAttempts = completed == 0 ? 0 : (double) totalAttempts.get() / completed;
        return new Result(scenario, strategy, seconds, latencies,
                held.get(), rejected.get(), errors.get(), avgAttempts);
    }
}
