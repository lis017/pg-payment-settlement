package com.toss.cashback.domain.payment.recovery.service;

import com.toss.cashback.domain.payment.audit.PaymentAuditEvent.Type;
import com.toss.cashback.domain.payment.audit.PaymentAuditService;
import com.toss.cashback.domain.account.repository.AccountRepository;
import com.toss.cashback.domain.payment.entity.IdempotencyStatus;
import com.toss.cashback.domain.payment.entity.PaymentIdempotency;
import com.toss.cashback.domain.payment.entity.PaymentStatus;
import com.toss.cashback.domain.payment.entity.PaymentTransaction;
import com.toss.cashback.domain.payment.repository.PaymentIdempotencyRepository;
import com.toss.cashback.domain.payment.repository.PaymentTransactionRepository;
import com.toss.cashback.domain.payment.service.PaymentService;
import com.toss.cashback.domain.settlement.repository.SettlementRepository;
import com.toss.cashback.domain.settlement.service.SettlementService;
import com.toss.cashback.domain.webhook.service.WebhookService;
import com.toss.cashback.global.error.CustomException;
import com.toss.cashback.global.error.ErrorCode;
import com.toss.cashback.infrastructure.api.BankApproval;
import com.toss.cashback.infrastructure.api.ExternalBankService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

@Service
@Slf4j
@RequiredArgsConstructor
public class PaymentCrashRecoveryService {
    private final PaymentAuditService paymentAudit;
    private static final int BATCH_SIZE = 100;

    private final PaymentIdempotencyRepository intents;
    private final PaymentTransactionRepository transactions;
    private final PaymentService payments;
    private final SettlementRepository settlementRecords;
    private final SettlementService settlements;
    private final ExternalBankService bank;
    private final WebhookService webhooks;
    private final AccountRepository accounts;
    private final TransactionTemplate transactionTemplate;

    @Value("${cashback.virtual-account.account-number:TOSS-VIRTUAL-001}")
    private String virtualAccountNumber;

    @Value("${cashback.recovery.stale-age:PT5M}")
    private Duration staleAge;

    @Value("${cashback.recovery.stale-scan-enabled:true}")
    private boolean scanEnabled;

    private volatile Long virtualAccountId;

    @EventListener(ApplicationReadyEvent.class)
    void initialize() {
        virtualAccountId = accounts.findByAccountNumber(virtualAccountNumber)
                .orElseThrow(() -> new IllegalStateException("Virtual account unavailable"))
                .getId();
    }

    @Scheduled(fixedDelayString = "${cashback.recovery.stale-scan-delay-ms:30000}",
            initialDelayString = "${cashback.recovery.stale-scan-delay-ms:30000}")
    public void recoverStalePayments() {
        if (!scanEnabled || virtualAccountId == null) {
            return;
        }
        LocalDateTime cutoff = LocalDateTime.now().minus(staleAge);
        long cursor = 0;
        List<PaymentIdempotency> batch;
        do {
            batch = intents.findRecoverable(IdempotencyStatus.PROCESSING, cutoff, cursor,
                    PageRequest.of(0, BATCH_SIZE));
            for (PaymentIdempotency intent : batch) {
                recover(intent);
                cursor = intent.getId();
            }
        } while (batch.size() == BATCH_SIZE);
    }

    private void recover(PaymentIdempotency intent) {
        String reference = intent.getBankReference();
        try {
            BankApproval approval = bank.findApproval(reference).orElse(null);
            if (approval == null) {
                if (transactions.findByBankReference(reference).isPresent()) {
                    log.error("Committed payment has no bank approval; intentId={}", intent.getId());
                    return;
                }
                validateAccounts(intent);
                approval = bank.approve(reference, intent.getRequestFromAccountId(), intent.getRequestAmount());
            }
            completeApproved(intent, approval);
        } catch (Exception failure) {
            log.warn("Stale payment remains unresolved; intentId={}, error={}",
                    intent.getId(), failure.getClass().getSimpleName());
        }
    }

    public void validateAccounts(PaymentIdempotency intent) {
        Long from = intent.getRequestFromAccountId();
        Long to = intent.getRequestToAccountId();
        if (from.equals(to) || from.equals(virtualAccountId) || to.equals(virtualAccountId)) {
            throw new CustomException(ErrorCode.SAME_ACCOUNT_TRANSFER);
        }
        if (!accounts.existsById(from) || !accounts.existsById(to)) {
            throw new CustomException(ErrorCode.ACCOUNT_NOT_FOUND);
        }
    }

    public Long completeApproved(PaymentIdempotency intent, BankApproval approval) {
        if (approval == null || !Objects.equals(intent.getBankReference(), approval.getReference())
                || !Objects.equals(intent.getRequestFromAccountId(), approval.getAccountId())
                || !Objects.equals(intent.getRequestAmount(), approval.getAmount())) {
            throw new CustomException(ErrorCode.INTERNAL_SERVER_ERROR);
        }

        Long transactionId;
        try {
            transactionId = payments.executeTransfer(intent.getRequestFromAccountId(),
                    intent.getRequestToAccountId(), virtualAccountId, intent.getRequestAmount(),
                    intent.getBankReference());
        } catch (RuntimeException failure) {
            log.error("Approved payment transfer incomplete; intentId={}, error={}",
                    intent.getId(), failure.getClass().getSimpleName());
            throw new CustomException(ErrorCode.INTERNAL_SERVER_ERROR);
        }
        boolean newlyCompleted;
        try {
            newlyCompleted = Boolean.TRUE.equals(transactionTemplate.execute(ignored ->
                    completeInTransaction(intent.getId(), transactionId)));
        } catch (RuntimeException failure) {
            payments.markTransactionPostProcessFailed(transactionId, failure.getClass().getSimpleName());
            throw new CustomException(ErrorCode.INTERNAL_SERVER_ERROR);
        }

        if (newlyCompleted) {
            try {
                webhooks.sendPaymentCompleted(transactionId, intent.getRequestToAccountId(), intent.getRequestAmount());
            } catch (RuntimeException failure) {
                log.warn("Payment completed; webhook failed; transactionId={}", transactionId);
            }
        }

        return transactionId;
    }

    private boolean completeInTransaction(Long intentId, Long transactionId) {
        PaymentIdempotency intent = intents.findByIdForUpdate(intentId).orElseThrow();
        if (intent.isCompleted()) {
            return false;
        }
        PaymentTransaction tx = transactions.findByIdForUpdate(transactionId).orElseThrow();
        if (tx.getStatus() == PaymentStatus.FAILED
                || !Objects.equals(tx.getBankReference(), intent.getBankReference())
                || !intent.matchesRequest(tx.getFromAccountId(), tx.getToAccountId(), tx.getAmount())) {
            throw new IllegalStateException("Payment ledger does not match the approved intent");
        }
        if (settlementRecords.findByPaymentTransactionId(transactionId).isEmpty()) {
            if (tx.getStatus() == PaymentStatus.SUCCESS) {
                throw new IllegalStateException("Settled payment is missing a settlement record");
            }
            settlements.createSettlementRecord(tx.getId(), tx.getVirtualAccountId(), tx.getToAccountId(), tx.getAmount());
        }
        if (tx.getStatus() != PaymentStatus.SUCCESS && tx.getStatus() != PaymentStatus.PENDING_SETTLEMENT) {
            PaymentStatus before = tx.getStatus();
            tx.markPendingSettlement();
            paymentAudit.record(tx.getId(), Type.SETTLEMENT_READY, tx.getId(), before, tx.getStatus());
        }
        intent.complete(transactionId, tx.getAmount());
        return true;
    }
}
