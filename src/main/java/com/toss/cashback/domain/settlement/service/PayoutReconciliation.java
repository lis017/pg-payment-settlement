package com.toss.cashback.domain.settlement.service;

import com.toss.cashback.global.error.CustomException;
import com.toss.cashback.global.error.ErrorCode;
import com.toss.cashback.infrastructure.api.BankApproval;
import com.toss.cashback.infrastructure.api.ExternalBankService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Objects;

@Component
@RequiredArgsConstructor
public class PayoutReconciliation {
    private final ExternalBankService bank;

    public boolean confirm(long settlementId, long merchantId, long amount) {
        String reference = "settlement:" + settlementId;
        BankApproval approval;
        try {
            // Empty is authoritative absence in this provider contract. Lookup failures propagate.
            approval = bank.findApproval(reference)
                    .orElseGet(() -> bank.approve(reference, merchantId, amount));
        } catch (CustomException failure) {
            if (failure.getErrorCode() == ErrorCode.IDEMPOTENCY_REQUEST_MISMATCH) {
                return false;
            }
            throw failure;
        }
        return approval != null
                && reference.equals(approval.getReference())
                && Objects.equals(approval.getAccountId(), merchantId)
                && Objects.equals(approval.getAmount(), amount);
    }
}
