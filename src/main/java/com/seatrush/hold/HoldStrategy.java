package com.seatrush.hold;

/**
 * The three ways this service can stop two buyers from holding the same seat.
 * Benchmarking them against each other is the point of milestone 1.
 */
public enum HoldStrategy {

    /**
     * Pessimistic locking: {@code SELECT ... FOR UPDATE} locks the seat row, then the
     * transaction checks and updates it. Concurrent buyers queue on the row lock.
     */
    PESSIMISTIC,

    /**
     * Optimistic locking: read the seat and its version without locking, then
     * {@code UPDATE ... WHERE version = ?}. Zero rows updated means someone else won;
     * re-read and retry a few times.
     */
    OPTIMISTIC,

    /**
     * Atomic conditional update: a single {@code UPDATE ... WHERE status = 'AVAILABLE'}.
     * The database checks and claims the seat in one statement, so there is no
     * read-then-write window at all.
     */
    ATOMIC
}
