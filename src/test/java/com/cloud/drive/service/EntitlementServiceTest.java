package com.cloud.drive.service;

import com.cloud.drive.model.Plan;
import com.cloud.drive.model.Subscription;
import com.cloud.drive.model.SubscriptionStatus;
import com.cloud.drive.repository.PlanRepository;
import com.cloud.drive.repository.SubscriptionRepository;
import com.cloud.drive.service.EntitlementService.Entitlements;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.*;

class EntitlementServiceTest {
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 1, 12, 0);
    private final SubscriptionRepository subscriptions = mock(SubscriptionRepository.class);
    private final PlanRepository plans = mock(PlanRepository.class);
    private final EntitlementService service = new EntitlementService(subscriptions, plans, 0);
    private final Subscription sub = new Subscription();

    @BeforeEach
    void setUp() {
        Plan free = new Plan();
        free.setSlug("FREE");
        free.setStorageLimitBytes(100);
        free.setMaxFileSizeBytes(10);
        free.setMaxTeams(1);
        free.setMaxTeamMembers(3);
        free.setRateLimitPerMinute(100);
        when(plans.findBySlug("FREE")).thenReturn(Optional.of(free));
        Plan business = new Plan();
        business.setSlug("BUSINESS");
        business.setStorageLimitBytes(10000);
        business.setMaxFileSizeBytes(500);
        business.setMaxTeams(-1);
        business.setMaxTeamMembers(50);
        business.setRateLimitPerMinute(2000);
        sub.setPlanRecord(business);
    }

    @ParameterizedTest
    @EnumSource(value = SubscriptionStatus.class, names = {"ACTIVE", "TRIALING"})
    void activeAndTrialPlansExpireAtTheFirstEndBoundary(SubscriptionStatus status) {
        sub.setStatus(status);
        assertThat(service.resolve(sub, NOW)).isEqualTo(new Entitlements("BUSINESS", 10000, 500, -1, 50, 2000, null));
        sub.setCurrentPeriodEnd(NOW.plusDays(2));
        sub.setEndDate(NOW.plusDays(1));
        assertThat(service.resolve(sub, NOW).validUntil()).isEqualTo(NOW.plusDays(1));
        assertThat(service.resolve(sub, NOW.plusDays(1)).plan()).isEqualTo("FREE");
        sub.setEndDate(null);
        assertThat(service.resolve(sub, NOW.plusDays(2)).plan()).isEqualTo("FREE");
    }

    @ParameterizedTest
    @EnumSource(value = SubscriptionStatus.class, names = {"INCOMPLETE", "INCOMPLETE_EXPIRED", "UNPAID", "PAUSED", "PAST_DUE"})
    void nonEntitledAccountsUseEveryFreeLimitEvenWithFutureDates(SubscriptionStatus status) {
        sub.setStatus(status);
        sub.setCurrentPeriodEnd(NOW.plusDays(1));
        sub.setEndDate(NOW.plusDays(1));
        assertThat(service.resolve(sub, NOW)).isEqualTo(new Entitlements("FREE", 100, 10, 1, 3, 100, null));
        assertThat(sub.getPlan()).isEqualTo("BUSINESS");
        assertThat(sub.getStatusValue()).isEqualTo(status);
    }

    @Test
    void cancellationRequiresRemainingTimeAndImmediateCancellationOverridesThePeriod() {
        sub.setCancelAtPeriodEnd(true);
        sub.setCurrentPeriodEnd(NOW.plusDays(1));
        assertThat(service.resolve(sub, NOW).plan()).isEqualTo("BUSINESS");
        assertThat(service.resolve(sub, NOW.plusDays(1)).plan()).isEqualTo("FREE");
        sub.setStatus(SubscriptionStatus.CANCELLED);
        assertThat(service.resolve(sub, NOW).plan()).isEqualTo("BUSINESS");
        sub.cancelNow(NOW);
        assertThat(service.resolve(sub, NOW).plan()).isEqualTo("FREE");
        sub.setCurrentPeriodEnd(null);
        sub.setEndDate(null);
        assertThat(service.resolve(sub, NOW).plan()).isEqualTo("FREE");
    }

    @Test
    void optionalGraceNeedsAPeriodEndAndCannotOutliveAnExplicitEnd() {
        var grace = new EntitlementService(subscriptions, plans, 3);
        sub.setStatus(SubscriptionStatus.PAST_DUE);
        assertThat(grace.resolve(sub, NOW).plan()).isEqualTo("FREE");
        sub.setCurrentPeriodEnd(NOW.minusDays(1));
        assertThat(service.resolve(sub, NOW).plan()).isEqualTo("FREE");
        assertThat(grace.resolve(sub, NOW).validUntil()).isEqualTo(NOW.plusDays(2));
        assertThat(grace.resolve(sub, NOW.plusDays(2)).plan()).isEqualTo("FREE");
        sub.setEndDate(NOW);
        assertThat(grace.resolve(sub, NOW).plan()).isEqualTo("FREE");
        assertThatIllegalArgumentException().isThrownBy(() -> new EntitlementService(subscriptions, plans, -1));
    }

    @Test
    void missingSubscriptionUsesFreeWithoutProvisioning() {
        assertThat(service.forUser("new@example.com").plan()).isEqualTo("FREE");
        verify(subscriptions, never()).save(any());
    }
}
