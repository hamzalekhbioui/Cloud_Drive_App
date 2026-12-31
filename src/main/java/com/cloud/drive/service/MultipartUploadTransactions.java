package com.cloud.drive.service;

import com.cloud.drive.exception.ApiException;
import com.cloud.drive.model.FileEntity;
import com.cloud.drive.repository.FileRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/** Separate transaction boundaries so the multipart transfer never holds the quota lock. */
@Service
@Transactional
public class MultipartUploadTransactions {
    private static final Logger log = LoggerFactory.getLogger(MultipartUploadTransactions.class);

    private final FileRepository files;
    private final SubscriptionService subscriptions;
    private final BlobStorageService blobs;

    public MultipartUploadTransactions(FileRepository files, SubscriptionService subscriptions,
                                       BlobStorageService blobs) {
        this.files = files;
        this.subscriptions = subscriptions;
        this.blobs = blobs;
    }

    public Long reserve(FileEntity pending) {
        subscriptions.reserveQuota(pending.getUserId(), pending.getSize());
        return files.save(pending).getId();
    }

    public FileEntity activate(Long id, String url) {
        FileEntity file = files.lockPendingUpload(id)
                .orElseThrow(() -> new ApiException("Upload is no longer pending", HttpStatus.CONFLICT));
        file.setUrl(url);
        file.setStatus("ACTIVE");
        file.setUploadExpiresAt(null);
        return file;
    }

    public void abort(Long id) {
        // A commit error can have an ambiguous outcome. Never delete an already active blob.
        files.lockPendingUpload(id).ifPresent(file -> {
            long reserved = file.getSize();
            boolean deleted = false;
            try {
                blobs.deleteFile(file.getBlobFileName());
                deleted = true;
            } catch (RuntimeException cleanupFailure) {
                // The sweeper retries deletion. Zero bytes keeps reconciliation and retry quota-neutral.
                file.setSize(0L);
                file.setUploadExpiresAt(LocalDateTime.now());
                log.warn("Deferring multipart blob cleanup for file {}", id, cleanupFailure);
            }
            if (deleted) files.delete(file);
            if (reserved > 0) subscriptions.releaseQuota(file.getUserId(), reserved);
        });
    }
}
