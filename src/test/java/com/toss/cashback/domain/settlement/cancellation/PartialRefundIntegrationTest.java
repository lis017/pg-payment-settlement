package com.toss.cashback.domain.settlement.cancellation;

import com.toss.cashback.domain.account.entity.Account;
import com.toss.cashback.domain.account.repository.AccountRepository;
import com.toss.cashback.domain.payment.entity.PaymentTransaction;
import com.toss.cashback.domain.payment.repository.PaymentTransactionRepository;
import com.toss.cashback.domain.settlement.entity.SettlementRecord;
import com.toss.cashback.domain.settlement.entity.SettlementStatus;
import com.toss.cashback.domain.settlement.repository.SettlementRepository;
import com.toss.cashback.domain.settlement.scheduler.SettlementScheduler;
import com.toss.cashback.domain.settlement.service.SettlementService;
import com.toss.cashback.global.error.CustomException;
import com.toss.cashback.global.error.ErrorCode;
import com.toss.cashback.infrastructure.api.ExternalBankService;
import com.toss.cashback.infrastructure.api.BankApproval;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyLong;

@EnabledIfEnvironmentVariable(named = "PG_PAYOUT_MYSQL_TEST", matches = "true")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:mysql://127.0.0.1:${PG_PAYOUT_TEST_MYSQL_PORT:13376}/pg_payout_test?useSSL=false&allowPublicKeyRetrieval=true",
        "spring.datasource.username=root",
        "spring.datasource.password=${PG_PAYOUT_TEST_MYSQL_PASSWORD}",
        "spring.jpa.hibernate.ddl-auto=update",
        "redis.host=127.0.0.1",
        "redis.port=${PG_PAYOUT_TEST_REDIS_PORT:16386}"
})
class PartialRefundIntegrationTest {

    @Autowired private PartialRefundService refunds;
    @Autowired private PartialRefundRepository refundRecords;
    @Autowired private SettlementOffsetRepository offsets;
    @Autowired private TransactionTemplate transactions;
    @Autowired private SettlementService settlements;
    @Autowired private SettlementRepository settlementRecords;
    @Autowired private SettlementScheduler scheduler;
    @Autowired private PaymentTransactionRepository payments;
    @Autowired private JdbcTemplate db;
    @SpyBean private AccountRepository accounts;
    @MockBean private ExternalBankService bank;

    @BeforeEach
    void simulatedBankApprovesTheRequestedAmount() {
        when(bank.approve(anyString(), anyLong(), anyLong())).thenAnswer(call ->
                new BankApproval(call.getArgument(0), call.getArgument(1), call.getArgument(2)));
    }

    @Test
    void partialRefundsBeforePayoutReuseKeyAndKeepOriginalAmounts() {
        long merchant = account(0);
        long virtual = account(100_000);
        Fixture payment = createPayment(10_000, virtual, merchant);
        BigDecimal openingTotal = totalBalance();

        PartialRefund first = refunds.refund(payment.paymentId(), "first", 2_500);
        assertThat(refunds.refund(payment.paymentId(), "first", 2_500).getId()).isEqualTo(first.getId());
        assertThatThrownBy(() -> refunds.refund(payment.paymentId(), "first", 2_501))
                .isInstanceOfSatisfying(CustomException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.IDEMPOTENCY_REQUEST_MISMATCH));
        PartialRefund second = refunds.refund(payment.paymentId(), "second", 2_500);
        assertThat(first.getMerchantAmount() + second.getMerchantAmount()).isEqualTo(4_808);
        assertThat(first.getFeeAmount() + second.getFeeAmount()).isEqualTo(175);
        assertThat(first.getVatAmount() + second.getVatAmount()).isEqualTo(17);
        assertThat(totalBalance()).isEqualByComparingTo(openingTotal);

        scheduler.runDailySettlement();

        assertThat(balance(payment.buyerId())).isEqualTo(995_000);
        assertThat(balance(virtual)).isEqualTo(90_193);
        assertThat(balance(merchant)).isEqualTo(4_807);
        SettlementRecord settled = settlement(payment);
        assertThat(settled.getGrossAmount()).isEqualTo(10_000);
        assertThat(settled.getNetAmount()).isEqualTo(9_615);
        assertThat(settled.getPayoutAmount()).isEqualTo(4_807);
        assertThat(payments.findById(payment.paymentId()).orElseThrow().getAmount()).isEqualTo(10_000);
        assertThat(totalBalance()).isEqualByComparingTo(openingTotal);
    }

    @Test
    void refundAllowsPairTotalAboveLongMaxAndRollsBackAnOverflowingCredit() {
        long virtual = account(100_000);
        Fixture payment = createPayment(10_000, virtual, account(0), LocalDate.now().plusDays(1));
        db.update("update accounts set balance = ? where id = ?", Long.MAX_VALUE - 2_500, payment.buyerId());
        BigDecimal openingTotal = totalBalance();

        refunds.refund(payment.paymentId(), "exact-maximum", 2_500);
        assertThat(balance(payment.buyerId())).isEqualTo(Long.MAX_VALUE);
        assertThat(balance(virtual)).isEqualTo(97_500);
        assertThat(totalBalance()).isEqualByComparingTo(openingTotal);

        assertThatThrownBy(() -> refunds.refund(payment.paymentId(), "overflow", 1))
                .isInstanceOfSatisfying(CustomException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.INTERNAL_SERVER_ERROR));
        assertThat(balance(payment.buyerId())).isEqualTo(Long.MAX_VALUE);
        assertThat(balance(virtual)).isEqualTo(97_500);
        assertThat(refundRecords.findByPaymentId(payment.paymentId())).hasSize(1);
        assertThat(settlement(payment).getStatus()).isEqualTo(SettlementStatus.PENDING);
        assertThat(totalBalance()).isEqualByComparingTo(openingTotal);
    }

    @Test
    void refundRollsBackTheDebitAndRefundRecordWhenCreditIsMissing() {
        long virtual = account(100_000);
        Fixture payment = createPayment(10_000, virtual, account(0), LocalDate.now().plusDays(1));
        BigDecimal openingTotal = totalBalance();
        Account buyerWithMissingCredit = spy(accounts.findById(payment.buyerId()).orElseThrow());
        doNothing().when(buyerWithMissingCredit).deposit(2_500L);
        doReturn(Optional.of(buyerWithMissingCredit)).when(accounts).findByIdForUpdate(payment.buyerId());

        assertThatThrownBy(() -> refunds.refund(payment.paymentId(), "missing-credit", 2_500))
                .isInstanceOfSatisfying(CustomException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.INTERNAL_SERVER_ERROR));
        verify(buyerWithMissingCredit).deposit(2_500L);
        assertThat(balance(virtual)).isEqualTo(100_000);
        assertThat(balance(payment.buyerId())).isEqualTo(990_000);
        assertThat(refundRecords.findByPaymentId(payment.paymentId())).isEmpty();
        assertThat(settlement(payment).getStatus()).isEqualTo(SettlementStatus.PENDING);
        assertThat(totalBalance()).isEqualByComparingTo(openingTotal);
    }

    @Test
    void offsetAfterPayoutCarriesForwardAcrossOnlyTheSameMerchantsSettlements() {
        long virtual = account(100_000);
        long merchant = account(0);
        Fixture original = createPayment(10_000, virtual, merchant);
        scheduler.runDailySettlement();
        var firstPayout = settlement(original);
        PartialRefund refund = refunds.refund(original.paymentId(), "after-payout", 2_500);
        assertThat(refund.isDeferred()).isTrue();

        long otherMerchant = account(0);
        Fixture other = createPayment(1_000, virtual, otherMerchant);
        Fixture small = createPayment(1_000, virtual, merchant);
        scheduler.runDailySettlement();
        assertThat(settlement(small).getPayoutAmount()).isZero();
        assertThat(settlement(other).getPayoutAmount()).isEqualTo(961);
        assertThat(transactions.<Long>execute(status -> offsets.amountReserved(refund.getId()))).isEqualTo(961);
        verify(bank, never()).approve("settlement:" + small.settlementId(), merchant, 0L);

        Fixture next = createPayment(10_000, virtual, merchant);
        scheduler.runDailySettlement();
        scheduler.runDailySettlement();
        assertThat(settlement(next).getPayoutAmount()).isEqualTo(8_172);
        assertThat(transactions.<Long>execute(status -> offsets.amountReserved(refund.getId()))).isEqualTo(2_404);
        assertThat(settlement(original).getPayoutAmount()).isEqualTo(9_615);
        assertThat(settlement(original).getSettledAt()).isEqualTo(firstPayout.getSettledAt());
        assertThat(balance(merchant)).isEqualTo(17_787);
        assertThat(balance(otherMerchant)).isEqualTo(961);
    }

    @Test
    void concurrentRefundsCannotExceedGrossAndFullRefundMakesNoPayout() throws Exception {
        long merchant = account(0);
        Fixture payment = createPayment(10_000, account(100_000), merchant);
        CyclicBarrier start = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> attempt(payment, "a", start));
            var second = workers.submit(() -> attempt(payment, "b", start));
            assertThat(java.util.stream.Stream.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS))
                    .filter(java.util.Objects::nonNull).toList()).containsExactly(ErrorCode.REFUND_AMOUNT_EXCEEDED);
        } finally {
            workers.shutdownNow();
        }
        assertThat(refundRecords.findByPaymentId(payment.paymentId())).hasSize(1);
        refunds.refund(payment.paymentId(), "remainder", 4_000);
        scheduler.runDailySettlement();

        assertThat(balance(payment.buyerId())).isEqualTo(1_000_000);
        assertThat(balance(merchant)).isZero();
        assertThat(settlement(payment).getPayoutAmount()).isZero();
        assertThat(settlement(payment).getStatus()).isEqualTo(SettlementStatus.SETTLED);
    }

    @Test
    void insufficientPgFundsRollBackAndSameKeyCanRetry() {
        long virtual = account(100);
        Fixture payment = createPayment(10_000, virtual, account(0));
        SettlementRecord futureSettlement = settlement(payment);
        ReflectionTestUtils.setField(futureSettlement, "expectedSettlementDate", LocalDate.now().plusDays(1));
        settlementRecords.saveAndFlush(futureSettlement);
        assertThatThrownBy(() -> refunds.refund(payment.paymentId(), "retry", 2_500))
                .isInstanceOfSatisfying(CustomException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo(ErrorCode.INSUFFICIENT_BALANCE));
        assertThat(refundRecords.findByPaymentId(payment.paymentId())).isEmpty();
        assertThat(balance(payment.buyerId())).isEqualTo(990_000);
        var funded = accounts.findById(virtual).orElseThrow();
        funded.deposit(3_000L);
        accounts.saveAndFlush(funded);
        refunds.refund(payment.paymentId(), "retry", 2_500);
        assertThat(refundRecords.findByPaymentId(payment.paymentId())).hasSize(1);
        assertThat(balance(virtual)).isEqualTo(600);
    }

    private ErrorCode attempt(Fixture payment, String key, CyclicBarrier start) throws Exception {
        start.await(10, TimeUnit.SECONDS);
        try {
            refunds.refund(payment.paymentId(), key, 6_000);
            return null;
        } catch (CustomException error) {
            return error.getErrorCode();
        }
    }

    private Fixture createPayment(long gross, long virtual, long merchant) {
        return createPayment(gross, virtual, merchant, LocalDate.now());
    }

    private Fixture createPayment(long gross, long virtual, long merchant, LocalDate dueDate) {
        long buyer = account(1_000_000 - gross);
        PaymentTransaction payment = new PaymentTransaction(buyer, merchant, virtual, gross);
        payment.markPendingSettlement();
        long id = payments.saveAndFlush(payment).getId();
        var settlement = settlements.createSettlementRecord(id, virtual, merchant, gross);
        ReflectionTestUtils.setField(settlement, "expectedSettlementDate", dueDate);
        settlementRecords.saveAndFlush(settlement);
        return new Fixture(buyer, id, settlement.getId());
    }

    private long account(long balance) {
        return accounts.saveAndFlush(new Account(UUID.randomUUID().toString().substring(0, 20),
                "Partial refund synthetic", balance)).getId();
    }

    private long balance(long account) {
        return accounts.findById(account).orElseThrow().getBalance();
    }

    private BigDecimal totalBalance() {
        return db.queryForObject("select coalesce(sum(balance), 0) from accounts", BigDecimal.class);
    }

    private SettlementRecord settlement(Fixture fixture) {
        return settlementRecords.findById(fixture.settlementId()).orElseThrow();
    }

    private record Fixture(long buyerId, long paymentId, long settlementId) {}
}
