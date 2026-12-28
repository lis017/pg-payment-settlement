package com.toss.cashback.correctness;

import com.fasterxml.jackson.databind.JsonNode;
import com.toss.cashback.CashbackSystemApplication;
import com.toss.cashback.domain.account.repository.AccountRepository;
import com.toss.cashback.domain.payment.recovery.service.PaymentCrashRecoveryService;
import com.toss.cashback.domain.settlement.repository.MerchantSettlementPolicyRepository;
import com.toss.cashback.domain.settlement.scheduler.SettlementScheduler;
import com.toss.cashback.global.error.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static com.toss.cashback.correctness.FinancialScenarioFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        classes = {CashbackSystemApplication.class, BankFaultConfiguration.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "server.address=127.0.0.1",
                "server.tomcat.threads.max=32",
                "lock.account.wait-seconds=20",
                "cashback.recovery.stale-age=PT0S",
                "logging.level.com.toss.cashback=WARN",
                "logging.level.org.springframework.boot.autoconfigure.security=ERROR"
        }
)
@EnabledIfEnvironmentVariable(named = "PG_FINANCE_CORRECTNESS", matches = "true")
class FinancialCorrectnessIntegrationTest {

    private static final String PAYMENTS = "/api/v1/payments";
    private static final int UNIQUE_PURCHASES = 128;
    private static final int REPEATED_PURCHASES = 16;
    private static final int REPEATS_PER_KEY = 6;
    private static final int PARALLEL_REQUESTS = 24;

    @Autowired private TestRestTemplate http;
    @Autowired private JdbcTemplate db;
    @Autowired private AccountRepository accounts;
    @Autowired private MerchantSettlementPolicyRepository policies;
    @Autowired private SettlementScheduler settlementScheduler;
    @Autowired private PaymentCrashRecoveryService recovery;
    @Autowired private BankFaults bankFaults;

    // The test invokes the real scheduled entry points after each invariant is observed.
    @MockBean private TaskScheduler taskScheduler;

    @DynamicPropertySource
    static void infra(DynamicPropertyRegistry properties) {
        int mysqlPort = port("PG_FINANCE_MYSQL_PORT");
        int redisPort = port("PG_FINANCE_REDIS_PORT");
        properties.add("spring.datasource.url", () -> "jdbc:mysql://127.0.0.1:" + mysqlPort
                + "/pg_correctness?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Seoul");
        properties.add("spring.datasource.username", () -> "pg_correctness");
        properties.add("spring.datasource.password", () -> required("PG_FINANCE_MYSQL_PASSWORD"));
        properties.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
        properties.add("redis.host", () -> "127.0.0.1");
        properties.add("redis.port", () -> redisPort);
    }

    @Test
    void httpPaymentAndPayoutPreserveTheBalanceOfAllAccounts() {
        var fixture = new FinancialScenarioFixtures(accounts, policies);
        long virtual = accounts.findByAccountNumber("TOSS-VIRTUAL-001").orElseThrow().getId();
        long openingVirtual = balance(virtual);
        long unrelated = fixture.buyer();
        Purchase purchase = fixture.purchase(fixture.buyer(), fixture.merchant(true), 0);
        BigDecimal openingTotal = totalBalance();

        long transactionId = assertSuccess(purchase, send(purchase));
        assertHeld(purchase, transactionId, virtual);
        assertThat(totalBalance()).isEqualByComparingTo(openingTotal);
        assertThat(assertSuccess(purchase, send(purchase))).isEqualTo(transactionId);
        assertThat(totalBalance()).isEqualByComparingTo(openingTotal);

        settlementScheduler.runDailySettlement();
        assertAfterSettlement(Map.of(purchase, transactionId), virtual);
        assertThat(balance(purchase.buyer())).isEqualTo(OPENING_BALANCE - purchase.amounts().gross());
        assertThat(balance(purchase.merchant().accountId())).isEqualTo(purchase.amounts().net());
        assertThat(balance(virtual)).isEqualTo(openingVirtual + purchase.amounts().fee() + purchase.amounts().vat());
        assertThat(balance(unrelated)).isEqualTo(OPENING_BALANCE);
        assertThat(totalBalance()).isEqualByComparingTo(openingTotal);
        System.out.printf("FUNDS_CONSERVATION payment=1 payout=1 duplicate=1 totalDeltaWon=%s fee=%d vat=%d%n",
                totalBalance().subtract(openingTotal).toPlainString(), purchase.amounts().fee(), purchase.amounts().vat());
    }

    @Test
    void paymentAndPayoutOverflowRollBackAndRecoverWithOneApprovalEach() {
        var fixture = new FinancialScenarioFixtures(accounts, policies);
        long virtual = accounts.findByAccountNumber("TOSS-VIRTUAL-001").orElseThrow().getId();
        Purchase purchase = fixture.purchase(fixture.buyer(), fixture.merchant(true), 0);
        long merchant = purchase.merchant().accountId();
        long openingVirtual = balance(virtual);
        try {
            setBalance(virtual, Long.MAX_VALUE);
            BigDecimal totalBeforeFailure = totalBalance();
            assertError(send(purchase), ErrorCode.INTERNAL_SERVER_ERROR);
            assertThat(balance(purchase.buyer())).isEqualTo(OPENING_BALANCE);
            assertThat(balance(virtual)).isEqualTo(Long.MAX_VALUE);
            assertThat(txCount(purchase.buyer())).isZero();
            assertThat(keyState(purchase)).isEqualTo("PROCESSING");
            assertApproval(bankReference(purchase), purchase.buyer(), purchase.amounts().gross());
            assertThat(totalBalance()).isEqualByComparingTo(totalBeforeFailure);
        } finally {
            setBalance(virtual, openingVirtual);
        }

        BigDecimal openingTotal = totalBalance();
        recovery.recoverStalePayments();
        long transactionId = assertSuccess(purchase, send(purchase));
        assertHeld(purchase, transactionId, virtual);
        long settlementId = assertSettlement(purchase, transactionId, virtual, false);
        assertThat(approvalCount(purchase.buyer())).isEqualTo(1);
        assertThat(totalBalance()).isEqualByComparingTo(openingTotal);

        try {
            setBalance(merchant, Long.MAX_VALUE);
            BigDecimal totalBeforeFailure = totalBalance();
            settlementScheduler.runDailySettlement();
            assertHeld(purchase, transactionId, virtual);
            assertThat(balance(merchant)).isEqualTo(Long.MAX_VALUE);
            assertThat(balance(virtual)).isEqualTo(openingVirtual + purchase.amounts().gross());
            assertThat(totalBalance()).isEqualByComparingTo(totalBeforeFailure);
            assertApproval("settlement:" + settlementId, merchant, purchase.amounts().net());
        } finally {
            setBalance(merchant, 0);
        }

        settlementScheduler.runDailySettlement();
        assertAfterSettlement(Map.of(purchase, transactionId), virtual);
        assertThat(balance(merchant)).isEqualTo(purchase.amounts().net());
        assertThat(approvalCount(merchant)).isEqualTo(1);
        assertThat(totalBalance()).isEqualByComparingTo(openingTotal);
    }

    @Test
    void moneyAndLedgersAgreeAfterMixedHttpPaymentsRecoveryAndSettlement() throws Exception {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5_000);
        factory.setReadTimeout(30_000);
        http.getRestTemplate().setRequestFactory(factory);

        var fixture = new FinancialScenarioFixtures(accounts, policies);
        long virtual = accounts.findByAccountNumber("TOSS-VIRTUAL-001").orElseThrow().getId();
        long openingVirtual = balance(virtual);
        Merchant dueMerchant = fixture.merchant(true);
        Merchant futureMerchant = fixture.merchant(false);

        // A serial, known-good payment must pass before interpreting parallel results.
        Purchase normal = fixture.purchase(fixture.buyer(), dueMerchant, 0);
        long normalTransaction = assertSuccess(normal, send(normal));
        assertThat(assertSuccess(normal, send(normal))).isEqualTo(normalTransaction);
        assertHeld(normal, normalTransaction, virtual);
        assertThat(balance(normal.buyer())).isEqualTo(OPENING_BALANCE - normal.amounts().gross());
        assertThat(balance(virtual)).isEqualTo(openingVirtual + normal.amounts().gross());
        assertThat(balance(dueMerchant.accountId())).isZero();

        List<Long> buyers = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            buyers.add(fixture.buyer());
        }
        List<Purchase> expected = new ArrayList<>();
        List<Callable<Attempt>> mixedWork = new ArrayList<>();
        List<Callable<Attempt>> openingDuplicateWave = new ArrayList<>();
        for (int i = 0; i < UNIQUE_PURCHASES + REPEATED_PURCHASES; i++) {
            Merchant merchant = i % 2 == 0 ? dueMerchant : futureMerchant;
            Purchase purchase = fixture.purchase(buyers.get(i % buyers.size()), merchant, i);
            expected.add(purchase);
            int repetitions = i < UNIQUE_PURCHASES ? 1 : REPEATS_PER_KEY;
            for (int attempt = 0; attempt < repetitions; attempt++) {
                List<Callable<Attempt>> batch = i == UNIQUE_PURCHASES ? openingDuplicateWave : mixedWork;
                batch.add(() -> new Attempt(purchase, send(purchase)));
            }
        }

        Purchase declined = fixture.purchase(fixture.buyer(), dueMerchant, 1);
        Purchase timedOut = fixture.purchase(fixture.buyer(), dueMerchant, 4);
        bankFaults.inject(declined.buyer(), BankFaults.Fault.CONFIRMED_DECLINE);
        bankFaults.inject(timedOut.buyer(), BankFaults.Fault.RESPONSE_TIMEOUT_AFTER_COMMIT);
        mixedWork.add(() -> new Attempt(declined, send(declined)));
        mixedWork.add(() -> new Attempt(timedOut, send(timedOut)));
        Collections.shuffle(mixedWork, new Random(8_170));
        List<Callable<Attempt>> work = new ArrayList<>(openingDuplicateWave);
        work.addAll(mixedWork);

        BigDecimal openingTotal = totalBalance();
        Map<Purchase, List<Attempt>> result = runConcurrent(work).stream()
                .collect(Collectors.groupingBy(Attempt::purchase));
        assertThat(result).hasSize(UNIQUE_PURCHASES + REPEATED_PURCHASES + 2);
        assertThat(totalBalance()).isEqualByComparingTo(openingTotal);

        Map<Purchase, Long> completed = new LinkedHashMap<>();
        completed.put(normal, normalTransaction);
        int inFlightDuplicates = 0;
        for (Purchase purchase : expected) {
            List<Long> successfulIds = new ArrayList<>();
            for (Attempt attempt : result.get(purchase)) {
                JsonNode body = attempt.response().getBody();
                if (body != null && body.hasNonNull("transactionId")) {
                    successfulIds.add(assertSuccess(purchase, attempt.response()));
                } else {
                    assertError(attempt.response(), ErrorCode.DUPLICATE_PAYMENT_REQUEST);
                    inFlightDuplicates++;
                }
            }
            assertThat(successfulIds).as("HTTP receipt for logical payment %s", purchase.key()).isNotEmpty();
            long transactionId = successfulIds.get(0);
            assertThat(successfulIds).containsOnly(transactionId);
            completed.put(purchase, transactionId);
        }
        assertThat(completed.size()).isEqualTo(1 + UNIQUE_PURCHASES + REPEATED_PURCHASES);

        assertError(result.get(declined).get(0).response(), ErrorCode.EXTERNAL_BANK_REJECTED);
        assertRejectedWithoutEffects(declined);
        assertError(result.get(timedOut).get(0).response(), ErrorCode.EXTERNAL_BANK_TIMEOUT);
        assertThat(balance(timedOut.buyer())).isEqualTo(OPENING_BALANCE);
        assertThat(txCount(timedOut.buyer())).isZero();
        assertThat(keyState(timedOut)).isEqualTo("PROCESSING");
        String ambiguousReference = bankReference(timedOut);
        assertApproval(ambiguousReference, timedOut.buyer(), timedOut.amounts().gross());

        recovery.recoverStalePayments();
        assertThat(keyState(timedOut)).isEqualTo("COMPLETED");
        long recoveredTransaction = assertSuccess(timedOut, send(timedOut));
        assertThat(bankReference(timedOut)).isEqualTo(ambiguousReference);
        assertThat(totalBalance()).isEqualByComparingTo(openingTotal);
        completed.put(timedOut, recoveredTransaction);
        assertThat(completed.values()).doesNotHaveDuplicates();
        for (var entry : completed.entrySet()) {
            assertHeld(entry.getKey(), entry.getValue(), virtual);
        }

        long gross = completed.keySet().stream().mapToLong(p -> p.amounts().gross()).sum();
        long eligibleNet = completed.keySet().stream().filter(p -> p.merchant().dueToday())
                .mapToLong(p -> p.amounts().net()).sum();
        long fee = completed.keySet().stream().mapToLong(p -> p.amounts().fee()).sum();
        long vat = completed.keySet().stream().mapToLong(p -> p.amounts().vat()).sum();
        assertBalances(completed, virtual, openingVirtual + gross, dueMerchant, futureMerchant, 0);

        settlementScheduler.runDailySettlement();
        assertAfterSettlement(completed, virtual);
        assertBalances(completed, virtual, openingVirtual + gross - eligibleNet,
                dueMerchant, futureMerchant, eligibleNet);
        assertRejectedWithoutEffects(declined);

        long eligibleCount = completed.keySet().stream().filter(p -> p.merchant().dueToday()).count();
        assertThat(approvalCount(dueMerchant.accountId())).isEqualTo(eligibleCount);
        assertThat(approvalCount(futureMerchant.accountId())).isZero();
        assertThat(number("select count(*) from settlement_records where merchant_account_id in (?,?)",
                dueMerchant.accountId(), futureMerchant.accountId())).isEqualTo(completed.size());

        settlementScheduler.runDailySettlement();
        assertAfterSettlement(completed, virtual);
        assertBalances(completed, virtual, openingVirtual + gross - eligibleNet,
                dueMerchant, futureMerchant, eligibleNet);
        assertThat(approvalCount(dueMerchant.accountId())).isEqualTo(eligibleCount);
        assertThat(approvalCount(futureMerchant.accountId())).isZero();
        assertThat(totalBalance()).isEqualByComparingTo(openingTotal);

        System.out.printf("FINANCE_CORRECTNESS mixedRequests=%d finished=%d unissued=0 transportFailures=0 "
                        + "additionalPosts=3 parallelism=%d logicalCompleted=%d declaredInFlightDuplicates=%d "
                        + "declined=1 recoveredTimeout=1 unresolved=0 paymentApprovals=%d payoutApprovals=%d "
                        + "payouts=%d futureSettlements=%d gross=%d fee=%d vat=%d merchantNet=%d "
                        + "virtualBalanceDelta=%d replayPayouts=0 totalDeltaWon=%s%n",
                work.size(), result.values().stream().mapToInt(List::size).sum(), PARALLEL_REQUESTS,
                completed.size(), inFlightDuplicates, completed.size(), eligibleCount, eligibleCount,
                completed.size() - eligibleCount, gross, fee, vat, eligibleNet, gross - eligibleNet,
                totalBalance().subtract(openingTotal).toPlainString());
    }

    private List<Attempt> runConcurrent(List<Callable<Attempt>> work) throws Exception {
        var executor = Executors.newFixedThreadPool(PARALLEL_REQUESTS);
        var started = new AtomicInteger();
        List<Callable<Attempt>> countedWork = work.stream().<Callable<Attempt>>map(request -> () -> {
            started.incrementAndGet();
            return request.call();
        }).toList();
        try {
            var futures = executor.invokeAll(countedWork, 90, TimeUnit.SECONDS);
            List<Attempt> results = new ArrayList<>();
            int cancelled = 0;
            int failed = 0;
            Throwable firstFailure = null;
            for (var future : futures) {
                if (future.isCancelled()) {
                    cancelled++;
                    continue;
                }
                try {
                    results.add(future.get());
                } catch (java.util.concurrent.ExecutionException failure) {
                    failed++;
                    if (firstFailure == null) {
                        firstFailure = failure.getCause();
                    }
                }
            }
            if (cancelled != 0 || failed != 0) {
                int unissued = work.size() - started.get();
                throw new AssertionError("planned=" + work.size() + ", completed=" + results.size()
                        + ", unissued=" + unissued + ", timed out after start=" + (cancelled - unissued)
                        + ", transport failures=" + failed, firstFailure);
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private void assertHeld(Purchase purchase, long transactionId, long virtual) {
        assertTransaction(purchase, transactionId, virtual, "PENDING_SETTLEMENT");
        assertSettlement(purchase, transactionId, virtual, false);
    }

    private void assertAfterSettlement(Map<Purchase, Long> completed, long virtual) {
        completed.forEach((purchase, transactionId) -> {
            boolean paid = purchase.merchant().dueToday();
            assertTransaction(purchase, transactionId, virtual, paid ? "SUCCESS" : "PENDING_SETTLEMENT");
            long settlementId = assertSettlement(purchase, transactionId, virtual, paid);
            String payoutReference = "settlement:" + settlementId;
            if (paid) {
                assertApproval(payoutReference, purchase.merchant().accountId(), purchase.amounts().net());
            } else {
                assertThat(number("select count(*) from bank_approvals where reference = ?", payoutReference)).isZero();
            }
        });
    }

    private void assertTransaction(Purchase purchase, long transactionId, long virtual, String expectedState) {
        Map<String, Object> tx = db.queryForMap("select * from payment_transactions where id = ?", transactionId);
        assertThat(tx).containsEntry("from_account_id", purchase.buyer())
                .containsEntry("to_account_id", purchase.merchant().accountId())
                .containsEntry("virtual_account_id", virtual)
                .containsEntry("amount", purchase.amounts().gross())
                .containsEntry("status", expectedState);
        Map<String, Object> key = db.queryForMap(
                "select status, transaction_id, bank_reference from payment_idempotency where idempotency_key = ?",
                purchase.key());
        String reference = (String) key.get("bank_reference");
        assertThat(key).containsEntry("status", "COMPLETED").containsEntry("transaction_id", transactionId);
        assertThat(tx).containsEntry("bank_reference", reference);
        assertApproval(reference, purchase.buyer(), purchase.amounts().gross());
    }

    private long assertSettlement(Purchase purchase, long transactionId, long virtual, boolean paid) {
        var settlement = db.queryForMap("select * from settlement_records where payment_transaction_id = ?", transactionId);
        var amounts = purchase.amounts();
        assertThat(settlement).containsEntry("merchant_account_id", purchase.merchant().accountId())
                .containsEntry("virtual_account_id", virtual)
                .containsEntry("gross_amount", amounts.gross())
                .containsEntry("fee_amount", amounts.fee())
                .containsEntry("vat_amount", amounts.vat())
                .containsEntry("net_amount", amounts.net())
                .containsEntry("policy_vat_included", purchase.merchant().vatIncluded())
                .containsEntry("status", paid ? "SETTLED" : "PENDING");
        assertThat((BigDecimal) settlement.get("policy_fee_rate")).isEqualByComparingTo(purchase.merchant().feeRate());
        Object createdAt = settlement.get("created_at");
        LocalDate creationDate = createdAt instanceof java.time.LocalDateTime time
                ? time.toLocalDate() : ((java.sql.Timestamp) createdAt).toLocalDateTime().toLocalDate();
        assertThat(((Date) settlement.get("expected_settlement_date")).toLocalDate())
                .isEqualTo(creationDate.plusDays(purchase.merchant().cycleDays()));
        if (paid) {
            assertThat(settlement.get("settled_at")).isNotNull();
        } else {
            assertThat(settlement.get("settled_at")).isNull();
        }
        return ((Number) settlement.get("id")).longValue();
    }

    private void assertBalances(Map<Purchase, Long> completed, long virtual, long expectedVirtual,
                                Merchant dueMerchant, Merchant futureMerchant, long paid) {
        var byBuyer = completed.keySet().stream().collect(Collectors.groupingBy(Purchase::buyer));
        byBuyer.forEach((buyer, purchases) -> {
            long gross = purchases.stream().mapToLong(p -> p.amounts().gross()).sum();
            assertThat(balance(buyer)).isEqualTo(OPENING_BALANCE - gross);
            assertThat(txCount(buyer)).isEqualTo(purchases.size());
            assertThat(approvalCount(buyer)).isEqualTo(purchases.size());
            assertThat(number("select count(*) from payment_idempotency where request_from_account_id = ? "
                    + "and status <> 'COMPLETED'", buyer)).isZero();
        });
        assertThat(balance(virtual)).isEqualTo(expectedVirtual);
        assertThat(balance(dueMerchant.accountId())).isEqualTo(paid);
        assertThat(balance(futureMerchant.accountId())).isZero();
    }

    private void assertRejectedWithoutEffects(Purchase declined) {
        assertThat(txCount(declined.buyer())).isZero();
        assertThat(approvalCount(declined.buyer())).isZero();
        assertThat(balance(declined.buyer())).isEqualTo(OPENING_BALANCE);
        assertThat(number("select count(*) from payment_idempotency where idempotency_key = ? "
                + "and status in ('COMPLETED', 'PROCESSING')", declined.key())).isZero();
    }

    private void assertApproval(String reference, long account, long amount) {
        assertThat(reference).isNotBlank();
        assertThat(db.queryForMap("select account_id, amount from bank_approvals where reference = ?", reference))
                .containsEntry("account_id", account).containsEntry("amount", amount);
    }

    private long txCount(long buyer) {
        return number("select count(*) from payment_transactions where from_account_id = ?", buyer);
    }

    private long approvalCount(long account) {
        return number("select count(*) from bank_approvals where account_id = ?", account);
    }

    private long balance(long account) {
        return number("select balance from accounts where id = ?", account);
    }

    private void setBalance(long account, long balance) {
        db.update("update accounts set balance = ? where id = ?", balance, account);
    }

    private BigDecimal totalBalance() {
        return db.queryForObject("select coalesce(sum(balance), 0) from accounts", BigDecimal.class);
    }

    private String keyState(Purchase purchase) {
        return db.queryForObject("select status from payment_idempotency where idempotency_key = ?",
                String.class, purchase.key());
    }

    private String bankReference(Purchase purchase) {
        return db.queryForObject("select bank_reference from payment_idempotency where idempotency_key = ?",
                String.class, purchase.key());
    }

    private long number(String sql, Object... arguments) {
        return db.queryForObject(sql, Long.class, arguments);
    }

    private ResponseEntity<JsonNode> send(Purchase purchase) {
        return http.postForEntity(PAYMENTS, purchase.request(), JsonNode.class);
    }

    private static long assertSuccess(Purchase purchase, ResponseEntity<JsonNode> response) {
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        JsonNode body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.path("status").asText()).isEqualTo("SUCCESS");
        assertThat(body.path("amount").asLong()).isEqualTo(purchase.amounts().gross());
        long id = body.path("transactionId").asLong();
        assertThat(id).isPositive();
        return id;
    }

    private static void assertError(ResponseEntity<JsonNode> response, ErrorCode errorCode) {
        assertThat(response.getStatusCode().value()).isEqualTo(errorCode.getHttpStatus().value());
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().path("code").asText()).isEqualTo(errorCode.getCode());
    }

    private static int port(String name) {
        int value = Integer.parseInt(required(name));
        if (value < 1024 || value > 65_535) {
            throw new IllegalArgumentException(name + " must be a dedicated loopback port");
        }
        return value;
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required for isolated correctness tests");
        }
        return value;
    }

    private record Attempt(Purchase purchase, ResponseEntity<JsonNode> response) {}
}
