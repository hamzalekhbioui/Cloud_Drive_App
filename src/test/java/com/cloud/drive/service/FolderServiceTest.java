package com.cloud.drive.service;

import com.cloud.drive.dto.folder.CreateFolderRequest;
import com.cloud.drive.dto.folder.UpdateFolderRequest;
import com.cloud.drive.exception.ApiException;
import com.cloud.drive.model.Folder;
import com.cloud.drive.repository.FolderRepository;
import com.cloud.drive.repository.TeamMemberRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FolderServiceTest {
    private static final String OWNER = "owner@example.com";
    @Mock private FolderRepository folders;
    @Mock private TeamMemberRepository members;
    @InjectMocks private FolderService service;

    @BeforeEach
    void lockPersonalTree() {
        when(folders.lockPersonalTree(OWNER)).thenReturn(Optional.of(10L));
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 2, 5})
    void cannotMoveUnderSelfOrDescendantEvenSeveralLevelsDown(long target) {
        Folder root = folder(1L, null);
        FolderRepository.Scope scope = mock(FolderRepository.Scope.class);
        when(scope.getUserId()).thenReturn(OWNER);
        when(scope.getTeamId()).thenReturn(null);
        when(folders.findScopeById(1L)).thenReturn(Optional.of(scope));
        when(folders.findById(1L)).thenReturn(Optional.of(root));
        for (long id = 2; id <= target; id++) {
            when(folders.findById(id)).thenReturn(Optional.of(folder(id, id - 1)));
        }
        UpdateFolderRequest move = new UpdateFolderRequest();
        move.setParentId(target);
        move.setName("changed");

        assertThatThrownBy(() -> service.update(1L, OWNER, move))
                .isInstanceOf(ApiException.class).hasFieldOrPropertyWithValue("status", HttpStatus.BAD_REQUEST);
        assertThat(root.getParentId()).isNull();
        assertThat(root.getName()).isEqualTo("original");
        verify(folders, never()).save(any());
    }

    @Test
    void createRejectsAParentChainThatEntersAnExistingCycle() {
        when(folders.findById(4L)).thenReturn(Optional.of(folder(4L, 3L)));
        when(folders.findById(3L)).thenReturn(Optional.of(folder(3L, 2L)));
        when(folders.findById(2L)).thenReturn(Optional.of(folder(2L, 3L)));
        CreateFolderRequest request = new CreateFolderRequest();
        request.setName("child");
        request.setParentId(4L);

        assertThatThrownBy(() -> service.create(OWNER, request))
                .isInstanceOf(ApiException.class).hasFieldOrPropertyWithValue("status", HttpStatus.CONFLICT);
        verify(folders, never()).save(any());
    }

    private Folder folder(long id, Long parentId) {
        Folder folder = new Folder();
        folder.setId(id);
        folder.setName("original");
        folder.setUserId(OWNER);
        folder.setParentId(parentId);
        return folder;
    }
}
