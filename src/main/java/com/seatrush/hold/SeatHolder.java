package com.seatrush.hold;

import java.time.Duration;

/** One implementation per {@link HoldStrategy}. */
public interface SeatHolder {

    HoldStrategy strategy();

    /**
     * Try to hold {@code seatId} for {@code holderId} for {@code ttl}.
     * A seat can be held if it is AVAILABLE, or HELD by a hold that has already expired.
     * Expiry is always computed from the database clock ({@code now()}), never the JVM's,
     * so several API instances can't disagree about time.
     */
    HoldResult hold(long seatId, String holderId, Duration ttl);
}
