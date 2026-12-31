package com.cloud.drive.service;

import com.cloud.drive.model.FileEntity;
import com.cloud.drive.repository.FileRepository;
import com.cloud.drive.repository.FileShareRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FilePurgeServiceTest {
    @Mock private FileRepository files;
    @Mock private FileShareRepository shares;
    @Mock private BlobStorageService blobs;
    @Mock private SubscriptionService subscriptions;
    @InjectMocks private FilePurgeService purge;

    @Test
    void purgeReleasesTheUploadersBytesForTeamFiles() {
        FileEntity file = file(512L);
        file.setTeamId(8L);

        purge.purgeLocked(file);

        verify(blobs).deleteFile("blob-key");
        verify(shares).deleteByFileId(42L);
        verify(files).delete(file);
        verify(subscriptions).releaseQuotaIfPresent("uploader@example.com", 512L);
        verifyNoMoreInteractions(subscriptions);
    }

    @Test
    void storageFailureLeavesMetadataAndQuotaUntouched() {
        var failure = new IllegalStateException("Azure unavailable");
        doThrow(failure).when(blobs).deleteFile("blob-key");

        assertThatThrownBy(() -> purge.purgeLocked(file(512L))).isSameAs(failure);

        verifyNoInteractions(files, shares, subscriptions);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {0, -1})
    void cleanupWithoutReservedBytesNeverAdjustsQuota(Long size) {
        FileEntity file = file(size);

        purge.finishLocked(file);

        verify(files).delete(file);
        verifyNoInteractions(blobs, subscriptions);
    }

    private FileEntity file(Long size) {
        FileEntity file = new FileEntity();
        file.setId(42L);
        file.setBlobFileName("blob-key");
        file.setUserId("uploader@example.com");
        file.setSize(size);
        return file;
    }
}
