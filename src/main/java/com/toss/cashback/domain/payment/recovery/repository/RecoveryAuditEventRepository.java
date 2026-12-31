package com.toss.cashback.domain.payment.recovery.repository;

import com.toss.cashback.domain.payment.recovery.entity.RecoveryAuditEvent;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface RecoveryAuditEventRepository extends JpaRepository<RecoveryAuditEvent, Long> {
    @Query("""
            select event from RecoveryAuditEvent event, RecoveryApproval approval
            where event.approvalId = approval.id and approval.paymentTransactionId = :paymentId
                and event.id > :afterId
            order by event.id
            """)
    List<RecoveryAuditEvent> findByPaymentId(@Param("paymentId") long paymentId,
            @Param("afterId") long afterId, Pageable page);

    List<RecoveryAuditEvent> findByApprovalIdAndIdGreaterThanOrderByIdAsc(
            Long approvalId, Long afterId, Pageable page);
}
