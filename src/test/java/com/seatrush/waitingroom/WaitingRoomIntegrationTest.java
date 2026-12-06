package com.seatrush.waitingroom;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.seatrush.TestEvents;
import com.seatrush.WebTestBase;
import com.seatrush.event.EventService;
import com.seatrush.waitingroom.WaitingRoomService.Config;
import com.seatrush.waitingroom.WaitingRoomService.State;
import com.seatrush.waitingroom.WaitingRoomService.TicketStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The waiting room against a real Redis: FIFO order, the cap on active shoppers, and the
 * rule that holding a seat needs a pass issued to you.
 */
class WaitingRoomIntegrationTest extends WebTestBase {

    @Autowired TestRestTemplate http;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient jdbc;
    @Autowired EventService events;
    @Autowired WaitingRoomService rooms;

    @Test
    void eventWithoutWaitingRoomNeedsNoTicket() {
        List<Long> seats = TestEvents.eventWithSeats(events, jdbc, 1);

        assertThat(hold(seats.get(0), "walk-in", null).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void buyersAreAdmittedInOrderAndOnlyUpToTheCap() throws Exception {
        List<Long> seats = TestEvents.eventWithSeats(events, jdbc, 3);
        long eventId = eventOf(seats.get(0));
        rooms.enable(eventId, new Config(1, 1, Duration.ofMinutes(5)));

        assertThat(hold(seats.get(0), "alice", null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        JsonNode alice = join(eventId, "alice");
        JsonNode bob = join(eventId, "bob");
        assertThat(alice.get("state").asText()).isEqualTo("WAITING");
        assertThat(alice.get("position").asLong()).isEqualTo(1);
        assertThat(bob.get("position").asLong()).isEqualTo(2);
        String aliceTicket = alice.get("ticket").asText();
        String bobTicket = bob.get("ticket").asText();

        // In line but not admitted yet: still no seat.
        assertThat(hold(seats.get(0), "alice", aliceTicket).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(rooms.admitNow(eventId)).isEqualTo(1);
        assertThat(rooms.status(eventId, aliceTicket).state()).isEqualTo(State.ADMITTED);
        TicketStatus bobNow = rooms.status(eventId, bobTicket);
        assertThat(bobNow.state()).isEqualTo(State.WAITING);
        assertThat(bobNow.position()).isEqualTo(1);

        assertThat(hold(seats.get(0), "alice", aliceTicket).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        // A pass belongs to the holder it was issued to; bob can't borrow alice's.
        assertThat(hold(seats.get(1), "bob", aliceTicket).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // maxActive = 1: bob waits until alice leaves.
        assertThat(rooms.admitNow(eventId)).isZero();
        rooms.leave(eventId, aliceTicket);
        assertThat(rooms.admitNow(eventId)).isEqualTo(1);
        assertThat(hold(seats.get(1), "bob", bobTicket).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void joiningAgainKeepsYourPlace() throws Exception {
        long eventId = eventOf(TestEvents.eventWithSeats(events, jdbc, 1).get(0));
        rooms.enable(eventId, new Config(10, 10, Duration.ofMinutes(5)));

        JsonNode first = join(eventId, "carol");
        join(eventId, "dave");
        JsonNode again = join(eventId, "carol");

        assertThat(again.get("ticket").asText()).isEqualTo(first.get("ticket").asText());
        assertThat(again.get("position").asLong()).isEqualTo(1);
        assertThat(rooms.queueLength(eventId)).isEqualTo(2);
    }

    @Test
    void disablingTheWaitingRoomOpensTheSale() {
        List<Long> seats = TestEvents.eventWithSeats(events, jdbc, 1);
        long eventId = eventOf(seats.get(0));
        rooms.enable(eventId, new Config(10, 10, Duration.ofMinutes(5)));
        assertThat(hold(seats.get(0), "erin", null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        rooms.disable(eventId);

        assertThat(hold(seats.get(0), "erin", null).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    private JsonNode join(long eventId, String holder) throws Exception {
        ResponseEntity<String> response = http.postForEntity("/api/events/" + eventId + "/queue",
                jsonEntity(Map.of("holderId", holder), null), String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        return json.readTree(response.getBody());
    }

    private ResponseEntity<String> hold(long seatId, String holder, String ticket) {
        return http.postForEntity("/api/seats/" + seatId + "/hold?strategy=atomic",
                jsonEntity(Map.of("holderId", holder), ticket), String.class);
    }

    private static HttpEntity<Map<String, String>> jsonEntity(Map<String, String> body, String ticket) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (ticket != null) {
            headers.set("X-Queue-Ticket", ticket);
        }
        return new HttpEntity<>(body, headers);
    }

    private long eventOf(long seatId) {
        return jdbc.sql("SELECT event_id FROM seats WHERE id = :id").param("id", seatId).query(Long.class).single();
    }
}
