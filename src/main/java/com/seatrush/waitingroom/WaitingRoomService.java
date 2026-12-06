package com.seatrush.waitingroom;

import static com.seatrush.waitingroom.WaitingRoomKeys.ENABLED_EVENTS;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

/**
 * A virtual waiting room in Redis, like the ones Ticketmaster puts in front of big sales.
 *
 * <p>Buyers join a FIFO queue and get a ticket. Every admit interval, the next batch in
 * line is given a time-limited pass, but only while the number of active shoppers is
 * under the event's cap. Holding a seat requires a valid pass. This converts a spike of
 * 50,000 simultaneous buyers into a steady flow Postgres can handle.
 *
 * <p>Redis errors are NOT swallowed here: the waiting room fails CLOSED (503). If we
 * can't tell who was admitted, letting everyone in would recreate the stampede the
 * waiting room exists to prevent.
 */
@Service
public class WaitingRoomService {

    /** Per-event settings, set by an operator before the sale starts. */
    public record Config(int admitPerTick, int maxActive, Duration passTtl) {
    }

    public enum State { NOT_REQUIRED, WAITING, ADMITTED, EXPIRED }

    /**
     * @param position             1 = next in line (only when WAITING)
     * @param passExpiresInSeconds time left to shop (only when ADMITTED)
     */
    public record TicketStatus(String ticket, State state, Long position, Long passExpiresInSeconds) {
    }

    public enum Admission { NOT_REQUIRED, ADMITTED, NOT_ADMITTED }

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> JOIN =
            RedisScript.of(new ClassPathResource("redis/waiting_room_join.lua"), List.class);
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> ADMIT =
            RedisScript.of(new ClassPathResource("redis/waiting_room_admit.lua"), List.class);

    private final StringRedisTemplate redis;
    private final WaitingRoomProperties properties;
    private final MeterRegistry meters;

    public WaitingRoomService(StringRedisTemplate redis, WaitingRoomProperties properties, MeterRegistry meters) {
        this.redis = redis;
        this.properties = properties;
        this.meters = meters;
    }

    public void enable(long eventId, Config config) {
        redis.opsForHash().putAll(WaitingRoomKeys.config(eventId), Map.of(
                "admitPerTick", String.valueOf(config.admitPerTick()),
                "maxActive", String.valueOf(config.maxActive()),
                "passTtlMs", String.valueOf(config.passTtl().toMillis())));
        redis.opsForSet().add(ENABLED_EVENTS, String.valueOf(eventId));
    }

    /** Switches the waiting room off and clears its queue. Holds no longer need a pass. */
    public void disable(long eventId) {
        redis.opsForSet().remove(ENABLED_EVENTS, String.valueOf(eventId));
        redis.delete(List.of(WaitingRoomKeys.config(eventId), WaitingRoomKeys.queue(eventId),
                WaitingRoomKeys.arrivals(eventId), WaitingRoomKeys.active(eventId)));
    }

    public Optional<Config> config(long eventId) {
        Map<Object, Object> raw = redis.opsForHash().entries(WaitingRoomKeys.config(eventId));
        if (raw.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new Config(
                Integer.parseInt((String) raw.get("admitPerTick")),
                Integer.parseInt((String) raw.get("maxActive")),
                Duration.ofMillis(Long.parseLong((String) raw.get("passTtlMs")))));
    }

    /** Joins the line. Joining again with the same holder id returns the same ticket. */
    public TicketStatus join(long eventId, String holderId) {
        if (!isEnabled(eventId)) {
            return new TicketStatus(null, State.NOT_REQUIRED, null, null);
        }
        String newTicket = UUID.randomUUID().toString();
        List<?> result = redis.execute(JOIN,
                List.of(WaitingRoomKeys.queue(eventId), WaitingRoomKeys.arrivals(eventId),
                        WaitingRoomKeys.holder(eventId, holderId), WaitingRoomKeys.ticket(eventId, newTicket)),
                newTicket, holderId, String.valueOf(properties.ticketTtl().toMillis()));
        if (toLong(result.get(1)) == 1) {
            meters.counter("seatrush.waitingroom.joined").increment();
        }
        return status(eventId, (String) result.get(0));
    }

    public TicketStatus status(long eventId, String ticket) {
        if (!isEnabled(eventId)) {
            return new TicketStatus(ticket, State.NOT_REQUIRED, null, null);
        }
        Long passMs = redis.getExpire(WaitingRoomKeys.pass(eventId, ticket), TimeUnit.MILLISECONDS);
        if (passMs != null && passMs > 0) {
            return new TicketStatus(ticket, State.ADMITTED, null, Math.max(1, passMs / 1000));
        }
        Long rank = redis.opsForZSet().rank(WaitingRoomKeys.queue(eventId), ticket);
        if (rank != null) {
            return new TicketStatus(ticket, State.WAITING, rank + 1, null);
        }
        return new TicketStatus(ticket, State.EXPIRED, null, null);
    }

    /**
     * The check in front of every seat hold: is this holder allowed to shop right now?
     * The pass stores the holder id it was issued to, so a leaked ticket can't be used
     * by somebody else.
     */
    public Admission checkAdmission(long eventId, String ticket, String holderId) {
        if (!isEnabled(eventId)) {
            return Admission.NOT_REQUIRED;
        }
        if (ticket == null || ticket.isBlank()) {
            return Admission.NOT_ADMITTED;
        }
        String passHolder = redis.opsForValue().get(WaitingRoomKeys.pass(eventId, ticket));
        return Objects.equals(passHolder, holderId) ? Admission.ADMITTED : Admission.NOT_ADMITTED;
    }

    /** Leaves the line, or gives up a pass early so the next person can be admitted. */
    public void leave(long eventId, String ticket) {
        redis.opsForZSet().remove(WaitingRoomKeys.queue(eventId), ticket);
        redis.opsForZSet().remove(WaitingRoomKeys.active(eventId), ticket);
        redis.delete(WaitingRoomKeys.pass(eventId, ticket));
    }

    /**
     * Admits the next batch for one event right now. Called by {@link WaitingRoomAdmitter}
     * once per tick (and directly by tests).
     *
     * @return how many people were admitted
     */
    public long admitNow(long eventId) {
        Optional<Config> config = config(eventId);
        if (config.isEmpty()) {
            return 0;
        }
        List<?> result = redis.execute(ADMIT,
                List.of(WaitingRoomKeys.queue(eventId), WaitingRoomKeys.active(eventId)),
                String.valueOf(config.get().maxActive()),
                String.valueOf(config.get().admitPerTick()),
                String.valueOf(config.get().passTtl().toMillis()),
                WaitingRoomKeys.prefix(eventId));
        long admitted = toLong(result.get(0));
        if (admitted > 0) {
            meters.counter("seatrush.waitingroom.admitted").increment(admitted);
        }
        return admitted;
    }

    /**
     * With several app instances, each one's scheduler fires every tick. A short lease
     * makes sure only one of them admits per event per tick, so the admit rate doesn't
     * silently multiply by the number of instances.
     */
    boolean tryTakeAdmitLease(long eventId) {
        long leaseMs = Math.max(100, properties.admitInterval().toMillis() * 8 / 10);
        return Boolean.TRUE.equals(redis.opsForValue()
                .setIfAbsent(WaitingRoomKeys.admitLease(eventId), "1", Duration.ofMillis(leaseMs)));
    }

    Set<String> enabledEvents() {
        return redis.opsForSet().members(ENABLED_EVENTS);
    }

    public long queueLength(long eventId) {
        Long size = redis.opsForZSet().zCard(WaitingRoomKeys.queue(eventId));
        return size == null ? 0 : size;
    }

    /** People holding a pass right now (expired passes are cleared on the next admit). */
    public long activeCount(long eventId) {
        Long size = redis.opsForZSet().zCard(WaitingRoomKeys.active(eventId));
        return size == null ? 0 : size;
    }

    private boolean isEnabled(long eventId) {
        return Boolean.TRUE.equals(redis.opsForSet().isMember(ENABLED_EVENTS, String.valueOf(eventId)));
    }

    private static long toLong(Object value) {
        return value instanceof Number n ? n.longValue() : Long.parseLong(value.toString());
    }
}
