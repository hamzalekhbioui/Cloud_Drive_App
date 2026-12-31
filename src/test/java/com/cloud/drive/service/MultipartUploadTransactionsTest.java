package com.cloud.drive.service;

import com.cloud.drive.model.FileEntity;
import com.cloud.drive.repository.FileRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class MultipartUploadTransactionsTest {
    @Mock private FileRepository files;
    @Mock private SubscriptionService subscriptions;
    @Mock private BlobStorageService blobs;
    @InjectMocks private MultipartUploadTransactions uploads;

    @Test
    void abortDoesNothingIfUploadAlreadyActivatedOrRemoved() {
        when(files.lockPendingUpload(42L)).thenReturn(Optional.empty());

        uploads.abort(42L);

        verifyNoInteractions(blobs, subscriptions);
        verify(files, never()).delete(any());
    }

    @Test
    void blobDeletionFailureReleasesQuotaOnceAndLeavesAnExpiredRetry() {
        FileEntity pending = new FileEntity();
        pending.setStatus("PENDING");
        pending.setUserId("owner@example.com");
        pending.setBlobFileName("upload.png");
        pending.setSize(100L);
        pending.setUploadExpiresAt(LocalDateTime.now().plusMinutes(10));
        when(files.lockPendingUpload(42L)).thenReturn(Optional.of(pending));
        doThrow(new IllegalStateException("Azure unavailable")).doNothing()
                .when(blobs).deleteFile("upload.png");

        uploads.abort(42L);

        assertThat(pending.getStatus()).isEqualTo("PENDING");
        assertThat(pending.getSize()).isZero();
        assertThat(pending.getUploadExpiresAt()).isBeforeOrEqualTo(LocalDateTime.now());
        verify(files, never()).delete(pending);

        uploads.abort(42L);

        verify(files).delete(pending);
        verify(subscriptions).releaseQuota("owner@example.com", 100L);
        verifyNoMoreInteractions(subscriptions);
    }
}
