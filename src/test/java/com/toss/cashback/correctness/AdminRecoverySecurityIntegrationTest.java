package com.toss.cashback.correctness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toss.cashback.domain.account.repository.AccountRepository;
import com.toss.cashback.domain.payment.entity.PaymentStatus;
import com.toss.cashback.domain.payment.entity.PaymentTransaction;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryAttempt;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryTriggerType;
import com.toss.cashback.domain.payment.recovery.repository.RecoveryAttemptRepository;
import com.toss.cashback.domain.payment.recovery.service.RecoveryService;
import com.toss.cashback.domain.payment.repository.PaymentTransactionRepository;
import com.toss.cashback.domain.settlement.repository.SettlementRepository;
import com.toss.cashback.domain.settlement.service.SettlementService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdminRecoverySecurityIntegrationTest {

    private static final String ADMIN = "/api/v1/admin";
    private static final String REQUEST_BODY = "{\"reason\":\"POST_PROCESS_FAILURE\"}";
    private static final String FIXTURE_PASSWORD = "disposable-fixture-auth";
    private static final String FIXTURE_HASH = new BCryptPasswordEncoder(4).encode(FIXTURE_PASSWORD);

    @LocalServerPort private int serverPort;
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private PaymentTransactionRepository payments;
    @Autowired private SettlementRepository settlements;
    @Autowired private AccountRepository accounts;
    @Autowired private RecoveryAttemptRepository attempts;
    @Autowired private RecoveryService recovery;
    @MockBean private RedissonClient redis;
    @SpyBean private SettlementService settlementService;

    @DynamicPropertySource
    static void testConfiguration(DynamicPropertyRegistry properties) {
        properties.add("cashback.admin.require-https", () -> "false");
        operator(properties, 0, "requester", "RECOVERY_REQUEST", "RECOVERY_APPROVE");
        operator(properties, 1, "approver", "RECOVERY_APPROVE");
        operator(properties, 2, "reader", "RECOVERY_READ");
        operator(properties, 3, "other-approver", "RECOVERY_APPROVE");

        String mysql = System.getenv("PG_ADMIN_TEST_MYSQL_URL");
        if (mysql == null) {
            properties.add("spring.datasource.url", () -> "jdbc:h2:mem:adminRecovery;MODE=MySQL;DB_CLOSE_DELAY=-1");
        } else {
            if (!mysql.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/pg_admin_test")) {
                throw new IllegalArgumentException("Admin tests require a disposable pg_admin_test database on 127.0.0.1");
            }
            properties.add("spring.datasource.url", () -> mysql);
            properties.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
            properties.add("spring.datasource.username", () -> "root");
            properties.add("spring.datasource.password", () -> System.getenv("PG_ADMIN_TEST_MYSQL_PASSWORD"));
            properties.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.MySQLDialect");
        }
    }

    private static void operator(DynamicPropertyRegistry registry, int index, String username,
                                 String... authorities) {
        String prefix = "cashback.admin.operators[" + index + "].";
        registry.add(prefix + "username", () -> username);
        registry.add(prefix + "password-hash", () -> FIXTURE_HASH);
        for (int i = 0; i < authorities.length; i++) {
            String authority = authorities[i];
            registry.add(prefix + "authorities[" + i + "]", () -> authority);
        }
    }

    @Test
    void realHttpKeepsAuthenticationStatusThroughErrorDispatch() throws Exception {
        URI uri = URI.create("http://127.0.0.1:" + serverPort + ADMIN + "/payments/999999/recover");
        var anonymous = HttpRequest.newBuilder(uri).POST(HttpRequest.BodyPublishers.noBody()).build();
        var missingCsrf = HttpRequest.newBuilder(uri)
                .header(HttpHeaders.AUTHORIZATION, basic("requester"))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        var http = HttpClient.newHttpClient();
        var response = http.send(anonymous, HttpResponse.BodyHandlers.discarding());
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("WWW-Authenticate")).isPresent();
        assertThat(http.send(missingCsrf, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403);
    }

    @Test
    void authenticationAndRolesProtectAdminRoutes() throws Exception {
        Long paymentId = failedPayment();
        mvc.perform(get(ADMIN + "/payments/{id}/recovery-history", paymentId))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(ADMIN + "/payments/{id}/recover", paymentId))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(ADMIN + "/payments/{id}/recovery-history", paymentId)
                        .header(HttpHeaders.AUTHORIZATION, basic("requester")))
                .andExpect(status().isForbidden());
        mvc.perform(get(ADMIN + "/payments/{id}/recovery-history", paymentId)
                        .header(HttpHeaders.AUTHORIZATION, basic("reader")))
                .andExpect(status().isOk());
        mvc.perform(withCsrf(request(paymentId), "reader")).andExpect(status().isForbidden());
        mvc.perform(request(paymentId).header(HttpHeaders.AUTHORIZATION, basic("requester")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/payments/{id}", paymentId)).andExpect(status().isOk());
        assertThat(settlements.findByPaymentTransactionId(paymentId)).isEmpty();
    }

    @Test
    void sameActorCannotApproveEvenWhenGrantedBothAuthorities() throws Exception {
        Long paymentId = failedPayment();
        long approvalId = createApproval(paymentId);
        mvc.perform(withCsrf(approval(approvalId), "requester"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("R003"));
        mvc.perform(withCsrf(approval(approvalId), "reader")).andExpect(status().isForbidden());
        assertThat(audit(approvalId)).hasSize(1);
        assertThat(settlements.findByPaymentTransactionId(paymentId)).isEmpty();
    }

    @Test
    void repeatedSubmissionReturnsSameIdAndMutatedInputConflicts() throws Exception {
        Long paymentId = failedPayment();
        long approvalId = createApproval(paymentId);
        assertThat(createApproval(paymentId)).isEqualTo(approvalId);
        mvc.perform(withCsrf(request(paymentId).content("{\"reason\":\"INCIDENT_FOLLOW_UP\"}"), "requester"))
                .andExpect(status().isConflict());
        mvc.perform(withCsrf(request(paymentId).content("{\"reason\":\"arbitrary\"}"), "requester"))
                .andExpect(status().isBadRequest());
        assertThat(audit(approvalId)).hasSize(1);
    }

    @Test
    void concurrentAndRepeatedApprovalRunsOneManualRecovery() throws Exception {
        Long paymentId = failedPayment();
        long balanceBefore = accounts.findAll().stream().mapToLong(account -> account.getBalance()).sum();
        long approvalId = createApproval(paymentId);
        CountDownLatch enteredRecovery = new CountDownLatch(1);
        CountDownLatch releaseRecovery = new CountDownLatch(1);
        doAnswer(call -> {
            enteredRecovery.countDown();
            if (!releaseRecovery.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Concurrency fixture did not release recovery");
            }
            return call.callRealMethod();
        }).when(settlementService).createSettlementRecord(anyLong(), anyLong(), anyLong(), anyLong());

        var first = withCsrf(approval(approvalId), "approver");
        var duplicate = withCsrf(approval(approvalId), "approver");
        var workers = Executors.newFixedThreadPool(2);
        try {
            var firstResult = workers.submit(() -> mvc.perform(first).andReturn());
            try {
                assertThat(enteredRecovery.await(10, TimeUnit.SECONDS)).isTrue();
                var duplicateResult = workers.submit(() -> mvc.perform(duplicate).andReturn());
                assertThrows(TimeoutException.class, () -> duplicateResult.get(300, TimeUnit.MILLISECONDS));
                releaseRecovery.countDown();
                assertThat(firstResult.get(10, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(200);
                assertThat(duplicateResult.get(10, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(200);
            } finally {
                releaseRecovery.countDown();
            }
        } finally {
            workers.shutdownNow();
        }
        mvc.perform(withCsrf(approval(approvalId), "approver")).andExpect(status().isOk());
        mvc.perform(withCsrf(approval(approvalId), "other-approver")).andExpect(status().isForbidden());
        verify(settlementService, times(1)).createSettlementRecord(anyLong(), anyLong(), anyLong(), anyLong());
        assertThat(settlements.findByPaymentTransactionId(paymentId)).hasSize(1);
        assertThat(accounts.findAll().stream().mapToLong(account -> account.getBalance()).sum())
                .isEqualTo(balanceBefore);
        assertThat(attempts.findByPaymentTransactionIdOrderByAttemptedAtDesc(paymentId))
                .extracting(RecoveryAttempt::getTriggerType).containsExactly(RecoveryTriggerType.MANUAL);

        List<JsonNode> events = audit(approvalId);
        assertThat(events).extracting(event -> event.get("type").asText())
                .containsExactly("REQUESTED", "AUTHORIZED", "APPLIED");
        JsonNode result = events.get(2);
        assertThat(result.get("actor").asText()).isEqualTo("approver");
        assertThat(result.get("reason").asText()).isEqualTo("POST_PROCESS_FAILURE");
        assertThat(result.get("beforeStatus").asText()).isEqualTo("POST_PROCESS_FAILED");
        assertThat(result.get("afterStatus").asText()).isEqualTo("PENDING_SETTLEMENT");
        mvc.perform(get(ADMIN + "/recoveries/approvals/{id}/audit", approvalId)
                        .param("afterId", events.get(1).get("id").asText())
                        .header(HttpHeaders.AUTHORIZATION, basic("reader")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].type").value("APPLIED"));
    }

    @Test
    void failedExecutionIsAuditedAndOriginalApproverCanRetry() throws Exception {
        Long paymentId = failedPayment();
        long id = createApproval(paymentId);
        AtomicInteger executions = new AtomicInteger();
        doAnswer(call -> {
            Object written = call.callRealMethod();
            if (executions.incrementAndGet() == 1) {
                throw new IllegalStateException("private failure detail");
            }
            return written;
        }).when(settlementService).createSettlementRecord(anyLong(), anyLong(), anyLong(), anyLong());

        mvc.perform(withCsrf(approval(id), "approver")).andExpect(status().isInternalServerError());
        mvc.perform(get(ADMIN + "/recoveries/approvals/{id}", id)
                        .header(HttpHeaders.AUTHORIZATION, basic("reader")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("AUTHORIZED"));
        assertThat(settlements.findByPaymentTransactionId(paymentId)).isEmpty();
        assertThat(payments.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.POST_PROCESS_FAILED);
        JsonNode failed = audit(id).get(2);
        assertThat(failed.get("type").asText()).isEqualTo("FAILED");
        assertThat(failed.get("errorCode").asText()).isEqualTo("S001");
        assertThat(failed.get("beforeStatus").asText()).isEqualTo("POST_PROCESS_FAILED");
        assertThat(failed.get("afterStatus").asText()).isEqualTo("POST_PROCESS_FAILED");
        assertThat(failed.toString()).doesNotContain("private failure detail");

        mvc.perform(withCsrf(approval(id), "approver")).andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("FINISHED"));
        assertThat(audit(id)).extracting(event -> event.get("type").asText())
                .containsExactly("REQUESTED", "AUTHORIZED", "FAILED", "APPLIED");
        assertThat(settlements.findByPaymentTransactionId(paymentId)).hasSize(1);
    }

    @Test
    void automaticRecoveryBeforeApprovalIsRecordedAsNoChange() throws Exception {
        Long paymentId = failedPayment();
        long id = createApproval(paymentId);

        recovery.recover(paymentId, RecoveryTriggerType.AUTO);
        mvc.perform(withCsrf(approval(id), "approver")).andExpect(status().isOk());
        assertThat(audit(id)).extracting(event -> event.get("type").asText())
                .containsExactly("REQUESTED", "AUTHORIZED", "NO_CHANGE");
        assertThat(settlements.findByPaymentTransactionId(paymentId)).hasSize(1);
    }

    private Long failedPayment() {
        var payment = PaymentTransaction.builder()
                .fromAccountId(1500L).toAccountId(1501L).virtualAccountId(1502L).amount(10_000L).build();
        payment.markPostProcessFailed("verification fixture");
        return payments.saveAndFlush(payment).getId();
    }

    private MockHttpServletRequestBuilder request(long paymentId) {
        return post(ADMIN + "/payments/{id}/recover", paymentId)
                .contentType(MediaType.APPLICATION_JSON).content(REQUEST_BODY);
    }

    private MockHttpServletRequestBuilder approval(long id) {
        return post(ADMIN + "/recoveries/approvals/{id}/approve", id);
    }

    private long createApproval(long paymentId) throws Exception {
        var response = mvc.perform(withCsrf(request(paymentId), "requester"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse();
        long id = json.readTree(response.getContentAsString()).get("id").asLong();
        assertThat(response.getHeader(HttpHeaders.LOCATION)).isEqualTo(ADMIN + "/recoveries/approvals/" + id);
        return id;
    }

    private List<JsonNode> audit(long id) throws Exception {
        String body = mvc.perform(get(ADMIN + "/recoveries/approvals/{id}/audit", id)
                        .header(HttpHeaders.AUTHORIZATION, basic("reader")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readerForListOf(JsonNode.class).readValue(body);
    }

    private MockHttpServletRequestBuilder withCsrf(MockHttpServletRequestBuilder request, String name)
            throws Exception {
        String authorization = basic(name);
        var response = mvc.perform(get(ADMIN + "/csrf").header(HttpHeaders.AUTHORIZATION, authorization))
                .andExpect(status().isOk()).andReturn().getResponse();
        Cookie cookie = response.getCookie("XSRF-TOKEN");
        assertThat(cookie).isNotNull();
        JsonNode token = json.readTree(response.getContentAsString());
        return request.header(HttpHeaders.AUTHORIZATION, authorization)
                .header(token.get("headerName").asText(), token.get("token").asText())
                .cookie(cookie);
    }

    private String basic(String user) {
        return "Basic " + Base64.getEncoder().encodeToString(
                (user + ":" + FIXTURE_PASSWORD).getBytes(StandardCharsets.UTF_8));
    }
}
