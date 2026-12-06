package com.seatrush.waitingroom;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Every admit interval, lets the next batch in for every event with a waiting room,
 * and publishes queue length and active shoppers as gauges for Grafana.
 */
@Component
class WaitingRoomAdmitter {

    private static final Logger log = LoggerFactory.getLogger(WaitingRoomAdmitter.class);

    private final WaitingRoomService rooms;
    private final MeterRegistry meters;
    private final Map<Long, AtomicLong> queueLengths = new ConcurrentHashMap<>();
    private final Map<Long, AtomicLong> activeShoppers = new ConcurrentHashMap<>();

    WaitingRoomAdmitter(WaitingRoomService rooms, MeterRegistry meters) {
        this.rooms = rooms;
        this.meters = meters;
    }

    @Scheduled(fixedDelayString = "${seatrush.waiting-room.admit-interval:PT1S}")
    void tick() {
        try {
            for (String id : rooms.enabledEvents()) {
                long eventId = Long.parseLong(id);
                if (rooms.tryTakeAdmitLease(eventId)) {
                    long admitted = rooms.admitNow(eventId);
                    if (admitted > 0) {
                        log.debug("waitingroom.admitted event={} count={}", eventId, admitted);
                    }
                }
                gauge(queueLengths, "seatrush.waitingroom.queue", eventId).set(rooms.queueLength(eventId));
                gauge(activeShoppers, "seatrush.waitingroom.active", eventId).set(rooms.activeCount(eventId));
            }
        } catch (DataAccessException e) {
            // Nobody gets admitted while Redis is down; the next tick tries again.
            log.warn("Waiting room admitter could not reach Redis: {}", e.getMessage());
        }
    }

    private AtomicLong gauge(Map<Long, AtomicLong> values, String name, long eventId) {
        return values.computeIfAbsent(eventId, id -> {
            AtomicLong value = new AtomicLong();
            Gauge.builder(name, value, AtomicLong::get).tag("event", String.valueOf(id)).register(meters);
            return value;
        });
    }
}
