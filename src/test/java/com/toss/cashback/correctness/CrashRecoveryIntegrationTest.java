package com.toss.cashback.correctness;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledIfEnvironmentVariable(named = "PG_CRASH_JDBC_URL",
        matches = "jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/pg_crash_it([?].*)?")
class CrashRecoveryIntegrationTest {
    private static final long AMOUNT = 10_000;
    private static final Pattern READY = Pattern.compile("PG_CRASH_TEST_READY=(\\d+)");
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    private Path evidence;

    @ParameterizedTest
    @CsvSource({"BEFORE_BANK,0,0", "AFTER_BANK,1,0", "AFTER_TRANSFER,1,1"})
    void recoversAfterAbruptJvmExit(String point, int approvalsAtCrash, int transfersAtCrash) throws Exception {
        Path evidenceRoot = Files.createDirectories(Path.of("build", "crash-evidence"));
        evidence = Files.createTempDirectory(evidenceRoot, point + "-");
        String key = UUID.randomUUID().toString();
        Process crashed = start(point);
        long buyer;
        long virtual;
        long merchant;
        long originalBalance;
        long escrowBalance;
        long merchantBalance;
        try {
            int port = awaitReady(crashed, point);
            buyer = value("select id from accounts where account_number = ?", "110-1234-5678");
            virtual = value("select id from accounts where account_number = ?", "TOSS-VIRTUAL-001");
            merchant = value("select id from accounts where account_number = ?", "220-9876-5432");
            originalBalance = value("select balance from accounts where id = ?", buyer);
            escrowBalance = value("select balance from accounts where id = ?", virtual);
            merchantBalance = value("select balance from accounts where id = ?", merchant);
            assertThatThrownBy(() -> pay(port, key, buyer, merchant)).isInstanceOf(IOException.class);
            assertThat(crashed.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(crashed.exitValue()).isEqualTo(137);
        } finally {
            stop(crashed);
        }

        assertThat(bankCount(key)).isEqualTo(approvalsAtCrash);
        assertThat(transferCount(key)).isEqualTo(transfersAtCrash);
        assertThat(value("select count(*) from payment_idempotency where idempotency_key=? and status='PROCESSING'", key))
                .isEqualTo(1);
        assertThat(value("select balance from accounts where id = ?", buyer))
                .isEqualTo(originalBalance - AMOUNT * transfersAtCrash);
        assertThat(settlementCount(key)).isZero();

        Process restarted = start("NONE");
        try {
            int port = awaitReady(restarted, "NONE");
            awaitCompletion(key);
            long transactionId = value("select transaction_id from payment_idempotency where idempotency_key=?", key);
            var response = pay(port, key, buyer, merchant);
            assertThat(response.statusCode()).isEqualTo(200);
            var receipt = new ObjectMapper().readTree(response.body());
            assertThat(receipt.get("transactionId").asLong()).isEqualTo(transactionId);
            assertThat(receipt.get("amount").asLong()).isEqualTo(AMOUNT);
            assertThat(bankCount(key)).isEqualTo(1);
            assertThat(transferCount(key)).isEqualTo(1);
            assertThat(settlementCount(key)).isEqualTo(1);
            assertThat(value("select net_amount from settlement_records where payment_transaction_id=?", transactionId))
                    .isEqualTo(9_615);
            assertThat(value("select balance from accounts where id = ?", buyer)).isEqualTo(originalBalance - AMOUNT);
            assertThat(value("select balance from accounts where id = ?", virtual)).isEqualTo(escrowBalance + AMOUNT);
            assertThat(value("select balance from accounts where id = ?", merchant)).isEqualTo(merchantBalance);
            System.out.printf("%s crash approval=%d transfer=%d; recovered approval=1 transfer=1 settlement=1 HTTP=200%n",
                    point, approvalsAtCrash, transfersAtCrash);
        } finally {
            stop(restarted);
        }
    }

    private HttpResponse<String> pay(int port, String key, long buyer, long merchant) throws Exception {
        String body = """
                {"fromAccountId":%d,"toAccountId":%d,"amount":%d,"idempotencyKey":"%s"}
                """.formatted(buyer, merchant, AMOUNT, key);
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/payments"))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private Process start(String stage) throws IOException {
        Path args = evidence.resolve(stage + ".args");
        String classpath = System.getProperty("pg.crash.classpath").replace("\\", "/");
        Files.writeString(args, "-cp \"" + classpath + "\"\n" + CrashTestConfiguration.class.getName());
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx384m", "-Djava.net.preferIPv4Stack=true", "-Dfile.encoding=UTF-8", "@" + args,
                "--server.address=127.0.0.1", "--server.port=0", "--server.tomcat.threads.max=24",
                "--pg.crash.stage=" + stage, "--spring.jpa.hibernate.ddl-auto=update",
                "--spring.jpa.show-sql=false",
                "--logging.level.org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration=ERROR",
                "--cashback.reconciliation.cron=-",
                "--cashback.recovery.stale-age=PT0S", "--cashback.recovery.stale-scan-delay-ms=750",
                "--cashback.recovery.stale-scan-enabled=" + stage.equals("NONE"))
                .redirectErrorStream(true).redirectOutput(evidence.resolve(stage + ".log").toFile());
        child.environment().put("SPRING_DATASOURCE_URL", System.getenv("PG_CRASH_JDBC_URL"));
        child.environment().put("SPRING_DATASOURCE_USERNAME", System.getenv("PG_CRASH_DB_USER"));
        child.environment().put("SPRING_DATASOURCE_PASSWORD", System.getenv("PG_CRASH_DB_PASSWORD"));
        child.environment().put("REDIS_HOST", "127.0.0.1");
        child.environment().put("REDIS_PORT", System.getenv("PG_CRASH_REDIS_PORT"));
        return child.start();
    }

    private int awaitReady(Process child, String stage) throws Exception {
        Path log = evidence.resolve(stage + ".log");
        for (int attempt = 0; attempt < 160 && child.isAlive(); attempt++) {
            var ready = READY.matcher(readLog(log));
            if (ready.find()) {
                return Integer.parseInt(ready.group(1));
            }
            Thread.sleep(250);
        }
        throw new AssertionError("Child did not start:\n" + readLog(log));
    }

    private void awaitCompletion(String key) throws Exception {
        for (int attempt = 0; attempt < 80; attempt++) {
            if (value("select count(*) from payment_idempotency where idempotency_key=? and status='COMPLETED'", key) == 1) {
                return;
            }
            Thread.sleep(250);
        }
        throw new AssertionError("Stale payment did not reach COMPLETED:\n" + readLog(evidence.resolve("NONE.log")));
    }

    private long bankCount(String key) throws Exception {
        return value("""
                select count(*) from bank_approvals a join payment_idempotency i
                on a.reference=i.bank_reference where i.idempotency_key=?
                """, key);
    }

    private long transferCount(String key) throws Exception {
        return value("""
                select count(*) from payment_transactions p join payment_idempotency i
                on p.bank_reference=i.bank_reference where i.idempotency_key=?
                """, key);
    }

    private long settlementCount(String key) throws Exception {
        return value("""
                select count(*) from settlement_records s join payment_transactions p
                on s.payment_transaction_id=p.id join payment_idempotency i
                on p.bank_reference=i.bank_reference where i.idempotency_key=?
                """, key);
    }

    private long value(String query, Object parameter) throws Exception {
        try (var connection = DriverManager.getConnection(System.getenv("PG_CRASH_JDBC_URL"),
                System.getenv("PG_CRASH_DB_USER"), System.getenv("PG_CRASH_DB_PASSWORD"));
             var statement = connection.prepareStatement(query)) {
            statement.setObject(1, parameter);
            try (var rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getLong(1);
            }
        }
    }

    private String readLog(Path log) throws IOException {
        return new String(Files.readAllBytes(log), StandardCharsets.UTF_8);
    }

    private void stop(Process child) throws InterruptedException {
        if (child.isAlive()) {
            child.destroyForcibly();
            assertThat(child.waitFor(15, TimeUnit.SECONDS)).isTrue();
        }
    }
}
