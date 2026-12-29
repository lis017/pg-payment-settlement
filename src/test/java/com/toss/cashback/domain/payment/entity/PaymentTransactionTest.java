package com.toss.cashback.domain.payment.entity;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaymentTransactionTest {

    private final PaymentTransaction payment = new PaymentTransaction(1L, 2L, 3L, 100L);

    @Test
    void rejectsSuccessBeforeSettlement() {
        assertThatThrownBy(payment::markSuccess)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("from=PENDING, to=SUCCESS");
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PENDING);
    }

    @Test
    void rejectsFailureRewriteAndPreservesOriginalReason() {
        payment.markFailed("original failure");

        assertThatThrownBy(() -> payment.markPostProcessFailed("new failure"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("from=FAILED, to=POST_PROCESS_FAILED");
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(payment.getFailureReason()).isEqualTo("original failure");
    }

    @Test
    void allowsRecoveryToRejoinSettlementAndReplayPending() {
        payment.markPostProcessFailed("settlement unavailable");

        payment.markPendingSettlement();
        payment.markPendingSettlement();
        payment.markSuccess();

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(payment.getFailureReason()).isNull();
    }
}
