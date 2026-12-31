package com.cloud.drive.service;

import com.cloud.drive.exception.ApiException;
import com.cloud.drive.model.Plan;
import com.cloud.drive.model.Subscription;
import com.cloud.drive.repository.PlanRepository;
import com.cloud.drive.repository.SubscriptionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SubscriptionServiceTest {

    @Mock private SubscriptionRepository subRepo;
    @Mock private PlanRepository planRepo;

    private SubscriptionService subscriptionService;

    @BeforeEach
    void setUp() {
        subscriptionService = new SubscriptionService(subRepo, new EntitlementService(subRepo, planRepo, 0));
    }

    private static final String EMAIL = "alice@example.com";

    private Subscription subscription(String plan) {
        Subscription sub = new Subscription();
        sub.setUserEmail(EMAIL);
        sub.setPlan(plan);
        sub.setStatus("ACTIVE");
        return sub;
    }

    private Plan plan(String slug, long storageLimitBytes) {
        Plan plan = new Plan();
        plan.setSlug(slug);
        plan.setStorageLimitBytes(storageLimitBytes);
        return plan;
    }

    @Test
    void reserveQuota_throwsPaymentRequired_whenUploadExceedsPlanLimit() {
        Subscription sub = subscription("FREE");
        sub.setUsedBytes(5L * 1024 * 1024 * 1024 - 1);
        when(planRepo.findBySlug("FREE")).thenReturn(Optional.of(plan("FREE", 5L * 1024 * 1024 * 1024)));
        when(subRepo.findForUpdate(EMAIL)).thenReturn(Optional.of(sub));

        assertThatThrownBy(() -> subscriptionService.reserveQuota(EMAIL, 2))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("status", HttpStatus.PAYMENT_REQUIRED);
    }

    @Test
    void reserveQuota_rejectsOversizedFileWithoutChangingUsage() {
        Subscription sub = subscription("FREE");
        Plan plan = plan("FREE", 1000);
        plan.setMaxFileSizeBytes(100);
        sub.setPlanRecord(plan);
        when(subRepo.findForUpdate(EMAIL)).thenReturn(Optional.of(sub));

        assertThatThrownBy(() -> subscriptionService.reserveQuota(EMAIL, 101))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("status", HttpStatus.PAYLOAD_TOO_LARGE);
        assertThat(sub.getUsedBytes()).isZero();
        verify(subRepo, never()).save(any());
    }

    @Test
    void reserveQuota_rejectsNegativeSizesBeforeProvisioning() {
        assertThatThrownBy(() -> subscriptionService.reserveQuota(EMAIL, -1))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("status", HttpStatus.BAD_REQUEST);
        verify(subRepo, never()).findForUpdate(anyString());
    }

    @Test
    void getSubscription_autoProvisionsFreePlan() {
        Plan free = plan("FREE", 5L * 1024 * 1024 * 1024);
        when(subRepo.findByUserEmail(EMAIL)).thenReturn(java.util.Optional.empty());
        when(planRepo.findBySlug("FREE")).thenReturn(java.util.Optional.of(free));
        when(subRepo.save(any(Subscription.class))).thenAnswer(invocation -> invocation.getArgument(0));

        var response = subscriptionService.getSubscription(EMAIL);

        assertThat(response.getPlan()).isEqualTo("FREE");
        assertThat(response.getStatus()).isEqualTo("ACTIVE");
        verify(subRepo).save(any(Subscription.class));
    }

    @Test
    void downgradePreservesUsageAndAllowsConsumptionOnlyAfterEnoughSpaceIsReleased() {
        Subscription sub = subscription("PRO");
        sub.setPlanRecord(plan("PRO", 1000));
        sub.setUsedBytes(120);
        sub.cancelNow(null);
        Plan free = plan("FREE", 100);
        free.setMaxFileSizeBytes(10);
        when(planRepo.findBySlug("FREE")).thenReturn(Optional.of(free));
        when(subRepo.findForUpdate(EMAIL)).thenReturn(Optional.of(sub));
        when(subRepo.findByUserEmail(EMAIL)).thenReturn(Optional.of(sub));

        var response = subscriptionService.getSubscription(EMAIL);
        assertThat(response.getPlan()).isEqualTo("FREE");
        assertThat(response.getStatus()).isEqualTo("CANCELLED");
        assertThat(response.getUsagePercent()).isEqualTo(120);
        assertThat(subscriptionService.getStorageLimitBytes(EMAIL)).isEqualTo(100);
        assertThatThrownBy(() -> subscriptionService.reserveQuota(EMAIL, 1))
                .hasFieldOrPropertyWithValue("status", HttpStatus.PAYMENT_REQUIRED);
        assertThat(sub.getUsedBytes()).isEqualTo(120);
        assertThat(sub.getPlan()).isEqualTo("PRO");

        subscriptionService.releaseQuota(EMAIL, 40);
        assertThatThrownBy(() -> subscriptionService.reserveQuota(EMAIL, 11))
                .hasFieldOrPropertyWithValue("status", HttpStatus.PAYLOAD_TOO_LARGE);
        subscriptionService.reserveQuota(EMAIL, 10);
        assertThat(sub.getUsedBytes()).isEqualTo(90);
    }

    @Test
    void reconcileUsedBytes_usesOneBatchedAggregateUpdate() {
        when(subRepo.reconcileUsedBytesFromFiles()).thenReturn(3);

        subscriptionService.reconcileUsedBytes();

        verify(subRepo).reconcileUsedBytesFromFiles();
        verify(subRepo, never()).findAll();
    }
}
