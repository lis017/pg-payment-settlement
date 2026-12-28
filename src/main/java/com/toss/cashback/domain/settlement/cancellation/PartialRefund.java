package com.toss.cashback.domain.settlement.cancellation;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Entity
@Table(name = "partial_refunds", uniqueConstraints =
        @UniqueConstraint(name = "uk_refund_payment_key", columnNames = {"payment_id", "request_key"}),
        indexes = @Index(name = "idx_refund_merchant", columnList = "merchant_id,id"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PartialRefund {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false)
    private long paymentId;
    @Column(nullable = false)
    private long settlementId;
    @Column(nullable = false)
    private long merchantId;
    @Column(nullable = false, length = 100)
    private String requestKey;
    @Column(nullable = false)
    private long amount;
    @Column(nullable = false)
    private long merchantAmount;
    @Column(nullable = false)
    private long feeAmount;
    @Column(nullable = false)
    private long vatAmount;
    @Column(nullable = false)
    private boolean deferred;
    @Column(nullable = false)
    private LocalDateTime createdAt;

    PartialRefund(long paymentId, long settlementId, long merchantId, String requestKey,
                  long amount, long merchantAmount, long feeAmount, long vatAmount, boolean deferred) {
        this.paymentId = paymentId;
        this.settlementId = settlementId;
        this.merchantId = merchantId;
        this.requestKey = requestKey;
        this.amount = amount;
        this.merchantAmount = merchantAmount;
        this.feeAmount = feeAmount;
        this.vatAmount = vatAmount;
        this.deferred = deferred;
        this.createdAt = LocalDateTime.now();
    }
}
