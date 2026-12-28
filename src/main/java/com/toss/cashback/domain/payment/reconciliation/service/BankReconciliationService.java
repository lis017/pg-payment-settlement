package com.toss.cashback.domain.payment.reconciliation.service;

import com.toss.cashback.domain.payment.entity.PaymentTransaction;
import com.toss.cashback.domain.payment.reconciliation.entity.ReconciliationFinding;
import com.toss.cashback.domain.payment.reconciliation.entity.ReconciliationFinding.Kind;
import com.toss.cashback.domain.payment.reconciliation.repository.ReconciliationFindingRepository;
import com.toss.cashback.domain.payment.repository.PaymentTransactionRepository;
import com.toss.cashback.infrastructure.api.BankApproval;
import com.toss.cashback.infrastructure.api.ExternalBankService;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

@Service
@RequiredArgsConstructor
public class BankReconciliationService {
    private static final int PAGE_SIZE = 200;

    private final ExternalBankService bank;
    private final PaymentTransactionRepository payments;
    private final ReconciliationFindingRepository findings;

    /** Each side is scanned in ID order. Use a cutoff older than the normal payment window. */
    public void reconcile(LocalDateTime cutoff) {
        long bankCursor = 0;
        List<BankApproval> bankPage;
        do {
            bankPage = bank.listPaymentApprovals(bankCursor, cutoff, PAGE_SIZE);
            for (BankApproval approval : bankPage) {
                PaymentTransaction payment = payments.findByBankReference(approval.getReference()).orElse(null);
                if (payment == null) {
                    record(approval.getReference(), Kind.MISSING_INTERNAL);
                } else {
                    compare(approval, payment);
                }
                bankCursor = approval.getId();
            }
        } while (bankPage.size() == PAGE_SIZE);

        long paymentCursor = 0;
        List<PaymentTransaction> paymentPage;
        do {
            paymentPage = payments.findByIdGreaterThanAndBankReferenceIsNotNullAndCreatedAtBeforeOrderById(
                    paymentCursor, cutoff, PageRequest.of(0, PAGE_SIZE));
            for (PaymentTransaction payment : paymentPage) {
                String reference = payment.getBankReference();
                bank.findApproval(reference).ifPresentOrElse(
                        approval -> compare(approval, payment),
                        () -> record(reference, Kind.MISSING_BANK));
                paymentCursor = payment.getId();
            }
        } while (paymentPage.size() == PAGE_SIZE);
    }

    private void compare(BankApproval approval, PaymentTransaction payment) {
        if (approval.getAccountId().equals(payment.getFromAccountId())
                && approval.getAmount().equals(payment.getAmount())) {
            findings.resolve(approval.getReference(), LocalDateTime.now());
        } else {
            record(approval.getReference(), Kind.TERMS_MISMATCH);
        }
    }

    private void record(String reference, Kind kind) {
        if (findings.existsByBankReferenceAndKind(reference, kind)) {
            findings.reopen(reference, kind);
            return;
        }
        try {
            findings.saveAndFlush(new ReconciliationFinding(reference, kind, LocalDateTime.now()));
        } catch (DataIntegrityViolationException collision) {
            if (!findings.existsByBankReferenceAndKind(reference, kind)) {
                throw collision;
            }
            findings.reopen(reference, kind);
        }
    }
}
