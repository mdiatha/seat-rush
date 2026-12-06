package com.seatrush.ratelimit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Per-client token bucket settings. Mutable at runtime so tests (and an operator during a
 * sale) can tighten or relax limits without a restart.
 */
@Component
public class RateLimitSettings {

    private volatile boolean enabled;
    private volatile int capacity;
    private volatile double refillPerSecond;

    public RateLimitSettings(@Value("${seatrush.rate-limit.enabled:true}") boolean enabled,
                             @Value("${seatrush.rate-limit.capacity:20}") int capacity,
                             @Value("${seatrush.rate-limit.refill-per-second:5}") double refillPerSecond) {
        this.enabled = enabled;
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
    }

    public boolean enabled() {
        return enabled;
    }

    public int capacity() {
        return capacity;
    }

    public double refillPerSecond() {
        return refillPerSecond;
    }

    public void set(boolean enabled, int capacity, double refillPerSecond) {
        this.enabled = enabled;
        this.capacity = capacity;
        this.refillPerSecond = refillPerSecond;
    }
}
