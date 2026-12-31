package com.cloud.drive.config;

import com.cloud.drive.service.EntitlementService;
import com.cloud.drive.service.admin.AdminBillingService.SubscriptionChanged;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-user (or per-IP for guests) rate limiter.
 * Refresh at the plan deadline or after five minutes, whichever comes first.
 * Committed admin changes invalidate the affected user's local bucket.
 *
 *   FREE      → 100 req / min
 *   PRO       → 500 req / min
 *   BUSINESS  → 2 000 req / min
 *   Guest IP  →  30 req / min
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private record BucketEntry(Bucket bucket, LocalDateTime refreshAt) {}

    private final Map<String, BucketEntry> buckets = new ConcurrentHashMap<>();
    private final EntitlementService entitlements;

    public RateLimitFilter(EntitlementService entitlements) {
        this.entitlements = entitlements;
    }

    @TransactionalEventListener
    public void onSubscriptionChanged(SubscriptionChanged change) {
        buckets.remove("user:" + change.userEmail());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String key = resolveKey(request);
        Bucket bucket = getOrRefresh(key);

        if (bucket.tryConsume(1)) {
            chain.doFilter(request, response);
        } else {
            response.setStatus(429);
            response.setContentType("application/json");
            response.getWriter().write(
                    "{\"error\":\"Too many requests\",\"retryAfterSeconds\":60,\"status\":429}");
        }
    }

    private String resolveKey(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && !"anonymousUser".equals(String.valueOf(auth.getPrincipal()))) {
            return "user:" + auth.getName();
        }
        return "ip:" + clientIp(request);
    }

    private Bucket getOrRefresh(String key) {
        return buckets.compute(key, (k, entry) -> {
            LocalDateTime now = LocalDateTime.now();
            if (entry != null && now.isBefore(entry.refreshAt())) return entry;
            return buildBucket(k, now.plusMinutes(5));
        }).bucket();
    }

    private BucketEntry buildBucket(String key, LocalDateTime refreshAt) {
        long capacity = 30L;
        if (key.startsWith("user:")) {
            var limits = entitlements.forUser(key.substring(5));
            capacity = limits.rateLimitPerMinute();
            if (limits.validUntil() != null && limits.validUntil().isBefore(refreshAt)) {
                refreshAt = limits.validUntil();
            }
        }
        Bucket bucket = Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(capacity)
                        .refillGreedy(capacity, Duration.ofMinutes(1))
                        .build())
                .build();
        return new BucketEntry(bucket, refreshAt);
    }

    private String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}
