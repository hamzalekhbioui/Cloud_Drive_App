package com.cloud.drive.service;

import com.cloud.drive.dto.folder.*;
import com.cloud.drive.exception.ApiException;
import com.cloud.drive.model.Folder;
import com.cloud.drive.model.TeamMember;
import com.cloud.drive.repository.FolderRepository;
import com.cloud.drive.repository.TeamMemberRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

@Service
public class FolderService {
    private final FolderRepository folderRepository;
    private final TeamMemberRepository teamMemberRepository;

    public FolderService(FolderRepository folderRepository, TeamMemberRepository teamMemberRepository) {
        this.folderRepository = folderRepository;
        this.teamMemberRepository = teamMemberRepository;
    }

    @Transactional
    public FolderResponse create(String email, CreateFolderRequest request) {
        authorizeScope(email, request.getTeamId(), false);
        lockTree(email, request.getTeamId());
        validateParent(email, request.getTeamId(), request.getParentId(), null);
        String name = request.getName().trim();
        if (name.isEmpty() || folderRepository.existsByUserIdAndTeamIdAndParentIdAndNameIgnoreCase(
                email, request.getTeamId(), request.getParentId(), name)) {
            throw new ApiException("A folder with this name already exists", HttpStatus.CONFLICT);
        }
        Folder folder = new Folder();
        folder.setName(name); folder.setUserId(email); folder.setTeamId(request.getTeamId());
        folder.setParentId(request.getParentId());
        folder.setCreatedAt(LocalDateTime.now()); folder.setUpdatedAt(LocalDateTime.now());
        return toResponse(folderRepository.save(folder));
    }

    public List<FolderResponse> list(String email, Long teamId) {
        authorizeScope(email, teamId, false);
        return (teamId == null ? folderRepository.findByUserIdAndTeamIdIsNullOrderByNameAsc(email)
                : folderRepository.findByTeamIdOrderByNameAsc(teamId)).stream().map(this::toResponse).toList();
    }

    @Transactional
    public FolderResponse update(Long id, String email, UpdateFolderRequest request) {
        // Read only immutable scope fields before waiting. Load the current folder
        // and its proposed ancestry after acquiring the shared tree lock.
        FolderRepository.Scope scope = folderRepository.findScopeById(id)
                .orElseThrow(() -> new ApiException("Folder not found", HttpStatus.NOT_FOUND));
        if (!email.equals(scope.getUserId())) {
            if (scope.getTeamId() == null) throw new ApiException("Access denied", HttpStatus.FORBIDDEN);
            authorizeScope(email, scope.getTeamId(), true);
        }
        lockTree(scope.getUserId(), scope.getTeamId());
        Folder folder = folderRepository.findById(id)
                .orElseThrow(() -> new ApiException("Folder not found", HttpStatus.NOT_FOUND));
        validateParent(folder.getUserId(), folder.getTeamId(), request.getParentId(), id);
        String name = request.getName().trim();
        if (name.isEmpty()) throw new ApiException("Folder name is required", HttpStatus.BAD_REQUEST);
        folder.setName(name); folder.setParentId(request.getParentId()); folder.setUpdatedAt(LocalDateTime.now());
        return toResponse(folderRepository.save(folder));
    }

    private void lockTree(String owner, Long teamId) {
        var locked = teamId == null ? folderRepository.lockPersonalTree(owner)
                : folderRepository.lockTeamTree(teamId);
        if (locked.isEmpty()) throw new ApiException("Folder scope not found", HttpStatus.NOT_FOUND);
    }

    private void authorizeScope(String email, Long teamId, boolean mutate) {
        if (teamId != null) {
            TeamMember member = teamMemberRepository.findByTeamIdAndUserEmail(teamId, email)
                    .filter(m -> "ACTIVE".equals(m.getStatus())).orElseThrow(
                            () -> new ApiException("Not a member of this team", HttpStatus.FORBIDDEN));
            if (mutate && !"OWNER".equals(member.getRole()) && !"ADMIN".equals(member.getRole())) {
                throw new ApiException("Insufficient permissions", HttpStatus.FORBIDDEN);
            }
        }
    }

    private void validateParent(String owner, Long teamId, Long parentId, Long movingId) {
        Set<Long> visited = new HashSet<>();
        Long current = parentId;
        while (current != null) {
            if (current.equals(movingId)) {
                throw new ApiException("A folder cannot be moved under itself or its descendants", HttpStatus.BAD_REQUEST);
            }
            if (!visited.add(current)) {
                throw new ApiException("The parent hierarchy contains a cycle", HttpStatus.CONFLICT);
            }
            Folder ancestor = folderRepository.findById(current)
                    .orElseThrow(() -> new ApiException("Parent folder not found", HttpStatus.NOT_FOUND));
            if (!Objects.equals(teamId, ancestor.getTeamId())
                    || (teamId == null && !owner.equals(ancestor.getUserId()))) {
                throw new ApiException("Parent folder is outside the target scope", HttpStatus.FORBIDDEN);
            }
            current = ancestor.getParentId();
        }
    }

    private FolderResponse toResponse(Folder f) {
        return new FolderResponse(f.getId(), f.getName(), f.getUserId(), f.getTeamId(), f.getParentId(),
                f.getCreatedAt(), f.getUpdatedAt());
    }
}
