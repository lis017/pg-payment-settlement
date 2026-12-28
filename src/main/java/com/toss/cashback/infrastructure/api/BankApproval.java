package com.toss.cashback.infrastructure.api;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Entity
@Table(name = "bank_approvals")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class BankApproval {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 80, updatable = false)
    private String reference;

    @Column(nullable = false, updatable = false)
    private Long accountId;

    @Column(nullable = false, updatable = false)
    private Long amount;

    @Column(nullable = false, updatable = false)
    private LocalDateTime approvedAt;

    public BankApproval(String reference, Long accountId, Long amount) {
        this.reference = reference;
        this.accountId = accountId;
        this.amount = amount;
        this.approvedAt = LocalDateTime.now();
    }
}
