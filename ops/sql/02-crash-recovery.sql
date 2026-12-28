-- Apply after 01-bank-reconciliation.sql on MySQL 8 before this release.
CREATE INDEX idx_idempotency_recovery ON payment_idempotency (status, id);
