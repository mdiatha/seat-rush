package com.seatrush.payment;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Talks to the payment provider over HTTP.
 *
 * <p>Every charge for an order uses the same provider idempotency key, {@code order-<id>}.
 * However many times we retry, after a timeout, a crash or a duplicate request, the
 * provider charges at most once and returns the original result.
 */
@Component
public class PaymentClient {

    private static final Logger log = LoggerFactory.getLogger(PaymentClient.class);

    /** The provider's JSON for a charge. */
    public record ProviderCharge(String chargeId, String status, String reason) {
    }

    private final PaymentProperties properties;
    private final Environment environment;
    private volatile RestClient client;

    public PaymentClient(PaymentProperties properties, Environment environment) {
        this.properties = properties;
        this.environment = environment;
    }

    public static String idempotencyKey(long orderId) {
        return "order-" + orderId;
    }

    public ChargeOutcome charge(long orderId, int amountCents) {
        try {
            return client().post()
                    .uri("/charges")
                    .header("Idempotency-Key", idempotencyKey(orderId))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("orderId", orderId, "amountCents", amountCents))
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        if (status == 200) {
                            ProviderCharge charge = response.bodyTo(ProviderCharge.class);
                            return new ChargeOutcome.Succeeded(charge.chargeId());
                        }
                        if (status == 402) {
                            ProviderCharge charge = response.bodyTo(ProviderCharge.class);
                            return new ChargeOutcome.Declined(charge.chargeId(), charge.reason());
                        }
                        // 5xx or anything unexpected: we can't tell whether money moved.
                        return new ChargeOutcome.Unknown("provider returned HTTP " + status);
                    });
        } catch (RestClientException e) {
            // Timeouts and connection errors land here.
            log.warn("payment.charge_unknown order={} error={}", orderId, e.getMessage());
            return new ChargeOutcome.Unknown(e.getClass().getSimpleName());
        }
    }

    /** Asks the provider what actually happened to an order's charge. Empty = no charge exists. */
    public Optional<ProviderCharge> lookup(long orderId) {
        return client().get()
                .uri(uri -> uri.path("/charges").queryParam("idempotencyKey", idempotencyKey(orderId)).build())
                .exchange((request, response) -> response.getStatusCode().value() == 404
                        ? Optional.<ProviderCharge>empty()
                        : Optional.ofNullable(response.bodyTo(ProviderCharge.class)));
    }

    /** The provider's JSON for a refund. */
    public record ProviderRefund(String refundId, String chargeId, int amountCents) {
    }

    /**
     * Refunds a charge. Key {@code refund-order-<id>} makes this safe to repeat: a second call
     * returns the first refund instead of refunding twice.
     *
     * @return the provider's refund id
     * @throws IllegalStateException (or a RestClientException) if the refund was not confirmed
     */
    public String refund(long orderId, String chargeId, int amountCents) {
        ProviderRefund refund = client().post()
                .uri("/refunds")
                .header("Idempotency-Key", "refund-order-" + orderId)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("chargeId", chargeId, "amountCents", amountCents))
                .retrieve()
                .body(ProviderRefund.class);
        if (refund == null || refund.refundId() == null) {
            throw new IllegalStateException("Provider returned no refund for order " + orderId);
        }
        return refund.refundId();
    }

    /** Built lazily: the mock provider's address depends on the port the server started on. */
    private RestClient client() {
        RestClient current = client;
        if (current == null) {
            synchronized (this) {
                if (client == null) {
                    String baseUrl = properties.providerBaseUrl();
                    if (baseUrl == null || baseUrl.isBlank()) {
                        String port = environment.getProperty("local.server.port",
                                environment.getProperty("server.port", "8080"));
                        baseUrl = "http://localhost:" + port + "/mock-provider";
                    }
                    JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build());
                    factory.setReadTimeout(properties.readTimeout());
                    client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
                }
                current = client;
            }
        }
        return current;
    }
}
