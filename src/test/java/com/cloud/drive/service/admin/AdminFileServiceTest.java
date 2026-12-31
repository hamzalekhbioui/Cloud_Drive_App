package com.cloud.drive.service.admin;

import com.cloud.drive.exception.ApiException;
import com.cloud.drive.model.FileEntity;
import com.cloud.drive.repository.*;
import com.cloud.drive.service.FilePurgeService;
import com.cloud.drive.security.admin.AdminPrincipal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.List;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AdminFileServiceTest {
    @Mock private FileRepository fileRepository;
    @Mock private FileShareRepository shareRepository;
    @Mock private TeamRepository teamRepository;
    @Mock private FilePurgeService filePurgeService;
    @Mock private AdminAuditService auditService;

    @InjectMocks private AdminFileService service;

    @Test
    void softDeleteAndRestore_areGlobalAndUpdateDeletedAt() {
        FileEntity file = file();
        when(fileRepository.lockAvailableFile(7L)).thenReturn(Optional.of(file));
        when(fileRepository.save(any(FileEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));

        service.softDelete(7L);
        assertThat(file.getDeletedAt()).isNotNull();
        service.restore(7L);
        assertThat(file.getDeletedAt()).isNull();
        verifyNoInteractions(filePurgeService);
    }

    @Test
    void purge_delegatesLockedFileToSharedPurge() {
        FileEntity file = file();
        when(fileRepository.lockAvailableFile(7L)).thenReturn(Optional.of(file));

        service.purge(7L);

        verify(filePurgeService).purgeLocked(file);
    }

    @Test
    void purge_recordsExactlyOneAuditRowBeforeMutation() {
        FileEntity file = file();
        AdminPrincipal admin = new AdminPrincipal(1L, "admin@example.com", "Admin");
        when(fileRepository.lockAvailableFile(7L)).thenReturn(Optional.of(file));

        service.purge(7L, admin, "10.0.0.1");

        var order = inOrder(auditService, filePurgeService);
        order.verify(auditService).record(admin, AdminAuditActions.FILE_PURGE, "FILE", "7",
                "{\"fileId\":7}", "10.0.0.1");
        order.verify(filePurgeService).purgeLocked(file);
        verifyNoMoreInteractions(auditService, filePurgeService);
    }

    @Test
    void missingFile_isRejected() {
        when(fileRepository.lockAvailableFile(7L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.purge(7L))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("File not found");
        verifyNoInteractions(filePurgeService, auditService);
    }

    @Test
    void listFiles_batchLoadsRelatedRowsForTheWholePage() {
        FileEntity first = file();
        FileEntity second = file();
        second.setId(8L);
        second.setOriginalFileName("photo.png");
        PageRequest pageable = PageRequest.of(0, 20);
        when(fileRepository.findAllForAdmin(isNull(), isNull(), isNull(), isNull(), isNull(),
                isNull(), isNull(), eq(pageable)))
                .thenReturn(new PageImpl<>(List.of(first, second), pageable, 2));
        when(shareRepository.findByFileIdInOrderByCreatedAtDesc(List.of(7L, 8L))).thenReturn(List.of());

        var result = service.listFiles(null, null, null, null, null, null, null, pageable);

        assertThat(result.getContent()).hasSize(2);
        verify(shareRepository).findByFileIdInOrderByCreatedAtDesc(List.of(7L, 8L));
        verify(shareRepository, never()).findByFileIdOrderByCreatedAtDesc(anyLong());
        verify(fileRepository, never()).findById(anyLong());
    }

    private FileEntity file() {
        FileEntity file = new FileEntity();
        file.setId(7L);
        file.setOriginalFileName("report.pdf");
        file.setUserId("owner@example.com");
        file.setBlobFileName("blob-key");
        file.setSize(10L);
        return file;
    }
}
