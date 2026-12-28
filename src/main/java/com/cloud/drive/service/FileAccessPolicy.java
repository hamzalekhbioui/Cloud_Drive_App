package com.cloud.drive.service;

import com.cloud.drive.exception.ApiException;
import com.cloud.drive.model.TeamMember;
import org.springframework.http.HttpStatus;

final class FileAccessPolicy {
    enum FileAction { READ, COMMIT, DELETE, RESTORE, PURGE, STAR, ORGANIZE }

    private FileAccessPolicy() {}

    static void requireAllowed(FileAction action, boolean owner, TeamMember membership, boolean pending) {
        if (owner) return;
        boolean active = membership != null && "ACTIVE".equals(membership.getStatus());
        boolean admin = active && ("OWNER".equals(membership.getRole()) || "ADMIN".equals(membership.getRole()));
        String denial = switch (action) {
            case READ -> active ? null : "Access denied";
            case COMMIT -> admin ? null : "Only the file owner or a team administrator can commit this upload";
            case DELETE, RESTORE, PURGE, ORGANIZE ->
                    admin ? null : "Only the file owner or a team administrator can modify this file";
            case STAR -> "Only the file owner can perform this action";
        };
        if (denial != null) {
            throw new ApiException(denial, HttpStatus.FORBIDDEN);
        }
        if (pending && !admin) {
            throw new ApiException("File upload is still in progress", HttpStatus.FORBIDDEN);
        }
    }
}
