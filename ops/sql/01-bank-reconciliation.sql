-- MySQL 8. Apply once before starting this version with Hibernate ddl-auto=validate.
-- Nullable references preserve legacy rows; no historical bank identity is inferred.
ALTER TABLE payment_idempotency
    ADD COLUMN bank_reference varchar(80),
    ADD CONSTRAINT uk_idempotency_bank_reference UNIQUE (bank_reference);

ALTER TABLE payment_transactions
    ADD COLUMN bank_reference varchar(80),
    ADD CONSTRAINT uk_transaction_bank_reference UNIQUE (bank_reference);

CREATE TABLE bank_approvals (
    id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
    reference varchar(80) NOT NULL UNIQUE,
    account_id bigint NOT NULL,
    amount bigint NOT NULL,
    approved_at datetime(6) NOT NULL
);

CREATE TABLE reconciliation_findings (
    id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
    bank_reference varchar(80) NOT NULL,
    kind enum('MISSING_INTERNAL', 'MISSING_BANK', 'TERMS_MISMATCH') NOT NULL,
    detected_at datetime(6) NOT NULL,
    resolved_at datetime(6),
    CONSTRAINT uk_reconciliation_reference_kind UNIQUE (bank_reference, kind)
);
