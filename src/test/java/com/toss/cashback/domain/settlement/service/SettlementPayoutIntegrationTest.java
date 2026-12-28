package com.toss.cashback.domain.settlement.service;

import com.toss.cashback.domain.account.entity.Account;
import com.toss.cashback.domain.account.repository.AccountRepository;
import com.toss.cashback.domain.payment.entity.PaymentStatus;
import com.toss.cashback.domain.payment.entity.PaymentTransaction;
import com.toss.cashback.domain.payment.repository.PaymentTransactionRepository;
import com.toss.cashback.domain.settlement.entity.MerchantSettlementPolicy;
import com.toss.cashback.domain.settlement.entity.SettlementRecord;
import com.toss.cashback.domain.settlement.entity.SettlementStatus;
import com.toss.cashback.domain.settlement.repository.SettlementRepository;
import com.toss.cashback.domain.settlement.scheduler.SettlementScheduler;
import com.toss.cashback.infrastructure.api.ExternalBankService;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "PG_PAYOUT_MYSQL_TEST", matches = "true")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://127.0.0.1:${PG_PAYOUT_TEST_MYSQL_PORT:13376}/pg_payout_test?useSSL=false&allowPublicKeyRetrieval=true",
        "spring.datasource.username=root",
        "spring.datasource.password=${PG_PAYOUT_TEST_MYSQL_PASSWORD}",
        "spring.jpa.hibernate.ddl-auto=update",
        "redis.host=127.0.0.1",
        "redis.port=${PG_PAYOUT_TEST_REDIS_PORT:16386}",
        "lock.account.wait-seconds=15",
        "lock.account.lease-seconds=2"
})
class SettlementPayoutIntegrationTest {

    private static final long GROSS = 10_000L;
    private static final long NET = 9_615L;
    private static final long PG_BALANCE = 1_010_000L;

    @Autowired private SettlementScheduler scheduler;
    @Autowired private SettlementCalculator calculator;
    @Autowired private SettlementRepository settlements;
    @Autowired private AccountRepository accounts;
    @SpyBean private PaymentTransactionRepository transactions;
    @MockBean private ExternalBankService bank;

    @RepeatedTest(10)
    void twoBatchesPayOneSettlementOnce() throws Exception {
        Fixture fixture = pendingSettlement();
        CyclicBarrier bothSelectedTheSamePendingRecord = new CyclicBarrier(2);
        doAnswer(invocation -> {
            bothSelectedTheSamePendingRecord.await(10, TimeUnit.SECONDS);
            return null;
        }).when(bank).approve(fixture.merchantId(), NET);

        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(scheduler::runDailySettlement);
            var second = workers.submit(scheduler::runDailySettlement);
            first.get(30, TimeUnit.SECONDS);
            second.get(30, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }

        verify(bank, times(2)).approve(fixture.merchantId(), NET);
        assertPaidOnce(fixture);
        scheduler.runDailySettlement();
        verifyNoMoreInteractions(bank);
        assertPaidOnce(fixture);
    }

    @Test
    void rolledBackPayoutRemainsPendingAndNextBatchPaysOnce() {
        Fixture fixture = pendingSettlement();
        doThrow(new IllegalStateException("Synthetic payout failure before commit"))
                .when(transactions).findById(fixture.transactionId());

        scheduler.runDailySettlement();

        reset(transactions);
        assertAll(
                () -> assertThat(balance(fixture.virtualId())).isEqualTo(PG_BALANCE),
                () -> assertThat(balance(fixture.merchantId())).isZero(),
                () -> assertThat(settlement(fixture).getStatus()).isEqualTo(SettlementStatus.PENDING),
                () -> assertThat(transactions.findById(fixture.transactionId()).orElseThrow().getStatus())
                        .isEqualTo(PaymentStatus.PENDING_SETTLEMENT));

        scheduler.runDailySettlement();
        assertPaidOnce(fixture);
        scheduler.runDailySettlement();
        verify(bank, times(2)).approve(fixture.merchantId(), NET);
        verifyNoMoreInteractions(bank);
        assertPaidOnce(fixture);
    }

    private Fixture pendingSettlement() {
        long buyer = createAccount(990_000L);
        long virtual = createAccount(PG_BALANCE);
        long merchant = createAccount(0L);
        PaymentTransaction transaction = new PaymentTransaction(buyer, merchant, virtual, GROSS);
        transaction.markPendingSettlement();
        long transactionId = transactions.saveAndFlush(transaction).getId();

        var amounts = calculator.calculate(GROSS, MerchantSettlementPolicy.createDefault(merchant));
        SettlementRecord record = SettlementRecord.createPending(transactionId, virtual, merchant, amounts);
        ReflectionTestUtils.setField(record, "expectedSettlementDate", LocalDate.now());
        settlements.saveAndFlush(record);
        return new Fixture(buyer, virtual, merchant, transactionId);
    }

    private long createAccount(long balance) {
        return accounts.saveAndFlush(new Account(UUID.randomUUID().toString().substring(0, 20),
                "Synthetic payout fixture", balance)).getId();
    }

    private long balance(long accountId) {
        return accounts.findById(accountId).orElseThrow().getBalance();
    }

    private SettlementRecord settlement(Fixture fixture) {
        var records = settlements.findByPaymentTransactionId(fixture.transactionId());
        assertThat(records).hasSize(1);
        return records.get(0);
    }

    private void assertPaidOnce(Fixture fixture) {
        assertAll(
                () -> assertThat(balance(fixture.buyerId())).isEqualTo(990_000L),
                () -> assertThat(balance(fixture.virtualId())).as("PG debit").isEqualTo(PG_BALANCE - NET),
                () -> assertThat(balance(fixture.merchantId())).as("merchant payout").isEqualTo(NET),
                () -> assertThat(settlement(fixture).getStatus()).isEqualTo(SettlementStatus.SETTLED),
                () -> assertThat(transactions.findById(fixture.transactionId()).orElseThrow().getStatus())
                        .isEqualTo(PaymentStatus.SUCCESS));
    }

    private record Fixture(long buyerId, long virtualId, long merchantId, long transactionId) {}
}
