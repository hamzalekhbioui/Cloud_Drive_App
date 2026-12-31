package com.cloud.drive.service;

import com.cloud.drive.model.FileEntity;
import com.cloud.drive.repository.FileRepository;
import com.cloud.drive.storage.StorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;

@Service
public class FileCleanupService {
    private static final Logger log = LoggerFactory.getLogger(FileCleanupService.class);
    private static final PageRequest BATCH = PageRequest.of(0, 100);
    private static final int RETENTION_DAYS = 30;
    private static final int RETRY_MINUTES = 10;

    private final FileRepository files;
    private final SubscriptionService subscriptions;
    private final StorageService storage;
    private final TransactionTemplate transaction;

    public FileCleanupService(FileRepository files, SubscriptionService subscriptions,
                              StorageService storage, PlatformTransactionManager manager) {
        this.files = files;
        this.subscriptions = subscriptions;
        this.storage = storage;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Scheduled(fixedDelayString = "${app.upload.cleanup-delay-ms:60000}")
    public void cleanupExpiredUploads() {
        // Also recover interrupted deletions without waiting for the next trash sweep.
        sweep(Kind.UPLOAD_OR_RETRY, LocalDateTime.now());
    }

    @Scheduled(fixedDelayString = "${app.trash.cleanup-delay-ms:21600000}",
            initialDelayString = "${app.trash.cleanup-initial-delay-ms:120000}")
    public void cleanupExpiredTrash() {
        sweep(Kind.TRASH, LocalDateTime.now().minusDays(RETENTION_DAYS));
    }

    private enum Kind { UPLOAD_OR_RETRY, TRASH }
    private record Claim(long id, String blobKey, LocalDateTime claimedAt) {}

    private void sweep(Kind kind, LocalDateTime cutoff) {
        LocalDateTime retryBefore = LocalDateTime.now(ZoneOffset.UTC).minusMinutes(RETRY_MINUTES);
        long after = 0;
        while (true) {
            List<Long> ids = kind == Kind.TRASH
                    ? files.expiredTrashIds(after, cutoff, BATCH)
                    : files.expiredUploadAndRetryIds(after, cutoff, retryBefore, BATCH);
            for (Long id : ids) {
                try {
                    Claim claim = transaction.execute(tx -> claim(id, kind, cutoff, retryBefore));
                    if (claim == null) continue;

                    // Deletion is idempotent. No database lock is held during the Azure request.
                    storage.delete(claim.blobKey());
                    transaction.executeWithoutResult(tx -> finish(claim));
                } catch (RuntimeException ex) {
                    log.error("file_cleanup_failed fileId={} kind={}", id, kind, ex);
                }
            }
            if (ids.size() < BATCH.getPageSize()) return;
            after = ids.get(ids.size() - 1);
        }
    }

    private Claim claim(long id, Kind kind, LocalDateTime cutoff, LocalDateTime retryBefore) {
        FileEntity file = files.lockCleanupCandidate(id).orElse(null);
        if (file == null) return null;

        // The scan is only a hint. Recheck the current row after taking its lock.
        if (file.getCleanupClaimedAt() != null) {
            if (kind != Kind.UPLOAD_OR_RETRY || !file.getCleanupClaimedAt().isBefore(retryBefore)) return null;
        } else if (kind == Kind.TRASH) {
            if (!"ACTIVE".equals(file.getStatus()) || file.getDeletedAt() == null
                    || !file.getDeletedAt().isBefore(cutoff)) return null;
        } else if (!"PENDING".equals(file.getStatus()) || file.getUploadExpiresAt() == null
                || !file.getUploadExpiresAt().isBefore(cutoff)) {
            return null;
        }

        // Match PostgreSQL timestamp precision so a stale worker cannot finalize a newer claim.
        LocalDateTime claimedAt = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        file.setCleanupClaimedAt(claimedAt);
        return new Claim(id, file.getBlobFileName(), claimedAt);
    }

    private void finish(Claim claim) {
        files.lockCleanupClaim(claim.id(), claim.claimedAt()).ifPresent(file -> {
            files.delete(file);
            if (file.getSize() != null && file.getSize() > 0) {
                subscriptions.releaseQuota(file.getUserId(), file.getSize());
            }
        });
    }
}
