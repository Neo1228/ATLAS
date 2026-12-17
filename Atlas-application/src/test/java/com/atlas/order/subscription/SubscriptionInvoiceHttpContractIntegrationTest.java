package com.atlas.order.subscription;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.atlas.account.dto.request.AccountRequest;
import com.atlas.account.repository.AccountRepository;
import com.atlas.account.service.AccountService;
import com.atlas.support.SharedPostgresContainer;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
class SubscriptionInvoiceHttpContractIntegrationTest {
    private static final String PATH = "/api/internal/payment/recovery/subscription-invoices/{id}";
    private static final String SKIP = "/api/buyers/{buyer}/subscriptions/{id}/skip";
    private static final String OPERATOR = "recovery-operator";
    private static final String PASSWORD = "local-test-operator-secret-at-least-32-characters";

    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.hikari.connection-init-sql", () -> "SET lock_timeout TO '200ms'");
        registry.add("atlas.subscription.strict-transitions", () -> "true");
        registry.add("atlas.subscription.billing.enabled", () -> "false");
        registry.add("atlas.payment.recovery.worker.enabled", () -> "false");
        registry.add("atlas.payment.recovery.operator.enabled", () -> "true");
        registry.add("atlas.payment.recovery.operator.username", () -> OPERATOR);
        registry.add("atlas.payment.recovery.operator.password", () -> PASSWORD);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AccountRepository accounts;
    @Autowired private AccountService accountService;
    @Autowired private PasswordEncoder passwordEncoder;
    private SubscriptionRows rows;

    @BeforeEach
    void setUp() {
        rows = new SubscriptionRows(jdbc);
    }

    @Test
    void operatorAuthenticationPrecedesLookupAndInvalidInputsHaveNoEffect() throws Exception {
        UUID invoice = SubscriptionRows.openInvoice(jdbc, "fixture");
        mvc.perform(post(PATH + "/paid", invoice)).andExpect(status().isUnauthorized());
        mvc.perform(post(PATH + "/failed", invoice).header("Idempotency-Key", "known"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(PATH + "/paid", invoice).with(httpBasic(OPERATOR, PASSWORD)))
                .andExpect(status().isBadRequest());
        for (String invalid : List.of(" ", "a b", "a\tb", "x".repeat(129))) {
            mvc.perform(failure(invoice, invalid, "DECLINED")).andExpect(status().isBadRequest());
        }
        mvc.perform(failure(invoice, "known", "x".repeat(65))).andExpect(status().isBadRequest());
        mvc.perform(failure(invoice, "known", " ")).andExpect(status().isBadRequest());
        mvc.perform(failure(UUID.randomUUID(), "known", "DECLINED")).andExpect(status().isNotFound());
        assertThat(rows.attempts(invoice)).isZero();
    }

    @Test
    void onlyTheOwnerCanSkipTheDisplayedPeriodOnce() throws Exception {
        String email = "skip-" + UUID.randomUUID() + "@example.com";
        String password = "local-buyer-password-123";
        UUID account = accounts.createAccount(email, passwordEncoder.encode(password)).orElseThrow();
        accounts.createBuyer(account);
        accounts.verifyEmail(account, Instant.now());
        String bearer = "Bearer " + accountService.login(new AccountRequest.Login(email, password), "198.51.100.34")
                .tokens().accessToken();
        String owner = accountService.buyerRef(account);
        UUID id = rows.create(owner, SubscriptionRows.START);
        String expected = SubscriptionRows.START.toString();
        mvc.perform(post(SKIP, "foreign", id).header("Authorization", bearer)
                .param("expectedPeriodStart", expected)).andExpect(status().isForbidden());
        mvc.perform(post(SKIP, owner, rows.create("foreign", SubscriptionRows.START)).header("Authorization", bearer)
                .param("expectedPeriodStart", expected)).andExpect(status().isNotFound());
        mvc.perform(post(SKIP, owner, id).header("Authorization", bearer)).andExpect(status().isBadRequest());
        mvc.perform(post(SKIP, owner, id).header("Authorization", bearer)
                .param("expectedPeriodStart", "not-an-instant")).andExpect(status().isBadRequest());
        mvc.perform(post(SKIP, owner, id).header("Authorization", bearer)
                .param("expectedPeriodStart", expected)).andExpect(status().isOk());
        mvc.perform(post(SKIP, owner, id).header("Authorization", bearer)
                .param("expectedPeriodStart", expected)).andExpect(status().isConflict());
    }

    private static MockHttpServletRequestBuilder failure(UUID id, String key, String code) {
        return post(PATH + "/failed", id).with(httpBasic(OPERATOR, PASSWORD)).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"failureCode":"%s"}
                        """.formatted(code));
    }
}
