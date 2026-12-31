package com.cloud.drive.service;

import com.cloud.drive.model.FileEntity;
import com.cloud.drive.repository.FileRepository;
import com.cloud.drive.repository.FileShareRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Callers authorize the action and hold the file row lock until the purge commits. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class FilePurgeService {
    private final FileRepository files;
    private final FileShareRepository shares;
    private final BlobStorageService blobs;
    private final SubscriptionService subscriptions;

    public FilePurgeService(FileRepository files, FileShareRepository shares,
                            BlobStorageService blobs, SubscriptionService subscriptions) {
        this.files = files;
        this.shares = shares;
        this.blobs = blobs;
        this.subscriptions = subscriptions;
    }

    public void purgeLocked(FileEntity file) {
        String key = file.getBlobFileName();
        if (key != null && !key.isBlank()) {
            blobs.deleteFile(key);
        }
        finishLocked(file);
    }

    /** Scheduled cleanup has already deleted the blob before locking its claim. */
    void finishLocked(FileEntity file) {
        shares.deleteByFileId(file.getId());
        files.delete(file);
        Long bytes = file.getSize();
        if (bytes != null && bytes > 0) {
            subscriptions.releaseQuotaIfPresent(file.getUserId(), bytes);
        }
    }
}
