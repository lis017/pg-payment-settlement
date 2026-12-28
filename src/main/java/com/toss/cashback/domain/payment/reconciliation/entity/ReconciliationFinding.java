package com.toss.cashback.domain.payment.reconciliation.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Entity
@Table(name = "reconciliation_findings",
        uniqueConstraints = @UniqueConstraint(name = "uk_reconciliation_reference_kind",
                columnNames = {"bank_reference", "kind"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ReconciliationFinding {
    public enum Kind {
        MISSING_INTERNAL, MISSING_BANK, TERMS_MISMATCH
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "bank_reference", nullable = false, length = 80, updatable = false)
    private String bankReference;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24, updatable = false)
    private Kind kind;

    @Column(nullable = false, updatable = false)
    private LocalDateTime detectedAt;

    private LocalDateTime resolvedAt;

    public ReconciliationFinding(String bankReference, Kind kind, LocalDateTime detectedAt) {
        this.bankReference = bankReference;
        this.kind = kind;
        this.detectedAt = detectedAt;
    }
}
