package com.seatrush.waitingroom;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings under {@code seatrush.waiting-room} in application.yml.
 *
 * @param admitInterval how often the admitter lets the next batch in
 * @param ticketTtl     how long a queue ticket stays valid (someone who closes the tab
 *                      eventually stops holding a place in line)
 */
@ConfigurationProperties(prefix = "seatrush.waiting-room")
public record WaitingRoomProperties(Duration admitInterval, Duration ticketTtl) {

    public WaitingRoomProperties {
        if (admitInterval == null) {
            admitInterval = Duration.ofSeconds(1);
        }
        if (ticketTtl == null) {
            ticketTtl = Duration.ofHours(2);
        }
    }
}
