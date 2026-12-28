package com.toss.cashback.domain.payment.recovery.entity;

import com.toss.cashback.domain.payment.entity.PaymentStatus;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.Immutable;

import java.time.Instant;

@Entity
@Immutable
@Table(name = "recovery_audit_events", indexes = @Index(
        name = "idx_recovery_audit_approval", columnList = "approval_id,id"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class RecoveryAuditEvent {

    public enum Type { REQUESTED, AUTHORIZED, APPLIED, NO_CHANGE, FAILED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "approval_id", nullable = false)
    private Long approvalId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Type type;

    @Column(nullable = false, length = 64)
    private String actor;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private RecoveryApproval.Reason reason;

    @Enumerated(EnumType.STRING)
    @Column(length = 32)
    private PaymentStatus beforeStatus;

    @Enumerated(EnumType.STRING)
    @Column(length = 32)
    private PaymentStatus afterStatus;

    @Column(length = 16)
    private String errorCode;

    @CreationTimestamp
    @Column(nullable = false)
    private Instant recordedAt;

    public static RecoveryAuditEvent record(RecoveryApproval approval, Type type, String actor,
                                            PaymentStatus before, PaymentStatus after, String errorCode) {
        RecoveryAuditEvent event = new RecoveryAuditEvent();
        event.approvalId = approval.getId();
        event.type = type;
        event.actor = actor;
        event.reason = approval.getReason();
        event.beforeStatus = before;
        event.afterStatus = after;
        event.errorCode = errorCode;
        return event;
    }
}
