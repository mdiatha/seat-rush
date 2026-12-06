package com.seatrush.outbox;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "seatrush.outbox")
public record OutboxProperties(Duration relayInterval, int batchSize) {

    public OutboxProperties {
        if (relayInterval == null) {
            relayInterval = Duration.ofSeconds(1);
        }
        if (batchSize <= 0) {
            batchSize = 100;
        }
    }
}
