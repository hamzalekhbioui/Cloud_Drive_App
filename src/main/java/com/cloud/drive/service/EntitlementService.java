package com.cloud.drive.service;

import com.cloud.drive.exception.ApiException;
import com.cloud.drive.model.Plan;
import com.cloud.drive.model.Subscription;
import com.cloud.drive.model.SubscriptionStatus;
import com.cloud.drive.repository.PlanRepository;
import com.cloud.drive.repository.SubscriptionRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Locale;

@Service
public class EntitlementService {
    public record Entitlements(String plan, long storageLimitBytes, long maxFileSizeBytes,
                               int maxTeams, int maxTeamMembers, long rateLimitPerMinute,
                               LocalDateTime validUntil) {}

    private final SubscriptionRepository subscriptions;
    private final PlanRepository plans;
    private final int pastDueGraceDays;

    public EntitlementService(SubscriptionRepository subscriptions, PlanRepository plans,
                              @Value("${subscription.past-due-grace-days:0}") int pastDueGraceDays) {
        if (pastDueGraceDays < 0) throw new IllegalArgumentException("Grace days cannot be negative");
        this.subscriptions = subscriptions;
        this.plans = plans;
        this.pastDueGraceDays = pastDueGraceDays;
    }

    @Transactional(readOnly = true)
    public Entitlements forUser(String email) {
        return subscriptions.findByUserEmail(email)
                .map(this::resolve)
                .orElseGet(() -> limits(freePlan(), null));
    }

    // Callers holding a subscription lock must evaluate that same row.
    Entitlements resolve(Subscription subscription) {
        return resolve(subscription, LocalDateTime.now());
    }

    Entitlements resolve(Subscription subscription, LocalDateTime now) {
        LocalDateTime end = subscription.getEndDate();
        LocalDateTime period = subscription.getCurrentPeriodEnd();
        SubscriptionStatus status = subscription.getStatusValue();
        if (status == SubscriptionStatus.PAST_DUE && period != null) {
            period = period.plusDays(pastDueGraceDays);
        }
        LocalDateTime deadline = earlier(end, period);
        boolean eligible = switch (status) {
            case ACTIVE, TRIALING -> deadline != null || !subscription.isCancelAtPeriodEnd();
            case CANCELLED -> deadline != null;
            case PAST_DUE -> pastDueGraceDays > 0 && period != null;
            case INCOMPLETE, INCOMPLETE_EXPIRED, UNPAID, PAUSED -> false;
        };
        if (!eligible || (deadline != null && !now.isBefore(deadline))) return limits(freePlan(), null);
        Plan assigned = subscription.getPlanRecord();
        if (assigned == null) assigned = plan(subscription.getPlan());
        return limits(assigned, deadline);
    }

    private static LocalDateTime earlier(LocalDateTime a, LocalDateTime b) {
        if (a == null) return b;
        return b == null || a.isBefore(b) ? a : b;
    }

    Plan freePlan() {
        return plan("FREE");
    }

    private Plan plan(String slug) {
        return plans.findBySlug(slug.toUpperCase(Locale.ROOT))
                .orElseThrow(() -> new ApiException("Plan not configured: " + slug, HttpStatus.INTERNAL_SERVER_ERROR));
    }

    private static Entitlements limits(Plan plan, LocalDateTime deadline) {
        return new Entitlements(plan.getSlug(), plan.getStorageLimitBytes(), plan.getMaxFileSizeBytes(),
                plan.getMaxTeams(), plan.getMaxTeamMembers(), plan.getRateLimitPerMinute(), deadline);
    }
}
