package com.seatrush.messaging;

import java.util.concurrent.ThreadLocalRandom;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Failure injection for the workers. Mutable so tests can force failures. */
@Component
public class WorkerSettings {

    private volatile double emailFailureRate;

    public WorkerSettings(@Value("${seatrush.workers.email-failure-rate:0.05}") double emailFailureRate) {
        this.emailFailureRate = emailFailureRate;
    }

    boolean emailProviderFailsNow() {
        return ThreadLocalRandom.current().nextDouble() < emailFailureRate;
    }

    public void setEmailFailureRate(double rate) {
        this.emailFailureRate = rate;
    }
}
