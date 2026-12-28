package com.toss.cashback.correctness;

import com.fasterxml.jackson.databind.JsonNode;
import com.toss.cashback.domain.account.entity.Account;
import com.toss.cashback.domain.account.repository.AccountRepository;
import com.toss.cashback.domain.payment.dto.request.PaymentRequest;
import com.toss.cashback.domain.payment.entity.PaymentIdempotency;
import com.toss.cashback.domain.payment.entity.PaymentStatus;
import com.toss.cashback.domain.payment.repository.PaymentIdempotencyRepository;
import com.toss.cashback.domain.payment.service.PaymentFacade;
import org.springframework.test.util.ReflectionTestUtils;
import com.toss.cashback.domain.payment.entity.PaymentTransaction;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryResult;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryTriggerType;
import com.toss.cashback.domain.payment.recovery.repository.RecoveryAttemptRepository;
import com.toss.cashback.domain.payment.repository.PaymentTransactionRepository;
import com.toss.cashback.domain.payment.scheduler.PostProcessRecoveryScheduler;
import com.toss.cashback.domain.payment.service.PaymentService;
import com.toss.cashback.domain.settlement.repository.SettlementRepository;
import com.toss.cashback.domain.settlement.service.SettlementService;
import com.toss.cashback.infrastructure.api.ExternalBankService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.Mockito.doAnswer;

@EnabledIfEnvironmentVariable(named = "PG_RECOVERY_RACE_TEST", matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:mysql://127.0.0.1:${PG_RECOVERY_RACE_MYSQL_PORT:13383}/pg_recovery_race?useSSL=false&allowPublicKeyRetrieval=true",
        "spring.datasource.username=root",
        "spring.datasource.password=${PG_RECOVERY_RACE_MYSQL_PASSWORD}",
        "spring.jpa.hibernate.ddl-auto=update",
        "cashback.admin.require-https=false",
        "server.address=127.0.0.1",
        "redis.host=127.0.0.1",
        "redis.port=${PG_RECOVERY_RACE_REDIS_PORT:16383}",
        "lock.account.wait-seconds=15",
        "lock.account.lease-seconds=2"
})
class RecoveryConcurrencyIntegrationTest {

    private static final String ADMIN = "/api/v1/admin";
    private static final String FIXTURE_PASSWORD = "disposable-recovery-race";
    private static final long GROSS = 10_000L;

    @DynamicPropertySource
    static void configureOperators(DynamicPropertyRegistry properties) {
        String hash = new BCryptPasswordEncoder(4).encode(FIXTURE_PASSWORD);
        properties.add("cashback.admin.operators[0].username", () -> "race-requester");
        properties.add("cashback.admin.operators[0].password-hash", () -> hash);
        properties.add("cashback.admin.operators[0].authorities[0]", () -> "RECOVERY_REQUEST");
        properties.add("cashback.admin.operators[1].username", () -> "race-approver");
        properties.add("cashback.admin.operators[1].password-hash", () -> hash);
        properties.add("cashback.admin.operators[1].authorities[0]", () -> "RECOVERY_APPROVE");
        properties.add("cashback.admin.operators[1].authorities[1]", () -> "RECOVERY_READ");
    }

    @Autowired private PostProcessRecoveryScheduler scheduler;
    @Autowired private PaymentIdempotencyRepository idempotencies;
    @Autowired private PaymentFacade paymentFacade;
    @Autowired private TestRestTemplate http;
    @Autowired private PaymentService paymentService;
    @Autowired private ExternalBankService bank;
    @PersistenceContext private EntityManager entityManager;
    @SpyBean private AccountRepository accounts;
    @Autowired private PaymentTransactionRepository payments;
    @Autowired private RecoveryAttemptRepository attempts;
    @Autowired private SettlementRepository settlements;
    @SpyBean private SettlementService settlementService;

    @Test
    void automaticAndManualRecoveryCommitOneTransition() throws Exception {
        Fixture fixture = failedPayment();
        String approval = requestApproval(fixture.transactionId());
        var approver = http.withBasicAuth("race-approver", FIXTURE_PASSWORD);
        var approve = new HttpEntity<Void>(csrfHeaders(approver));

        CountDownLatch firstInsideSettlement = new CountDownLatch(1);
        CountDownLatch secondInsideSettlement = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger creations = new AtomicInteger();
        doAnswer(invocation -> {
            if (creations.incrementAndGet() == 1) {
                firstInsideSettlement.countDown();
                assertThat(releaseFirst.await(10, TimeUnit.SECONDS)).isTrue();
            } else {
                secondInsideSettlement.countDown();
            }
            return invocation.callRealMethod();
        }).when(settlementService).createSettlementRecord(
                fixture.transactionId(), fixture.virtualId(), fixture.merchantId(), GROSS);

        var workers = Executors.newFixedThreadPool(2);
        try {
            var automatic = workers.submit(scheduler::recoverPostProcessFailed);
            assertThat(firstInsideSettlement.await(10, TimeUnit.SECONDS)).isTrue();
            var manual = workers.submit(() -> approver.postForEntity(
                    approval + "/approve", approve, JsonNode.class));
            try {
                // Give the manual approver time to reach the held payment lock.
                secondInsideSettlement.await(2, TimeUnit.SECONDS);
            } finally {
                releaseFirst.countDown();
            }
            automatic.get(15, TimeUnit.SECONDS);
            var response = manual.get(15, TimeUnit.SECONDS);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody().get("state").asText()).isEqualTo("FINISHED");
        } finally {
            releaseFirst.countDown();
            workers.shutdownNow();
        }

        JsonNode audit = approver.getForObject(approval + "/audit", JsonNode.class);
        assertThat(audit.get(2).get("type").asText()).as("persisted audit %s", audit).isEqualTo("NO_CHANGE");
        var history = attempts.findByPaymentTransactionIdOrderByAttemptedAtDesc(fixture.transactionId());
        assertAll(
                () -> assertThat(creations.get()).as("entrances into settlement creation").isEqualTo(1),
                () -> assertThat(history).extracting(attempt -> attempt.getTriggerType())
                        .containsExactlyInAnyOrder(RecoveryTriggerType.AUTO, RecoveryTriggerType.MANUAL),
                () -> assertThat(history).extracting(attempt -> attempt.getResult())
                        .containsExactlyInAnyOrder(RecoveryResult.SUCCESS, RecoveryResult.SKIPPED),
                () -> assertRecoveredOnce(fixture));
    }

    @Test
    void rollbackAfterSettlementInsertLeavesOneRecoverablePayment() {
        Fixture fixture = failedPayment();
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            Object settlement = invocation.callRealMethod();
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("Synthetic failure after settlement insert");
            }
            return settlement;
        }).when(settlementService).createSettlementRecord(
                fixture.transactionId(), fixture.virtualId(), fixture.merchantId(), GROSS);

        String approval = requestApproval(fixture.transactionId());
        var approver = http.withBasicAuth("race-approver", FIXTURE_PASSWORD);
        var approve = new HttpEntity<Void>(csrfHeaders(approver));
        var manual = approver.postForEntity(approval + "/approve", approve, JsonNode.class);

        assertAll(
                () -> assertThat(manual.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR),
                () -> assertThat(settlements.findByPaymentTransactionId(fixture.transactionId())).isEmpty(),
                () -> assertThat(payments.findById(fixture.transactionId()).orElseThrow().getStatus())
                        .isEqualTo(PaymentStatus.POST_PROCESS_FAILED),
                () -> assertThat(attempts.findByPaymentTransactionIdOrderByAttemptedAtDesc(fixture.transactionId()))
                        .extracting(attempt -> attempt.getResult())
                        .containsExactly(RecoveryResult.FAILED));

        scheduler.recoverPostProcessFailed();

        assertRecoveredOnce(fixture);
        assertThat(attempts.findByPaymentTransactionIdOrderByAttemptedAtDesc(fixture.transactionId()))
                .extracting(attempt -> attempt.getResult())
                .containsExactlyInAnyOrder(RecoveryResult.FAILED, RecoveryResult.SUCCESS);
    }

    @Test
    void sameApprovalReturnsOneTransferAfterRedisLeaseExpires() throws Exception {
        long buyer = account(1_000_000L);
        long virtual = account(0L);
        long merchant = account(0L);
        String reference = "payment:" + UUID.randomUUID();
        bank.approve(reference, buyer, GROSS);

        var firstHasDatabaseLock = new CountDownLatch(1);
        var allowFirstToCommit = new CountDownLatch(1);
        var secondReachedDatabase = new CountDownLatch(1);
        var firstLockCalls = new AtomicInteger();
        var accountQueries = new JpaRepositoryFactory(entityManager).getRepository(AccountRepository.class);
        doAnswer(invocation -> {
            boolean first = firstLockCalls.incrementAndGet() == 1;
            if (!first) {
                secondReachedDatabase.countDown();
            }

            var lockedAccount = accountQueries.findByIdForUpdate(buyer);
            if (first) {
                firstHasDatabaseLock.countDown();
                assertThat(allowFirstToCommit.await(15, TimeUnit.SECONDS)).isTrue();
            }
            return lockedAccount;
        }).when(accounts).findByIdForUpdate(buyer);

        var workers = Executors.newFixedThreadPool(2);
        Long transactionId;
        try {
            var first = workers.submit(() -> paymentService.executeTransfer(buyer, merchant, virtual, GROSS, reference));
            assertThat(firstHasDatabaseLock.await(10, TimeUnit.SECONDS)).isTrue();
            var second = workers.submit(() -> paymentService.executeTransfer(buyer, merchant, virtual, GROSS, reference));
            try {
                assertThat(secondReachedDatabase.await(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                allowFirstToCommit.countDown();
            }
            transactionId = first.get(15, TimeUnit.SECONDS);
            assertThat(second.get(15, TimeUnit.SECONDS)).isEqualTo(transactionId);
        } finally {
            allowFirstToCommit.countDown();
            workers.shutdownNow();
        }

        assertAll(
                () -> assertThat(balance(buyer)).isEqualTo(990_000L),
                () -> assertThat(balance(virtual)).isEqualTo(GROSS),
                () -> assertThat(balance(merchant)).isZero(),
                () -> assertThat(payments.findByBankReference(reference).orElseThrow().getId()).isEqualTo(transactionId),
                () -> assertThat(payments.findByFromAccountIdOrderByCreatedAtDesc(buyer)).hasSize(1));
    }

    private String requestApproval(long transactionId) {
        var requester = http.withBasicAuth("race-requester", FIXTURE_PASSWORD);
        var request = new HttpEntity<>("{\"reason\":\"POST_PROCESS_FAILURE\"}", csrfHeaders(requester));
        var requested = requester.postForEntity(
                ADMIN + "/payments/{id}/recover", request, JsonNode.class, transactionId);
        assertThat(requested.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        return ADMIN + "/recoveries/approvals/" + requested.getBody().get("id").asLong();
    }

    private HttpHeaders csrfHeaders(TestRestTemplate operator) {
        var response = operator.getForEntity(ADMIN + "/csrf", JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode token = response.getBody();
        String cookie = response.getHeaders().getFirst(HttpHeaders.SET_COOKIE).split(";", 2)[0];
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set(HttpHeaders.COOKIE, cookie);
        headers.set(token.get("headerName").asText(), token.get("token").asText());
        return headers;
    }

    private void assertRecoveredOnce(Fixture fixture) {
        PaymentRequest request = new PaymentRequest();
        ReflectionTestUtils.setField(request, "idempotencyKey", fixture.key());
        ReflectionTestUtils.setField(request, "fromAccountId", fixture.buyerId());
        ReflectionTestUtils.setField(request, "toAccountId", fixture.merchantId());
        ReflectionTestUtils.setField(request, "amount", GROSS);
        var originalIntent = idempotencies.findByIdempotencyKeyAndExpiresAtAfter(
                fixture.key(), java.time.LocalDateTime.now()).orElseThrow();
        assertThat(originalIntent.isCompleted()).isTrue();
        assertThat(originalIntent.getTransactionId()).isEqualTo(fixture.transactionId());
        assertThat(paymentFacade.processPayment(request).getTransactionId()).isEqualTo(fixture.transactionId());
        assertThat(payments.findByFromAccountIdOrderByCreatedAtDesc(fixture.buyerId())).hasSize(1);
        assertAll(
                () -> assertThat(payments.findById(fixture.transactionId()).orElseThrow().getStatus())
                        .isEqualTo(PaymentStatus.PENDING_SETTLEMENT),
                () -> assertThat(settlements.findByPaymentTransactionId(fixture.transactionId())).hasSize(1),
                () -> assertThat(balance(fixture.buyerId())).isEqualTo(990_000L),
                () -> assertThat(balance(fixture.virtualId())).isEqualTo(GROSS),
                () -> assertThat(balance(fixture.merchantId())).isZero());
    }

    private Fixture failedPayment() {
        long buyer = account(990_000L);
        long virtual = account(GROSS);
        long merchant = account(0);
        String key = UUID.randomUUID().toString();
        var intent = idempotencies.saveAndFlush(PaymentIdempotency.createProcessing(key, buyer, merchant, GROSS));
        PaymentTransaction tx = new PaymentTransaction(buyer, merchant, virtual, GROSS, intent.getBankReference());
        tx.markPostProcessFailed("Synthetic failure after buyer transfer");
        long transactionId = payments.saveAndFlush(tx).getId();
        return new Fixture(buyer, virtual, merchant, transactionId, key);
    }

    private long account(long balance) {
        return accounts.saveAndFlush(new Account(UUID.randomUUID().toString().substring(0, 20),
                "Synthetic recovery fixture", balance)).getId();
    }

    private long balance(long accountId) {
        return accounts.findById(accountId).orElseThrow().getBalance();
    }

    private record Fixture(long buyerId, long virtualId, long merchantId, long transactionId, String key) {}
}
