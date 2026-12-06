package com.seatrush.mockprovider;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Delivers the mock provider's webhooks after a delay, sometimes twice with the SAME
 * event id, because that is what real at-least-once delivery looks like.
 */
@Component
class MockWebhookSender {

    private static final Logger log = LoggerFactory.getLogger(MockWebhookSender.class);

    private final TaskScheduler scheduler;
    private final MockProviderProperties properties;
    private final MockProviderBehavior behavior;
    private final Environment environment;
    private final RestClient http = RestClient.create();

    MockWebhookSender(TaskScheduler scheduler, MockProviderProperties properties,
                      MockProviderBehavior behavior, Environment environment) {
        this.scheduler = scheduler;
        this.properties = properties;
        this.behavior = behavior;
        this.environment = environment;
    }

    void schedule(String type, long orderId, String chargeId, String reason) {
        if (!behavior.webhooksEnabled()) {
            return;
        }
        Map<String, Object> event = new java.util.HashMap<>();
        event.put("eventId", "evt_" + UUID.randomUUID());
        event.put("type", type);
        event.put("orderId", orderId);
        event.put("chargeId", chargeId);
        event.put("reason", reason);

        Instant at = Instant.now().plus(properties.webhookDelay());
        scheduler.schedule(() -> deliver(event), at);
        if (behavior.sendDuplicateWebhook()) {
            scheduler.schedule(() -> deliver(event), at.plusMillis(50));
        }
    }

    private void deliver(Map<String, Object> event) {
        try {
            http.post()
                    .uri(webhookUrl())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(event)
                    .retrieve()
                    .toBodilessEntity();
        } catch (RuntimeException e) {
            // A real provider would retry with backoff; reconciliation covers us anyway.
            log.warn("mock_provider.webhook_failed event={} error={}", event.get("eventId"), e.getMessage());
        }
    }

    private String webhookUrl() {
        String url = properties.webhookUrl();
        if (url != null && !url.isBlank()) {
            return url;
        }
        String port = environment.getProperty("local.server.port",
                environment.getProperty("server.port", "8080"));
        return "http://localhost:" + port + "/api/webhooks/payments";
    }
}
