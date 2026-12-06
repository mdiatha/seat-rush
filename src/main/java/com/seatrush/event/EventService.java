package com.seatrush.event;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EventService {

    public record SectionSpec(String name, int rows, int seatsPerRow) {
    }

    public record EventSummary(long id, String name, Instant startsAt,
                               long totalSeats, long available, long held, long sold) {
    }

    public record SeatView(long id, String section, String rowLabel, int seatNumber, String status) {
    }

    /**
     * Effective status: an expired hold is reported as AVAILABLE even if the
     * sweeper hasn't released it yet, which matches what the hold strategies do.
     */
    private static final String EFFECTIVE_STATUS = """
            CASE WHEN status = 'HELD' AND hold_expires_at < now() THEN 'AVAILABLE' ELSE status END
            """;

    private final JdbcClient jdbc;

    public EventService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Creates an event and generates its seats in one transaction (one INSERT per section). */
    @Transactional
    public EventSummary create(String name, Instant startsAt, List<SectionSpec> sections) {
        long eventId = jdbc.sql("INSERT INTO events (name, starts_at) VALUES (:name, :startsAt) RETURNING id")
                .param("name", name)
                .param("startsAt", OffsetDateTime.ofInstant(startsAt, ZoneOffset.UTC))
                .query(Long.class)
                .single();

        for (SectionSpec section : sections) {
            // generate_series builds the whole grid inside Postgres: no row-by-row inserts.
            jdbc.sql("""
                    INSERT INTO seats (event_id, section, row_label, seat_number)
                    SELECT :eventId, :section, 'R' || r, s
                      FROM generate_series(1, :rows) AS r,
                           generate_series(1, :seatsPerRow) AS s
                    """)
                    .param("eventId", eventId)
                    .param("section", section.name())
                    .param("rows", section.rows())
                    .param("seatsPerRow", section.seatsPerRow())
                    .update();
        }
        return summary(eventId).orElseThrow();
    }

    public Optional<EventSummary> summary(long eventId) {
        return jdbc.sql("""
                SELECT e.id, e.name, e.starts_at,
                       count(s.id) AS total,
                       count(s.id) FILTER (WHERE s.status = 'AVAILABLE'
                                              OR (s.status = 'HELD' AND s.hold_expires_at < now())) AS available,
                       count(s.id) FILTER (WHERE s.status = 'HELD' AND s.hold_expires_at >= now()) AS held,
                       count(s.id) FILTER (WHERE s.status = 'SOLD') AS sold
                  FROM events e
                  LEFT JOIN seats s ON s.event_id = e.id
                 WHERE e.id = :id
                 GROUP BY e.id
                """)
                .param("id", eventId)
                .query((rs, n) -> new EventSummary(
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getObject("starts_at", OffsetDateTime.class).toInstant(),
                        rs.getLong("total"),
                        rs.getLong("available"),
                        rs.getLong("held"),
                        rs.getLong("sold")))
                .optional();
    }

    public List<SeatView> seats(long eventId, boolean onlyAvailable, int limit) {
        String filter = onlyAvailable
                ? " AND (status = 'AVAILABLE' OR (status = 'HELD' AND hold_expires_at < now()))"
                : "";
        return jdbc.sql("SELECT id, section, row_label, seat_number, " + EFFECTIVE_STATUS + " AS status"
                        + " FROM seats WHERE event_id = :id" + filter
                        + " ORDER BY id LIMIT :limit")
                .param("id", eventId)
                .param("limit", limit)
                .query((rs, n) -> new SeatView(
                        rs.getLong("id"),
                        rs.getString("section"),
                        rs.getString("row_label"),
                        rs.getInt("seat_number"),
                        rs.getString("status")))
                .list();
    }
}
