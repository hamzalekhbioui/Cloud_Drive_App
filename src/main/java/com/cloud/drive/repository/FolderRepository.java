package com.cloud.drive.repository;

import com.cloud.drive.model.Folder;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.List;
import java.util.Optional;

public interface FolderRepository extends JpaRepository<Folder, Long> {
    interface Scope {
        String getUserId();
        Long getTeamId();
    }

    Optional<Scope> findScopeById(Long id);

    // The owner row is stable even when two disjoint branches change roots.
    @Query(value = "SELECT id FROM users WHERE email = :email FOR UPDATE", nativeQuery = true)
    Optional<Long> lockPersonalTree(@Param("email") String email);

    @Query(value = "SELECT id FROM teams WHERE id = :teamId FOR UPDATE", nativeQuery = true)
    Optional<Long> lockTeamTree(@Param("teamId") Long teamId);

    List<Folder> findByUserIdAndTeamIdIsNullOrderByNameAsc(String userId);
    List<Folder> findByTeamIdOrderByNameAsc(Long teamId);
    boolean existsByUserIdAndTeamIdAndParentIdAndNameIgnoreCase(
            String userId, Long teamId, Long parentId, String name);
}
