package com.toss.cashback.domain.payment.recovery.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Check;
import org.hibernate.annotations.CreationTimestamp;

import java.time.Instant;

@Entity
@Check(constraints = "(state = 'REQUESTED' AND approved_by IS NULL) OR "
        + "(state <> 'REQUESTED' AND approved_by IS NOT NULL AND approved_by <> requested_by)")
@Table(name = "recovery_approvals", uniqueConstraints = @UniqueConstraint(
        name = "uk_recovery_approval_payment", columnNames = "payment_transaction_id"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class RecoveryApproval {

    public enum State { REQUESTED, AUTHORIZED, FINISHED }
    public enum Reason { POST_PROCESS_FAILURE, BANK_RECONCILIATION, INCIDENT_FOLLOW_UP }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "payment_transaction_id", nullable = false, updatable = false)
    private Long paymentTransactionId;

    @Column(nullable = false, length = 64, updatable = false)
    private String requestedBy;

    @Column(length = 64)
    private String approvedBy;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32, updatable = false)
    private Reason reason;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private State state;

    @CreationTimestamp
    @Column(nullable = false, updatable = false)
    private Instant requestedAt;

    public static RecoveryApproval request(Long paymentId, String actor, Reason reason) {
        RecoveryApproval approval = new RecoveryApproval();
        approval.paymentTransactionId = paymentId;
        approval.requestedBy = actor;
        approval.reason = reason;
        approval.state = State.REQUESTED;
        return approval;
    }

    public void authorize(String actor) {
        approvedBy = actor;
        state = State.AUTHORIZED;
    }

    public void finish() {
        state = State.FINISHED;
    }
}
