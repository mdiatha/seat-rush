package com.seatrush.outbox;

import java.util.Map;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Records an event in the outbox table.
 *
 * <p>{@code Propagation.MANDATORY} is the important part: calling this outside a
 * transaction throws. The event must commit or roll back together with the state
 * change that caused it, otherwise you're back to the dual-write problem.
 */
@Component
public class OutboxWriter {

    private static final String INSERT = """
            INSERT INTO outbox_events (aggregate_type, aggregate_id, event_type, payload)
            VALUES (:aggregateType, :aggregateId, :eventType, CAST(:payload AS jsonb))
            """;

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public OutboxWriter(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void append(String aggregateType, Object aggregateId, String eventType, Map<String, ?> payload) {
        try {
            jdbc.sql(INSERT)
                    .param("aggregateType", aggregateType)
                    .param("aggregateId", String.valueOf(aggregateId))
                    .param("eventType", eventType)
                    .param("payload", json.writeValueAsString(payload))
                    .update();
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Outbox payload is not serializable", e);
        }
    }
}
