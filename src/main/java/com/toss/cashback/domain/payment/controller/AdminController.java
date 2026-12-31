package com.toss.cashback.domain.payment.controller;

import com.toss.cashback.domain.payment.audit.PaymentAuditService;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryApproval;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryAttempt;
import com.toss.cashback.domain.payment.recovery.entity.RecoveryAuditEvent;
import com.toss.cashback.domain.payment.recovery.service.RecoveryApprovalService;
import com.toss.cashback.domain.payment.recovery.service.RecoveryService;
import com.toss.cashback.global.error.CustomException;
import com.toss.cashback.global.error.ErrorCode;
import com.toss.cashback.global.error.ErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.net.URI;
import java.security.Principal;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/admin")
@RequiredArgsConstructor
public class AdminController {

    private final RecoveryService recoveryService;
    private final RecoveryApprovalService approvals;
    private final PaymentAuditService paymentAudit;

    @GetMapping("/payments/{transactionId}/audit")
    public PaymentAuditService.History getPaymentAudit(@PathVariable long transactionId,
            @RequestParam(defaultValue = "0") long afterTransactionId,
            @RequestParam(defaultValue = "0") long afterAdminId) {
        return paymentAudit.history(transactionId, afterTransactionId, afterAdminId);
    }

    @GetMapping("/csrf")
    public Map<String, String> csrf(CsrfToken token) {
        return Map.of("headerName", token.getHeaderName(), "token", token.getToken());
    }

    @PostMapping("/payments/{transactionId}/recover")
    public ResponseEntity<RecoveryApproval> requestRecovery(@PathVariable Long transactionId,
            @Valid @RequestBody RecoveryRequest request, Principal actor) {
        RecoveryApproval approval = approvals.request(transactionId, actor.getName(), request.reason());
        return ResponseEntity.accepted()
                .location(URI.create("/api/v1/admin/recoveries/approvals/" + approval.getId()))
                .body(approval);
    }

    @GetMapping("/recoveries/approvals/{approvalId}")
    public RecoveryApproval getApproval(@PathVariable Long approvalId) {
        return approvals.get(approvalId);
    }

    @PostMapping("/recoveries/approvals/{approvalId}/approve")
    public RecoveryApproval approveRecovery(@PathVariable Long approvalId, Principal actor) {
        return approvals.approve(approvalId, actor.getName());
    }

    @GetMapping("/recoveries/approvals/{approvalId}/audit")
    public List<RecoveryAuditEvent> getApprovalAudit(@PathVariable Long approvalId,
            @RequestParam(defaultValue = "0") long afterId) {
        if (afterId < 0) {
            throw new CustomException(ErrorCode.VALIDATION_FAILED);
        }
        return approvals.history(approvalId, afterId);
    }

    @GetMapping("/payments/{transactionId}/recovery-history")
    public List<RecoveryAttempt> getRecoveryHistory(@PathVariable Long transactionId) {
        return recoveryService.getRecoveryHistory(transactionId);
    }

    @GetMapping("/recoveries/failed")
    public List<RecoveryAttempt> getFailedRecoveries() {
        return recoveryService.getFailedRecoveries();
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    public ResponseEntity<ErrorResponse> invalidRequest(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(
                ErrorResponse.of(ErrorCode.VALIDATION_FAILED, request.getRequestURI()));
    }

    public record RecoveryRequest(@NotNull RecoveryApproval.Reason reason) {}
}
