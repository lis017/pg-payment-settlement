package com.toss.cashback.domain.payment.reconciliation;

import com.toss.cashback.domain.payment.entity.PaymentTransaction;
import com.toss.cashback.domain.payment.repository.PaymentTransactionRepository;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.util.Base64;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:statementAudit;MODE=MySQL;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BankStatementReconciliationIntegrationTest {
    private static final String ENDPOINT = "/api/v1/admin/reconciliation/bank-statements";
    private static final String HEADER = "bankReference,accountId,amount,approvedAt\n";
    private static final String FROM = "2025-01-01T00:00:00";
    private static final String UNTIL = "2025-02-01T00:00:00";
    private static final String FIXTURE_PASSWORD = "disposable-statement-fixture";
    private static final String FIXTURE_HASH = new BCryptPasswordEncoder(4).encode(FIXTURE_PASSWORD);

    @Autowired MockMvc mvc;
    @Autowired PaymentTransactionRepository payments;
    @Autowired JdbcTemplate jdbc;
    @MockBean RedissonClient redis;

    @DynamicPropertySource
    static void operators(DynamicPropertyRegistry properties) {
        properties.add("cashback.admin.require-https", () -> "false");
        properties.add("cashback.admin.operators[0].username", () -> "reader");
        properties.add("cashback.admin.operators[0].password-hash", () -> FIXTURE_HASH);
        properties.add("cashback.admin.operators[0].authorities[0]", () -> "RECOVERY_READ");
    }

    @Test
    void comparesBothSidesWithoutMutatingLedger() throws Exception {
        payment("match", 100, FROM);
        payment("inside", 200, FROM);
        payment("different", 300, FROM);
        payment("outside", 400, UNTIL);
        long before = payments.count();
        String csv = HEADER + "match,1,100," + FROM + "\n"
                + "different,1,301," + FROM + "\n" + "external,1,100," + FROM + "\n";
        for (int attempt = 0; attempt < 2; attempt++) {
            var token = mvc.perform(get("/api/v1/admin/csrf").header("Authorization", basicReader()))
                    .andExpect(status().isOk()).andReturn().getResponse();
            var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(token.getContentAsString());
            mvc.perform(request(csv).header("Authorization", basicReader())
                            .cookie(token.getCookies()).header(json.get("headerName").asText(), json.get("token").asText()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.counts.MATCHED").value(1))
                    .andExpect(jsonPath("$.counts.MISSING_INTERNAL").value(1))
                    .andExpect(jsonPath("$.counts.NOT_IN_STATEMENT").value(1))
                    .andExpect(jsonPath("$.counts.TERMS_MISMATCH").value(1))
                    .andExpect(jsonPath("$.findings.length()").value(4));
        }
        assertThat(payments.count()).isEqualTo(before);
        assertThat(jdbc.queryForObject("select count(*) from reconciliation_findings", Long.class)).isZero();
    }

    @Test
    void rejectsDuplicateBoundaryAndMissingCsrf() throws Exception {
        String row = "dupe,1,100," + FROM + "\n";
        mvc.perform(request(HEADER + row)).andExpect(status().isUnauthorized());
        mvc.perform(request(HEADER + row).header("Authorization", basicReader()))
                .andExpect(status().isForbidden());
        var token = mvc.perform(get("/api/v1/admin/csrf").header("Authorization", basicReader()))
                .andExpect(status().isOk()).andReturn().getResponse();
        var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(token.getContentAsString());
        for (String csv : new String[] {HEADER + row + row, HEADER + "late,1,100," + UNTIL + "\n"}) {
            mvc.perform(request(csv).header("Authorization", basicReader())
                            .cookie(token.getCookies()).header(json.get("headerName").asText(), json.get("token").asText()))
                    .andExpect(status().isBadRequest());
        }
    }

    private String basicReader() {
        return "Basic " + Base64.getEncoder().encodeToString(("reader:" + FIXTURE_PASSWORD)
                .getBytes(StandardCharsets.UTF_8));
    }

    private org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder request(String csv) {
        var request = multipart(ENDPOINT)
                .file(new MockMultipartFile("file", "statement.csv", "text/csv", csv.getBytes(StandardCharsets.UTF_8)));
        request.param("from", FROM).param("until", UNTIL);
        return request;
    }

    private void payment(String reference, long amount, String createdAt) {
        var payment = payments.saveAndFlush(PaymentTransaction.builder().fromAccountId(1L)
                .toAccountId(2L).virtualAccountId(3L).amount(amount).bankReference(reference).build());
        jdbc.update("update payment_transactions set created_at=? where id=?", LocalDateTime.parse(createdAt), payment.getId());
    }
}
