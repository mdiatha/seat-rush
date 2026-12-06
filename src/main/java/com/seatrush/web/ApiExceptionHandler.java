package com.seatrush.web;

import java.util.Map;
import java.util.concurrent.CancellationException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Turns overload-type database errors into 503s, so a load test can tell
 * "the system was saturated" apart from "the seat was taken" (409) and real bugs (500).
 */
@RestControllerAdvice
class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /** Lock wait exceeded lock_timeout, or a deadlock. Common with the pessimistic strategy. */
    @ExceptionHandler(PessimisticLockingFailureException.class)
    ResponseEntity<Map<String, String>> lockTimeout(PessimisticLockingFailureException e) {
        log.warn("Lock failure: {}", e.getMostSpecificCause().getMessage());
        return busy("LOCK_TIMEOUT");
    }

    /** No pooled connection became free within the Hikari connection timeout. */
    @ExceptionHandler(CannotGetJdbcConnectionException.class)
    ResponseEntity<Map<String, String>> poolExhausted(CannotGetJdbcConnectionException e) {
        log.warn("Connection pool exhausted: {}", e.getMostSpecificCause().getMessage());
        return busy("POOL_EXHAUSTED");
    }

    @ExceptionHandler(TransientDataAccessException.class)
    ResponseEntity<Map<String, String>> transientError(TransientDataAccessException e) {
        log.warn("Transient database error: {}", e.getMostSpecificCause().getMessage());
        return busy("DATABASE_BUSY");
    }

    /**
     * Redis is down. The rate limiter and the availability cache fail open on their own,
     * so this is the waiting room failing CLOSED: we can't check passes, so no new holds.
     */
    @ExceptionHandler(RedisConnectionFailureException.class)
    ResponseEntity<Map<String, String>> redisDown(RedisConnectionFailureException e) {
        log.warn("Redis unavailable: {}", e.getMostSpecificCause().getMessage());
        return busy("REDIS_UNAVAILABLE");
    }

    /** The request was cancelled mid-flight, usually the client giving up while the
     *  server's thread pool was too saturated to get to it in time. */
    @ExceptionHandler(CancellationException.class)
    ResponseEntity<Map<String, String>> cancelled(CancellationException e) {
        log.warn("Request cancelled, likely under overload");
        return busy("REQUEST_CANCELLED");
    }

    private static ResponseEntity<Map<String, String>> busy(String code) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", code));
    }
}
