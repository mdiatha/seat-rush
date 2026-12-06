package com.seatrush.hold;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings under {@code seatrush.hold} in application.yml.
 *
 * @param ttl                   how long a hold lasts before the seat is released
 * @param optimisticMaxRetries  retries after losing a version race (optimistic strategy only)
 * @param sweepInterval         how often expired holds are released
 */
@ConfigurationProperties(prefix = "seatrush.hold")
public record HoldProperties(Duration ttl, int optimisticMaxRetries, Duration sweepInterval) {

    public HoldProperties {
        if (ttl == null) {
            ttl = Duration.ofMinutes(10);
        }
        if (optimisticMaxRetries < 0) {
            optimisticMaxRetries = 0;
        }
        if (sweepInterval == null) {
            sweepInterval = Duration.ofSeconds(5);
        }
    }
}
