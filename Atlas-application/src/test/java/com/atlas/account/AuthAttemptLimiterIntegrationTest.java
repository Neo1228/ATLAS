package com.atlas.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.account.dto.request.AccountRequest;
import com.atlas.account.exception.AccountException;
import com.atlas.account.model.AuthAttemptScope.SubjectBucket;
import com.atlas.account.model.AuthAttemptScope;
import com.atlas.account.repository.AccountRepository;
import com.atlas.account.repository.AuthThrottleRepository;
import com.atlas.account.service.AccountService;
import com.atlas.account.service.AuthAttemptLimiter;
import com.atlas.account.service.impl.AuthAttemptLimiterImpl;
import com.atlas.support.SharedPostgresContainer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 인증 시도 제한을 실제 PostgreSQL에서 검증한다.
 *
 * <p>핵심 계약: 한도를 넘으면 <b>비밀번호 검증이 실행되지 않는다.</b> 그래야 PBKDF2 CPU 비용을
 * 공격자가 소비시키지 못한다. 그리고 응답은 실제 인증 실패와 구분되지 않아야 한다.
 */
@Testcontainers
@SpringBootTest
class AuthAttemptLimiterIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    private static final String ORIGIN = "198.51.100.42";
    private static final String PASSWORD = "long-enough-password-123";

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.auth.throttle.window", () -> "PT15M");
        properties.add("atlas.auth.throttle.subject-limit", () -> "3");
        properties.add("atlas.auth.throttle.origin-limit", () -> "100");
    }

    @Autowired private AccountRepository accounts;
    @Autowired private AccountService accountService;
    @Autowired private AuthAttemptLimiter limiter;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    @Test
    void repeatedWrongPasswordsLockTheSubjectAndStopPasswordHashing() {
        final String email = verifiedAccount();

        assertThatThrownBy(() -> accountService.login(new AccountRequest.Login(email, "wrong-password-1"), ORIGIN))
                .isInstanceOf(AccountException.class);
        assertThatThrownBy(() -> accountService.login(new AccountRequest.Login(email, "wrong-password-2"), ORIGIN))
                .isInstanceOf(AccountException.class);
        assertThatThrownBy(() -> accountService.login(new AccountRequest.Login(email, "wrong-password-3"), ORIGIN))
                .isInstanceOf(AccountException.class);

        assertThat(failures("LOGIN", email)).isEqualTo(3);

        // 한도를 넘은 뒤에는 올바른 비밀번호도 거절된다. 검증 전에 막히므로 CPU를 쓰지 않는다.
        long startedAt = System.nanoTime();
        assertThatThrownBy(() -> accountService.login(new AccountRequest.Login(email, PASSWORD), ORIGIN))
                .isInstanceOf(AccountException.class)
                .hasFieldOrPropertyWithValue("code", AccountException.Code.INVALID_CREDENTIALS);
        long elapsedNanos = System.nanoTime() - startedAt;

        // 실제 PBKDF2 검증 2회(약 100 ms)보다 확실히 짧아야 한다. 로컬 측정 기준의 느슨한 상한이다.
        assertThat(elapsedNanos).isLessThan(Duration.ofMillis(60).toNanos());
        assertThat(failures("LOGIN", email)).isEqualTo(3);
    }

    @Test
    void successfulLoginClearsTheFailureCounter() {
        String email = verifiedAccount();

        assertThatThrownBy(() -> accountService.login(new AccountRequest.Login(email, "wrong-password"), ORIGIN))
                .isInstanceOf(AccountException.class);
        assertThat(failures("LOGIN", email)).isEqualTo(1);

        accountService.login(new AccountRequest.Login(email, PASSWORD), ORIGIN);

        assertThat(failures("LOGIN", email)).isZero();
        // 초기화 후에는 다시 정상 로그인이 가능하다.
        assertThat(accountService.login(new AccountRequest.Login(email, PASSWORD), ORIGIN).mfaRequired()).isFalse();
    }

    @Test
    void correctPasswordsVerifiedAlongsideAWrongOneDoNotLockTheSubject() throws Exception {
        // 예약은 결과를 모르는 채 검증 전에 잡으므로 올바른 비밀번호도 검증 중에는 한 칸을 쓴다. 성공하면 ADR-0048
        // 결정 6대로 카운터를 지워 그 칸을 돌려줘야 한다. 돌려주지 않으면 올바른 로그인만으로 주체가 잠긴다.
        String email = verifiedAccount();
        List<String> passwords = List.of(PASSWORD, PASSWORD, "wrong-password");
        CyclicBarrier start = new CyclicBarrier(passwords.size());
        ExecutorService attempts = Executors.newFixedThreadPool(passwords.size());
        List<Future<Boolean>> results = new ArrayList<>();
        try {
            for (String password : passwords) {
                results.add(attempts.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    try {
                        accountService.login(new AccountRequest.Login(email, password), ORIGIN);
                        return true;
                    } catch (AccountException rejected) {
                        return false;
                    }
                }));
            }
            List<Boolean> loggedIn = new ArrayList<>();
            for (Future<Boolean> result : results) {
                loggedIn.add(result.get(30, TimeUnit.SECONDS));
            }
            assertThat(loggedIn).containsExactly(true, true, false);
        } finally {
            attempts.shutdownNow();
        }

        // 남을 수 있는 값은 마지막 성공보다 늦게 예약한 오답 1건뿐이다. 올바른 시도의 예약이 남으면 3이 되어 잠긴다.
        assertThat(failures("LOGIN", email)).isLessThanOrEqualTo(1);
        assertThat(accountService.login(new AccountRequest.Login(email, PASSWORD), ORIGIN).mfaRequired()).isFalse();
        assertThat(failures("LOGIN", email)).isZero();
    }

    @Test
    void expiredWindowReleasesTheSubjectWithoutOperatorAction() {
        String email = verifiedAccount();
        for (int attempt = 1; attempt <= 3; attempt++) {
            String wrongPassword = "wrong-password-" + attempt;
            assertThatThrownBy(() -> accountService.login(new AccountRequest.Login(email, wrongPassword), ORIGIN))
                    .isInstanceOf(AccountException.class);
        }
        assertThatThrownBy(() -> accountService.login(new AccountRequest.Login(email, PASSWORD), ORIGIN))
                .isInstanceOf(AccountException.class);

        // 창이 지난 상태를 재현한다. 잠금은 시간이 지나면 스스로 풀려야 한다.
        jdbc.update("""
                UPDATE auth_subject_bucket SET window_started_at = CURRENT_TIMESTAMP - INTERVAL '1 hour'
                WHERE scope = 'LOGIN'
                """);

        assertThat(accountService.login(new AccountRequest.Login(email, PASSWORD), ORIGIN).mfaRequired()).isFalse();
    }

    @Test
    void countersAreKeyedByDigestAndNeverStoreTheRawEmailOrAddress() {
        String email = verifiedAccount();
        assertThatThrownBy(() -> accountService.login(new AccountRequest.Login(email, "wrong-password"), ORIGIN))
                .isInstanceOf(AccountException.class);

        var rows = jdbc.queryForList("""
                SELECT subject_key, origin_key FROM auth_subject_bucket s
                LEFT JOIN auth_origin_bucket o ON TRUE
                """);
        assertThat(rows).isNotEmpty();
        for (var row : rows) {
            assertThat(String.valueOf(row.get("subject_key"))).doesNotContain(email);
            assertThat(String.valueOf(row.get("origin_key"))).doesNotContain(ORIGIN);
        }
    }

    @Test
    void originLimitIsSharedAcrossSubjectsSoOneSourceCannotSprayManyAccounts() {
        AuthAttemptLimiter strict = new AuthAttemptLimiterImpl(new AuthThrottleRepository(jdbc), transactionManager, Duration.ofMinutes(15), 100, 2);
        Instant now = Instant.now();
        String origin = "203.0.113." + UUID.randomUUID().toString().substring(0, 8);

        assertThat(strict.tryAcquire(AuthAttemptScope.LOGIN, "a@example.com", origin, now)).isTrue();
        assertThat(strict.tryAcquire(AuthAttemptScope.LOGIN, "b@example.com", origin, now)).isTrue();
        assertThat(strict.tryAcquire(AuthAttemptScope.LOGIN, "c@example.com", origin, now)).isFalse();
        // 다른 출처는 영향받지 않는다.
        assertThat(strict.tryAcquire(AuthAttemptScope.LOGIN, "d@example.com", "203.0.113.250", now)).isTrue();
    }

    @Test
    void mailRequestsStopSendingOnceTheOriginBudgetIsSpent() {
        AuthAttemptLimiter strict = new AuthAttemptLimiterImpl(new AuthThrottleRepository(jdbc), transactionManager, Duration.ofMinutes(15), 100, 1);
        Instant now = Instant.now();
        String origin = "192.0.2." + UUID.randomUUID().toString().substring(0, 8);

        assertThat(strict.tryAcquire(AuthAttemptScope.EMAIL, "one@example.com", origin, now)).isTrue();
        assertThat(strict.tryAcquire(AuthAttemptScope.EMAIL, "two@example.com", origin, now)).isFalse();
    }

    @Test
    void attemptsStillBeingVerifiedCannotPassTheSubjectLimitTogether() {
        // 검증(PBKDF2) 중인 시도는 결과가 나오기 전이다. 그 사이 들어온 시도가 같은 카운터 값을 읽고 모두
        // 통과하면 한도가 동시 시도 수만큼 늘어난다(EXP-118 H1). 결과를 기록하지 않고 tryAcquire만 이어서
        // 부르는 것이 "모두 검증 중"인 순간과 같다.
        AuthAttemptLimiter limited = new AuthAttemptLimiterImpl(new AuthThrottleRepository(jdbc), transactionManager,
                Duration.ofMinutes(15), 3, 100);
        Instant now = Instant.now();
        String subject = "in-flight-" + UUID.randomUUID() + "@example.com";
        int admitted = 0;
        for (int attempt = 0; attempt < 8; attempt++) {
            if (limited.tryAcquire(AuthAttemptScope.LOGIN, subject, "198.51.100." + attempt, now)) admitted++;
        }

        assertThat(admitted).isEqualTo(3);
    }

    @Test
    void correctLoginRefusedOnlyBecauseOthersAreStillBeingVerifiedSucceedsOnceTheyFinish() {
        // 받아들인 대가(ADR-0107, EXP-118 H1f): 한도만큼의 시도가 검증 중이면 그다음 시도는 비밀번호가 맞아도 검증 전에
        // 거절된다. 서버에서 기다렸다가 다시 예약하는 안은 거절된 시도마다 Tomcat 스레드를 쥐어 같은 인스턴스의 다른
        // 요청을 늦췄다. 대신 이 거절은 일시적이어야 한다. 검증 중이던 시도가 성공하면 카운터가 지워지고, 같은 사용자의
        // 다음 시도는 통과해 성공하며 카운터를 남기지 않는다.
        String email = verifiedAccount();
        Instant now = Instant.now();
        for (int inFlight = 0; inFlight < 3; inFlight++) {
            assertThat(limiter.tryAcquire(AuthAttemptScope.LOGIN, email, "198.51.100." + inFlight, now)).isTrue();
        }

        assertThatThrownBy(() -> accountService.login(new AccountRequest.Login(email, PASSWORD), ORIGIN))
                .isInstanceOf(AccountException.class)
                .hasFieldOrPropertyWithValue("code", AccountException.Code.INVALID_CREDENTIALS);
        assertThat(failures("LOGIN", email)).isEqualTo(3);

        // 검증 중이던 시도 하나가 성공으로 끝난다(AccountServiceImpl.login의 성공 경로와 같은 호출).
        limiter.resetSubject(SubjectBucket.LOGIN, email);

        assertThat(accountService.login(new AccountRequest.Login(email, PASSWORD), ORIGIN).mfaRequired()).isFalse();
        assertThat(failures("LOGIN", email)).isZero();
    }

    @Test
    void attemptRejectedByItsOriginDoesNotSpendTheSubjectLimit() {
        AuthAttemptLimiter limited = new AuthAttemptLimiterImpl(new AuthThrottleRepository(jdbc), transactionManager,
                Duration.ofMinutes(15), 3, 1);
        Instant now = Instant.now();
        String subject = "origin-spent-" + UUID.randomUUID() + "@example.com";
        String origin = "192.0.2." + UUID.randomUUID().toString().substring(0, 8);

        assertThat(limited.tryAcquire(AuthAttemptScope.LOGIN, subject, origin, now)).isTrue();
        assertThat(limited.tryAcquire(AuthAttemptScope.LOGIN, subject, origin, now)).isFalse();

        assertThat(failures("LOGIN", subject)).isEqualTo(1);
    }

    @Test
    void everyScopeIsStoredWithinTheBucketConstraints() {
        // 버킷 enum 값이 테이블 CHECK 제약과 어긋나면 PostgreSQL이 INSERT를 거절해 여기서 예외가 난다.
        AuthAttemptLimiter wide = new AuthAttemptLimiterImpl(new AuthThrottleRepository(jdbc), transactionManager,
                Duration.ofMinutes(15), 100, 100);
        Instant now = Instant.now();
        String subject = "scope-" + UUID.randomUUID();
        String key = AuthAttemptLimiterImpl.key(subject);

        for (AuthAttemptScope scope : AuthAttemptScope.values()) {
            assertThat(wide.tryAcquire(scope, subject, subject, now)).isTrue();
        }

        // MFA는 출처 제약에 값이 없어 LOGIN 출처 버킷을 같이 쓴다.
        assertThat(jdbc.queryForList("SELECT scope FROM auth_origin_bucket WHERE origin_key = ? ORDER BY scope",
                String.class, key)).containsExactly("EMAIL", "LOGIN");
        assertThat(jdbc.queryForList("SELECT scope FROM auth_subject_bucket WHERE subject_key = ? ORDER BY scope",
                String.class, key)).containsExactly("LOGIN", "MFA");

        for (SubjectBucket bucket : SubjectBucket.values()) {
            wide.resetSubject(bucket, subject);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_subject_bucket WHERE subject_key = ?",
                Integer.class, key)).isZero();
    }

    @Test
    void staleCountersArePurgedSoRowCountFollowsActiveSubjects() {
        String email = verifiedAccount();
        assertThatThrownBy(() -> accountService.login(new AccountRequest.Login(email, "wrong-password"), ORIGIN))
                .isInstanceOf(AccountException.class);
        assertThat(failures("LOGIN", email)).isEqualTo(1);

        int removed = limiter.purgeStale(Instant.now().plus(Duration.ofDays(1)), Duration.ofHours(1), 1000);

        assertThat(removed).isPositive();
        assertThat(failures("LOGIN", email)).isZero();
    }

    private int failures(String scope, String email) {
        return jdbc.query("""
                SELECT failures FROM auth_subject_bucket WHERE subject_key = ? AND scope = ?
                """, (row, number) -> row.getInt(1),
                AuthAttemptLimiterImpl.key(email.toLowerCase()), scope).stream().findFirst().orElse(0);
    }

    private String verifiedAccount() {
        String email = "throttle-" + UUID.randomUUID() + "@example.com";
        UUID accountId = accounts.createAccount(email, passwordEncoder.encode(PASSWORD)).orElseThrow();
        accounts.createBuyer(accountId);
        accounts.verifyEmail(accountId, Instant.now());
        return email;
    }
}
