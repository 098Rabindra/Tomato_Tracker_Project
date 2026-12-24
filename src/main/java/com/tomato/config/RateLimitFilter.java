package com.tomato.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bonus: lightweight fixed-window rate limiter per client key & endpoint bucket.
 * Location pings have a separate high-throughput quota so 5s fleet pings never starve API traffic.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RateLimitFilter extends OncePerRequestFilter {

    private static final long WINDOW_MS = 60_000L;

    private final boolean enabled;
    private final int defaultRpm;
    private final int locationRpm;
    private final ConcurrentHashMap<String, WindowCounter> counters = new ConcurrentHashMap<>();

    public RateLimitFilter(
            @Value("${app.rate-limit.enabled:true}") boolean enabled,
            @Value("${app.rate-limit.requests-per-minute:600}") int defaultRpm,
            @Value("${app.rate-limit.location-requests-per-minute:6000}") int locationRpm) {
        this.enabled = enabled;
        this.defaultRpm = defaultRpm;
        this.locationRpm = locationRpm;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!enabled) {
            return true;
        }
        String uri = request.getRequestURI();
        return uri == null
                || uri.equals("/actuator/health")
                || uri.startsWith("/docs")
                || uri.equals("/openapi.json")
                || uri.startsWith("/v3/api-docs")
                || uri.startsWith("/api/payments/webhook");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {

        String uri = request.getRequestURI();
        boolean isLocationPing = uri.endsWith("/location") && "POST".equalsIgnoreCase(request.getMethod());
        int limit = isLocationPing ? locationRpm : defaultRpm;
        String bucket = isLocationPing ? "loc" : "api";

        String clientKey = resolveClientKey(request) + ":" + bucket;
        long now = System.currentTimeMillis();

        WindowCounter counter = counters.compute(clientKey, (k, existing) -> {
            if (existing == null || (now - existing.windowStartMs) >= WINDOW_MS) {
                return new WindowCounter(now);
            }
            return existing;
        });

        int count = counter.count.incrementAndGet();
        int remaining = Math.max(0, limit - count);
        long resetSeconds = Math.max(1, (WINDOW_MS - (now - counter.windowStartMs)) / 1000L);

        response.setHeader("X-RateLimit-Limit", String.valueOf(limit));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(remaining));
        response.setHeader("X-RateLimit-Reset", String.valueOf(resetSeconds));

        if (count > limit) {
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            String msg = "Rate limit exceeded. Retry in " + resetSeconds + " seconds.";
            String body = "{\"error\":{\"code\":\"RATE_LIMITED\",\"message\":\"" + msg
                    + "\"},\"status\":429,\"message\":\"" + msg
                    + "\",\"timestamp\":\"" + Instant.now() + "\"}";
            response.getWriter().write(body);
            return;
        }

        // Opportunistic cleanup to keep memory bounded
        if (counters.size() > 10_000) {
            counters.entrySet().removeIf(e -> (now - e.getValue().windowStartMs) >= WINDOW_MS * 2);
        }

        filterChain.doFilter(request, response);
    }

    private String resolveClientKey(HttpServletRequest request) {
        String auth = request.getHeader("Authorization");
        if (auth != null && auth.length() > 16) {
            return "tok:" + auth.substring(auth.length() - 16);
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return "ip:" + forwarded.split(",")[0].trim();
        }
        return "ip:" + request.getRemoteAddr();
    }

    private static final class WindowCounter {
        final long windowStartMs;
        final AtomicInteger count = new AtomicInteger(0);

        WindowCounter(long windowStartMs) {
            this.windowStartMs = windowStartMs;
        }
    }
}
