package com.toss.cashback.domain.payment.audit;

import com.toss.cashback.domain.payment.entity.PaymentStatus;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Immutable;

import java.time.Instant;

@Entity
@Immutable
@Table(name = "payment_audit_events",
        indexes = @Index(name = "idx_payment_audit_cursor", columnList = "payment_id,id"),
        uniqueConstraints = @UniqueConstraint(name = "uk_payment_audit_operation",
                columnNames = {"payment_id", "event_type", "operation_id"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentAuditEvent {
    public enum Type { TRANSFER_COMMITTED, SETTLEMENT_READY, PAYOUT_COMMITTED, REFUND_COMMITTED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "payment_id", nullable = false)
    private long paymentId;

    @Enumerated(EnumType.STRING)
    @Column(name = "event_type", nullable = false, length = 32)
    private Type type;

    @Column(name = "operation_id", nullable = false)
    private long operationId;

    @Enumerated(EnumType.STRING)
    @Column(length = 32)
    private PaymentStatus beforeStatus;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private PaymentStatus afterStatus;

    @Column(nullable = false)
    private Instant recordedAt;

    PaymentAuditEvent(long paymentId, Type type, long operationId, PaymentStatus beforeStatus,
            PaymentStatus afterStatus) {
        this.paymentId = paymentId;
        this.type = type;
        this.operationId = operationId;
        this.beforeStatus = beforeStatus;
        this.afterStatus = afterStatus;
        this.recordedAt = Instant.now();
    }
}
