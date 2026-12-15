package com.atlas.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.atlas.account.dto.response.AccountResponse;
import com.atlas.account.dto.request.AccountRequest;
import com.atlas.account.repository.AccountRepository;
import com.atlas.account.service.AccountService;
import com.atlas.support.SharedPostgresContainer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.UUID;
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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 운영자 계정 정지 API 의 계약을 고정합니다.
 *
 * <p>강조하는 것: 일반 사용자 토큰으로는 접근할 수 없어야 하고, 정지 직후 대상
 * 계정의 세션이 즉시 끊겨야 하며, 같은 idempotency-key 재시도가 감사 기록을
 * 중복시키지 않아야 합니다.
 */
@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
class AccountSuspensionOperatorIntegrationTest {
    private static final String OPERATOR = "operator";
    private static final String OPERATOR_PASSWORD = "operator-password-at-least-32-chars-long";

    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create()
            .withDatabaseName("atlas")
            .withUsername("atlas")
            .withPassword("atlas");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.account.suspension.operator.enabled", () -> "true");
        registry.add("atlas.account.suspension.operator.username", () -> OPERATOR);
        registry.add("atlas.account.suspension.operator.password", () -> OPERATOR_PASSWORD);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private AccountService accountService;
    @Autowired private AccountRepository accounts;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void releaseDoesNotReactivateSelfClosedAccount() throws Exception {
        String password = "long-enough-password-123";
        UUID accountId = newVerifiedAccount(password);
        accountService.closeAccount(accountId, password);

        mockMvc.perform(delete("/api/internal/accounts/{id}/suspension", accountId)
                        .with(httpBasic(OPERATOR, OPERATOR_PASSWORD))
                        .header("Idempotency-Key", "release-closed")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"operator attempted release\"}"))
                .andExpect(status().isNoContent());

        assertThat(jdbc.queryForObject(
                "SELECT status FROM user_account WHERE account_id = ?", String.class, accountId))
                .isEqualTo("DISABLED");
        assertThat(jdbc.queryForObject(
                "SELECT closed_at IS NOT NULL FROM user_account WHERE account_id = ?", Boolean.class, accountId))
                .isTrue();
    }

    /**
     * 같은 key에 다른 action을 보내면 첫 결과를 조용히 돌려주지 않고 409로 거절한다(EXP-185 R2).
     *
     * <p>고치기 전에는 정지에 쓴 key로 해제를 보내면 204를 돌려주면서 계정이 DISABLED로 남았다. 운영자는 해제가 됐다고
     * 읽지만 실제로는 아무 일도 일어나지 않는 응답이었다.
     */
    @Test
    void reusingASuspensionKeyForAnotherActionIsRejectedInsteadOfSilentlySucceeding() throws Exception {
        UUID accountId = newVerifiedAccount("long-enough-password-123");
        mockMvc.perform(post("/api/internal/accounts/{id}/suspension", accountId)
                        .with(httpBasic(OPERATOR, OPERATOR_PASSWORD))
                        .header("Idempotency-Key", "suspend-then-release")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"fraud\"}"))
                .andExpect(status().isNoContent());

        mockMvc.perform(delete("/api/internal/accounts/{id}/suspension", accountId)
                        .with(httpBasic(OPERATOR, OPERATOR_PASSWORD))
                        .header("Idempotency-Key", "suspend-then-release")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"fraud\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        assertThat(jdbc.queryForObject("SELECT status FROM user_account WHERE account_id = ?", String.class, accountId))
                .isEqualTo("DISABLED");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM account_suspension_action WHERE account_id = ?", Integer.class, accountId))
                .isEqualTo(1);
    }

    /**
     * 같은 key의 동시 요청에서 패자도 500이 아니라 204로 재생된다(EXP-185 R3).
     *
     * <p>고치기 전에는 선조회와 INSERT 사이에 경쟁이 생겨 패자가 unique 위반으로 500 INTERNAL_ERROR를 받았다
     * (16-way 중 8건).
     */
    @Test
    void concurrentSuspensionsWithOneKeyAllSucceedAndLeaveOneAuditRow() throws Exception {
        UUID accountId = newVerifiedAccount("long-enough-password-123");
        int attempts = 8;
        ExecutorService pool = Executors.newFixedThreadPool(attempts);
        CyclicBarrier barrier = new CyclicBarrier(attempts);
        List<Integer> statuses = new ArrayList<>();
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < attempts; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    return mockMvc.perform(post("/api/internal/accounts/{id}/suspension", accountId)
                                    .with(httpBasic(OPERATOR, OPERATOR_PASSWORD))
                                    .header("Idempotency-Key", "concurrent-suspend")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"reason\":\"fraud\"}"))
                            .andReturn().getResponse().getStatus();
                }));
            }
            for (Future<Integer> future : futures) {
                statuses.add(future.get(60, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(statuses).containsOnly(204);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM account_suspension_action WHERE account_id = ?", Integer.class, accountId))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM user_account WHERE account_id = ?", String.class, accountId))
                .isEqualTo("DISABLED");
    }

    /** key 상한은 감사 테이블 컬럼 폭(128)이다. 넘치면 500이 아니라 400이다(EXP-185 R6). */
    @Test
    void aKeyLongerThanTheAuditColumnIsABadRequestNotAServerError() throws Exception {
        UUID accountId = newVerifiedAccount("long-enough-password-123");
        mockMvc.perform(post("/api/internal/accounts/{id}/suspension", accountId)
                        .with(httpBasic(OPERATOR, OPERATOR_PASSWORD))
                        .header("Idempotency-Key", "k".repeat(129))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"fraud\"}"))
                .andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM account_suspension_action WHERE account_id = ?", Integer.class, accountId))
                .isZero();
    }

    private UUID newVerifiedAccount(String password) {
        UUID accountId = accounts.createAccount("suspend-" + UUID.randomUUID() + "@example.com",
                passwordEncoder.encode(password)).orElseThrow();
        accounts.createBuyer(accountId);
        accounts.verifyEmail(accountId, Instant.now());
        return accountId;
    }

    @Test
    void suspensionCutsSessionsImmediatelyAndIsAudited() throws Exception {
        String password = "long-enough-password-123";
        UUID accountId = newVerifiedAccount(password);
        AccountResponse.Login session = accountService.login(new AccountRequest.Login(
                jdbc.queryForObject("SELECT email FROM user_account WHERE account_id = ?", String.class, accountId),
                password), "198.51.100.7");

        // 일반 사용자 토큰으로는 운영자 API 에 접근할 수 없다.
        mockMvc.perform(post("/api/internal/accounts/{id}/suspension", accountId)
                        .header("Authorization", "Bearer " + session.tokens().accessToken())
                        .header("Idempotency-Key", "user-token-attempt")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"attempt by user token\"}"))
                .andExpect(status().isUnauthorized());

        // 같은 운영자 체인이 정지 Seller 주문 환불 경로도 지킨다(ADR-0112). 계정에 연결되지 않은 Seller는 404다.
        String sellerRefund = "/api/internal/accounts/{id}/sellers/{sellerId}/orders/{orderId}/refund";
        mockMvc.perform(post(sellerRefund, accountId, UUID.randomUUID(), UUID.randomUUID())
                        .header("Authorization", "Bearer " + session.tokens().accessToken())
                        .header("Idempotency-Key", "user-token-refund"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post(sellerRefund, accountId, UUID.randomUUID(), UUID.randomUUID())
                        .with(httpBasic(OPERATOR, OPERATOR_PASSWORD))
                        .header("Idempotency-Key", "unlinked-seller-refund"))
                .andExpect(status().isNotFound());

        // 사유가 비어 있으면 거부된다.
        mockMvc.perform(post("/api/internal/accounts/{id}/suspension", accountId)
                        .with(httpBasic(OPERATOR, OPERATOR_PASSWORD))
                        .header("Idempotency-Key", "blank-reason")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"   \"}"))
                .andExpect(status().isBadRequest());

        // 정상 정지.
        mockMvc.perform(post("/api/internal/accounts/{id}/suspension", accountId)
                        .with(httpBasic(OPERATOR, OPERATOR_PASSWORD))
                        .header("Idempotency-Key", "suspend-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"fraud report #42\"}"))
                .andExpect(status().isNoContent());

        // 대상 계정의 세션이 즉시 끊긴다.
        mockMvc.perform(get("/api/auth/sessions")
                        .header("Authorization", "Bearer " + session.tokens().accessToken()))
                .andExpect(status().isUnauthorized());

        // 감사 기록이 남는다.
        mockMvc.perform(get("/api/internal/accounts/{id}/suspension/history", accountId)
                        .with(httpBasic(OPERATOR, OPERATOR_PASSWORD)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].action").value("SUSPEND"))
                .andExpect(jsonPath("$[0].reason").value("fraud report #42"))
                .andExpect(jsonPath("$[0].actor").isNotEmpty());

        // 같은 키로 다시 요청해도 감사 기록이 늘지 않는다.
        mockMvc.perform(post("/api/internal/accounts/{id}/suspension", accountId)
                        .with(httpBasic(OPERATOR, OPERATOR_PASSWORD))
                        .header("Idempotency-Key", "suspend-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"fraud report #42\"}"))
                .andExpect(status().isNoContent());
        Integer recorded = jdbc.queryForObject(
                "SELECT count(*) FROM account_suspension_action WHERE account_id = ?", Integer.class, accountId);
        assertThat(recorded).isEqualTo(1);

        // 해제하면 다시 로그인할 수 있다.
        mockMvc.perform(delete("/api/internal/accounts/{id}/suspension", accountId)
                        .with(httpBasic(OPERATOR, OPERATOR_PASSWORD))
                        .header("Idempotency-Key", "release-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"false positive\"}"))
                .andExpect(status().isNoContent());
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + jdbc.queryForObject(
                                "SELECT email FROM user_account WHERE account_id = ?", String.class, accountId)
                                + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk());
    }
}
