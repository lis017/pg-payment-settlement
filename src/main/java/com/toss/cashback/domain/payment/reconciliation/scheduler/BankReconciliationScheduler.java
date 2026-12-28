package com.toss.cashback.domain.payment.reconciliation.scheduler;

import com.toss.cashback.domain.payment.reconciliation.service.BankReconciliationService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;

@Component
@RequiredArgsConstructor
public class BankReconciliationScheduler {
    private final BankReconciliationService reconciliation;

    @Value("${cashback.reconciliation.grace-period:PT5M}")
    private Duration gracePeriod;

    @Scheduled(cron = "${cashback.reconciliation.cron:0 15 3 * * *}")
    public void run() {
        reconciliation.reconcile(LocalDateTime.now().minus(gracePeriod));
    }
}
