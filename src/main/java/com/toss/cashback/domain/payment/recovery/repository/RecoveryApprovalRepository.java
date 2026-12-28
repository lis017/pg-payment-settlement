package com.toss.cashback.domain.payment.recovery.repository;

import com.toss.cashback.domain.payment.recovery.entity.RecoveryApproval;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface RecoveryApprovalRepository extends JpaRepository<RecoveryApproval, Long> {
    Optional<RecoveryApproval> findByPaymentTransactionId(Long paymentTransactionId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select approval from RecoveryApproval approval where approval.id = :id")
    Optional<RecoveryApproval> findLockedById(@Param("id") Long id);
}
