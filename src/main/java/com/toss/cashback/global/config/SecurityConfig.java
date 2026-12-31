package com.toss.cashback.global.config;

import jakarta.servlet.DispatcherType;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandlerImpl;
import org.springframework.security.web.authentication.www.BasicAuthenticationEntryPoint;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.XorCsrfTokenRequestAttributeHandler;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Configuration
@EnableWebSecurity
@EnableConfigurationProperties(SecurityConfig.AdminOperators.class)
public class SecurityConfig {

    private static final String ADMIN = "/api/v1/admin";
    private static final String READ = "RECOVERY_READ";
    private static final String REQUEST = "RECOVERY_REQUEST";
    private static final String APPROVE = "RECOVERY_APPROVE";

    @Bean
    @Order(1)
    public SecurityFilterChain adminChain(HttpSecurity http, AdminOperators config) throws Exception {
        var basic = new BasicAuthenticationEntryPoint();
        basic.setRealmName("PG recovery");
        basic.afterPropertiesSet();

        var tokens = new CookieCsrfTokenRepository();
        tokens.setCookiePath(ADMIN);
        tokens.setCookieCustomizer(cookie -> cookie.httpOnly(true).sameSite("Strict"));
        var csrf = new CsrfFilter(tokens);
        csrf.setRequestHandler(new XorCsrfTokenRequestAttributeHandler());
        var denied = new AccessDeniedHandlerImpl();
        csrf.setAccessDeniedHandler((request, response, failure) -> {
            if (SecurityContextHolder.getContext().getAuthentication() == null) {
                basic.commence(request, response,
                        new AuthenticationCredentialsNotFoundException(
                                "Authentication required"));
            } else {
                denied.handle(request, response, failure);
            }
        });

        http.securityMatcher(ADMIN, ADMIN + "/**");
        if (config.requireHttps()) {
            http.requiresChannel(channel -> channel.anyRequest().requiresSecure());
        }
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .addFilterAfter(csrf, BasicAuthenticationFilter.class)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authenticationManager(new ProviderManager(adminAuthentication(config)))
                .httpBasic(authentication -> authentication.authenticationEntryPoint(basic))
                .exceptionHandling(errors -> errors.authenticationEntryPoint(basic))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, ADMIN + "/csrf").hasAnyAuthority(READ, REQUEST, APPROVE)
                        .requestMatchers(HttpMethod.GET,
                                ADMIN + "/payments/*/recovery-history",
                                ADMIN + "/payments/*/audit",
                                ADMIN + "/recoveries/failed",
                                ADMIN + "/recoveries/approvals/*",
                                ADMIN + "/recoveries/approvals/*/audit").hasAuthority(READ)
                        .requestMatchers(HttpMethod.POST,
                                ADMIN + "/reconciliation/bank-statements").hasAuthority(READ)
                        .requestMatchers(HttpMethod.POST, ADMIN + "/payments/*/recover").hasAuthority(REQUEST)
                        .requestMatchers(HttpMethod.POST,
                                ADMIN + "/recoveries/approvals/*/approve").hasAuthority(APPROVE)
                        .anyRequest().denyAll())
                .build();
    }

    @Bean
    @Order(2)
    public SecurityFilterChain paymentChain(HttpSecurity http) throws Exception {
        return http.csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers("/actuator/health", "/actuator/info").permitAll()
                        .requestMatchers("/api/v1/**").permitAll()
                        .anyRequest().denyAll())
                .build();
    }

    private DaoAuthenticationProvider adminAuthentication(AdminOperators config) {
        Set<String> configuredNames = new HashSet<>();
        var users = config.operators().stream().map(operator -> {
            if (operator.username() == null || !operator.username().matches("[a-z0-9][a-z0-9._-]{0,63}")
                    || !configuredNames.add(operator.username())) {
                throw new IllegalArgumentException("Administrator usernames must be unique lowercase identifiers");
            }
            if (operator.passwordHash() == null
                    || !operator.passwordHash().matches("\\$2[aby]\\$\\d{2}\\$[./A-Za-z0-9]{53}")) {
                throw new IllegalArgumentException("Administrator credentials require a BCrypt password hash");
            }
            var authorities = operator.authorities();
            if (authorities == null || authorities.isEmpty()
                    || !Set.of(READ, REQUEST, APPROVE).containsAll(authorities)) {
                throw new IllegalArgumentException("Administrator authorities must be configured explicitly");
            }
            return User.withUsername(operator.username()).password(operator.passwordHash())
                    .authorities(authorities.toArray(String[]::new)).build();
        }).toList();

        var provider = new DaoAuthenticationProvider();
        provider.setUserDetailsService(new InMemoryUserDetailsManager(users));
        provider.setPasswordEncoder(new BCryptPasswordEncoder());
        return provider;
    }

    @ConfigurationProperties(prefix = "cashback.admin")
    public record AdminOperators(List<Operator> operators, Boolean requireHttps) {
        public AdminOperators {
            operators = operators == null ? List.of() : List.copyOf(operators);
            requireHttps = requireHttps == null || requireHttps;
        }

        public record Operator(String username, String passwordHash, List<String> authorities) {
            @Override
            public String toString() {
                return "Operator[username=" + username + ", authorities=" + authorities + "]";
            }
        }
    }
}
