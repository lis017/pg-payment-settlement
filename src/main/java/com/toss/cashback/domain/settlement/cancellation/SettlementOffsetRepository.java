package com.toss.cashback.domain.settlement.cancellation;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

import java.util.List;

public interface SettlementOffsetRepository extends JpaRepository<SettlementOffset, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<SettlementOffset> findByRefundId(long refundId);

    default long amountReserved(long refundId) {
        return findByRefundId(refundId).stream().mapToLong(SettlementOffset::getAmount).sum();
    }
}
