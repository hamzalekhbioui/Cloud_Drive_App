package com.cloud.drive.service;

import com.cloud.drive.dto.FileResponseDto;
import com.cloud.drive.exception.ApiException;
import com.cloud.drive.model.FileEntity;
import com.cloud.drive.model.Folder;
import com.cloud.drive.model.TeamMember;
import com.cloud.drive.repository.FileRepository;
import com.cloud.drive.repository.FolderRepository;
import com.cloud.drive.repository.TeamMemberRepository;
import com.cloud.drive.storage.StorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FileServiceTest {

    @Mock private BlobStorageService blobStorageService;
    @Mock private FileRepository fileRepository;
    @Mock private FolderRepository folderRepository;
    @Mock private SubscriptionService subscriptionService;
    @Mock private TeamMemberRepository teamMemberRepository;
    @Mock private StorageService storageService;
    @Mock private MultipartUploadTransactions multipartUploads;
    @Mock private FilePurgeService filePurgeService;

    @InjectMocks private FileService fileService;

    private static final String OWNER = "alice@example.com";
    private static final String OTHER_USER = "bob@example.com";

    private FileEntity ownedFile() {
        FileEntity f = new FileEntity();
        f.setId(42L);
        f.setUserId(OWNER);
        f.setOriginalFileName("report.pdf");
        f.setBlobFileName("uuid-report.pdf");
        f.setUrl("https://blob/old-url");
        f.setSize(1024L);
        f.setType("application/pdf");
        f.setCreatedAt(LocalDateTime.now());
        f.setStarred(false);
        return f;
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = 8L)
    void uploadFile_reservesInRequestedScopeAndReturnsFreshSasUrl(Long teamId) throws IOException {
        if (teamId != null) {
            TeamMember member = new TeamMember();
            member.setStatus("ACTIVE");
            when(teamMemberRepository.findByTeamIdAndUserEmail(teamId, OWNER)).thenReturn(Optional.of(member));
        }
        MockMultipartFile multipart = new MockMultipartFile(
                "file", "report.pdf", "application/pdf", "%PDF-1.4\n%âãÏÓ\n".getBytes());
        when(blobStorageService.uploadFile(any(), anyString(), anyString())).thenReturn("https://blob/sas-url");
        when(multipartUploads.reserve(any())).thenReturn(42L);
        FileEntity uploaded = ownedFile();
        uploaded.setTeamId(teamId);
        uploaded.setUrl("https://blob/sas-url");
        when(multipartUploads.activate(42L, uploaded.getUrl())).thenReturn(uploaded);

        FileResponseDto dto = fileService.uploadFile(multipart, OWNER, teamId);

        assertThat(dto.getTeamId()).isEqualTo(teamId);
        assertThat(dto.getOriginalFileName()).isEqualTo("report.pdf");
        assertThat(dto.getUrl()).isEqualTo("https://blob/sas-url");
        assertThat(dto.getType()).isEqualTo("application/pdf");
        verify(multipartUploads).reserve(argThat(fe ->
                fe.getUserId().equals(OWNER)
                        && java.util.Objects.equals(fe.getTeamId(), teamId)
                        && fe.getBlobFileName().startsWith(OWNER + "/")
                        && fe.getBlobFileName().endsWith(".pdf")
                        && fe.getOriginalFileName().equals("report.pdf")
                        && fe.getSize() == multipart.getSize()
                        && fe.getStatus().equals("PENDING")
                        && fe.getUploadExpiresAt().isAfter(fe.getCreatedAt())));
    }

    @Test
    void pendingTeamMemberCannotReserveOrTransferMultipartUpload() {
        TeamMember pending = new TeamMember();
        pending.setStatus("PENDING");
        when(teamMemberRepository.findByTeamIdAndUserEmail(8L, OWNER)).thenReturn(Optional.of(pending));
        MockMultipartFile file = new MockMultipartFile("file", "team.txt", "text/plain", "text".getBytes());

        assertThatThrownBy(() -> fileService.uploadFile(file, OWNER, 8L))
                .isInstanceOf(ApiException.class).hasFieldOrPropertyWithValue("status", HttpStatus.FORBIDDEN);
        verifyNoInteractions(multipartUploads, blobStorageService);
    }

    @Test
    void multipartFailurePreservesTheTransferErrorIfCompensationAlsoFails() throws IOException {
        MockMultipartFile file = new MockMultipartFile("file", "report.txt", "text/plain", "text".getBytes());
        when(multipartUploads.reserve(any())).thenReturn(42L);
        IOException transferFailure = new IOException("Stream failed");
        when(blobStorageService.uploadFile(eq(file), anyString(), anyString())).thenThrow(transferFailure);
        RuntimeException cleanupFailure = new IllegalStateException("Database unavailable");
        doThrow(cleanupFailure).when(multipartUploads).abort(42L);

        assertThatThrownBy(() -> fileService.uploadFile(file, OWNER, null))
                .isSameAs(transferFailure)
                .hasSuppressedException(cleanupFailure);
        verify(multipartUploads, never()).activate(any(), anyString());
    }

    @Test
    void rejectedMultipartReservationDoesNotUploadOrReleaseBytes() throws IOException {
        MockMultipartFile file = new MockMultipartFile("file", "report.txt", "text/plain", "text".getBytes());
        when(multipartUploads.reserve(any())).thenThrow(new ApiException("Quota exceeded", HttpStatus.PAYMENT_REQUIRED));

        assertThatThrownBy(() -> fileService.uploadFile(file, OWNER, null))
                .hasFieldOrPropertyWithValue("status", HttpStatus.PAYMENT_REQUIRED);
        verify(blobStorageService, never()).uploadFile(any(), anyString(), anyString());
        verify(multipartUploads, never()).abort(any());
    }

    @Test
    void getFilesByUser_regeneratesSasUrlPerFile() {
        FileEntity file = ownedFile();
        PageRequest pageable = PageRequest.of(0, 50);
        when(fileRepository.findVisibleByUser(OWNER, "", pageable))
                .thenReturn(new PageImpl<>(List.of(file), pageable, 1));
        when(blobStorageService.generateSasUrlForBlob("uuid-report.pdf"))
                .thenReturn("https://blob/fresh-url");

        Page<FileResponseDto> result = fileService.getFilesByUser(OWNER, null, pageable);

        assertThat(result.getContent()).hasSize(1);
        assertThat(result.getContent().get(0).getUrl()).isEqualTo("https://blob/fresh-url");
        verify(blobStorageService).generateSasUrlForBlob("uuid-report.pdf");
    }

    @Test
    void deleteFile_setsDeletedAt() {
        FileEntity file = ownedFile();
        when(fileRepository.lockAvailableFile(42L)).thenReturn(Optional.of(file));

        fileService.deleteFile(42L, OWNER);

        assertThat(file.getDeletedAt()).isNotNull();
        verify(fileRepository).save(file);
    }

    @Test
    void deleteFile_throwsForbidden_whenNotOwner() {
        FileEntity file = ownedFile();
        when(fileRepository.lockAvailableFile(42L)).thenReturn(Optional.of(file));

        assertThatThrownBy(() -> fileService.deleteFile(42L, OTHER_USER))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("status", HttpStatus.FORBIDDEN);

        verify(fileRepository, never()).save(any());
    }

    @Test
    void deleteFile_throwsNotFound_whenMissing() {
        when(fileRepository.lockAvailableFile(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> fileService.deleteFile(99L, OWNER))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("status", HttpStatus.NOT_FOUND);
    }

    @Test
    void restoreFile_clearsDeletedAt() {
        FileEntity file = ownedFile();
        file.setDeletedAt(LocalDateTime.now());
        when(fileRepository.lockAvailableFile(42L)).thenReturn(Optional.of(file));

        fileService.restoreFile(42L, OWNER);

        assertThat(file.getDeletedAt()).isNull();
        verify(fileRepository).save(file);
    }

    @Test
    void permanentlyDelete_delegatesAuthorizedFileToSharedPurge() {
        FileEntity file = ownedFile();
        when(fileRepository.lockAvailableFile(42L)).thenReturn(Optional.of(file));

        fileService.permanentlyDeleteFile(42L, OWNER);

        verify(filePurgeService).purgeLocked(file);
    }

    @Test
    void toggleStar_flipsValue() {
        FileEntity file = ownedFile();
        when(fileRepository.lockAvailableFile(42L)).thenReturn(Optional.of(file));
        when(fileRepository.save(any(FileEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        FileResponseDto first = fileService.toggleStar(42L, OWNER);
        assertThat(first.isStarred()).isTrue();

        FileResponseDto second = fileService.toggleStar(42L, OWNER);
        assertThat(second.isStarred()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({
            ",",
            "MEMBER, ACTIVE",
            "ADMIN, PENDING",
            "OWNER, PENDING"
    })
    void cannotOrganizeAnotherUsersFileWithoutActiveAdminRole(String role, String status) {
        FileEntity file = ownedFile();
        file.setFolderId(5L);
        if (role != null) {
            file.setTeamId(8L);
            TeamMember member = new TeamMember();
            member.setRole(role);
            member.setStatus(status);
            when(teamMemberRepository.findByTeamIdAndUserEmail(8L, OTHER_USER)).thenReturn(Optional.of(member));
        }
        when(fileRepository.lockAvailableFile(42L)).thenReturn(Optional.of(file));

        assertThatThrownBy(() -> fileService.renameFile(42L, OTHER_USER, "changed.pdf"))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("status", HttpStatus.FORBIDDEN);
        assertThatThrownBy(() -> fileService.moveFile(42L, OTHER_USER, null))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("status", HttpStatus.FORBIDDEN);

        assertThat(file.getOriginalFileName()).isEqualTo("report.pdf");
        assertThat(file.getFolderId()).isEqualTo(5L);
        verify(fileRepository, never()).save(any());
    }

    @ParameterizedTest
    @CsvSource({
            "alice@example.com,",
            "bob@example.com, ADMIN",
            "bob@example.com, OWNER"
    })
    void ownerOrActiveTeamAdminCanOrganizeFileWithinScope(String user, String role) {
        FileEntity file = ownedFile();
        Folder folder = new Folder();
        folder.setId(5L);
        folder.setUserId(OWNER);
        if (role != null) {
            file.setTeamId(8L);
            folder.setTeamId(8L);
            TeamMember member = new TeamMember();
            member.setRole(role);
            member.setStatus("ACTIVE");
            when(teamMemberRepository.findByTeamIdAndUserEmail(8L, user)).thenReturn(Optional.of(member));
        }
        when(fileRepository.lockAvailableFile(42L)).thenReturn(Optional.of(file));
        when(folderRepository.findById(5L)).thenReturn(Optional.of(folder));
        when(fileRepository.save(file)).thenReturn(file);

        assertThat(fileService.renameFile(42L, user, "changed.pdf").getOriginalFileName()).isEqualTo("changed.pdf");
        assertThat(fileService.moveFile(42L, user, 5L).getFolderId()).isEqualTo(5L);
        assertThat(fileService.moveFile(42L, user, null).getFolderId()).isNull();
    }

    @Test
    void ownerCannotMoveFileIntoAnotherUsersPersonalFolder() {
        FileEntity file = ownedFile();
        Folder folder = new Folder();
        folder.setUserId(OTHER_USER);
        when(fileRepository.lockAvailableFile(42L)).thenReturn(Optional.of(file));
        when(folderRepository.findById(5L)).thenReturn(Optional.of(folder));

        assertThatThrownBy(() -> fileService.moveFile(42L, OWNER, 5L))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("status", HttpStatus.FORBIDDEN);
        verify(fileRepository, never()).save(any());
    }

    @Test
    void teamMember_canReadAnotherMembersFile_butCannotDeleteIt() throws IOException {
        FileEntity file = ownedFile();
        file.setTeamId(8L);
        when(fileRepository.findById(42L)).thenReturn(Optional.of(file));
        when(fileRepository.lockAvailableFile(42L)).thenReturn(Optional.of(file));
        TeamMember member = new TeamMember();
        member.setTeamId(8L);
        member.setUserEmail(OTHER_USER);
        member.setRole("MEMBER");
        member.setStatus("ACTIVE");
        when(teamMemberRepository.findByTeamIdAndUserEmail(8L, OTHER_USER)).thenReturn(Optional.of(member));

        assertThat(fileService.findOwnedForStream(42L, OTHER_USER)).isSameAs(file);
        assertThatThrownBy(() -> fileService.deleteFile(42L, OTHER_USER))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("status", HttpStatus.FORBIDDEN);
        verify(fileRepository, never()).save(file);
    }

    @Test
    void teamAdmin_canDeleteAnotherMembersFile() {
        FileEntity file = ownedFile();
        file.setTeamId(8L);
        when(fileRepository.lockAvailableFile(42L)).thenReturn(Optional.of(file));
        TeamMember admin = new TeamMember();
        admin.setTeamId(8L);
        admin.setUserEmail(OTHER_USER);
        admin.setRole("ADMIN");
        admin.setStatus("ACTIVE");
        when(teamMemberRepository.findByTeamIdAndUserEmail(8L, OTHER_USER)).thenReturn(Optional.of(admin));

        fileService.deleteFile(42L, OTHER_USER);

        assertThat(file.getDeletedAt()).isNotNull();
        verify(fileRepository).save(file);
    }

    @Test
    void inactiveTeamMember_cannotReadTeamFile() {
        FileEntity file = ownedFile();
        file.setTeamId(8L);
        when(fileRepository.findById(42L)).thenReturn(Optional.of(file));
        TeamMember member = new TeamMember();
        member.setTeamId(8L);
        member.setUserEmail(OTHER_USER);
        member.setRole("MEMBER");
        member.setStatus("PENDING");
        when(teamMemberRepository.findByTeamIdAndUserEmail(8L, OTHER_USER)).thenReturn(Optional.of(member));

        assertThatThrownBy(() -> fileService.findOwnedForStream(42L, OTHER_USER))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("status", HttpStatus.FORBIDDEN);
    }

    @Test
    void commitUpload_verifiesContentBeforeActivating() {
        FileEntity pending = ownedFile();
        pending.setStatus("PENDING");
        pending.setSize(1024L);
        pending.setType("application/pdf");
        when(fileRepository.lockAvailableFile(42L)).thenReturn(Optional.of(pending));
        when(fileRepository.save(any(FileEntity.class))).thenAnswer(inv -> inv.getArgument(0));

        FileResponseDto result = fileService.commitUpload(42L, OWNER);

        assertThat(result.getType()).isEqualTo("application/pdf");
        assertThat(pending.getStatus()).isEqualTo("ACTIVE");
        verify(storageService).assertLength("uuid-report.pdf", 1024L);
        verify(storageService).verifyContentAndSetHeaders(
                "uuid-report.pdf", "application/pdf", "report.pdf");
        verify(storageService, never()).delete(anyString());
    }

    @Test
    void commitUpload_ownerRetryRefreshesOnlyTheResponse() {
        FileEntity active = ownedFile();
        active.setStatus("ACTIVE");
        when(fileRepository.lockAvailableFile(42L)).thenReturn(Optional.of(active));
        when(storageService.createReadUrl("uuid-report.pdf", false, Duration.ofMinutes(15)))
                .thenReturn("https://blob/fresh-url");

        FileResponseDto result = fileService.commitUpload(42L, OWNER);

        assertThat(result.getId()).isEqualTo(42L);
        assertThat(result.getUrl()).isEqualTo("https://blob/fresh-url");
        assertThat(active.getUrl()).isEqualTo("https://blob/old-url");
        verify(storageService).createReadUrl("uuid-report.pdf", false, Duration.ofMinutes(15));
        verify(fileRepository).lockAvailableFile(42L);
        verifyNoMoreInteractions(storageService, fileRepository);
        verifyNoInteractions(subscriptionService);
    }

    @Test
    void commitUpload_cannotReplayTrashedFile() {
        FileEntity trashed = ownedFile();
        trashed.setStatus("ACTIVE");
        trashed.setDeletedAt(LocalDateTime.now());
        when(fileRepository.lockAvailableFile(42L)).thenReturn(Optional.of(trashed));

        assertThatThrownBy(() -> fileService.commitUpload(42L, OWNER))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("status", HttpStatus.CONFLICT);
        verifyNoInteractions(storageService, subscriptionService);
    }

    @Test
    void commitUpload_teamAdminCannotReplayAnotherMembersActiveFile() {
        FileEntity active = ownedFile();
        active.setStatus("ACTIVE");
        active.setTeamId(8L);
        TeamMember admin = new TeamMember();
        admin.setRole("ADMIN");
        admin.setStatus("ACTIVE");
        when(teamMemberRepository.findByTeamIdAndUserEmail(8L, OTHER_USER)).thenReturn(Optional.of(admin));
        when(fileRepository.lockAvailableFile(42L)).thenReturn(Optional.of(active));

        assertThatThrownBy(() -> fileService.commitUpload(42L, OTHER_USER))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("status", HttpStatus.CONFLICT);
        verifyNoInteractions(storageService, subscriptionService);
    }

    @Test
    void commitUpload_rejectsContentMismatchAndReleasesReservation() {
        FileEntity pending = ownedFile();
        pending.setStatus("PENDING");
        pending.setSize(1024L);
        pending.setType("application/pdf");
        when(fileRepository.lockAvailableFile(42L)).thenReturn(Optional.of(pending));
        doThrow(new ApiException("Uploaded content does not match the declared file type",
                HttpStatus.UNSUPPORTED_MEDIA_TYPE))
                .when(storageService)
                .verifyContentAndSetHeaders("uuid-report.pdf", "application/pdf", "report.pdf");

        assertThatThrownBy(() -> fileService.commitUpload(42L, OWNER))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("status", HttpStatus.UNSUPPORTED_MEDIA_TYPE);

        verify(storageService).delete("uuid-report.pdf");
        verify(fileRepository).delete(pending);
        verify(subscriptionService).releaseQuota(OWNER, 1024L);
        verify(fileRepository, never()).save(any(FileEntity.class));
    }
}
