package com.cloud.drive.service.admin;

import com.cloud.drive.dto.admin.billing.*;
import com.cloud.drive.exception.ApiException;
import com.cloud.drive.model.*;
import com.cloud.drive.repository.*;
import com.cloud.drive.security.admin.AdminPrincipal;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;

@Service
public class AdminBillingService {
    private final SubscriptionRepository subscriptionRepository;
    private final UsageTrackingRepository usageRepository;
    private final PlanRepository planRepository;
    private final AdminAuditService auditService;

    public AdminBillingService(SubscriptionRepository subscriptionRepository,
                               UsageTrackingRepository usageRepository,
                               PlanRepository planRepository,
                               AdminAuditService auditService) {
        this.subscriptionRepository = subscriptionRepository;
        this.usageRepository = usageRepository;
        this.planRepository = planRepository;
        this.auditService = auditService;
    }

    @Transactional(readOnly = true)
    public Page<AdminSubscriptionDto> listSubscriptions(String status, String plan,
                                                         LocalDateTime fromDate, LocalDateTime toDate,
                                                         Pageable pageable) {
        return subscriptionRepository.findAllForAdmin(blankToNull(status), blankToNull(plan),
                        fromDate, toDate, pageable).map(this::toSubscriptionDto);
    }

    @Transactional(readOnly = true)
    public Page<AdminUsageDto> listUsage(String userEmail, String plan, LocalDate fromDate,
                                         LocalDate toDate, Pageable pageable) {
        return usageRepository.findAllForAdmin(blankToNull(userEmail), blankToNull(plan), fromDate, toDate, pageable)
                .map(this::toUsageDto);
    }

    @Transactional
    public AdminSubscriptionDto overridePlan(String userId, Long planId) {
        return overridePlan(userId, planId, null, null);
    }

    @Transactional
    public AdminSubscriptionDto overridePlan(String userId, Long planId, AdminPrincipal admin, String ip) {
        Subscription subscription = findSubscriptionForUpdate(userId);
        Plan plan = planRepository.findById(planId)
                .orElseThrow(() -> new ApiException("Plan not found", HttpStatus.NOT_FOUND));
        record(admin, AdminAuditActions.PLAN_OVERRIDE, "USER", userId,
                "{\"userId\":\"" + userId + "\",\"planId\":" + planId + "}", ip);
        subscription.setPlanRecord(plan);
        subscription.setStatus(SubscriptionStatus.ACTIVE);
        subscription.setCancelAtPeriodEnd(false);
        return toSubscriptionDto(subscriptionRepository.save(subscription));
    }

    @Transactional
    public AdminSubscriptionDto extendSubscription(String userId, int days) {
        return extendSubscription(userId, days, null, null);
    }

    @Transactional
    public AdminSubscriptionDto extendSubscription(String userId, int days, AdminPrincipal admin, String ip) {
        if (days < 1) {
            throw new ApiException("Extension must be at least one day", HttpStatus.BAD_REQUEST);
        }
        Subscription subscription = findSubscriptionForUpdate(userId);
        record(admin, AdminAuditActions.SUBSCRIPTION_EXTEND, "USER", userId,
                "{\"userId\":\"" + userId + "\",\"days\":" + days + "}", ip);
        LocalDateTime base = subscription.getCurrentPeriodEnd() != null
                ? subscription.getCurrentPeriodEnd() : LocalDateTime.now();
        LocalDateTime extended = base.plusDays(days);
        subscription.setCurrentPeriodEnd(extended);
        subscription.setEndDate(extended);
        subscription.setCancelAtPeriodEnd(false);
        if (subscription.getStatusValue() == SubscriptionStatus.CANCELLED) {
            subscription.setStatus(SubscriptionStatus.ACTIVE);
        }
        return toSubscriptionDto(subscriptionRepository.save(subscription));
    }

    @Transactional
    public AdminSubscriptionDto cancelSubscription(String userId) {
        return cancelSubscription(userId, null, null);
    }

    @Transactional
    public AdminSubscriptionDto cancelSubscription(String userId, AdminPrincipal admin, String ip) {
        Subscription subscription = findSubscriptionForUpdate(userId);
        record(admin, AdminAuditActions.SUBSCRIPTION_CANCEL, "USER", userId,
                "{\"userId\":\"" + userId + "\"}", ip);
        subscription.cancelNow(LocalDateTime.now());
        return toSubscriptionDto(subscriptionRepository.save(subscription));
    }

    @Transactional
    public void resetUsage(String userEmail) {
        resetUsage(userEmail, null, null);
    }

    @Transactional
    public void resetUsage(String userEmail, AdminPrincipal admin, String ip) {
        record(admin, AdminAuditActions.USAGE_RESET, "USER", userEmail,
                "{\"userEmail\":\"" + userEmail + "\"}", ip);
        usageRepository.deleteByUserEmail(userEmail);
    }

    private Subscription findSubscriptionForUpdate(String userId) {
        return subscriptionRepository.findForUpdate(userId)
                .orElseThrow(() -> new ApiException("Subscription not found", HttpStatus.NOT_FOUND));
    }

    private AdminSubscriptionDto toSubscriptionDto(Subscription value) {
        AdminSubscriptionDto dto = new AdminSubscriptionDto();
        dto.setId(value.getId());
        dto.setUserEmail(value.getUserEmail());
        dto.setPlanId(value.getPlanRecord() == null ? null : value.getPlanRecord().getId());
        dto.setPlan(value.getPlan());
        dto.setStatus(value.getStatus());
        dto.setUsedBytes(value.getUsedBytes());
        dto.setStartDate(value.getStartDate());
        dto.setEndDate(value.getEndDate());
        dto.setCurrentPeriodStart(value.getCurrentPeriodStart());
        dto.setCurrentPeriodEnd(value.getCurrentPeriodEnd());
        dto.setCancelAtPeriodEnd(value.isCancelAtPeriodEnd());
        return dto;
    }

    private AdminUsageDto toUsageDto(UsageTracking value) {
        AdminUsageDto dto = new AdminUsageDto();
        dto.setId(value.getId());
        dto.setUserEmail(value.getUserEmail());
        dto.setResourceType(value.getResourceType());
        dto.setPeriodStart(value.getPeriodStart());
        dto.setPeriodEnd(value.getPeriodEnd());
        dto.setUsageCount(value.getUsageCount());
        return dto;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private void record(AdminPrincipal admin, String action, String targetType, String targetId,
                        String detail, String ip) {
        if (auditService != null && admin != null) {
            auditService.record(admin, action, targetType, targetId, detail, ip);
        }
    }
}
