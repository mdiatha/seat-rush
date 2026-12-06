package com.seatrush.waitingroom;

import java.time.Duration;

import com.seatrush.waitingroom.WaitingRoomService.Config;
import com.seatrush.waitingroom.WaitingRoomService.TicketStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/events/{eventId}")
class WaitingRoomController {

    record EnableRequest(@Min(1) @Max(10_000) int admitPerTick,
                         @Min(1) @Max(1_000_000) int maxActive,
                         @Min(30) @Max(3600) int passTtlSeconds) {
    }

    record JoinRequest(@NotBlank @Size(max = 64) String holderId) {
    }

    private final WaitingRoomService rooms;

    WaitingRoomController(WaitingRoomService rooms) {
        this.rooms = rooms;
    }

    /**
     * PUT /api/events/{id}/waiting-room  {"admitPerTick": 50, "maxActive": 500, "passTtlSeconds": 600}
     * Operator endpoint: from now on, holding a seat in this event needs a pass.
     */
    @PutMapping("/waiting-room")
    Config enable(@PathVariable long eventId, @Valid @RequestBody EnableRequest request) {
        Config config = new Config(request.admitPerTick(), request.maxActive(),
                Duration.ofSeconds(request.passTtlSeconds()));
        rooms.enable(eventId, config);
        return config;
    }

    @DeleteMapping("/waiting-room")
    ResponseEntity<Void> disable(@PathVariable long eventId) {
        rooms.disable(eventId);
        return ResponseEntity.noContent().build();
    }

    /** POST /api/events/{id}/queue  {"holderId": "user-42"}  -> your ticket and place in line. */
    @PostMapping("/queue")
    ResponseEntity<TicketStatus> join(@PathVariable long eventId, @Valid @RequestBody JoinRequest request) {
        TicketStatus status = rooms.join(eventId, request.holderId());
        HttpStatus code = status.state() == WaitingRoomService.State.WAITING ? HttpStatus.ACCEPTED : HttpStatus.OK;
        return ResponseEntity.status(code).body(status);
    }

    /** GET /api/events/{id}/queue/{ticket}: poll this until state is ADMITTED. */
    @GetMapping("/queue/{ticket}")
    TicketStatus status(@PathVariable long eventId, @PathVariable String ticket) {
        return rooms.status(eventId, ticket);
    }

    @DeleteMapping("/queue/{ticket}")
    ResponseEntity<Void> leave(@PathVariable long eventId, @PathVariable String ticket) {
        rooms.leave(eventId, ticket);
        return ResponseEntity.noContent().build();
    }
}
