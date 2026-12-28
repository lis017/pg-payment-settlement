package com.toss.cashback.domain.account.repository;

import com.toss.cashback.domain.account.entity.Account;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

// ======= [4번] 계좌 레포지토리 =======
/**
 * =====================================================================
 * [설계 의도] 계좌 리포지토리
 * =====================================================================
 *
 * 동시성 전략:
 * - 계좌 이체: Redisson MultiLock을 사용하고 DB 잔액 행을 ID 순서로 잠금 (PaymentService)
 * - 정산 이체: Redisson MultiLock을 사용하고 DB 잔액 행을 ID 순서로 잠금 (SettlementService)
 * =====================================================================
 */
public interface AccountRepository extends JpaRepository<Account, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select account from Account account where account.id = :id")
    Optional<Account> findByIdForUpdate(@Param("id") Long id);

    /** 계좌번호로 계좌 조회 */
    Optional<Account> findByAccountNumber(String accountNumber);
}
