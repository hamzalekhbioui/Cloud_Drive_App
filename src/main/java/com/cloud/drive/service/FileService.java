package com.cloud.drive.service;

import com.cloud.drive.dto.FileResponseDto;
import com.cloud.drive.dto.UploadTargetDto;
import com.cloud.drive.exception.ApiException;
import com.cloud.drive.model.FileEntity;
import com.cloud.drive.model.TeamMember;
import com.cloud.drive.repository.FileRepository;
import com.cloud.drive.repository.FolderRepository;
import com.cloud.drive.repository.TeamMemberRepository;
import com.cloud.drive.security.FilenamePolicy;
import com.cloud.drive.service.FileAccessPolicy.FileAction;
import com.cloud.drive.storage.StorageService;
import com.cloud.drive.util.MimePolicy;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class FileService {

    private static final Logger log = LoggerFactory.getLogger(FileService.class);
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String STATUS_PENDING = "PENDING";
    private static final long SAS_UPLOAD_TTL_SECONDS = 600;
    private static final Duration UPLOAD_RETENTION = Duration.ofSeconds(SAS_UPLOAD_TTL_SECONDS);

    private final BlobStorageService blobStorageService;
    private final StorageService storageService;
    private final FileRepository fileRepository;
    private final FolderRepository folderRepository;
    private final TeamMemberRepository teamMemberRepository;
    private final SubscriptionService subscriptionService;
    private final MultipartUploadTransactions multipartUploads;
    private final FilePurgeService filePurgeService;

    public FileService(BlobStorageService blobStorageService,
                       StorageService storageService,
                       FileRepository fileRepository,
                       FolderRepository folderRepository,
                       TeamMemberRepository teamMemberRepository,
                       SubscriptionService subscriptionService,
                       MultipartUploadTransactions multipartUploads,
                       FilePurgeService filePurgeService) {
        this.blobStorageService = blobStorageService;
        this.storageService = storageService;
        this.fileRepository = fileRepository;
        this.folderRepository = folderRepository;
        this.teamMemberRepository = teamMemberRepository;
        this.subscriptionService = subscriptionService;
        this.multipartUploads = multipartUploads;
        this.filePurgeService = filePurgeService;
    }

    // ── legacy multipart upload (retained for backward compatibility) ──────

    /**
     * @deprecated Use {@link #beginUpload} + client-side direct-to-Azure PUT + {@link #commitUpload} instead.
     *             This method proxies the entire file body through the backend, wasting heap and bandwidth.
     */
    @Deprecated
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public FileResponseDto uploadFile(MultipartFile file, String userId) throws IOException {
        return uploadFile(file, userId, null);
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public FileResponseDto uploadFile(MultipartFile file, String userId, Long teamId) throws IOException {
        if (teamId != null) {
            requireTeamMembership(teamId, userId);
        }
        long size = file.getSize();
        String safeName = FilenamePolicy.sanitize(file.getOriginalFilename());
        String ext = FilenamePolicy.extension(safeName);
        String detectedType;
        try (var input = file.getInputStream()) {
            detectedType = MimePolicy.detect(input, safeName);
        }
        blobStorageService.requireAzure();
        String blobKey = userId + "/" + UUID.randomUUID() + ext;
        FileEntity pending = pendingFile(userId, teamId, safeName, blobKey, size, detectedType);
        Long id = multipartUploads.reserve(pending);

        FileEntity uploaded;
        try {
            String url = blobStorageService.uploadFile(file, blobKey, detectedType);
            uploaded = multipartUploads.activate(id, url);
        } catch (IOException | RuntimeException failure) {
            try {
                multipartUploads.abort(id);
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
                log.error("Failed to compensate multipart upload {}", id, cleanupFailure);
            }
            throw failure;
        }
        return mapToDto(uploaded);
    }

    // ── two-phase direct-to-storage upload ────────────────────────────────

    /**
     * Phase 1 — reserve quota, create a PENDING file record, and mint a short-lived
     * write SAS URL the client can PUT to directly (bypassing the backend entirely).
     */
    @Transactional
    public UploadTargetDto beginUpload(String userId, long declaredSize, String rawFileName, Long teamId) {
        if (teamId != null) {
            requireTeamMembership(teamId, userId);
        }
        
        subscriptionService.reserveQuota(userId, declaredSize);

        String safeName = FilenamePolicy.sanitize(rawFileName);
        String ext = FilenamePolicy.extension(safeName);      // throws 400 if denied/unknown
        String blobKey = userId + "/" + UUID.randomUUID() + ext;

        String contentType = FilenamePolicy.contentTypeFor(ext);
        // P2.1 — also validate against MimePolicy allow-list for defense-in-depth
        MimePolicy.validateType(contentType);

        String writeUrl;
        try {
            writeUrl = storageService.createUploadTarget(blobKey,
                    contentType, declaredSize, Duration.ofSeconds(SAS_UPLOAD_TTL_SECONDS));
        } catch (RuntimeException ex) {
            subscriptionService.releaseQuota(userId, declaredSize);
            throw ex;
        }

        FileEntity pending = pendingFile(userId, teamId, safeName, blobKey, declaredSize, contentType);
        fileRepository.save(pending);
        return new UploadTargetDto(pending.getId(), writeUrl, blobKey, SAS_UPLOAD_TTL_SECONDS);
    }

    private static FileEntity pendingFile(String userId, Long teamId, String safeName, String blobKey,
                                          long declaredSize, String contentType) {
        FileEntity pending = new FileEntity();
        pending.setUserId(userId);
        pending.setTeamId(teamId);
        pending.setOriginalFileName(safeName);
        pending.setBlobFileName(blobKey);
        pending.setSize(declaredSize);
        pending.setType(contentType);
        pending.setStatus(STATUS_PENDING);
        pending.setCreatedAt(LocalDateTime.now());
        pending.setUploadExpiresAt(LocalDateTime.now().plus(UPLOAD_RETENTION));
        return pending;
    }

    /**
     * Phase 2 — client tells us it finished uploading; we verify the blob's actual
     * size matches the declared size (anti-forgery) and finalize the record atomically.
     */
    @Transactional(noRollbackFor = RejectedUpload.class)
    public FileResponseDto commitUpload(Long fileId, String userId) {
        FileEntity f = authorize(fileId, userId, FileAction.COMMIT);
        // A lost response can bring the uploader back after the first commit succeeded.
        if (STATUS_ACTIVE.equals(f.getStatus()) && f.getDeletedAt() == null && userId.equals(f.getUserId())) {
            FileResponseDto dto = mapToDto(f);
            dto.setUrl(storageService.createReadUrl(f.getBlobFileName(), false, Duration.ofMinutes(15)));
            return dto;
        }
        if (!STATUS_PENDING.equals(f.getStatus())) {
            throw new ApiException("Invalid commit — file is not in PENDING status", HttpStatus.CONFLICT);
        }
        try {
            storageService.assertLength(f.getBlobFileName(), f.getSize());
            storageService.verifyContentAndSetHeaders(
                    f.getBlobFileName(), f.getType(), f.getOriginalFileName());
        } catch (RuntimeException ex) {
            try {
                storageService.delete(f.getBlobFileName());
            } catch (RuntimeException cleanupFailure) {
                log.error("Failed to delete rejected upload blob {}", f.getBlobFileName(), cleanupFailure);
            }
            // Compensate in the transaction holding the file lock. A separate transaction
            // would wait on this row. Only a completed rejection is allowed to commit.
            fileRepository.delete(f);
            releaseReservedQuota(f);
            throw new RejectedUpload(ex);
        }
        f.setStatus(STATUS_ACTIVE);
        f.setUploadExpiresAt(null);
        f.setUrl(storageService.createReadUrl(f.getBlobFileName(), false, Duration.ofMinutes(15)));
        return mapToDto(fileRepository.save(f));
    }

    @Transactional
    public void cancelUpload(Long fileId, String userId) {
        FileEntity file = authorize(fileId, userId, FileAction.COMMIT);
        if (!STATUS_PENDING.equals(file.getStatus())) {
            throw new ApiException("Upload is no longer pending", HttpStatus.CONFLICT);
        }
        storageService.delete(file.getBlobFileName());
        fileRepository.delete(file);
        releaseReservedQuota(file);
    }

    private static final class RejectedUpload extends ApiException {
        RejectedUpload(RuntimeException cause) {
            super(cause instanceof ApiException ? cause.getMessage() : "An unexpected error occurred",
                    cause instanceof ApiException api ? api.getStatus() : HttpStatus.INTERNAL_SERVER_ERROR);
            initCause(cause);
            if (!(cause instanceof ApiException)) log.error("Upload verification failed", cause);
        }
    }

    private void releaseReservedQuota(FileEntity file) {
        if (file.getSize() != null && file.getSize() > 0) {
            subscriptionService.releaseQuota(file.getUserId(), file.getSize());
        }
    }

    // ── file queries ──────────────────────────────────────────────────────

    public Page<FileResponseDto> getFilesByUser(String userId, String query, Pageable pageable) {
        return refreshAndMap(fileRepository.findVisibleByUser(userId, normalizeQuery(query), pageable));
    }

    public Page<FileResponseDto> getStarredFiles(String userId, String query, Pageable pageable) {
        return refreshAndMap(fileRepository.findVisibleStarredByUser(userId, normalizeQuery(query), pageable));
    }

    public Page<FileResponseDto> getTrashFiles(String userId, String query, Pageable pageable) {
        return refreshAndMap(fileRepository.findTrashByUser(userId, normalizeQuery(query), pageable));
    }

    public Page<FileResponseDto> getTeamFiles(Long teamId, String userId, String query, Pageable pageable) {
        requireTeamMembership(teamId, userId);
        return refreshAndMap(fileRepository.findVisibleByTeam(teamId, normalizeQuery(query), pageable));
    }

    public void streamFile(Long fileId, String userId, HttpServletResponse response) throws IOException {
        FileEntity file = authorize(fileId, userId, FileAction.READ);
        String contentType = (file.getType() != null) ? file.getType() : "application/octet-stream";
        response.setContentType(contentType);
        response.setHeader("Content-Disposition", "inline; filename=\"" + file.getOriginalFileName() + "\"");
        blobStorageService.streamToOutput(file.getBlobFileName(), response.getOutputStream());
    }

    /**
     * Returns the file entity owned by the given user, for range-aware streaming.
     */
    public FileEntity findOwnedForStream(Long fileId, String userId) {
        return authorize(fileId, userId, FileAction.READ);
    }

    /**
     * Stream bytes from the underlying storage to the given output, supporting byte-range.
     *
     * @param file  the file entity
     * @param range two-element array [firstByte, lastByte] (inclusive), or {@code null} for the whole file
     * @param out   the servlet output stream
     */
    public void stream(FileEntity file, long[] range, OutputStream out) {
        storageService.streamTo(file.getBlobFileName(), range, out);
    }

    // ── mutators ──────────────────────────────────────────────────────────

    @Transactional
    public void deleteFile(Long fileId, String userId) {
        FileEntity file = authorize(fileId, userId, FileAction.DELETE);
        file.setDeletedAt(LocalDateTime.now());
        fileRepository.save(file);
    }

    @Transactional
    public void restoreFile(Long fileId, String userId) {
        FileEntity file = authorize(fileId, userId, FileAction.RESTORE);
        file.setDeletedAt(null);
        fileRepository.save(file);
    }

    @Transactional
    public void permanentlyDeleteFile(Long fileId, String userId) {
        FileEntity file = authorize(fileId, userId, FileAction.PURGE);
        filePurgeService.purgeLocked(file);
    }

    @Transactional
    public FileResponseDto toggleStar(Long fileId, String userId) {
        FileEntity file = authorize(fileId, userId, FileAction.STAR);
        file.setStarred(!file.isStarred());
        return mapToDto(fileRepository.save(file));
    }

    @Transactional
    public FileResponseDto renameFile(Long fileId, String userId, String name) {
        FileEntity file = authorize(fileId, userId, FileAction.ORGANIZE);
        String safeName = FilenamePolicy.sanitize(name);
        FilenamePolicy.extension(safeName);
        file.setOriginalFileName(safeName);
        return mapToDto(fileRepository.save(file));
    }

    @Transactional
    public FileResponseDto moveFile(Long fileId, String userId, Long folderId) {
        FileEntity file = authorize(fileId, userId, FileAction.ORGANIZE);
        if (folderId != null) {
            var folder = folderRepository.findById(folderId)
                    .orElseThrow(() -> new ApiException("Folder not found", HttpStatus.NOT_FOUND));
            if (!java.util.Objects.equals(file.getTeamId(), folder.getTeamId())
                    || (file.getTeamId() == null && !userId.equals(folder.getUserId()))) {
                throw new ApiException("Folder is outside the file's ownership scope", HttpStatus.FORBIDDEN);
            }
        }
        file.setFolderId(folderId);
        return mapToDto(fileRepository.save(file));
    }

    // ── private helpers ────────────────────────────────────────────────────

    private FileEntity authorize(Long fileId, String userId, FileAction action) {
        var available = action == FileAction.READ
                ? fileRepository.findById(fileId).filter(f -> f.getCleanupClaimedAt() == null)
                : fileRepository.lockAvailableFile(fileId);
        FileEntity file = available
                .orElseThrow(() -> new ApiException("File not found", HttpStatus.NOT_FOUND));
        boolean owner = userId.equals(file.getUserId());
        TeamMember membership = owner || file.getTeamId() == null ? null
                : teamMemberRepository.findByTeamIdAndUserEmail(file.getTeamId(), userId).orElse(null);
        FileAccessPolicy.requireAllowed(action, owner, membership, STATUS_PENDING.equals(file.getStatus()));
        return file;
    }

    private void requireTeamMembership(Long teamId, String userId) {
        teamMemberRepository.findByTeamIdAndUserEmail(teamId, userId)
                .filter(m -> "ACTIVE".equals(m.getStatus()))
                .orElseThrow(() -> new ApiException("Not a member of this team", HttpStatus.FORBIDDEN));
    }

    private Page<FileResponseDto> refreshAndMap(Page<FileEntity> entities) {
        List<FileResponseDto> content = entities.getContent().stream()
                .map(entity -> {
                    FileResponseDto dto = mapToDto(entity);
                    if (entity.getBlobFileName() != null) {
                        try {
                            dto.setUrl(blobStorageService.generateSasUrlForBlob(entity.getBlobFileName()));
                        } catch (Exception e) {
                            log.warn("Failed to generate SAS URL for blob {}", entity.getBlobFileName(), e);
                        }
                    }
                    return dto;
                }).collect(Collectors.toList());
        return new PageImpl<>(content, entities.getPageable(), entities.getTotalElements());
    }

    private FileResponseDto mapToDto(FileEntity entity) {
        FileResponseDto dto = new FileResponseDto();
        dto.setId(entity.getId());
        dto.setOriginalFileName(entity.getOriginalFileName());
        dto.setUrl(entity.getUrl());
        dto.setSize(entity.getSize());
        dto.setType(entity.getType());
        dto.setCreatedAt(entity.getCreatedAt());
        dto.setStarred(entity.isStarred());
        dto.setTeamId(entity.getTeamId());
        dto.setFolderId(entity.getFolderId());
        dto.setDeletedAt(entity.getDeletedAt());
        dto.setUserId(entity.getUserId());
        dto.setStatus(entity.getStatus());
        return dto;
    }

    private static String normalizeQuery(String value) {
        return value == null || value.isBlank() ? "" : value.trim();
    }

    // sanitizeFileName(), extension(), contentTypeFor() have been replaced by
    // FilenamePolicy — a centralised, security-hardened utility in the security package.
}
