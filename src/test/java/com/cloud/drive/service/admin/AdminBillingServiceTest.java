package com.cloud.drive.service.admin;

import com.cloud.drive.dto.admin.billing.AdminSubscriptionDto;
import com.cloud.drive.model.Plan;
import com.cloud.drive.model.Subscription;
import com.cloud.drive.repository.*;
import com.cloud.drive.security.admin.AdminPrincipal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AdminBillingServiceTest {
    @Mock private SubscriptionRepository subscriptionRepository;
    @Mock private UsageTrackingRepository usageRepository;
    @Mock private PlanRepository planRepository;
    @Mock private AdminAuditService auditService;

    @InjectMocks private AdminBillingService service;

    @Test
    void overridePlan_updatesSubscriptionPlanImmediately() {
        Plan plan = new Plan();
        plan.setId(2L);
        plan.setSlug("PRO");
        plan.setStorageLimitBytes(10_000L);
        Subscription subscription = new Subscription();
        subscription.setId(8L);
        subscription.setUserEmail("owner@example.com");
        subscription.setPlanRecord(plan);

        Plan business = new Plan();
        business.setId(3L);
        business.setSlug("BUSINESS");
        business.setStorageLimitBytes(100_000L);
        when(subscriptionRepository.findForUpdate("owner@example.com")).thenReturn(Optional.of(subscription));
        when(planRepository.findById(3L)).thenReturn(Optional.of(business));
        when(subscriptionRepository.save(any(Subscription.class))).thenAnswer(invocation -> invocation.getArgument(0));

        AdminSubscriptionDto result = service.overridePlan("owner@example.com", 3L);

        assertThat(subscription.getPlan()).isEqualTo("BUSINESS");
        assertThat(subscription.getPlanRecord()).isSameAs(business);
        assertThat(result.getPlan()).isEqualTo("BUSINESS");
        verify(subscriptionRepository).save(subscription);
    }

    @Test
    void overridePlan_recordsExactlyOneAuditRowBeforeMutation() {
        Subscription subscription = new Subscription();
        subscription.setUserEmail("owner@example.com");
        Plan current = new Plan();
        current.setSlug("FREE");
        subscription.setPlanRecord(current);
        Plan target = new Plan();
        target.setId(3L);
        target.setSlug("PRO");
        when(subscriptionRepository.findForUpdate("owner@example.com")).thenReturn(Optional.of(subscription));
        when(planRepository.findById(3L)).thenReturn(Optional.of(target));
        when(subscriptionRepository.save(any(Subscription.class))).thenAnswer(invocation -> invocation.getArgument(0));
        AdminPrincipal admin = new AdminPrincipal(1L, "admin@example.com", "Admin");

        service.overridePlan("owner@example.com", 3L, admin, "10.0.0.1");

        verify(auditService).record(admin, AdminAuditActions.PLAN_OVERRIDE, "USER", "owner@example.com",
                "{\"userId\":\"owner@example.com\",\"planId\":3}", "10.0.0.1");
        verify(auditService, times(1)).record(any(), any(), any(), any(), any(), any());
    }
}
