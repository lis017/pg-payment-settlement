CREATE TABLE payment_audit_events (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    payment_id BIGINT NOT NULL,
    event_type ENUM('TRANSFER_COMMITTED', 'SETTLEMENT_READY', 'PAYOUT_COMMITTED', 'REFUND_COMMITTED') NOT NULL,
    operation_id BIGINT NOT NULL,
    before_status ENUM('PENDING', 'PENDING_SETTLEMENT', 'SUCCESS', 'FAILED', 'POST_PROCESS_FAILED'),
    after_status ENUM('PENDING', 'PENDING_SETTLEMENT', 'SUCCESS', 'FAILED', 'POST_PROCESS_FAILED') NOT NULL,
    recorded_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_payment_audit_operation (payment_id, event_type, operation_id),
    KEY idx_payment_audit_cursor (payment_id, id)
);
