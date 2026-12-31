package com.cloud.drive.service;

import com.cloud.drive.dto.subscription.SubscriptionResponse;
import com.cloud.drive.exception.ApiException;
import com.cloud.drive.model.Subscription;
import com.cloud.drive.repository.SubscriptionRepository;
import com.cloud.drive.service.EntitlementService.Entitlements;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

@Service
public class SubscriptionService {

    private static final Logger log = LoggerFactory.getLogger(SubscriptionService.class);

    private final SubscriptionRepository subRepo;
    private final EntitlementService entitlements;

    public SubscriptionService(SubscriptionRepository subRepo, EntitlementService entitlements) {
        this.subRepo = subRepo;
        this.entitlements = entitlements;
    }

    /** Returns the user's subscription, creating a FREE one if none exists. */
    @Transactional
    public SubscriptionResponse getSubscription(String userEmail) {
        Subscription sub = subRepo.findByUserEmail(userEmail).orElseGet(() -> createFree(userEmail));
        return toResponse(sub);
    }

    // ── atomic quota operations ─────────────────────────────────────────────

    /**
     * Both upload paths check the per-file and total limits under the same subscription lock.
     *
     * <p>The lock prevents concurrent uploads from reading the same {@code usedBytes}
     * value (TOCTOU race). The reservation is committed with the caller's transaction.</p>
     */
    @Transactional
    public void reserveQuota(String userEmail, long declaredBytes) {
        if (declaredBytes < 0) {
            throw new ApiException("File size cannot be negative", HttpStatus.BAD_REQUEST);
        }
        Subscription sub = subRepo.findForUpdate(userEmail)
                .orElseGet(() -> createFree(userEmail));
        Entitlements limits = entitlements.resolve(sub);
        long max = limits.maxFileSizeBytes();
        if (max > 0 && declaredBytes > max) {
            throw new ApiException("File exceeds the maximum size allowed by your plan.",
                    HttpStatus.PAYLOAD_TOO_LARGE);
        }
        if (declaredBytes > limits.storageLimitBytes() - sub.getUsedBytes()) {
            throw new ApiException(
                    "Storage quota exceeded for the " + limits.plan() + " plan. Permanently delete some files to free up space.",
                    HttpStatus.PAYMENT_REQUIRED);
        }
        sub.reserve(declaredBytes);
        subRepo.save(sub);
    }

    /**
     * Releases previously-reserved bytes when a file is permanently deleted.
     * Acquires a pessimistic lock to prevent concurrent modification.
     */
    @Transactional
    public void releaseQuota(String userEmail, long bytes) {
        if (!releaseQuotaIfPresent(userEmail, bytes)) {
            throw new ApiException("Subscription not found", HttpStatus.NOT_FOUND);
        }
    }

    // Files created before subscriptions existed may have no quota counter to update.
    @Transactional
    boolean releaseQuotaIfPresent(String userEmail, long bytes) {
        var existing = subRepo.findForUpdate(userEmail);
        if (existing.isEmpty()) return false;
        Subscription sub = existing.get();
        sub.setUsedBytes(Math.max(0, sub.getUsedBytes() - bytes));
        subRepo.save(sub);
        return true;
    }

    public long getStorageLimitBytes(String userEmail) {
        return entitlements.forUser(userEmail).storageLimitBytes();
    }

    @Transactional
    public Entitlements getEntitlementsForUpdate(String userEmail) {
        Subscription subscription = subRepo.findForUpdate(userEmail)
                .orElseGet(() -> createFree(userEmail));
        return entitlements.resolve(subscription);
    }

    @Transactional(readOnly = true)
    public long getStorageUsedBytes(String userEmail) {
        return subRepo.findByUserEmail(userEmail).map(Subscription::getUsedBytes).orElse(0L);
    }

    // ── periodic reconciliation ─────────────────────────────────────────────

    /**
     * Correctness repair: recomputes {@code usedBytes} from {@code SUM(size)}
     * to heal any drift caused by failed commits or bugs.
     * Runs every 6 hours.
     */
    @Scheduled(fixedDelay = 6 * 60 * 60 * 1000, initialDelay = 60_000)
    @Transactional
    public void reconcileUsedBytes() {
        int corrected = subRepo.reconcileUsedBytesFromFiles();
        if (corrected > 0) {
            log.info("Quota reconciliation: corrected {} subscription(s)", corrected);
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private Subscription createFree(String userEmail) {
        Subscription s = new Subscription();
        s.setUserEmail(userEmail);
        s.setPlanRecord(entitlements.freePlan());
        s.setStatus("ACTIVE");
        s.setStartDate(LocalDateTime.now());
        return subRepo.save(s);
    }

    private SubscriptionResponse toResponse(Subscription sub) {
        Entitlements limits = entitlements.resolve(sub);
        long used  = sub.getUsedBytes();
        long limit = limits.storageLimitBytes();

        SubscriptionResponse r = new SubscriptionResponse();
        r.setPlan(limits.plan());
        r.setStatus(sub.getStatus());
        r.setStorageLimitBytes(limit);
        r.setStorageUsedBytes(used);
        r.setUsagePercent(limit > 0 ? (used * 100.0 / limit) : 0);
        r.setStartDate(sub.getStartDate());
        r.setEndDate(sub.getEndDate());
        r.setBillingInterval(sub.getBillingInterval());
        r.setCurrentPeriodStart(sub.getCurrentPeriodStart());
        r.setCurrentPeriodEnd(sub.getCurrentPeriodEnd());
        r.setCancelAtPeriodEnd(sub.isCancelAtPeriodEnd());
        return r;
    }
}
