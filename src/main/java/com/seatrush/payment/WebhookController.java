package com.seatrush.payment;

import java.util.Map;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Receives payment events from the provider: {@code charge.succeeded} / {@code charge.declined}.
 *
 * <p>Providers deliver webhooks <b>at least once</b>, in <b>no guaranteed order</b>, and
 * retry anything that doesn't get a 2xx. So handling must be idempotent: duplicates are
 * detected by event id, and stale events can't undo newer state (see OrderFinalizer).
 *
 * <p>A real integration would also verify the provider's signature header here.
 */
@RestController
@RequestMapping("/api/webhooks")
class WebhookController {

    record PaymentEvent(@NotBlank String eventId, @NotBlank String type, @NotNull Long orderId,
                        String chargeId, String reason) {
    }

    private final WebhookService webhooks;

    WebhookController(WebhookService webhooks) {
        this.webhooks = webhooks;
    }

    @PostMapping("/payments")
    ResponseEntity<Map<String, Object>> payment(@Valid @RequestBody PaymentEvent event) {
        boolean applied = webhooks.handle(event.eventId(), event.type(), event.orderId(),
                event.chargeId(), event.reason());
        // 200 either way: a duplicate was handled correctly, so the provider should stop retrying.
        return ResponseEntity.ok(Map.of("eventId", event.eventId(), "duplicate", !applied));
    }
}
