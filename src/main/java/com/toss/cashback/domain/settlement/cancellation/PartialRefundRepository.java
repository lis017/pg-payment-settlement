package com.toss.cashback.domain.settlement.cancellation;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

import java.util.List;
import java.util.Optional;

public interface PartialRefundRepository extends JpaRepository<PartialRefund, Long> {
    Optional<PartialRefund> findByPaymentIdAndRequestKey(long paymentId, String requestKey);
    List<PartialRefund> findByPaymentId(long paymentId);
    List<PartialRefund> findBySettlementIdAndDeferredFalse(long settlementId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<PartialRefund> findByMerchantIdAndDeferredTrueOrderById(long merchantId);
}
