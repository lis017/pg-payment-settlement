package com.toss.cashback.domain.payment.recovery.repository;

import com.toss.cashback.domain.payment.recovery.entity.RecoveryAuditEvent;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface RecoveryAuditEventRepository extends JpaRepository<RecoveryAuditEvent, Long> {
    List<RecoveryAuditEvent> findByApprovalIdAndIdGreaterThanOrderByIdAsc(
            Long approvalId, Long afterId, Pageable page);
}
