package com.toss.cashback.domain.payment.reconciliation.service;

import com.toss.cashback.domain.payment.entity.PaymentTransaction;
import com.toss.cashback.domain.payment.repository.PaymentTransactionRepository;
import com.toss.cashback.global.error.CustomException;
import com.toss.cashback.global.error.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class BankStatementReconciliationService {
    private static final int MAX_BYTES = 256 * 1024;
    private static final int MAX_ROWS = 1_000;
    private static final String HEADER = "bankReference,accountId,amount,approvedAt";

    private final PaymentTransactionRepository payments;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Report reconcile(MultipartFile file, String fromText, String untilText) {
        LocalDateTime from;
        LocalDateTime until;
        try {
            from = LocalDateTime.parse(fromText);
            until = LocalDateTime.parse(untilText);
        } catch (DateTimeParseException invalidPeriod) {
            throw invalid();
        }
        if (!from.isBefore(until) || Duration.between(from, until).compareTo(Duration.ofDays(31)) > 0) {
            throw invalid();
        }
        Map<String, Entry> statement = readStatement(file, from, until);
        List<PaymentTransaction> inPeriod = payments.findStatementPeriod(from, until, PageRequest.of(0, MAX_ROWS + 1));
        if (inPeriod.size() > MAX_ROWS) {
            throw invalid();
        }
        Map<String, PaymentTransaction> byReference = payments.findAllByBankReferenceIn(statement.keySet()).stream()
                .collect(Collectors.toMap(PaymentTransaction::getBankReference, Function.identity()));
        var findings = new ArrayList<Finding>();
        statement.forEach((reference, entry) -> {
            PaymentTransaction payment = byReference.get(reference);
            Kind kind = payment == null ? Kind.MISSING_INTERNAL
                    : payment.getFromAccountId().equals(entry.account()) && payment.getAmount().equals(entry.amount())
                            ? Kind.MATCHED : Kind.TERMS_MISMATCH;
            findings.add(new Finding(reference, kind));
        });
        for (PaymentTransaction payment : inPeriod) {
            if (!statement.containsKey(payment.getBankReference())) {
                findings.add(new Finding(payment.getBankReference(), Kind.NOT_IN_STATEMENT));
            }
        }
        findings.sort(Comparator.comparing(Finding::bankReference));
        Map<Kind, Long> counts = new EnumMap<>(Kind.class);
        for (Kind kind : Kind.values()) {
            counts.put(kind, 0L);
        }
        for (Finding finding : findings) {
            counts.merge(finding.kind(), 1L, Long::sum);
        }
        return new Report(counts, findings);
    }

    private Map<String, Entry> readStatement(MultipartFile file, LocalDateTime from, LocalDateTime until) {
        if (file.isEmpty() || file.getSize() > MAX_BYTES) {
            throw invalid();
        }
        String csv = readUtf8(file);
        if (csv.startsWith("\ufeff")) {
            csv = csv.substring(1);
        }
        List<String> lines = csv.lines().toList();
        if (lines.isEmpty() || !HEADER.equals(lines.get(0)) || lines.size() > MAX_ROWS + 1) {
            throw invalid();
        }
        Map<String, Entry> rows = new LinkedHashMap<>();
        Set<String> references = new HashSet<>();
        for (String line : lines.subList(1, lines.size())) {
            String[] fields = line.split(",", -1);
            if (fields.length != 4 || !fields[0].matches("[A-Za-z0-9][A-Za-z0-9_-]{0,79}")
                    || !references.add(fields[0].toLowerCase(Locale.ROOT))) {
                throw invalid();
            }
            try {
                if (!fields[1].matches("[0-9]+") || !fields[2].matches("[0-9]+")) {
                    throw invalid();
                }
                long account = Long.parseLong(fields[1]);
                long amount = Long.parseLong(fields[2]);
                LocalDateTime approvedAt = LocalDateTime.parse(fields[3]);
                if (account <= 0 || amount <= 0 || approvedAt.isBefore(from) || !approvedAt.isBefore(until)) {
                    throw invalid();
                }
                rows.put(fields[0], new Entry(account, amount));
            } catch (NumberFormatException | DateTimeParseException invalidField) {
                throw invalid();
            }
        }
        return rows;
    }

    private String readUtf8(MultipartFile file) {
        try (var stream = file.getInputStream()) {
            byte[] bytes = stream.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) {
                throw invalid();
            }
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException invalidEncoding) {
            throw invalid();
        } catch (IOException unreadable) {
            throw invalid();
        }
    }

    private CustomException invalid() {
        return new CustomException(ErrorCode.VALIDATION_FAILED);
    }

    private record Entry(Long account, Long amount) {}
    public enum Kind { MATCHED, MISSING_INTERNAL, NOT_IN_STATEMENT, TERMS_MISMATCH }
    public record Finding(String bankReference, Kind kind) {}
    public record Report(Map<Kind, Long> counts, List<Finding> findings) {}
}
