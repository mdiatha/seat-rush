package com.seatrush;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;

/**
 * Real infrastructure for the whole test run: Postgres 16, RabbitMQ and Redis, started once
 * by Testcontainers (needs Docker running).
 *
 * <p>To use existing servers instead: TEST_DATABASE_URL (+ TEST_DATABASE_USER /
 * TEST_DATABASE_PASSWORD) for Postgres, TEST_RABBITMQ_HOST (+ TEST_RABBITMQ_PORT) for RabbitMQ,
 * TEST_REDIS_HOST (+ TEST_REDIS_PORT) for Redis.
 */
public final class TestDatabase {

    private static final String EXTERNAL_DB_URL = System.getenv("TEST_DATABASE_URL");
    private static final String EXTERNAL_RABBIT_HOST = System.getenv("TEST_RABBITMQ_HOST");
    private static final String EXTERNAL_REDIS_HOST = System.getenv("TEST_REDIS_HOST");

    private static final PostgreSQLContainer<?> POSTGRES;
    private static final RabbitMQContainer RABBIT;
    private static final GenericContainer<?> REDIS;

    static {
        if (EXTERNAL_DB_URL == null) {
            POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
                    .withCommand("postgres", "-c", "max_connections=300");
            POSTGRES.start();
        } else {
            POSTGRES = null;
        }
        if (EXTERNAL_RABBIT_HOST == null) {
            RABBIT = new RabbitMQContainer("rabbitmq:3.13-management");
            RABBIT.start();
        } else {
            RABBIT = null;
        }
        if (EXTERNAL_REDIS_HOST == null) {
            REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
            REDIS.start();
        } else {
            REDIS = null;
        }
    }

    private TestDatabase() {
    }

    public static void register(DynamicPropertyRegistry registry) {
        if (POSTGRES != null) {
            registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
            registry.add("spring.datasource.username", POSTGRES::getUsername);
            registry.add("spring.datasource.password", POSTGRES::getPassword);
        } else {
            registry.add("spring.datasource.url", () -> EXTERNAL_DB_URL);
            registry.add("spring.datasource.username", () -> envOr("TEST_DATABASE_USER", "postgres"));
            registry.add("spring.datasource.password", () -> envOr("TEST_DATABASE_PASSWORD", ""));
        }
        if (RABBIT != null) {
            registry.add("spring.rabbitmq.host", RABBIT::getHost);
            registry.add("spring.rabbitmq.port", RABBIT::getAmqpPort);
            registry.add("spring.rabbitmq.username", RABBIT::getAdminUsername);
            registry.add("spring.rabbitmq.password", RABBIT::getAdminPassword);
        } else {
            registry.add("spring.rabbitmq.host", () -> EXTERNAL_RABBIT_HOST);
            registry.add("spring.rabbitmq.port", () -> envOr("TEST_RABBITMQ_PORT", "5672"));
        }
        if (REDIS != null) {
            registry.add("spring.data.redis.host", REDIS::getHost);
            registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        } else {
            registry.add("spring.data.redis.host", () -> EXTERNAL_REDIS_HOST);
            registry.add("spring.data.redis.port", () -> envOr("TEST_REDIS_PORT", "6379"));
        }
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "40");
        // Background jobs are switched off (1 hour); tests trigger them explicitly.
        registry.add("seatrush.hold.sweep-interval", () -> "PT1H");
        registry.add("seatrush.outbox.relay-interval", () -> "PT1H");
        registry.add("seatrush.payments.reconcile-interval", () -> "PT1H");
        registry.add("seatrush.waiting-room.admit-interval", () -> "PT1H");
        // Off by default so other tests aren't throttled; RateLimitIntegrationTest turns it on.
        registry.add("seatrush.rate-limit.enabled", () -> "false");
        registry.add("seatrush.cache.event-summary-ttl", () -> "PT30S");
        // No Jaeger in tests: don't try to export traces.
        registry.add("management.tracing.enabled", () -> "false");
        // Deterministic unless a test forces a behaviour.
        registry.add("seatrush.mock-provider.decline-rate", () -> "0");
        registry.add("seatrush.mock-provider.timeout-rate", () -> "0");
        registry.add("seatrush.mock-provider.duplicate-webhook-rate", () -> "0");
        registry.add("seatrush.mock-provider.webhook-delay", () -> "PT0.2S");
        registry.add("seatrush.mock-provider.slow-response", () -> "PT2S");
        registry.add("seatrush.payments.read-timeout", () -> "PT0.5S");
        registry.add("seatrush.workers.email-failure-rate", () -> "0");
    }

    private static String envOr(String name, String fallback) {
        String value = System.getenv(name);
        return value == null ? fallback : value;
    }
}
