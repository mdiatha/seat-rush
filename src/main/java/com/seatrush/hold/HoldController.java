package com.seatrush.hold;

import java.time.Instant;
import java.util.Locale;

import com.seatrush.waitingroom.WaitingRoomService;
import com.seatrush.waitingroom.WaitingRoomService.Admission;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/seats/{seatId}/hold")
class HoldController {

    record HoldRequest(@NotBlank @Size(max = 64) String holderId) {
    }

    record HoldResponse(long seatId, String holderId, Instant expiresAt, String strategy, int attempts) {
    }

    record ErrorResponse(String error, long seatId, String strategy, int attempts) {
    }

    private final SeatHoldService holds;
    private final SeatEventLookup seatEvents;
    private final WaitingRoomService waitingRoom;

    HoldController(SeatHoldService holds, SeatEventLookup seatEvents, WaitingRoomService waitingRoom) {
        this.holds = holds;
        this.seatEvents = seatEvents;
        this.waitingRoom = waitingRoom;
    }

    /**
     * POST /api/seats/{seatId}/hold?strategy=atomic   body: {"holderId": "user-42"}
     * 201 = held, 409 = someone else has it, 404 = no such seat.
     * {@code strategy} picks the locking approach so you can benchmark them side by side.
     * If the event has a waiting room, the X-Queue-Ticket header must carry an admitted
     * ticket issued to this holder, otherwise 403. That check happens in Redis, before
     * Postgres is touched.
     */
    @PostMapping
    ResponseEntity<?> hold(@PathVariable long seatId,
                           @RequestParam(defaultValue = "atomic") String strategy,
                           @RequestHeader(name = "X-Queue-Ticket", required = false) String ticket,
                           @Valid @RequestBody HoldRequest request) {
        HoldStrategy chosen = parse(strategy);
        Long eventId = seatEvents.eventOf(seatId).orElse(null);
        if (eventId == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ErrorResponse(
                    "SEAT_NOT_FOUND", seatId, chosen.name(), 0));
        }
        if (waitingRoom.checkAdmission(eventId, ticket, request.holderId()) == Admission.NOT_ADMITTED) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(new ErrorResponse(
                    "NOT_ADMITTED_FROM_WAITING_ROOM", seatId, chosen.name(), 0));
        }
        HoldResult result = holds.hold(seatId, request.holderId(), chosen);
        return switch (result.outcome()) {
            case HELD -> ResponseEntity.status(HttpStatus.CREATED).body(new HoldResponse(
                    seatId, result.holderId(), result.expiresAt(), chosen.name(), result.attempts()));
            case UNAVAILABLE -> ResponseEntity.status(HttpStatus.CONFLICT).body(new ErrorResponse(
                    "SEAT_UNAVAILABLE", seatId, chosen.name(), result.attempts()));
            case NOT_FOUND -> ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ErrorResponse(
                    "SEAT_NOT_FOUND", seatId, chosen.name(), result.attempts()));
        };
    }

    /** DELETE /api/seats/{seatId}/hold?holderId=user-42 releases your own hold early. */
    @DeleteMapping
    ResponseEntity<Void> release(@PathVariable long seatId, @RequestParam String holderId) {
        return holds.release(seatId, holderId)
                ? ResponseEntity.noContent().build()
                : ResponseEntity.status(HttpStatus.CONFLICT).build();
    }

    private static HoldStrategy parse(String value) {
        try {
            return HoldStrategy.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unknown strategy '" + value + "'. Use pessimistic, optimistic or atomic.");
        }
    }
}
