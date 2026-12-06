package com.seatrush;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Service-level tests against a real Postgres, because locking behaviour is the thing under
 * test and an in-memory database would hide exactly the bugs we're looking for.
 * See {@link TestDatabase} for how the database is provided.
 *
 * <p>RabbitMQ listeners are switched off here. Spring caches test contexts, so this context stays
 * alive while the web tests run; if its workers were listening too, they would compete for the
 * same queues and steal messages from the context under test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "spring.rabbitmq.listener.simple.auto-startup=false")
public abstract class PostgresTestBase {

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        TestDatabase.register(registry);
    }
}
