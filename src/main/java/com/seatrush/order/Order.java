package com.seatrush.order;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;

public record Order(long id, long seatId, String holderId, int amountCents, Status status,
                    String providerChargeId, String failureReason, Instant createdAt) {

    public enum Status {
        /** Charge requested; outcome not yet known. */
        PENDING_PAYMENT,
        /** Paid and the seat is SOLD to this buyer. */
        CONFIRMED,
        /** The provider declined the payment (or no charge ever happened). */
        FAILED,
        /** Money was taken but the seat was no longer ours to sell: refund needed. */
        REFUND_REQUIRED,
        /** The refund worker returned the money (milestone 3). */
        REFUNDED
    }

    static final String COLUMNS =
            "id, seat_id, holder_id, amount_cents, status, provider_charge_id, failure_reason, created_at";

    static Order map(ResultSet rs, int rowNum) throws SQLException {
        return new Order(
                rs.getLong("id"),
                rs.getLong("seat_id"),
                rs.getString("holder_id"),
                rs.getInt("amount_cents"),
                Status.valueOf(rs.getString("status")),
                rs.getString("provider_charge_id"),
                rs.getString("failure_reason"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
