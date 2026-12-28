package com.toss.cashback.domain.payment.reconciliation;

import com.toss.cashback.domain.payment.entity.PaymentTransaction;
import com.toss.cashback.domain.payment.reconciliation.entity.ReconciliationFinding;
import com.toss.cashback.domain.payment.reconciliation.entity.ReconciliationFinding.Kind;
import com.toss.cashback.domain.payment.reconciliation.repository.ReconciliationFindingRepository;
import com.toss.cashback.domain.payment.reconciliation.service.BankReconciliationService;
import com.toss.cashback.domain.payment.repository.PaymentTransactionRepository;
import com.toss.cashback.infrastructure.api.ExternalBankService;
import com.toss.cashback.infrastructure.redis.RedissonLockService;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "cashback.reconciliation.cron=-")
@ActiveProfiles("test")
class BankReconciliationIntegrationTest {
    @MockBean RedissonClient redissonClient;
    @MockBean RedissonLockService locks;
    @SpyBean ExternalBankService bank;
    @Autowired TestRestTemplate http;
    @Autowired BankReconciliationService reconciliation;
    @Autowired PaymentTransactionRepository payments;
    @Autowired ReconciliationFindingRepository findings;

    @Test
    void reconcilesHttpPaymentAndTracksOnlyUnmatchedReferences() throws Exception {
        doAnswer(call -> ((Callable<?>) call.getArgument(3)).call())
                .when(locks).executeWithMultiLock(anyList(), anyLong(), anyLong(), any());
        String missingInternal = reference();
        String missingBank = reference();
        String termsMismatch = reference();
        bank.approve(missingInternal, 1L, 320L);
        assertThat(bank.approve(missingInternal, 1L, 320L).getId())
                .isEqualTo(bank.findApproval(missingInternal).orElseThrow().getId());
        payment(missingBank, 320L);
        bank.approve(termsMismatch, 8L, 321L);
        payment(termsMismatch, 320L);
        payment(null, 320L);

        var response = http.postForEntity("/api/v1/payments", Map.of(
                "fromAccountId", 1L, "toAccountId", 2L, "amount", 10_000L,
                "idempotencyKey", UUID.randomUUID().toString()), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(bank.listPaymentApprovals(0, LocalDateTime.now().plusSeconds(1), 200))
                .anySatisfy(approval -> {
                    assertThat(approval.getAmount()).isEqualTo(10_000L);
                    assertThat(payments.findByBankReference(approval.getReference())).isPresent();
                });

        LocalDateTime cutoff = LocalDateTime.now().plusMinutes(1);
        reconciliation.reconcile(cutoff);
        reconciliation.reconcile(cutoff);
        assertThat(findings.findAll()).extracting(ReconciliationFinding::getBankReference,
                ReconciliationFinding::getKind).containsExactlyInAnyOrder(
                tuple(missingInternal, Kind.MISSING_INTERNAL),
                tuple(missingBank, Kind.MISSING_BANK),
                tuple(termsMismatch, Kind.TERMS_MISMATCH));

        payment(missingInternal, 320L);
        reconciliation.reconcile(cutoff);
        assertThat(findings.findAll()).filteredOn(f -> f.getResolvedAt() != null)
                .extracting(ReconciliationFinding::getBankReference).containsExactly(missingInternal);
    }

    @Test
    void unavailableBankDoesNotCreateMissingBankFinding() {
        String reference = reference();
        payment(reference, 320L);
        doThrow(new IllegalStateException("bank lookup unavailable")).when(bank).findApproval(reference);
        assertThatThrownBy(() -> reconciliation.reconcile(LocalDateTime.now().plusMinutes(1)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(findings.existsByBankReferenceAndKind(reference, Kind.MISSING_BANK)).isFalse();
        payments.findByBankReference(reference).ifPresent(payments::delete);
    }

    private void payment(String reference, Long amount) {
        payments.saveAndFlush(new PaymentTransaction(1L, 2L, 3L, amount, reference));
    }

    private String reference() {
        return "payment:" + UUID.randomUUID();
    }
}
