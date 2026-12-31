-- Once claimed, a file can only be finalized or retried by cleanup.
ALTER TABLE files ADD COLUMN cleanup_claimed_at TIMESTAMP(6);

CREATE INDEX idx_files_cleanup_retry ON files(cleanup_claimed_at)
    WHERE cleanup_claimed_at IS NOT NULL;
