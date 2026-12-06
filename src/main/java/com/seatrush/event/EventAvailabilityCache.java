package com.seatrush.event;

import java.time.Duration;
import java.util.Optional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.seatrush.event.EventService.EventSummary;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Cache-aside for "how many seats are left?", the most-polled endpoint during a sale.
 * Without it, every refresh by every waiting buyer is a COUNT over thousands of seat rows.
 *
 * <p>The cache is allowed to be slightly stale (a short TTL bounds how stale) because it
 * only informs the buyer. It never decides who gets a seat: that's still the conditional
 * UPDATE in Postgres. A stale "3 left" just means a buyer might try and get a 409.
 *
 * <p>Fails OPEN: if Redis is down, read straight from Postgres.
 */
@Component
public class EventAvailabilityCache {

    private static final Logger log = LoggerFactory.getLogger(EventAvailabilityCache.class);

    private final EventService events;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final Duration ttl;

    public EventAvailabilityCache(EventService events, StringRedisTemplate redis, ObjectMapper json,
                                  MeterRegistry meters,
                                  @Value("${seatrush.cache.event-summary-ttl:PT2S}") Duration ttl) {
        this.events = events;
        this.redis = redis;
        this.json = json;
        this.meters = meters;
        this.ttl = ttl;
    }

    public Optional<EventSummary> summary(long eventId) {
        String key = "cache:event:" + eventId + ":summary";
        try {
            String cached = redis.opsForValue().get(key);
            if (cached != null) {
                meters.counter("seatrush.cache", "result", "hit").increment();
                return Optional.of(json.readValue(cached, EventSummary.class));
            }
        } catch (DataAccessException | JsonProcessingException e) {
            log.warn("Availability cache read failed, using Postgres: {}", e.getMessage());
            meters.counter("seatrush.cache", "result", "error").increment();
            return events.summary(eventId);
        }

        meters.counter("seatrush.cache", "result", "miss").increment();
        Optional<EventSummary> fresh = events.summary(eventId);
        fresh.ifPresent(summary -> {
            try {
                redis.opsForValue().set(key, json.writeValueAsString(summary), ttl);
            } catch (DataAccessException | JsonProcessingException e) {
                log.warn("Availability cache write failed: {}", e.getMessage());
            }
        });
        return fresh;
    }

    public void evict(long eventId) {
        try {
            redis.delete("cache:event:" + eventId + ":summary");
        } catch (DataAccessException e) {
            log.warn("Availability cache evict failed: {}", e.getMessage());
        }
    }
}
