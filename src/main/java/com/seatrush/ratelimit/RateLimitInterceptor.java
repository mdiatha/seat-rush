package com.seatrush.ratelimit;

import java.nio.charset.StandardCharsets;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Applies the per-client token bucket to the expensive write endpoints (holds, checkout,
 * joining a waiting room). Clients are identified by the X-Client-Id header, falling back
 * to their IP address. A real system would use the authenticated user id.
 */
@Component
class RateLimitInterceptor implements HandlerInterceptor {

    static final String CLIENT_HEADER = "X-Client-Id";

    private final RateLimiter limiter;
    private final RateLimitSettings settings;

    RateLimitInterceptor(RateLimiter limiter, RateLimitSettings settings) {
        this.limiter = limiter;
        this.settings = settings;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        if (!settings.enabled() || !"POST".equals(request.getMethod())) {
            return true;
        }
        String client = request.getHeader(CLIENT_HEADER);
        if (client == null || client.isBlank()) {
            client = request.getRemoteAddr();
        }
        RateLimiter.Decision decision = limiter.tryAcquire(client, settings.capacity(), settings.refillPerSecond());
        if (decision.remaining() >= 0) {
            response.setHeader("X-RateLimit-Remaining", String.valueOf(decision.remaining()));
        }
        if (decision.allowed()) {
            return true;
        }
        long retryAfterSeconds = Math.max(1, (decision.retryAfterMs() + 999) / 1000);
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader("Retry-After", String.valueOf(retryAfterSeconds));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"error\":\"RATE_LIMITED\",\"retryAfterMs\":" + decision.retryAfterMs() + "}");
        return false;
    }
}
