package com.seatrush.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.seatrush.TestEvents;
import com.seatrush.WebTestBase;
import com.seatrush.event.EventService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

class RateLimitIntegrationTest extends WebTestBase {

    @Autowired TestRestTemplate http;
    @Autowired JdbcClient jdbc;
    @Autowired EventService events;
    @Autowired RateLimitSettings settings;

    /** Fresh client ids per test, so buckets from other tests don't interfere. */
    private final String run = UUID.randomUUID().toString();

    @AfterEach
    void reset() {
        settings.set(false, 20, 5);
    }

    @Test
    void clientOverItsBurstGets429WithRetryAfter() {
        settings.set(true, 3, 0.5); // burst of 3, then one request every 2 seconds
        List<Long> seats = TestEvents.eventWithSeats(events, jdbc, 5);

        for (int i = 0; i < 3; i++) {
            assertThat(hold(seats.get(i), "bot-1").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        }
        ResponseEntity<String> limited = hold(seats.get(3), "bot-1");

        assertThat(limited.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(limited.getHeaders().getFirst("Retry-After")).isIn("1", "2");
        assertThat(limited.getBody()).contains("RATE_LIMITED");
        // Rejected before reaching Postgres: the seat is untouched.
        assertThat(TestEvents.heldBy(jdbc, seats.get(3))).isNull();
    }

    @Test
    void eachClientHasItsOwnBucket() {
        settings.set(true, 1, 0.01);
        List<Long> seats = TestEvents.eventWithSeats(events, jdbc, 3);

        assertThat(hold(seats.get(0), "client-a").getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(hold(seats.get(1), "client-a").getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(hold(seats.get(2), "client-b").getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    private ResponseEntity<String> hold(long seatId, String client) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Client-Id", client + "-" + run);
        return http.postForEntity("/api/seats/" + seatId + "/hold?strategy=atomic",
                new HttpEntity<>(Map.of("holderId", client), headers), String.class);
    }
}
