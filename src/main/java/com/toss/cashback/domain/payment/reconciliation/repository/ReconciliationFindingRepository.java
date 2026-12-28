package com.toss.cashback.domain.payment.reconciliation.repository;

import com.toss.cashback.domain.payment.reconciliation.entity.ReconciliationFinding;
import com.toss.cashback.domain.payment.reconciliation.entity.ReconciliationFinding.Kind;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

public interface ReconciliationFindingRepository extends JpaRepository<ReconciliationFinding, Long> {
    boolean existsByBankReferenceAndKind(String bankReference, Kind kind);

    @Modifying
    @Transactional
    @Query("""
            update ReconciliationFinding f set f.resolvedAt = null
            where f.bankReference = :reference and f.kind = :kind and f.resolvedAt is not null
            """)
    void reopen(String reference, Kind kind);

    @Modifying
    @Transactional
    @Query("""
            update ReconciliationFinding f set f.resolvedAt = :now
            where f.bankReference = :reference and f.resolvedAt is null
            """)
    void resolve(String reference, LocalDateTime now);
}
