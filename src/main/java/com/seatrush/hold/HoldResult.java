package com.seatrush.hold;

import java.time.Instant;

/**
 * Result of one attempt to hold a seat.
 *
 * @param outcome    what happened
 * @param seatId     the seat that was requested
 * @param holderId   who asked
 * @param expiresAt  when the hold ends (only set when {@code outcome == HELD})
 * @param attempts   database attempts it took (above 1 only for optimistic retries)
 */
public record HoldResult(Outcome outcome, long seatId, String holderId, Instant expiresAt, int attempts) {

    public enum Outcome {
        /** This holder now holds the seat. */
        HELD,
        /** The seat exists but is held by someone else or already sold. */
        UNAVAILABLE,
        /** No seat with that id. */
        NOT_FOUND
    }

    public static HoldResult held(long seatId, String holderId, Instant expiresAt, int attempts) {
        return new HoldResult(Outcome.HELD, seatId, holderId, expiresAt, attempts);
    }

    public static HoldResult unavailable(long seatId, String holderId, int attempts) {
        return new HoldResult(Outcome.UNAVAILABLE, seatId, holderId, null, attempts);
    }

    public static HoldResult notFound(long seatId, String holderId, int attempts) {
        return new HoldResult(Outcome.NOT_FOUND, seatId, holderId, null, attempts);
    }

    public boolean isHeld() {
        return outcome == Outcome.HELD;
    }
}
