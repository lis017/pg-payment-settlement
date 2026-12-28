package com.toss.cashback.domain.payment.recovery.service;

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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class RecoveryServiceTest {

    @Mock private PaymentTransactionRepository transactions;
    @Mock private PaymentIdempotencyRepository idempotencies;
    @Mock private SettlementService settlements;
    @Mock private RecoveryAttemptRepository attempts;
    @Mock private PlatformTransactionManager transactionManager;
    @InjectMocks private RecoveryService service;

    @BeforeEach
    void mockTransactionBoundary() {
        when(transactionManager.getTransaction(any())).thenAnswer(ignored -> new SimpleTransactionStatus());
    }

    @Test
    void successfulRecoveryRecordsActualTransition() {
        PaymentTransaction payment = failedPayment();
        when(transactions.findByIdForUpdate(1L)).thenReturn(Optional.of(payment));
        SettlementRecord settlement = mock(SettlementRecord.class);
        when(settlement.getStatus()).thenReturn(SettlementStatus.PENDING);
        when(settlements.createSettlementRecord(1L, 100L, 2L, 100_000L)).thenReturn(settlement);

        var result = service.recover(1L, RecoveryTriggerType.AUTO);

        assertThat(result.before()).isEqualTo(PaymentStatus.POST_PROCESS_FAILED);
        assertThat(result.after()).isEqualTo(PaymentStatus.PENDING_SETTLEMENT);
        assertThat(result.applied()).isTrue();
        assertAttempt(RecoveryResult.SUCCESS, RecoveryTriggerType.AUTO);
    }

    @Test
    void failedRecoveryAuditsAfterRollback() {
        when(transactions.findByIdForUpdate(1L)).thenReturn(Optional.of(failedPayment()));
        when(settlements.createSettlementRecord(1L, 100L, 2L, 100_000L))
                .thenThrow(new IllegalStateException("Synthetic failure"));

        assertThatThrownBy(() -> service.recover(1L, RecoveryTriggerType.AUTO))
                .isInstanceOf(CustomException.class)
                .extracting("errorCode")
                .isEqualTo(ErrorCode.INTERNAL_SERVER_ERROR);

        verify(transactionManager).rollback(any());
        verify(transactionManager).commit(any());
        var attempt = assertAttempt(RecoveryResult.FAILED, RecoveryTriggerType.AUTO);
        assertThat(attempt.getFailureReason()).isEqualTo("IllegalStateException");
    }

    @Test
    void alreadyRecoveredRecordsSkipWithoutRecreatingSettlement() {
        PaymentTransaction payment = failedPayment();
        payment.markPendingSettlement();
        when(transactions.findByIdForUpdate(1L)).thenReturn(Optional.of(payment));

        var result = service.recover(1L, RecoveryTriggerType.MANUAL);

        assertThat(result.applied()).isFalse();
        assertThat(result.before()).isEqualTo(result.after());
        verifyNoInteractions(settlements);
        assertAttempt(RecoveryResult.SKIPPED, RecoveryTriggerType.MANUAL);
    }

    @Test
    void alreadyPaidLegacySettlementRepairsPaymentStatusWithoutRepayment() {
        when(transactions.findByIdForUpdate(1L)).thenReturn(Optional.of(failedPayment()));
        SettlementRecord settlement = mock(SettlementRecord.class);
        when(settlement.getStatus()).thenReturn(SettlementStatus.SETTLED);
        when(settlements.createSettlementRecord(1L, 100L, 2L, 100_000L)).thenReturn(settlement);

        var result = service.recover(1L, RecoveryTriggerType.MANUAL);

        assertThat(result.after()).isEqualTo(PaymentStatus.SUCCESS);
        assertAttempt(RecoveryResult.SUCCESS, RecoveryTriggerType.MANUAL);
    }

    private RecoveryAttempt assertAttempt(RecoveryResult result, RecoveryTriggerType trigger) {
        var captor = ArgumentCaptor.forClass(RecoveryAttempt.class);
        verify(attempts).save(captor.capture());
        assertThat(captor.getValue().getResult()).isEqualTo(result);
        assertThat(captor.getValue().getTriggerType()).isEqualTo(trigger);
        return captor.getValue();
    }

    private PaymentTransaction failedPayment() {
        PaymentTransaction payment = new PaymentTransaction(1L, 2L, 100L, 100_000L);
        payment.markPostProcessFailed("Synthetic failure");
        return payment;
    }
}
