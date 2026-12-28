-- MySQL 8: extend the existing enum before deploying the payout reconciliation worker.
ALTER TABLE settlement_records
  MODIFY COLUMN status ENUM('PENDING', 'SETTLED', 'REVIEW') NOT NULL;