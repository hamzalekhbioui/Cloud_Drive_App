-- Keep the preflight and constraints in the same Flyway transaction. Never
-- guess a replacement owner, move data to root or delete damaged rows.
LOCK TABLE folders, files IN SHARE ROW EXCLUSIVE MODE;

CREATE INDEX idx_folders_parent_id ON folders(parent_id);

DO $$
DECLARE
    invalid_id BIGINT;
BEGIN
    SELECT child.id INTO invalid_id
      FROM folders child
      LEFT JOIN folders parent ON parent.id = child.parent_id
     WHERE child.parent_id IS NOT NULL
       AND (parent.id IS NULL
            OR child.team_id IS DISTINCT FROM parent.team_id
            OR (child.team_id IS NULL AND child.user_id IS DISTINCT FROM parent.user_id))
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Folder % has a missing or out-of-scope parent. Repair parent_id before retrying V20.', invalid_id;
    END IF;

    SELECT f.id INTO invalid_id
      FROM files f
      LEFT JOIN folders folder ON folder.id = f.folder_id
     WHERE f.folder_id IS NOT NULL
       AND (folder.id IS NULL
            OR f.team_id IS DISTINCT FROM folder.team_id
            OR (f.team_id IS NULL AND f.user_id IS DISTINCT FROM folder.user_id))
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'File % has a missing or out-of-scope folder. Repair folder_id before retrying V20.', invalid_id;
    END IF;

    -- With one parent per folder and no dangling links, only cycles and their
    -- descendants are unreachable from roots. Each rooted node is visited once.
    WITH RECURSIVE rooted(id) AS (
        SELECT id FROM folders WHERE parent_id IS NULL
        UNION ALL
        SELECT child.id FROM folders child JOIN rooted ON child.parent_id = rooted.id
    )
    SELECT f.id INTO invalid_id FROM folders f
     WHERE NOT EXISTS (SELECT 1 FROM rooted WHERE rooted.id = f.id)
     LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Folder % has a cycle in its ancestry. Repair parent_id before retrying V20.', invalid_id;
    END IF;
END $$;

-- Only empty folders can be removed. Moving children to root is explicit.
ALTER TABLE folders
    ADD CONSTRAINT ck_folders_not_self_parent CHECK (parent_id <> id),
    ADD CONSTRAINT fk_folders_parent FOREIGN KEY (parent_id) REFERENCES folders(id) ON DELETE RESTRICT;

ALTER TABLE files
    ADD CONSTRAINT fk_files_folder FOREIGN KEY (folder_id) REFERENCES folders(id) ON DELETE RESTRICT;
