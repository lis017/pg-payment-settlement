package com.toss.cashback.infrastructure.api;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

interface BankApprovalRepository extends JpaRepository<BankApproval, Long> {
    Optional<BankApproval> findByReference(String reference);

    @Query("""
            select a from BankApproval a
            where a.id > :id and substring(a.reference, 1, 8) = 'payment:' and a.approvedAt < :cutoff
            order by a.id
            """)
    List<BankApproval> findPaymentApprovals(long id, LocalDateTime cutoff, Pageable page);
}
