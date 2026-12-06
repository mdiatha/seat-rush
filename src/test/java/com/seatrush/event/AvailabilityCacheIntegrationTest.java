package com.seatrush.event;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import com.seatrush.TestEvents;
import com.seatrush.WebTestBase;
import com.seatrush.hold.HoldStrategy;
import com.seatrush.hold.SeatHoldService;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

class AvailabilityCacheIntegrationTest extends WebTestBase {

    @Autowired TestRestTemplate http;
    @Autowired JdbcClient jdbc;
    @Autowired EventService events;
    @Autowired SeatHoldService holds;
    @Autowired EventAvailabilityCache cache;
    @Autowired MeterRegistry meters;

    @Test
    void repeatedReadsAreServedFromRedisAndMayBeBrieflyStale() {
        List<Long> seats = TestEvents.eventWithSeats(events, jdbc, 4);
        long eventId = jdbc.sql("SELECT event_id FROM seats WHERE id = :id")
                .param("id", seats.get(0)).query(Long.class).single();

        assertThat(available(eventId)).isEqualTo(4);          // miss: loaded from Postgres
        double hitsBefore = hits();

        holds.hold(seats.get(0), "fan", HoldStrategy.ATOMIC);

        // Within the TTL the cached answer is served, even though a seat was just held.
        // That's acceptable: the cache informs buyers, Postgres decides who gets seats.
        assertThat(available(eventId)).isEqualTo(4);
        assertThat(hits()).isGreaterThan(hitsBefore);

        cache.evict(eventId);
        assertThat(available(eventId)).isEqualTo(3);
    }

    private long available(long eventId) {
        return http.getForObject("/api/events/" + eventId, EventService.EventSummary.class).available();
    }

    private double hits() {
        var counter = meters.find("seatrush.cache").tag("result", "hit").counter();
        return counter == null ? 0 : counter.count();
    }
}
