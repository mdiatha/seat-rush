package com.seatrush.messaging;

import java.nio.charset.StandardCharsets;

import com.seatrush.outbox.OutboxEvent;
import com.seatrush.outbox.OutboxPublisher;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Publishes outbox events to RabbitMQ and waits for the broker's confirmation.
 *
 * <ul>
 *   <li><b>messageId = "outbox-&lt;id&gt;"</b>: stable across re-publishes, so consumers can
 *       recognise a duplicate even when the relay sends the same event twice.</li>
 *   <li><b>persistent delivery</b>: the broker writes the message to disk.</li>
 *   <li><b>publisher confirm</b>: {@code waitForConfirmsOrDie} throws if the broker didn't
 *       accept the message; the relay then keeps the outbox row and retries with backoff.</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "seatrush.outbox.publisher", havingValue = "rabbit", matchIfMissing = true)
class RabbitOutboxPublisher implements OutboxPublisher {

    private static final long CONFIRM_TIMEOUT_MS = 5_000;

    private final RabbitTemplate rabbit;
    private final MeterRegistry meters;

    RabbitOutboxPublisher(RabbitTemplate rabbit, MeterRegistry meters) {
        this.rabbit = rabbit;
        this.meters = meters;
    }

    @Override
    public void publish(OutboxEvent event) {
        Message message = MessageBuilder
                .withBody(event.payload().getBytes(StandardCharsets.UTF_8))
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setMessageId("outbox-" + event.id())
                .setType(event.eventType())
                .setHeader("aggregateType", event.aggregateType())
                .setHeader("aggregateId", event.aggregateId())
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .build();

        // invoke() pins one channel so the confirm we wait for is for THIS message.
        rabbit.invoke(ops -> {
            ops.send(Messaging.EVENTS_EXCHANGE, Messaging.routingKey(event.eventType()), message);
            ops.waitForConfirmsOrDie(CONFIRM_TIMEOUT_MS);
            return null;
        });
        meters.counter("seatrush.outbox.published", "type", event.eventType(), "publisher", "rabbit").increment();
    }
}
