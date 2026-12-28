package com.cloud.drive.service;

import com.cloud.drive.exception.ApiException;
import com.cloud.drive.model.TeamMember;
import com.cloud.drive.service.FileAccessPolicy.FileAction;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileAccessPolicyTest {

    @ParameterizedTest
    @EnumSource(FileAction.class)
    void enforcesPermissionsForEveryAction(FileAction action) {
        FileAccessPolicy.requireAllowed(action, true, null, false);
        assertDenied(action, null, false);
        assertDenied(action, membership("ADMIN", "PENDING"), false);

        TeamMember member = membership("MEMBER", "ACTIVE");
        if (action == FileAction.READ) {
            FileAccessPolicy.requireAllowed(action, false, member, false);
        } else {
            assertDenied(action, member, false);
        }
        assertDenied(action, member, true);

        for (String role : new String[]{"ADMIN", "OWNER"}) {
            TeamMember admin = membership(role, "ACTIVE");
            if (action == FileAction.STAR) {
                assertDenied(action, admin, false);
            } else {
                FileAccessPolicy.requireAllowed(action, false, admin, false);
            }
        }
    }

    private static void assertDenied(FileAction action, TeamMember membership, boolean pending) {
        assertThatThrownBy(() -> FileAccessPolicy.requireAllowed(action, false, membership, pending))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("status", HttpStatus.FORBIDDEN);
    }

    private static TeamMember membership(String role, String status) {
        TeamMember member = new TeamMember();
        member.setRole(role);
        member.setStatus(status);
        return member;
    }
}
