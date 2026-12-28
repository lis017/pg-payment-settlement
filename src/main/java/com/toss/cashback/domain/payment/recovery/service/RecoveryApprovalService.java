package com.toss.cashback.domain.payment.recovery.service;

import com.toss.cashback.domain.payment.entity.PaymentStatus;
import com.toss.cashback.domain.payment.entity.PaymentTransaction;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryApproval;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryApproval.State;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryAttempt;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryAuditEvent;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryAuditEvent.Type;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryTriggerType;
import com.toss.cashback.domain.payment.recovery.repository.RecoveryApprovalRepository;
import com.toss.cashback.domain.payment.recovery.repository.RecoveryAttemptRepository;
import com.toss.cashback.domain.payment.recovery.repository.RecoveryAuditEventRepository;
import com.toss.cashback.global.error.CustomException;
import com.toss.cashback.global.error.ErrorCode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

@Slf4j
@Service
public class RecoveryApprovalService {

    private final RecoveryApprovalRepository approvals;
    private final RecoveryAuditEventRepository audit;
    private final RecoveryAttemptRepository attempts;
    private final EntityManager entityManager;
    private final RecoveryService recovery;
    private final TransactionTemplate transaction;

    public RecoveryApprovalService(RecoveryApprovalRepository approvals, RecoveryAuditEventRepository audit,
                                   RecoveryAttemptRepository attempts, EntityManager entityManager,
                                   RecoveryService recovery, PlatformTransactionManager manager) {
        this.approvals = approvals;
        this.audit = audit;
        this.attempts = attempts;
        this.entityManager = entityManager;
        this.recovery = recovery;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public RecoveryApproval request(Long paymentId, String actor, RecoveryApproval.Reason reason) {
        return transaction.execute(status -> {
            PaymentTransaction payment = requirePayment(paymentId, LockModeType.PESSIMISTIC_WRITE);
            RecoveryApproval existing = approvals.findByPaymentTransactionId(paymentId).orElse(null);
            if (existing != null) {
                if (existing.getRequestedBy().equals(actor) && existing.getReason() == reason) {
                    return existing;
                }
                throw new CustomException(ErrorCode.RECOVERY_APPROVAL_CONFLICT);
            }
            if (payment.getStatus() != PaymentStatus.POST_PROCESS_FAILED) {
                throw new CustomException(ErrorCode.RECOVERY_APPROVAL_CONFLICT);
            }

            RecoveryApproval approval = approvals.save(RecoveryApproval.request(paymentId, actor, reason));
            audit.save(RecoveryAuditEvent.record(approval, Type.REQUESTED, actor,
                    payment.getStatus(), payment.getStatus(), null));
            return approval;
        });
    }

    public RecoveryApproval approve(Long approvalId, String actor) {
        // Commit who authorized the operation before entering its execution transaction.
        transaction.executeWithoutResult(status -> authorize(lockedApproval(approvalId), actor));

        Attempt attempt = new Attempt();
        try {
            return transaction.execute(status -> execute(lockedApproval(approvalId), actor, attempt));
        } catch (RuntimeException failure) {
            if (attempt.before == null) {
                throw failure;
            }
            ErrorCode code = failure instanceof CustomException business
                    ? business.getErrorCode() : ErrorCode.INTERNAL_SERVER_ERROR;
            transaction.executeWithoutResult(status -> recordFailure(approvalId, actor, attempt.before, code));
            log.warn("Approved recovery rolled back. approvalId={} code={}", approvalId, code.getCode());
            throw new CustomException(code);
        }
    }

    private void authorize(RecoveryApproval approval, String actor) {
        if (approval.getRequestedBy().equals(actor)
                || (approval.getApprovedBy() != null && !approval.getApprovedBy().equals(actor))) {
            throw new CustomException(ErrorCode.RECOVERY_APPROVER_FORBIDDEN);
        }
        if (approval.getState() != State.REQUESTED) {
            return;
        }
        PaymentStatus current = requirePayment(approval.getPaymentTransactionId(), LockModeType.NONE).getStatus();
        approval.authorize(actor);
        audit.save(RecoveryAuditEvent.record(approval, Type.AUTHORIZED, actor, current, current, null));
    }

    private RecoveryApproval execute(RecoveryApproval approval, String actor, Attempt attempt) {
        if (approval.getState() == State.FINISHED) {
            return approval;
        }

        Long paymentId = approval.getPaymentTransactionId();
        attempt.before = requirePayment(paymentId, LockModeType.PESSIMISTIC_WRITE).getStatus();
        RecoveryService.RecoveryOutcome result = recovery.recoverInTransaction(paymentId, RecoveryTriggerType.MANUAL);
        Type type = result.applied() ? Type.APPLIED : Type.NO_CHANGE;
        // Recovery, final approval state and successful audit share the same database commit.
        audit.save(RecoveryAuditEvent.record(approval, type, actor, result.before(), result.after(), null));
        approval.finish();
        return approval;
    }

    private void recordFailure(Long approvalId, String actor, PaymentStatus before, ErrorCode error) {
        RecoveryApproval approval = lockedApproval(approvalId);
        Long paymentId = approval.getPaymentTransactionId();
        PaymentStatus after = requirePayment(paymentId, LockModeType.PESSIMISTIC_WRITE).getStatus();
        attempts.save(RecoveryAttempt.failure(paymentId, RecoveryTriggerType.MANUAL, error.getCode()));
        audit.save(RecoveryAuditEvent.record(approval, Type.FAILED, actor, before, after, error.getCode()));
    }

    public RecoveryApproval get(Long approvalId) {
        return approvals.findById(approvalId)
                .orElseThrow(() -> new CustomException(ErrorCode.RECOVERY_APPROVAL_NOT_FOUND));
    }

    public List<RecoveryAuditEvent> history(Long approvalId, long afterId) {
        if (!approvals.existsById(approvalId)) {
            throw new CustomException(ErrorCode.RECOVERY_APPROVAL_NOT_FOUND);
        }
        return audit.findByApprovalIdAndIdGreaterThanOrderByIdAsc(approvalId, afterId, PageRequest.of(0, 100));
    }

    private RecoveryApproval lockedApproval(Long id) {
        // This is the first read in each write phase. A web request may retain the previous phase's entities.
        entityManager.clear();
        return approvals.findLockedById(id)
                .orElseThrow(() -> new CustomException(ErrorCode.RECOVERY_APPROVAL_NOT_FOUND));
    }

    private PaymentTransaction requirePayment(Long id, LockModeType lockMode) {
        PaymentTransaction payment = entityManager.find(PaymentTransaction.class, id, lockMode);
        if (payment == null) {
            throw new CustomException(ErrorCode.PAYMENT_NOT_FOUND);
        }
        return payment;
    }

    private static final class Attempt {
        private PaymentStatus before;
    }
}
