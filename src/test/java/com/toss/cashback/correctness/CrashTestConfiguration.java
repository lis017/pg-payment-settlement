package com.toss.cashback.correctness;

import com.toss.cashback.CashbackSystemApplication;
import org.aspectj.lang.annotation.AfterReturning;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Before;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

@TestConfiguration(proxyBeanMethods = false)
public class CrashTestConfiguration {
    public static void main(String[] args) {
        var app = (ServletWebServerApplicationContext)
                new SpringApplication(CashbackSystemApplication.class, CrashTestConfiguration.class).run(args);
        System.out.println("PG_CRASH_TEST_READY=" + app.getWebServer().getPort());
    }

    @Bean
    CrashPoints crashPoints(@Value("${pg.crash.stage:NONE}") String stage) {
        return new CrashPoints(stage);
    }

    @Aspect
    public static class CrashPoints {
        private final String stage;

        CrashPoints(String stage) {
            this.stage = stage;
        }

        @Before("execution(* com.toss.cashback.infrastructure.api.ExternalBankService.approve(String, Long, Long))")
        public void beforeBank() {
            haltAt("BEFORE_BANK");
        }

        @AfterReturning("execution(* com.toss.cashback.infrastructure.api.ExternalBankService.approve(String, Long, Long))")
        public void afterBank() {
            haltAt("AFTER_BANK");
        }

        @AfterReturning("execution(* com.toss.cashback.domain.payment.service.PaymentService.executeTransfer(Long, Long, Long, Long, String))")
        public void afterTransfer() {
            haltAt("AFTER_TRANSFER");
        }

        private void haltAt(String point) {
            if (stage.equals(point)) {
                Runtime.getRuntime().halt(137);
            }
        }
    }
}
