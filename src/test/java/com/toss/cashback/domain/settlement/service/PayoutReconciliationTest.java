package com.toss.cashback.domain.settlement.service;

import com.toss.cashback.global.error.CustomException;
import com.toss.cashback.global.error.ErrorCode;
import com.toss.cashback.infrastructure.api.BankApproval;
import com.toss.cashback.infrastructure.api.ExternalBankService;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class PayoutReconciliationTest {
    private static final String REFERENCE = "settlement:1";
    private final ExternalBankService bank = mock(ExternalBankService.class);
    private final PayoutReconciliation reconciliation = new PayoutReconciliation(bank);

    @Test
    void unavailableLookupDoesNotSendAnotherPayout() {
        when(bank.findApproval(REFERENCE)).thenThrow(new CustomException(ErrorCode.EXTERNAL_BANK_TIMEOUT));

        assertThatThrownBy(() -> reconciliation.confirm(1L, 2L, 9_615L))
                .isInstanceOf(CustomException.class);
        verify(bank).findApproval(REFERENCE);
        verifyNoMoreInteractions(bank);
    }

    @Test
    void firstSubmissionUsesTheSameReferenceAsLookup() {
        when(bank.findApproval(REFERENCE)).thenReturn(Optional.empty());
        when(bank.approve(REFERENCE, 2L, 9_615L)).thenReturn(new BankApproval(REFERENCE, 2L, 9_615L));

        assertThat(reconciliation.confirm(1L, 2L, 9_615L)).isTrue();
        var inOrder = inOrder(bank);
        inOrder.verify(bank).findApproval(REFERENCE);
        inOrder.verify(bank).approve(REFERENCE, 2L, 9_615L);
    }

    @Test
    void existingApprovalForDifferentRecipientCannotCompletePayment() {
        when(bank.findApproval(REFERENCE)).thenReturn(Optional.of(new BankApproval(REFERENCE, 3L, 9_615L)));

        assertThat(reconciliation.confirm(1L, 2L, 9_615L)).isFalse();
        verify(bank).findApproval(REFERENCE);
        verifyNoMoreInteractions(bank);
    }
}
