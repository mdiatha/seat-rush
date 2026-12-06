package com.seatrush.hold;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * seat id -> event id. A seat never moves to another event, so this mapping can be cached
 * forever in memory: no invalidation problem, and the waiting-room check in front of every
 * hold doesn't cost an extra database query.
 */
@Component
class SeatEventLookup {

    private final JdbcClient jdbc;
    private final Map<Long, Long> cache = new ConcurrentHashMap<>();

    SeatEventLookup(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Long> eventOf(long seatId) {
        Long cached = cache.get(seatId);
        if (cached != null) {
            return Optional.of(cached);
        }
        Optional<Long> found = jdbc.sql("SELECT event_id FROM seats WHERE id = :id")
                .param("id", seatId)
                .query(Long.class)
                .optional();
        found.ifPresent(eventId -> cache.put(seatId, eventId));
        return found;
    }
}
