ALTER TABLE settlement_records ADD COLUMN payout_amount BIGINT NULL;

CREATE TABLE partial_refunds (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    payment_id BIGINT NOT NULL,
    settlement_id BIGINT NOT NULL,
    merchant_id BIGINT NOT NULL,
    request_key VARCHAR(100) NOT NULL,
    amount BIGINT NOT NULL,
    merchant_amount BIGINT NOT NULL,
    fee_amount BIGINT NOT NULL,
    vat_amount BIGINT NOT NULL,
    deferred BOOLEAN NOT NULL,
    created_at DATETIME(6) NOT NULL,
    CONSTRAINT uk_refund_payment_key UNIQUE (payment_id, request_key),
    INDEX idx_refund_merchant (merchant_id, id)
);

CREATE TABLE settlement_offsets (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    refund_id BIGINT NOT NULL,
    settlement_id BIGINT NOT NULL,
    amount BIGINT NOT NULL,
    CONSTRAINT uk_offset_refund_settlement UNIQUE (refund_id, settlement_id)
);
