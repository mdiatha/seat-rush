package com.seatrush.outbox;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Logs events instead of sending them anywhere. Only active with
 * {@code seatrush.outbox.publisher=log}, e.g. to run the API without RabbitMQ.
 */
@Component
@ConditionalOnProperty(name = "seatrush.outbox.publisher", havingValue = "log")
class LoggingOutboxPublisher implements OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(LoggingOutboxPublisher.class);

    private final MeterRegistry meters;

    LoggingOutboxPublisher(MeterRegistry meters) {
        this.meters = meters;
    }

    @Override
    public void publish(OutboxEvent event) {
        log.info("outbox.publish id={} type={} aggregate={}:{} payload={}",
                event.id(), event.eventType(), event.aggregateType(), event.aggregateId(), event.payload());
        meters.counter("seatrush.outbox.published", "type", event.eventType(), "publisher", "log").increment();
    }
}
