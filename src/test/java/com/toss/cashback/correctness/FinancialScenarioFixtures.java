package com.toss.cashback.correctness;

import com.toss.cashback.domain.account.entity.Account;
import com.toss.cashback.domain.account.repository.AccountRepository;
import com.toss.cashback.domain.settlement.entity.MerchantSettlementPolicy;
import com.toss.cashback.domain.settlement.repository.MerchantSettlementPolicyRepository;
import com.toss.cashback.global.error.CustomException;
import com.toss.cashback.global.error.ErrorCode;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

final class FinancialScenarioFixtures {

    static final long OPENING_BALANCE = 1_000_000;

    // Independent expected amounts, including half-even boundaries in both directions.
    private static final List<Amounts> TAXABLE = List.of(
            new Amounts(10_000, 350, 35),
            new Amounts(10_100, 354, 35),
            new Amounts(10_300, 360, 36),
            new Amounts(10_430, 365, 36),
            new Amounts(10_720, 375, 38)
    );
    private static final Amounts VAT_EXEMPT = new Amounts(1_020, 26, 0);

    private final AccountRepository accounts;
    private final MerchantSettlementPolicyRepository policies;

    FinancialScenarioFixtures(AccountRepository accounts, MerchantSettlementPolicyRepository policies) {
        this.accounts = accounts;
        this.policies = policies;
    }

    long buyer() {
        return account("buyer", OPENING_BALANCE);
    }

    Merchant merchant(boolean dueToday) {
        long id = account("merchant", 0);
        BigDecimal rate = new BigDecimal(dueToday ? "0.0350" : "0.0250");
        int cycleDays = dueToday ? 0 : 2;
        policies.saveAndFlush(MerchantSettlementPolicy.create(id, rate, dueToday, cycleDays));
        return new Merchant(id, rate, dueToday, cycleDays);
    }

    Purchase purchase(long buyer, Merchant merchant, int fixture) {
        Amounts amounts = merchant.dueToday()
                ? TAXABLE.get(fixture % TAXABLE.size()) : VAT_EXEMPT;
        return new Purchase(UUID.randomUUID().toString(), buyer, merchant, amounts);
    }

    private Long account(String role, long balance) {
        return accounts.saveAndFlush(Account.builder()
                .accountNumber(role + "-" + UUID.randomUUID())
                .ownerName("synthetic " + role)
                .balance(balance)
                .build()).getId();
    }

    record Merchant(long accountId, BigDecimal feeRate, boolean vatIncluded, int cycleDays) {
        boolean dueToday() {
            return cycleDays == 0;
        }
    }

    record Amounts(long gross, long fee, long vat) {
        long net() {
            return gross - fee - vat;
        }
    }

    record Purchase(String key, long buyer, Merchant merchant, Amounts amounts) {
        Map<String, Object> request() {
            return Map.of("idempotencyKey", key, "fromAccountId", buyer,
                    "toAccountId", merchant.accountId(), "amount", amounts.gross());
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class BankFaultConfiguration {
        @Bean
        BankFaults financialBankFaults() {
            return new BankFaults();
        }
    }

    @Aspect
    @Order(Ordered.HIGHEST_PRECEDENCE + 10)
    static class BankFaults {
        enum Fault { CONFIRMED_DECLINE, RESPONSE_TIMEOUT_AFTER_COMMIT }

        private final Map<Long, Fault> nextByBuyer = new ConcurrentHashMap<>();

        void inject(long buyer, Fault fault) {
            nextByBuyer.put(buyer, fault);
        }

        @Around("execution(* com.toss.cashback.infrastructure.api.ExternalBankService+.approve("
                + "java.lang.String, java.lang.Long, java.lang.Long))")
        public Object apply(ProceedingJoinPoint request) throws Throwable {
            Fault fault = nextByBuyer.remove((Long) request.getArgs()[1]);
            if (fault == Fault.CONFIRMED_DECLINE) {
                throw new CustomException(ErrorCode.EXTERNAL_BANK_REJECTED);
            }
            Object approval = request.proceed();
            if (fault == Fault.RESPONSE_TIMEOUT_AFTER_COMMIT) {
                throw new CustomException(ErrorCode.EXTERNAL_BANK_TIMEOUT);
            }
            return approval;
        }
    }
}
