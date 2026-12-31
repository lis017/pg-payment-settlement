package com.toss.cashback.domain.payment.audit;

import com.toss.cashback.domain.payment.entity.PaymentStatus;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryAuditEvent;
import com.toss.cashback.domain.payment.recovery.repository.RecoveryAuditEventRepository;
import com.toss.cashback.global.error.CustomException;
import com.toss.cashback.global.error.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

@Service
@RequiredArgsConstructor
public class PaymentAuditService {
    private static final PageRequest AUDIT_PAGE = PageRequest.of(0, 100);

    private final PaymentAuditEventRepository events;
    private final RecoveryAuditEventRepository adminEvents;

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(long paymentId, PaymentAuditEvent.Type type, long operationId,
            PaymentStatus before, PaymentStatus after) {
        events.save(new PaymentAuditEvent(paymentId, type, operationId, before, after));
    }

    @Transactional(readOnly = true)
    public History history(long paymentId, long afterTransactionId, long afterAdminId) {
        if (paymentId <= 0 || afterTransactionId < 0 || afterAdminId < 0) {
            throw new CustomException(ErrorCode.VALIDATION_FAILED);
        }
        List<TransactionEvent> transactionEvents = events
                .findByPaymentIdAndIdGreaterThanOrderByIdAsc(paymentId, afterTransactionId, AUDIT_PAGE)
                .stream().map(TransactionEvent::from).toList();
        return new History(transactionEvents, adminEvents.findByPaymentId(paymentId, afterAdminId, AUDIT_PAGE));
    }

    public record History(List<TransactionEvent> transactionEvents, List<RecoveryAuditEvent> adminEvents) {}

    public record TransactionEvent(long id, PaymentAuditEvent.Type type, long operationId, String actor,
            PaymentStatus beforeStatus, PaymentStatus afterStatus, Instant recordedAt) {
        private static TransactionEvent from(PaymentAuditEvent event) {
            return new TransactionEvent(event.getId(), event.getType(), event.getOperationId(), "SYSTEM",
                    event.getBeforeStatus(), event.getAfterStatus(), event.getRecordedAt());
        }
    }
}
