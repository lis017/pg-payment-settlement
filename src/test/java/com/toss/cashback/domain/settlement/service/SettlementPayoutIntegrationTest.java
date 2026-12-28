package com.toss.cashback.domain.settlement.service;

import com.toss.cashback.domain.account.entity.Account;
import com.toss.cashback.domain.account.repository.AccountRepository;
import com.toss.cashback.domain.payment.entity.PaymentStatus;
import com.toss.cashback.domain.payment.entity.PaymentTransaction;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryTriggerType;
import com.toss.cashback.domain.payment.recovery.service.RecoveryService;
import com.toss.cashback.domain.payment.repository.PaymentTransactionRepository;
import com.toss.cashback.domain.settlement.entity.MerchantSettlementPolicy;
import com.toss.cashback.domain.settlement.entity.SettlementRecord;
import com.toss.cashback.domain.settlement.entity.SettlementStatus;
import com.toss.cashback.domain.settlement.repository.SettlementRepository;
import com.toss.cashback.domain.settlement.scheduler.SettlementScheduler;
import com.toss.cashback.infrastructure.api.ExternalBankService;
import com.toss.cashback.global.error.CustomException;
import com.toss.cashback.global.error.ErrorCode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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
    @Autowired private RecoveryService recovery;
    @Autowired private JdbcTemplate jdbcTemplate;
    @PersistenceContext private EntityManager entityManager;
    @SpyBean private SettlementRepository settlements;
    @SpyBean private AccountRepository accounts;
    @SpyBean private PaymentTransactionRepository transactions;
    @SpyBean private ExternalBankService bank;

    @RepeatedTest(10)
    void twoBatchesPayOneSettlementOnce() throws Exception {
        Fixture fixture = pendingSettlement(createAccount(PG_BALANCE));
        CyclicBarrier bothWorkersReachedBank = new CyclicBarrier(2);
        doAnswer(invocation -> {
            bothWorkersReachedBank.await(10, TimeUnit.SECONDS);
            return invocation.callRealMethod();
        }).when(bank).approve(fixture.reference(), fixture.merchantId(), NET);

        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(scheduler::runDailySettlement);
            var second = workers.submit(scheduler::runDailySettlement);
            first.get(30, TimeUnit.SECONDS);
            second.get(30, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }

        assertPaidOnce(fixture);
        assertThat(balance(fixture.virtualId())).isEqualTo(PG_BALANCE - NET);
        scheduler.runDailySettlement();
        verify(bank, times(2)).approve(fixture.reference(), fixture.merchantId(), NET);
        assertPaidOnce(fixture);
        assertThat(balance(fixture.virtualId())).isEqualTo(PG_BALANCE - NET);
    }

    @Test
    void rolledBackPayoutReusesBankApprovalOnRetry() {
        Fixture fixture = pendingSettlement(createAccount(PG_BALANCE));
        var paymentQueries = new JpaRepositoryFactory(entityManager).getRepository(PaymentTransactionRepository.class);
        var failingCommits = new AtomicInteger();
        doAnswer(invocation -> {
            var payment = paymentQueries.findByIdForUpdate(fixture.transactionId());
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    failingCommits.incrementAndGet();
                    throw new IllegalStateException("Synthetic payout failure before commit");
                }
            });
            return payment;
        }).when(transactions).findByIdForUpdate(fixture.transactionId());

        scheduler.runDailySettlement();
        reset(transactions);
        assertThat(failingCommits.get()).isEqualTo(1);

        assertAll(
                () -> assertThat(balance(fixture.virtualId())).isEqualTo(PG_BALANCE),
                () -> assertThat(balance(fixture.merchantId())).isZero(),
                () -> assertThat(settlement(fixture).getStatus()).isEqualTo(SettlementStatus.PENDING),
                () -> assertThat(settlement(fixture).getFailureReason()).isEqualTo("INTERNAL_SERVER_ERROR"),
                () -> assertThat(transactions.findById(fixture.transactionId()).orElseThrow().getStatus())
                        .isEqualTo(PaymentStatus.PENDING_SETTLEMENT),
                () -> assertOneApproval(fixture));

        scheduler.runDailySettlement();
        scheduler.runDailySettlement();
        verify(bank).approve(fixture.reference(), fixture.merchantId(), NET);
        assertPaidOnce(fixture);
        assertThat(balance(fixture.virtualId())).isEqualTo(PG_BALANCE - NET);
        assertThat(settlement(fixture).getFailureReason()).isNull();
    }

    @Test
    void paymentRecoveryEnablesPendingSettlementWithoutEarlierBankEffect() {
        Fixture fixture = pendingSettlement(createAccount(PG_BALANCE));
        PaymentTransaction payment = transactions.findById(fixture.transactionId()).orElseThrow();
        payment.markPostProcessFailed("Synthetic unapplied payment finalization");
        transactions.saveAndFlush(payment);

        scheduler.runDailySettlement();

        assertThat(approvalCount(fixture)).isZero();
        assertThat(settlement(fixture).getStatus()).isEqualTo(SettlementStatus.PENDING);
        assertThat(balance(fixture.virtualId())).isEqualTo(PG_BALANCE);

        assertThat(recovery.recover(fixture.transactionId(), RecoveryTriggerType.AUTO).applied()).isTrue();
        scheduler.runDailySettlement();

        assertPaidOnce(fixture);
        assertThat(balance(fixture.virtualId())).isEqualTo(PG_BALANCE - NET);
    }

    @Test
    void expiredRedisLeaseDoesNotLoseDebitAcrossTwoPaymentsSharingAnAccount() throws Exception {
        long sharedVirtual = createAccount(PG_BALANCE);
        Fixture firstFixture = pendingSettlement(sharedVirtual);
        Fixture secondFixture = pendingSettlement(sharedVirtual);

        // Separate worker snapshots so each worker locks a different payment row.
        var firstCandidates = List.of(settlement(firstFixture));
        var secondCandidates = List.of(settlement(secondFixture));
        doReturn(firstCandidates).doReturn(secondCandidates)
                .when(settlements).findByStatusAndExpectedSettlementDateLessThanEqual(
                        eq(SettlementStatus.PENDING), any(LocalDate.class));

        var firstHasDatabaseLock = new CountDownLatch(1);
        var allowFirstToCommit = new CountDownLatch(1);
        var secondReachedDatabase = new CountDownLatch(1);
        var secondAcquiredDatabaseLock = new CountDownLatch(1);
        var virtualLockCalls = new AtomicInteger();
        var accountQueries = new JpaRepositoryFactory(entityManager).getRepository(AccountRepository.class);
        doAnswer(invocation -> {
            int currentCall = virtualLockCalls.incrementAndGet();
            if (currentCall == 2) {
                secondReachedDatabase.countDown();
            }

            var lockedAccount = accountQueries.findByIdForUpdate(sharedVirtual);
            if (currentCall == 1) {
                firstHasDatabaseLock.countDown();
                assertThat(allowFirstToCommit.await(15, TimeUnit.SECONDS)).isTrue();
            } else {
                secondAcquiredDatabaseLock.countDown();
            }
            return lockedAccount;
        }).when(accounts).findByIdForUpdate(sharedVirtual);

        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(scheduler::runDailySettlement);
            assertThat(firstHasDatabaseLock.await(10, TimeUnit.SECONDS)).isTrue();
            var second = workers.submit(scheduler::runDailySettlement);
            try {
                assertThat(secondReachedDatabase.await(10, TimeUnit.SECONDS))
                        .as("the second worker entered after the Redis lease expired").isTrue();
                assertThat(secondAcquiredDatabaseLock.await(400, TimeUnit.MILLISECONDS))
                        .as("the second worker is still blocked by the first transaction").isFalse();
            } finally {
                allowFirstToCommit.countDown();
            }
            first.get(15, TimeUnit.SECONDS);
            second.get(15, TimeUnit.SECONDS);
        } finally {
            allowFirstToCommit.countDown();
            workers.shutdownNow();
        }

        assertThat(secondAcquiredDatabaseLock.getCount()).isZero();
        assertPaidOnce(firstFixture);
        assertPaidOnce(secondFixture);
        assertThat(balance(sharedVirtual)).isEqualTo(PG_BALANCE - 2 * NET);
    }

    private Fixture pendingSettlement(long virtual) {
        long buyer = createAccount(990_000L);
        long merchant = createAccount(0L);
        PaymentTransaction transaction = new PaymentTransaction(buyer, merchant, virtual, GROSS);
        transaction.markPendingSettlement();
        long transactionId = transactions.saveAndFlush(transaction).getId();

        var amounts = calculator.calculate(GROSS, MerchantSettlementPolicy.createDefault(merchant));
        SettlementRecord record = SettlementRecord.createPending(transactionId, virtual, merchant, amounts);
        ReflectionTestUtils.setField(record, "expectedSettlementDate", LocalDate.now());
        long recordId = settlements.saveAndFlush(record).getId();
        return new Fixture(buyer, virtual, merchant, transactionId, recordId);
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

    @Test
    void lostResponseLooksUpStoredApprovalAndPaysOnce() {
        Fixture fixture = pendingSettlement(createAccount(PG_BALANCE));
        doAnswer(invocation -> {
            recordBankApproval(fixture, NET);
            throw new CustomException(ErrorCode.EXTERNAL_BANK_TIMEOUT);
        }).when(bank).approve(fixture.reference(), fixture.merchantId(), NET);

        scheduler.runDailySettlement();
        assertOneApproval(fixture);
        assertThat(balance(fixture.merchantId())).isZero();

        scheduler.runDailySettlement();
        scheduler.runDailySettlement();

        assertOneApproval(fixture);
        assertPaidOnce(fixture);
        verify(bank).approve(fixture.reference(), fixture.merchantId(), NET);
        verify(bank, times(2)).findApproval(fixture.reference());
    }

    @Test
    void mismatchedApprovalIsHeldWithoutRetryingOrMovingMoney() {
        Fixture fixture = pendingSettlement(createAccount(PG_BALANCE));
        recordBankApproval(fixture, NET + 1);

        scheduler.runDailySettlement();
        scheduler.runDailySettlement();

        assertThat(settlements.findById(fixture.recordId()).orElseThrow().getStatus())
                .isEqualTo(SettlementStatus.REVIEW);
        assertThat(balance(fixture.merchantId())).isZero();
        assertThat(balance(fixture.virtualId())).isEqualTo(PG_BALANCE);
        verify(bank, never()).approve(fixture.reference(), fixture.merchantId(), NET);
        verify(bank).findApproval(fixture.reference());
    }

    private void recordBankApproval(Fixture fixture, long amount) {
        jdbcTemplate.update("""
                insert into bank_approvals(reference, account_id, amount, approved_at)
                values (?, ?, ?, current_timestamp)
                """, fixture.reference(), fixture.merchantId(), amount);
    }

    private void assertPaidOnce(Fixture fixture) {
        assertAll(
                () -> assertThat(balance(fixture.buyerId())).isEqualTo(990_000L),
                () -> assertThat(balance(fixture.merchantId())).isEqualTo(NET),
                () -> assertThat(settlement(fixture).getStatus()).isEqualTo(SettlementStatus.SETTLED),
                () -> assertThat(transactions.findById(fixture.transactionId()).orElseThrow().getStatus())
                        .isEqualTo(PaymentStatus.SUCCESS),
                () -> assertOneApproval(fixture));
    }

    private long approvalCount(Fixture fixture) {
        return jdbcTemplate.queryForObject("select count(*) from bank_approvals where reference = ?",
                Long.class, fixture.reference());
    }

    private void assertOneApproval(Fixture fixture) {
        assertThat(approvalCount(fixture)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("select account_id from bank_approvals where reference = ?",
                Long.class, fixture.reference())).isEqualTo(fixture.merchantId());
        assertThat(jdbcTemplate.queryForObject("select amount from bank_approvals where reference = ?",
                Long.class, fixture.reference())).isEqualTo(NET);
    }

    private record Fixture(long buyerId, long virtualId, long merchantId, long transactionId, long recordId) {
        String reference() {
            return "settlement:" + recordId;
        }
    }
}
