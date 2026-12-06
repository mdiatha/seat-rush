package com.seatrush.mockprovider;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Failure-injection knobs for the mock provider ({@code seatrush.mock-provider}). Rates are 0.0 - 1.0. */
@ConfigurationProperties(prefix = "seatrush.mock-provider")
public record MockProviderProperties(double declineRate, double timeoutRate, double duplicateWebhookRate,
                                     Duration webhookDelay, Duration slowResponse, String webhookUrl) {

    public MockProviderProperties {
        if (webhookDelay == null) {
            webhookDelay = Duration.ofMillis(500);
        }
        if (slowResponse == null) {
            slowResponse = Duration.ofSeconds(3);
        }
    }
}
