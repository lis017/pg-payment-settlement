package com.toss.cashback.correctness;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toss.cashback.domain.account.entity.Account;
import com.toss.cashback.domain.account.repository.AccountRepository;
import com.toss.cashback.domain.payment.audit.PaymentAuditEvent.Type;
import com.toss.cashback.domain.payment.audit.PaymentAuditService;
import com.toss.cashback.domain.payment.entity.PaymentStatus;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryApproval;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryAuditEvent;
import com.toss.cashback.domain.payment.recovery.repository.RecoveryApprovalRepository;
import com.toss.cashback.domain.payment.recovery.repository.RecoveryAuditEventRepository;
import com.toss.cashback.domain.payment.repository.PaymentTransactionRepository;
import com.toss.cashback.domain.payment.service.PaymentService;
import com.toss.cashback.domain.settlement.cancellation.PartialRefundService;
import com.toss.cashback.domain.settlement.service.PayoutReconciliation;
import com.toss.cashback.domain.settlement.service.SettlementService;
import com.toss.cashback.infrastructure.api.BankApproval;
import com.toss.cashback.infrastructure.api.ExternalBankService;
import com.toss.cashback.infrastructure.redis.RedissonLockService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:paymentAudit;MODE=MySQL;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PaymentAuditIntegrationTest {
    private static final String FIXTURE_PASSWORD = "disposable-audit-fixture";
    private static final String FIXTURE_HASH = new BCryptPasswordEncoder(4).encode(FIXTURE_PASSWORD);

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AccountRepository accounts;
    @Autowired PaymentTransactionRepository payments;
    @Autowired PaymentService paymentService;
    @Autowired SettlementService settlements;
    @Autowired PartialRefundService refunds;
    @Autowired RecoveryApprovalRepository approvals;
    @Autowired RecoveryAuditEventRepository recoveryAudit;
    @Autowired JdbcTemplate jdbc;
    @MockBean RedissonClient redis;
    @MockBean RedissonLockService locks;
    @MockBean ExternalBankService bank;
    @MockBean PayoutReconciliation payout;
    @SpyBean PaymentAuditService audit;

    @DynamicPropertySource
    static void configureOperators(DynamicPropertyRegistry properties) {
        properties.add("cashback.admin.require-https", () -> "false");
        operator(properties, 0, "reader", "RECOVERY_READ");
        operator(properties, 1, "operator", "RECOVERY_REQUEST");
    }

    private static void operator(DynamicPropertyRegistry properties, int index, String name, String authority) {
        String prefix = "cashback.admin.operators[" + index + "].";
        properties.add(prefix + "username", () -> name);
        properties.add(prefix + "password-hash", () -> FIXTURE_HASH);
        properties.add(prefix + "authorities[0]", () -> authority);
    }

    @BeforeEach
    void approveFixtureRequests() {
        when(bank.approve(anyString(), anyLong(), anyLong())).thenAnswer(call ->
                new BankApproval(call.getArgument(0), call.getArgument(1), call.getArgument(2)));
        when(payout.confirm(anyLong(), anyLong(), anyLong())).thenReturn(true);
        when(locks.executeWithMultiLock(anyList(), anyLong(), anyLong(), any())).thenAnswer(call ->
                ((Callable<?>) call.getArgument(3)).call());
    }

    @Test
    void committedPaymentPayoutRefundAndExistingAdminEventAreQueryable() throws Exception {
        long buyer = account(100_000);
        long merchant = account(0);
        String paymentKey = UUID.randomUUID().toString();
        String payload = json.writeValueAsString(Map.of("idempotencyKey", paymentKey,
                "fromAccountId", buyer, "toAccountId", merchant, "amount", 10_000));

        long id = pay(payload);
        assertThat(pay(payload)).isEqualTo(id);
        refunds.refund(id, "fixture-refund", 1_000);
        refunds.refund(id, "fixture-refund", 1_000);
        jdbc.update("update settlement_records set expected_settlement_date=? where payment_transaction_id=?",
                LocalDate.now(), id);
        settlements.processAllPendingSettlements();
        settlements.processAllPendingSettlements();
        assertThat(payments.findById(id).orElseThrow().getStatus()).isEqualTo(PaymentStatus.SUCCESS);

        var approval = approvals.save(RecoveryApproval.request(id, "fixture-operator",
                RecoveryApproval.Reason.POST_PROCESS_FAILURE));
        recoveryAudit.save(RecoveryAuditEvent.record(approval, RecoveryAuditEvent.Type.REQUESTED,
                "fixture-operator", PaymentStatus.SUCCESS, PaymentStatus.SUCCESS, null));
        String endpoint = "/api/v1/admin/payments/" + id + "/audit";

        mvc.perform(get(endpoint)).andExpect(status().isUnauthorized());
        mvc.perform(get(endpoint).header("Authorization", basic("operator"))).andExpect(status().isForbidden());
        var response = mvc.perform(get(endpoint).header("Authorization", basic("reader")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transactionEvents.length()").value(4))
                .andExpect(jsonPath("$.transactionEvents[0].type").value("TRANSFER_COMMITTED"))
                .andExpect(jsonPath("$.transactionEvents[1].type").value("SETTLEMENT_READY"))
                .andExpect(jsonPath("$.transactionEvents[2].type").value("REFUND_COMMITTED"))
                .andExpect(jsonPath("$.transactionEvents[3].type").value("PAYOUT_COMMITTED"))
                .andExpect(jsonPath("$.transactionEvents[0].actor").value("SYSTEM"))
                .andExpect(jsonPath("$.adminEvents[0].actor").value("fixture-operator"))
                .andReturn().getResponse().getContentAsString();
        assertThat(response).doesNotContain(paymentKey, "fixture-refund");
        var document = json.readTree(response);
        mvc.perform(get(endpoint).header("Authorization", basic("reader"))
                        .param("afterTransactionId", document.at("/transactionEvents/0/id").asText())
                        .param("afterAdminId", document.at("/adminEvents/0/id").asText()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transactionEvents.length()").value(3))
                .andExpect(jsonPath("$.adminEvents.length()").value(0));
        mvc.perform(get(endpoint).header("Authorization", basic("reader")).param("afterAdminId", "-1"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void auditFailureRollsBackTransferAndRetryRecordsOneSuccess() {
        long buyer = account(100_000);
        long merchant = account(0);
        long escrow = account(0);
        String bankReference = UUID.randomUUID().toString();
        PaymentAuditService target = AopTestUtils.getUltimateTargetObject(audit);
        doThrow(new IllegalStateException("fixture audit failure")).doCallRealMethod()
                .when(target).record(anyLong(), eq(Type.TRANSFER_COMMITTED), anyLong(), isNull(), eq(PaymentStatus.PENDING));

        assertThatThrownBy(() -> paymentService.executeTransfer(buyer, merchant, escrow, 10_000L, bankReference))
                .isInstanceOf(IllegalStateException.class);
        assertThat(accounts.findById(buyer).orElseThrow().getBalance()).isEqualTo(100_000);
        assertThat(accounts.findById(escrow).orElseThrow().getBalance()).isZero();
        assertThat(payments.findByBankReference(bankReference)).isEmpty();

        long id = paymentService.executeTransfer(buyer, merchant, escrow, 10_000L, bankReference);
        assertThat(paymentService.executeTransfer(buyer, merchant, escrow, 10_000L, bankReference)).isEqualTo(id);
        assertThat(audit.history(id, 0, 0).transactionEvents()).hasSize(1);
        assertThat(accounts.findById(buyer).orElseThrow().getBalance()).isEqualTo(90_000);
        assertThat(accounts.findById(escrow).orElseThrow().getBalance()).isEqualTo(10_000);
    }

    private long pay(String payload) throws Exception {
        String response = mvc.perform(post("/api/v1/payments").contentType(MediaType.APPLICATION_JSON).content(payload))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(response).get("transactionId").asLong();
    }

    private long account(long amount) {
        return accounts.save(Account.builder().accountNumber(UUID.randomUUID().toString())
                .ownerName("fixture").balance(amount).build()).getId();
    }

    private String basic(String operator) {
        return "Basic " + Base64.getEncoder().encodeToString((operator + ":" + FIXTURE_PASSWORD)
                .getBytes(StandardCharsets.UTF_8));
    }
}
