package com.toss.cashback.domain.payment.repository;

import com.toss.cashback.domain.payment.entity.PaymentStatus;
import com.toss.cashback.domain.payment.entity.PaymentTransaction;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

// ======= [5번] 결제 트랜잭션 레포지토리
/**
 * 결제 트랜잭션 이력 리포지토리
 *
 * 추후 리팩터:
 * - 대용량 이력 시 Pageable 파라미터 추가로 페이징 처리
 * - QueryDSL 또는 Specification으로 복합 조건 동적 쿼리 지원
 * - COMPENSATED 건만 조회하는 배치로 수동 검토 프로세스 구축 가능
 */
public interface PaymentTransactionRepository extends JpaRepository<PaymentTransaction, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select tx from PaymentTransaction tx where tx.id = :id")
    Optional<PaymentTransaction> findByIdForUpdate(@Param("id") Long id);

    Optional<PaymentTransaction> findByBankReference(String bankReference);

    List<PaymentTransaction> findAllByBankReferenceIn(java.util.Collection<String> references);

    @Query("""
            select tx from PaymentTransaction tx
            where tx.bankReference is not null and tx.createdAt >= :from and tx.createdAt < :until
            order by tx.id
            """)
    List<PaymentTransaction> findStatementPeriod(@Param("from") LocalDateTime from,
            @Param("until") LocalDateTime until, Pageable page);

    @Query("select payment.bankReference from PaymentTransaction payment where payment.id = :id")
    Optional<String> findBankReferenceById(@Param("id") Long id);

    List<PaymentTransaction> findByIdGreaterThanAndBankReferenceIsNotNullAndCreatedAtBeforeOrderById(
            long id, LocalDateTime cutoff, Pageable page);

    /** 특정 계좌의 결제 이력 최신순 조회 (마이페이지, 관리자 페이지용) */
    List<PaymentTransaction> findByFromAccountIdOrderByCreatedAtDesc(Long fromAccountId);

    /** 특정 상태의 결제 이력 조회 (배치 처리, 운영 모니터링용) */
    List<PaymentTransaction> findByStatus(PaymentStatus status);
}
