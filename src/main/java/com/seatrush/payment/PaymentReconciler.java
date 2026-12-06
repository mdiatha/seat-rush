package com.seatrush.payment;

import java.util.List;
import java.util.Optional;

import com.seatrush.order.Order;
import com.seatrush.order.OrderFinalizer;
import com.seatrush.order.OrderService;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The safety net. Webhooks can be lost and requests can time out, so every few seconds
 * this asks the provider directly about orders that have been PENDING too long.
 * Real payment systems all run some version of this.
 */
@Component
public class PaymentReconciler {

    private static final Logger log = LoggerFactory.getLogger(PaymentReconciler.class);
    private static final int BATCH = 100;

    private final OrderService orders;
    private final OrderFinalizer finalizer;
    private final PaymentClient payments;
    private final PaymentProperties properties;
    private final MeterRegistry meters;

    public PaymentReconciler(OrderService orders, OrderFinalizer finalizer, PaymentClient payments,
                             PaymentProperties properties, MeterRegistry meters) {
        this.orders = orders;
        this.finalizer = finalizer;
        this.payments = payments;
        this.properties = properties;
        this.meters = meters;
    }

    @Scheduled(fixedDelayString = "${seatrush.payments.reconcile-interval:PT10S}")
    public void reconcile() {
        List<Order> stuck = orders.pendingOlderThan(properties.reconcileAfter().toMillis() / 1000.0, BATCH);
        for (Order order : stuck) {
            try {
                reconcile(order);
            } catch (RuntimeException e) {
                // Provider unreachable, etc. Leave it pending and try again next round.
                log.warn("reconcile.failed order={} error={}", order.id(), e.getMessage());
            }
        }
    }

    private void reconcile(Order order) {
        Optional<PaymentClient.ProviderCharge> charge = payments.lookup(order.id());
        if (charge.isPresent() && "SUCCEEDED".equals(charge.get().status())) {
            finalizer.markPaid(order.id(), charge.get().chargeId());
            count("paid");
        } else if (charge.isPresent()) {
            finalizer.markFailed(order.id(), charge.get().chargeId(), charge.get().reason());
            count("declined");
        } else if (order.createdAt().plus(properties.paymentWindow()).isBefore(java.time.Instant.now())) {
            // The charge request never reached the provider, and the payment window is over.
            finalizer.markFailed(order.id(), null, "NO_CHARGE_FOUND");
            count("abandoned");
        }
        // else: no charge yet, but still inside the window; check again next round.
    }

    private void count(String result) {
        meters.counter("seatrush.reconciliation", "result", result).increment();
    }
}
