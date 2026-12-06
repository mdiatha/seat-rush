package com.seatrush.outbox;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import com.seatrush.PostgresTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.IllegalTransactionStateException;

class OutboxWriterTest extends PostgresTestBase {

    @Autowired
    OutboxWriter outbox;

    @Test
    void refusesToWriteOutsideATransaction() {
        // The whole point of the outbox is that the event commits WITH the state change.
        // Writing one on its own would reintroduce the dual-write problem, so it's forbidden.
        assertThatThrownBy(() -> outbox.append("order", 1, "OrderConfirmed", Map.of("orderId", 1)))
                .isInstanceOf(IllegalTransactionStateException.class);
    }
}
