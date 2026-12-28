package com.toss.cashback.domain.payment.recovery.service;

import com.toss.cashback.domain.payment.entity.PaymentIdempotency;
import com.toss.cashback.domain.payment.entity.PaymentStatus;
import com.toss.cashback.domain.payment.entity.PaymentTransaction;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryAttempt;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryResult;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryTriggerType;
import com.toss.cashback.domain.payment.recovery.repository.RecoveryAttemptRepository;
import com.toss.cashback.domain.payment.repository.PaymentIdempotencyRepository;
import com.toss.cashback.domain.payment.repository.PaymentTransactionRepository;
import com.toss.cashback.domain.settlement.entity.SettlementRecord;
import com.toss.cashback.domain.settlement.entity.SettlementStatus;
import com.toss.cashback.domain.settlement.service.SettlementService;
import com.toss.cashback.global.error.CustomException;
import com.toss.cashback.global.error.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Objects;

@Slf4j
@Service
public class RecoveryService {

    private final PaymentTransactionRepository transactionRepository;
    private final PaymentIdempotencyRepository idempotencies;
    private final SettlementService settlementService;
    private final RecoveryAttemptRepository recoveryAttemptRepository;
    private final TransactionTemplate recoveryTransaction;

    public RecoveryService(PaymentTransactionRepository transactionRepository,
                           PaymentIdempotencyRepository idempotencies,
                           SettlementService settlementService,
                           RecoveryAttemptRepository recoveryAttemptRepository,
                           PlatformTransactionManager transactionManager) {
        this.transactionRepository = transactionRepository;
        this.idempotencies = idempotencies;
        this.settlementService = settlementService;
        this.recoveryAttemptRepository = recoveryAttemptRepository;
        this.recoveryTransaction = new TransactionTemplate(transactionManager);
        this.recoveryTransaction.setPropagationBehavior(Propagation.REQUIRES_NEW.value());
    }

    public RecoveryOutcome recover(Long txId, RecoveryTriggerType triggerType) {
        try {
            return recoveryTransaction.execute(status -> recoverLocked(txId, triggerType));
        } catch (RuntimeException failure) {
            if (failure instanceof CustomException custom && custom.getErrorCode() == ErrorCode.PAYMENT_NOT_FOUND) {
                throw custom;
            }

            log.error("[복구 실패] txId={}, triggerType={}", txId, triggerType, failure);
            String reason = failure instanceof CustomException custom
                    ? custom.getErrorCode().name()
                    : failure.getClass().getSimpleName();
            recoveryTransaction.executeWithoutResult(status ->
                    recoveryAttemptRepository.save(RecoveryAttempt.failure(txId, triggerType, reason)));
            throw new CustomException(ErrorCode.INTERNAL_SERVER_ERROR);
        }
    }

    /** The approval executor can commit its audit and the recovery together. */
    @Transactional(propagation = Propagation.MANDATORY)
    public RecoveryOutcome recoverInTransaction(Long txId, RecoveryTriggerType triggerType) {
        return recoverLocked(txId, triggerType);
    }

    private RecoveryOutcome recoverLocked(Long txId, RecoveryTriggerType triggerType) {
        // Match crash recovery's lock order. Read only the immutable reference before locking the intent.
        var intent = transactionRepository.findBankReferenceById(txId)
                .flatMap(idempotencies::findByBankReferenceForUpdate);
        PaymentTransaction tx = transactionRepository.findByIdForUpdate(txId)
                .orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_NOT_FOUND));
        PaymentStatus before = tx.getStatus();
        if (before != PaymentStatus.POST_PROCESS_FAILED) {
            recoveryAttemptRepository.save(RecoveryAttempt.skipped(txId, triggerType));
            return new RecoveryOutcome(before, before);
        }

        SettlementRecord settlement = settlementService.createSettlementRecord(
                txId, tx.getVirtualAccountId(), tx.getToAccountId(), tx.getAmount());
        if (settlement.getStatus() == SettlementStatus.SETTLED) {
            tx.markSuccess();
        } else {
            tx.markPendingSettlement();
        }
        intent.ifPresent(key -> completeRequest(key, tx));
        recoveryAttemptRepository.save(RecoveryAttempt.success(txId, triggerType));
        return new RecoveryOutcome(before, tx.getStatus());
    }

    private void completeRequest(PaymentIdempotency key, PaymentTransaction tx) {
        if (!Objects.equals(key.getBankReference(), tx.getBankReference())
                || !key.matchesRequest(tx.getFromAccountId(), tx.getToAccountId(), tx.getAmount())
                || (key.getTransactionId() != null && !Objects.equals(key.getTransactionId(), tx.getId()))) {
            throw new IllegalStateException("Recovery intent does not match the committed payment");
        }
        if (!key.isCompleted()) {
            key.complete(tx.getId(), tx.getAmount());
        }
    }

    public List<RecoveryAttempt> getRecoveryHistory(Long txId) {
        return recoveryAttemptRepository.findByPaymentTransactionIdOrderByAttemptedAtDesc(txId);
    }

    public List<RecoveryAttempt> getFailedRecoveries() {
        return recoveryAttemptRepository.findByResult(RecoveryResult.FAILED);
    }

    public record RecoveryOutcome(PaymentStatus before, PaymentStatus after) {
        public boolean applied() {
            return before != after;
        }
    }
}
