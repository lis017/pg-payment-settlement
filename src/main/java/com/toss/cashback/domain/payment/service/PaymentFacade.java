package com.toss.cashback.domain.payment.service;

import com.toss.cashback.domain.payment.dto.request.PaymentRequest;
import com.toss.cashback.domain.payment.dto.response.PaymentResponse;
import com.toss.cashback.domain.payment.entity.PaymentIdempotency;
import com.toss.cashback.domain.payment.repository.PaymentIdempotencyRepository;
import com.toss.cashback.domain.payment.recovery.service.PaymentCrashRecoveryService;
import com.toss.cashback.global.error.CustomException;
import com.toss.cashback.global.error.ErrorCode;
import com.toss.cashback.global.util.LogMaskUtil;
import com.toss.cashback.infrastructure.api.BankApproval;
import com.toss.cashback.infrastructure.api.ExternalBankService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/** Accepts a new payment intent and resumes its authoritative bank-approved path. */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentFacade {
    private final ExternalBankService externalBankService;
    private final PaymentIdempotencyRepository idempotencyRepository;
    private final PaymentCrashRecoveryService recovery;

    public PaymentResponse processPayment(PaymentRequest request) {
        // [보안] idempotencyKey 앞 6자리만 출력 (전체 로그 노출 방지)
        log.info("[결제 시작] from={}, to={}, amount={}, key={}",
                request.getFromAccountId(), request.getToAccountId(), request.getAmount(),
                LogMaskUtil.maskKey(request.getIdempotencyKey()));

        // 멱등성 키 선등록: PROCESSING 상태로 먼저 저장 → 동시 중복 요청을 DB 제약으로 차단
        PaymentIdempotency idempotencyRecord = getOrCreateIdempotencyRecord(request);

        // COMPLETED 상태: 이미 완료된 동일 요청 → 저장된 결과 즉시 반환 (재처리 없음)
        if (idempotencyRecord.isCompleted()) {
            log.info("[멱등성] 완료된 중복 요청 반환 - key={}, txId={}",
                    LogMaskUtil.maskKey(request.getIdempotencyKey()), idempotencyRecord.getTransactionId());
            return PaymentResponse.success(
                    idempotencyRecord.getTransactionId(),
                    idempotencyRecord.getAmount()
            );
        }

        try {
            recovery.validateAccounts(idempotencyRecord);
        } catch (CustomException invalidRequest) {
            idempotencyRepository.deleteById(idempotencyRecord.getId());
            throw invalidRequest;
        }

        BankApproval approval;
        try {
            approval = externalBankService.approve(idempotencyRecord.getBankReference(),
                    request.getFromAccountId(), request.getAmount());
        } catch (CustomException e) {
            if (e.getErrorCode() == ErrorCode.EXTERNAL_BANK_REJECTED
                    || e.getErrorCode() == ErrorCode.CIRCUIT_BREAKER_OPEN) {
                idempotencyRepository.deleteById(idempotencyRecord.getId());
            }
            throw e;
        }
        Long transactionId = recovery.completeApproved(idempotencyRecord, approval);
        return PaymentResponse.success(transactionId, request.getAmount());
    }

    /**
     * 멱등성 레코드 조회 또는 PROCESSING 상태로 신규 생성.
     *
     * 응답 정책:
     * - 기존 COMPLETED + 동일 요청: 캐시된 결과 그대로 반환 (재처리 없음)
     * - 기존 COMPLETED + 다른 요청: 409 IDEMPOTENCY_REQUEST_MISMATCH (위조 방지)
     * - 기존 PROCESSING + 동일 요청: 409 DUPLICATE_PAYMENT_REQUEST (처리 중 안내)
     * - 기존 PROCESSING + 다른 요청: 409 IDEMPOTENCY_REQUEST_MISMATCH (위조 방지)
     * - 신규: PROCESSING 상태로 saveAndFlush (unique constraint로 동시 중복 요청 차단)
     */
    private PaymentIdempotency getOrCreateIdempotencyRecord(PaymentRequest request) {
        PaymentIdempotency existing = idempotencyRepository
                .findByIdempotencyKeyAndExpiresAtAfter(request.getIdempotencyKey(), LocalDateTime.now())
                .orElse(null);

        if (existing != null) {
            // [공통] 요청 내용 불일치 → 즉시 거부 (COMPLETED/PROCESSING 모두 동일)
            if (!existing.matchesRequest(request.getFromAccountId(),
                    request.getToAccountId(), request.getAmount())) {
                // [보안] key 전체 출력 금지
            log.warn("[멱등성] 요청 불일치 - key={}, 기존amount={}, 요청amount={}",
                        LogMaskUtil.maskKey(request.getIdempotencyKey()),
                        existing.getRequestAmount(), request.getAmount());
                throw new CustomException(ErrorCode.IDEMPOTENCY_REQUEST_MISMATCH);
            }

            if (existing.isCompleted()) {
                return existing;  // 캐시된 완료 결과 반환
            }

            // PROCESSING + 동일 요청: 처리 중 중복 안내
            log.warn("[멱등성] 처리 중인 중복 요청 - key={}", LogMaskUtil.maskKey(request.getIdempotencyKey()));
            throw new CustomException(ErrorCode.DUPLICATE_PAYMENT_REQUEST);
        }

        try {
            return idempotencyRepository.saveAndFlush(
                    PaymentIdempotency.createProcessing(
                            request.getIdempotencyKey(),
                            request.getFromAccountId(),
                            request.getToAccountId(),
                            request.getAmount()
                    ));
        } catch (DataIntegrityViolationException e) {
            log.warn("[멱등성] 동시 중복 요청 차단 - key={}", LogMaskUtil.maskKey(request.getIdempotencyKey()));
            throw new CustomException(ErrorCode.DUPLICATE_PAYMENT_REQUEST);
        }
    }
}
