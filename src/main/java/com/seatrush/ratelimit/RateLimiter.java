package com.seatrush.ratelimit;

import java.util.List;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

/**
 * Distributed token bucket: every app instance shares the same bucket per client in Redis,
 * and the whole read-refill-take step is one Lua script, so concurrent requests can't
 * both spend the last token.
 *
 * <p>Fails OPEN: if Redis is down, requests are allowed. Rate limiting is a guard rail,
 * not a correctness mechanism (Postgres still prevents double-booking), so losing it
 * briefly is better than rejecting every buyer.
 */
@Service
public class RateLimiter {

    public record Decision(boolean allowed, long remaining, long retryAfterMs) {
    }

    private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> TOKEN_BUCKET =
            RedisScript.of(new ClassPathResource("redis/token_bucket.lua"), List.class);

    private final StringRedisTemplate redis;
    private final MeterRegistry meters;

    public RateLimiter(StringRedisTemplate redis, MeterRegistry meters) {
        this.redis = redis;
        this.meters = meters;
    }

    public Decision tryAcquire(String clientKey, int capacity, double refillPerSecond) {
        try {
            List<?> result = redis.execute(TOKEN_BUCKET, List.of("rl:" + clientKey),
                    String.valueOf(capacity), String.valueOf(refillPerSecond), "1");
            boolean allowed = toLong(result.get(0)) == 1;
            meters.counter("seatrush.ratelimit", "outcome", allowed ? "allowed" : "rejected").increment();
            return new Decision(allowed, toLong(result.get(1)), toLong(result.get(2)));
        } catch (DataAccessException e) {
            log.warn("Rate limiter unavailable, allowing request: {}", e.getMessage());
            meters.counter("seatrush.ratelimit", "outcome", "fail_open").increment();
            return new Decision(true, -1, 0);
        }
    }

    private static long toLong(Object value) {
        return value instanceof Number n ? n.longValue() : Long.parseLong(value.toString());
    }
}
