package com.seatrush.payment;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Settings under {@code seatrush.payments}. See application.yml for what each one does. */
@ConfigurationProperties(prefix = "seatrush.payments")
public record PaymentProperties(String providerBaseUrl, Duration readTimeout, Duration paymentWindow,
                                Duration reconcileAfter, Duration reconcileInterval) {

    public PaymentProperties {
        if (readTimeout == null) {
            readTimeout = Duration.ofSeconds(2);
        }
        if (paymentWindow == null) {
            paymentWindow = Duration.ofMinutes(15);
        }
        if (reconcileAfter == null) {
            reconcileAfter = Duration.ofSeconds(30);
        }
        if (reconcileInterval == null) {
            reconcileInterval = Duration.ofSeconds(10);
        }
    }
}
