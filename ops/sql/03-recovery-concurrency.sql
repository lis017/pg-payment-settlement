-- Apply to the application schema before deploying the first version that writes SKIPPED.
ALTER TABLE recovery_attempts
    MODIFY COLUMN result ENUM('SUCCESS', 'FAILED', 'SKIPPED') NOT NULL;
