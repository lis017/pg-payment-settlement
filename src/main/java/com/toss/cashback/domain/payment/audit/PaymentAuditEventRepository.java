package com.toss.cashback.domain.payment.audit;

import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.Repository;

import java.util.List;

interface PaymentAuditEventRepository extends Repository<PaymentAuditEvent, Long> {
    PaymentAuditEvent save(PaymentAuditEvent event);

    List<PaymentAuditEvent> findByPaymentIdAndIdGreaterThanOrderByIdAsc(
            long paymentId, long afterId, Pageable page);
}
