package com.seatrush.waitingroom;

/**
 * Redis key layout. Every key for one event carries the {eventId} hash tag, so in a
 * Redis Cluster they all land on the same slot and one Lua script can touch them all.
 */
final class WaitingRoomKeys {

    /** Set of event ids whose waiting room is switched on (the admitter walks this). */
    static final String ENABLED_EVENTS = "wr:events";

    private WaitingRoomKeys() {
    }

    static String prefix(long eventId) {
        return "wr:{" + eventId + "}:";
    }

    static String config(long eventId) {
        return prefix(eventId) + "config";
    }

    static String queue(long eventId) {
        return prefix(eventId) + "queue";
    }

    static String arrivals(long eventId) {
        return prefix(eventId) + "seq";
    }

    static String active(long eventId) {
        return prefix(eventId) + "active";
    }

    static String holder(long eventId, String holderId) {
        return prefix(eventId) + "holder:" + holderId;
    }

    static String ticket(long eventId, String ticket) {
        return prefix(eventId) + "ticket:" + ticket;
    }

    static String pass(long eventId, String ticket) {
        return prefix(eventId) + "pass:" + ticket;
    }

    static String admitLease(long eventId) {
        return prefix(eventId) + "admit-lease";
    }
}
