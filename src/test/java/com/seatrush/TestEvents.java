package com.seatrush;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import com.seatrush.event.EventService;
import com.seatrush.event.EventService.SectionSpec;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Helpers for creating events and reading seat state in tests. */
public final class TestEvents {

    private TestEvents() {
    }

    /** Creates an event with exactly {@code seatCount} seats (one row) and returns the seat ids. */
    public static List<Long> eventWithSeats(EventService events, JdbcClient jdbc, int seatCount) {
        long eventId = events.create("Test event", Instant.now().plus(30, ChronoUnit.DAYS),
                List.of(new SectionSpec("A", 1, seatCount))).id();
        return jdbc.sql("SELECT id FROM seats WHERE event_id = :id ORDER BY id")
                .param("id", eventId)
                .query(Long.class)
                .list();
    }

    public static String heldBy(JdbcClient jdbc, long seatId) {
        return jdbc.sql("SELECT held_by FROM seats WHERE id = :id")
                .param("id", seatId)
                .query((rs, n) -> rs.getString("held_by"))
                .list()
                .get(0); // may be null when nobody holds the seat
    }
}
