package com.toss.cashback.domain.payment.reconciliation.controller;

import com.toss.cashback.domain.payment.reconciliation.service.BankStatementReconciliationService;
import jakarta.servlet.http.HttpServletRequest;
import com.toss.cashback.global.error.ErrorCode;
import com.toss.cashback.global.error.ErrorResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

@RestController
@RequiredArgsConstructor
public class BankStatementReconciliationController {
    private final BankStatementReconciliationService reconciliation;

    @PostMapping(path = "/api/v1/admin/reconciliation/bank-statements", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public BankStatementReconciliationService.Report reconcile(@RequestPart("file") MultipartFile file,
            @RequestParam String from,
            @RequestParam String until) {
        return reconciliation.reconcile(file, from, until);
    }

    @ExceptionHandler({MissingServletRequestParameterException.class, MissingServletRequestPartException.class,
            MethodArgumentTypeMismatchException.class})
    public ResponseEntity<ErrorResponse> invalidRequest(HttpServletRequest request) {
        return ResponseEntity.badRequest().body(
                ErrorResponse.of(ErrorCode.VALIDATION_FAILED, request.getRequestURI()));
    }
}
