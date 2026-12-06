package com.seatrush.mockprovider;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.stereotype.Component;

/**
 * Decides how the mock provider behaves for each NEW charge. Random by default (using the
 * configured rates); tests force exact sequences with {@link #forceNext}.
 */
@Component
public class MockProviderBehavior {

    public enum Mode {
        /** Charge succeeds and the response comes back normally. */
        SUCCEED,
        /** Card declined. */
        DECLINE,
        /** Charge succeeds, but the response is delayed past the client's timeout. */
        SUCCEED_THEN_SLOW_RESPONSE
    }

    private final MockProviderProperties properties;
    private final Queue<Mode> forced = new ConcurrentLinkedQueue<>();
    private volatile boolean webhooksEnabled = true;
    private volatile Boolean forceDuplicateWebhooks;

    public MockProviderBehavior(MockProviderProperties properties) {
        this.properties = properties;
    }

    Mode nextMode() {
        Mode next = forced.poll();
        if (next != null) {
            return next;
        }
        double roll = ThreadLocalRandom.current().nextDouble();
        if (roll < properties.declineRate()) {
            return Mode.DECLINE;
        }
        if (roll < properties.declineRate() + properties.timeoutRate()) {
            return Mode.SUCCEED_THEN_SLOW_RESPONSE;
        }
        return Mode.SUCCEED;
    }

    boolean sendDuplicateWebhook() {
        Boolean forcedValue = forceDuplicateWebhooks;
        if (forcedValue != null) {
            return forcedValue;
        }
        return ThreadLocalRandom.current().nextDouble() < properties.duplicateWebhookRate();
    }

    boolean webhooksEnabled() {
        return webhooksEnabled;
    }

    // ── test controls ─────────────────────────────────────────────────────────

    public void forceNext(Mode... modes) {
        forced.addAll(java.util.List.of(modes));
    }

    /** Simulates webhooks being lost entirely, so only reconciliation can settle orders. */
    public void setWebhooksEnabled(boolean enabled) {
        this.webhooksEnabled = enabled;
    }

    /** true/false forces duplicates on/off; null goes back to the random rate. */
    public void forceDuplicateWebhooks(Boolean value) {
        this.forceDuplicateWebhooks = value;
    }

    public void reset() {
        forced.clear();
        webhooksEnabled = true;
        forceDuplicateWebhooks = null;
    }
}
