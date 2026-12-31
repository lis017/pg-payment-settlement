package com.toss.cashback.domain.settlement.cancellation;

import com.toss.cashback.domain.payment.audit.PaymentAuditEvent.Type;
import com.toss.cashback.domain.payment.audit.PaymentAuditService;
import com.toss.cashback.domain.account.entity.Account;
import com.toss.cashback.domain.account.repository.AccountRepository;
import com.toss.cashback.domain.payment.entity.PaymentStatus;
import com.toss.cashback.domain.payment.repository.PaymentTransactionRepository;
import com.toss.cashback.domain.settlement.entity.SettlementRecord;
import com.toss.cashback.domain.settlement.entity.SettlementStatus;
import com.toss.cashback.domain.settlement.repository.SettlementRepository;
import com.toss.cashback.global.error.CustomException;
import com.toss.cashback.global.error.ErrorCode;
import com.toss.cashback.infrastructure.redis.RedissonLockService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Objects;

@Service
@RequiredArgsConstructor
public class PartialRefundService {
    private final PaymentAuditService paymentAudit;
    private final PaymentTransactionRepository payments;
    private final SettlementRepository settlements;
    private final PartialRefundRepository refunds;
    private final AccountRepository accounts;
    private final RedissonLockService locks;
    private final TransactionTemplate transactions;

    @Value("${lock.account.wait-seconds:5}")
    private long lockWait;
    @Value("${lock.account.lease-seconds:30}")
    private long lockLease;

    public PartialRefund refund(long paymentId, String requestKey, long amount) {
        if (requestKey == null || requestKey.isBlank() || requestKey.length() > 100) {
            throw new CustomException(ErrorCode.VALIDATION_FAILED);
        }
        if (amount <= 0) {
            throw new CustomException(ErrorCode.INVALID_AMOUNT);
        }
        var payment = payments.findById(paymentId)
                .orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_NOT_FOUND));
        long buyer = payment.getFromAccountId();
        long pg = payment.getVirtualAccountId();
        var lockKeys = List.of("lock:account:" + Math.min(buyer, pg), "lock:account:" + Math.max(buyer, pg));
        return locks.executeWithMultiLock(lockKeys, lockWait, lockLease, () ->
                Objects.requireNonNull(transactions.execute(ignored -> commitRefund(paymentId, requestKey, amount))));
    }

    private PartialRefund commitRefund(long paymentId, String requestKey, long amount) {
        var payment = payments.findByIdForUpdate(paymentId)
                .orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_NOT_FOUND));
        var existing = refunds.findByPaymentIdAndRequestKey(paymentId, requestKey);
        if (existing.isPresent()) {
            PartialRefund replay = existing.get();
            if (amount != replay.getAmount()) {
                throw new CustomException(ErrorCode.IDEMPOTENCY_REQUEST_MISMATCH);
            }
            return replay;
        }
        if (payment.getStatus() != PaymentStatus.PENDING_SETTLEMENT && payment.getStatus() != PaymentStatus.SUCCESS) {
            throw new CustomException(ErrorCode.PAYMENT_NOT_REFUNDABLE);
        }

        var settlement = settlements.findByPaymentTransactionIdForUpdate(paymentId)
                .orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_NOT_REFUNDABLE));
        long alreadyRefunded = refunds.findByPaymentId(paymentId).stream().mapToLong(PartialRefund::getAmount).sum();
        if (amount > settlement.getGrossAmount() - alreadyRefunded) {
            throw new CustomException(ErrorCode.REFUND_AMOUNT_EXCEEDED);
        }
        var before = allocation(settlement, alreadyRefunded);
        var after = allocation(settlement, alreadyRefunded + amount);

        long buyerId = payment.getFromAccountId();
        long pgId = payment.getVirtualAccountId();
        Account first = accounts.findByIdForUpdate(Math.min(buyerId, pgId))
                .orElseThrow(() -> new CustomException(ErrorCode.ACCOUNT_NOT_FOUND));
        Account second = accounts.findByIdForUpdate(Math.max(buyerId, pgId))
                .orElseThrow(() -> new CustomException(ErrorCode.ACCOUNT_NOT_FOUND));
        Account buyer = buyerId < pgId ? first : second;
        Account pg = buyerId < pgId ? second : first;
        pg.transferTo(buyer, amount);

        boolean deferred = settlement.getPayoutAmount() != null || settlement.getStatus() == SettlementStatus.SETTLED;
        PartialRefund refund = refunds.save(new PartialRefund(paymentId, settlement.getId(),
                settlement.getMerchantAccountId(), requestKey, amount, after.merchant() - before.merchant(),
                after.fee() - before.fee(), after.vat() - before.vat(), deferred));
        paymentAudit.record(paymentId, Type.REFUND_COMMITTED, refund.getId(), payment.getStatus(), payment.getStatus());
        return refund;
    }

    private Allocation allocation(SettlementRecord settlement, long refundTotal) {
        long merchant = proportional(settlement.getNetAmount(), refundTotal, settlement.getGrossAmount());
        long feeAndVat = refundTotal - merchant;
        long originalFeeAndVat = settlement.getFeeAmount() + settlement.getVatAmount();
        long vat = originalFeeAndVat == 0 ? 0 : proportional(settlement.getVatAmount(), feeAndVat, originalFeeAndVat);
        return new Allocation(merchant, feeAndVat - vat, vat);
    }

    private long proportional(long component, long part, long total) {
        return BigDecimal.valueOf(component).multiply(BigDecimal.valueOf(part))
                .divide(BigDecimal.valueOf(total), 0, RoundingMode.HALF_EVEN).longValueExact();
    }

    private record Allocation(long merchant, long fee, long vat) {}
}
