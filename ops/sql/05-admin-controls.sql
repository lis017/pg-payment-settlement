-- Run once with the selected PG MySQL database as the current schema.
CREATE TABLE recovery_approvals (
    id BIGINT NOT NULL AUTO_INCREMENT,
    payment_transaction_id BIGINT NOT NULL,
    requested_by VARCHAR(64) NOT NULL,
    approved_by VARCHAR(64) NULL,
    reason ENUM('POST_PROCESS_FAILURE', 'BANK_RECONCILIATION', 'INCIDENT_FOLLOW_UP') NOT NULL,
    state ENUM('REQUESTED', 'AUTHORIZED', 'FINISHED') NOT NULL,
    requested_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_recovery_approval_payment UNIQUE (payment_transaction_id),
    CONSTRAINT chk_recovery_distinct_actor CHECK (
        (state = 'REQUESTED' AND approved_by IS NULL) OR
        (state <> 'REQUESTED' AND approved_by IS NOT NULL AND approved_by <> requested_by)
    ),
    CONSTRAINT fk_recovery_approval_payment FOREIGN KEY (payment_transaction_id)
        REFERENCES payment_transactions(id)
) ENGINE=InnoDB;

CREATE TABLE recovery_audit_events (
    id BIGINT NOT NULL AUTO_INCREMENT,
    approval_id BIGINT NOT NULL,
    `type` ENUM('REQUESTED', 'AUTHORIZED', 'APPLIED', 'NO_CHANGE', 'FAILED') NOT NULL,
    actor VARCHAR(64) NOT NULL,
    reason ENUM('POST_PROCESS_FAILURE', 'BANK_RECONCILIATION', 'INCIDENT_FOLLOW_UP') NOT NULL,
    before_status ENUM('PENDING', 'PENDING_SETTLEMENT', 'SUCCESS', 'FAILED', 'POST_PROCESS_FAILED') NULL,
    after_status ENUM('PENDING', 'PENDING_SETTLEMENT', 'SUCCESS', 'FAILED', 'POST_PROCESS_FAILED') NULL,
    error_code VARCHAR(16) NULL,
    recorded_at DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    INDEX idx_recovery_audit_approval (approval_id, id),
    CONSTRAINT fk_recovery_audit_approval FOREIGN KEY (approval_id)
        REFERENCES recovery_approvals(id)
) ENGINE=InnoDB;
