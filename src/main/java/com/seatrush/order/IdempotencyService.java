package com.seatrush.order;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Idempotency keys, the way Stripe's API uses them.
 *
 * <p>The client sends an {@code Idempotency-Key} header with checkout. The first request
 * with a key runs; later requests with the same key get the stored response back instead
 * of running checkout again. So a client whose connection dropped can safely retry.
 *
 * <p>Claiming a key is a single {@code INSERT ... ON CONFLICT DO NOTHING}: if two copies of
 * the same request arrive at the same moment, exactly one insert wins.
 */
@Service
public class IdempotencyService {

    /** How long a key stays locked while its request runs. After that, a retry may take over. */
    private static final int LOCK_SECONDS = 30;

    public sealed interface Claim {
        /** First time this key is seen (or a crashed attempt timed out): run the request. */
        record Proceed() implements Claim {
        }

        /** Already completed: send this stored response back. */
        record Replay(int status, String body) implements Claim {
        }

        /** Another request with this key is running right now. */
        record InProgress() implements Claim {
        }

        /** Same key, different request body: client bug, reject. */
        record Mismatch() implements Claim {
        }
    }

    private static final String TRY_INSERT = """
            INSERT INTO idempotency_keys (holder_id, idempotency_key, request_hash, status, locked_until)
            VALUES (:holderId, :key, :hash, 'IN_PROGRESS', now() + make_interval(secs => :lockSeconds))
            ON CONFLICT DO NOTHING
            """;

    private static final String READ = """
            SELECT request_hash, status, response_status, CAST(response_body AS text) AS body,
                   locked_until < now() AS stale
              FROM idempotency_keys
             WHERE holder_id = :holderId AND idempotency_key = :key
            """;

    /** A crashed request left the key IN_PROGRESS; once its lock lapses, one retry may take over. */
    private static final String TAKE_OVER = """
            UPDATE idempotency_keys
               SET locked_until = now() + make_interval(secs => :lockSeconds)
             WHERE holder_id = :holderId AND idempotency_key = :key
               AND status = 'IN_PROGRESS' AND locked_until < now()
            """;

    private static final String COMPLETE = """
            UPDATE idempotency_keys
               SET status = 'COMPLETED', response_status = :status, response_body = CAST(:body AS jsonb)
             WHERE holder_id = :holderId AND idempotency_key = :key
            """;

    /** If the request threw, forget the key so the client can retry immediately. */
    private static final String RELEASE =
            "DELETE FROM idempotency_keys WHERE holder_id = :holderId AND idempotency_key = :key AND status = 'IN_PROGRESS'";

    private record Stored(String hash, String status, Integer responseStatus, String body, boolean stale) {
    }

    private final JdbcClient jdbc;

    public IdempotencyService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Claim claim(String holderId, String key, String requestHash) {
        int inserted = jdbc.sql(TRY_INSERT)
                .param("holderId", holderId)
                .param("key", key)
                .param("hash", requestHash)
                .param("lockSeconds", LOCK_SECONDS)
                .update();
        if (inserted == 1) {
            return new Claim.Proceed();
        }

        Stored stored = jdbc.sql(READ)
                .param("holderId", holderId)
                .param("key", key)
                .query((rs, n) -> new Stored(
                        rs.getString("request_hash"),
                        rs.getString("status"),
                        (Integer) rs.getObject("response_status"),
                        rs.getString("body"),
                        rs.getBoolean("stale")))
                .single();

        if (!stored.hash().equals(requestHash)) {
            return new Claim.Mismatch();
        }
        if ("COMPLETED".equals(stored.status())) {
            return new Claim.Replay(stored.responseStatus(), stored.body());
        }
        if (stored.stale()) {
            int tookOver = jdbc.sql(TAKE_OVER)
                    .param("holderId", holderId)
                    .param("key", key)
                    .param("lockSeconds", LOCK_SECONDS)
                    .update();
            if (tookOver == 1) {
                return new Claim.Proceed();
            }
        }
        return new Claim.InProgress();
    }

    public void complete(String holderId, String key, int status, String body) {
        jdbc.sql(COMPLETE)
                .param("holderId", holderId)
                .param("key", key)
                .param("status", status)
                .param("body", body)
                .update();
    }

    public void release(String holderId, String key) {
        jdbc.sql(RELEASE).param("holderId", holderId).param("key", key).update();
    }

    /** Fingerprint of the request, so a reused key with a different body is caught. */
    public static String hash(String canonicalRequest) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonicalRequest.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
