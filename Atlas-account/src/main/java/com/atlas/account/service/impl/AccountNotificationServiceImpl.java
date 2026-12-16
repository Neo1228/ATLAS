package com.atlas.account.service.impl;

import com.atlas.account.dto.response.AccountResponse;
import com.atlas.account.model.AccountActionTokenPurpose;
import com.atlas.account.model.AccountNotificationOutcome;
import com.atlas.account.model.AccountNotificationStatus;
import com.atlas.account.persistence.projection.AccountProjections.AccountNotificationRecipient;
import com.atlas.account.persistence.projection.AccountProjections.ClaimedAccountNotification;
import com.atlas.account.repository.AccountNotificationRepository;
import com.atlas.account.repository.AccountRepository;
import com.atlas.account.service.AccountEmailSender;
import com.atlas.account.service.AccountNotificationPublisher;
import com.atlas.account.service.AccountNotificationService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 알림 outbox 행을 하나씩 청구해 토큰을 발급하고 SMTP로 보낸다(ADR-0102, EXP-113).
 *
 * <p>순서: (1) 한 transaction에서 임대를 잡고 계정 상태를 확인한 뒤 토큰을 발급해 커밋, (2) transaction 밖에서 전송,
 * (3) 성공이면 행을 지우고 실패면 지수 backoff로 재예약하거나 최대 횟수 뒤 FAILED로 남긴다. SMTP 호출은 DB 연결을
 * 쥐지 않는다. (1)과 (3) 사이에 프로세스가 죽으면 임대 만료 뒤 다른 worker가 다시 잡아 새 토큰으로 보낸다.
 * 한 번에 한 행만 청구하므로 임대는 메일 한 통의 최대 전송 시간(SMTP timeout 합)만 덮으면 된다.
 */
@Service
public class AccountNotificationServiceImpl implements AccountNotificationService {
    private static final Logger LOGGER = LoggerFactory.getLogger(AccountNotificationServiceImpl.class);
    private final AccountNotificationRepository notifications;
    private final AccountEmailSender emailSender;
    private final ActionTokenIssuer actionTokens;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final Duration leaseDuration;
    private final Duration initialBackoff;
    private final Duration maxBackoff;
    private final int maxAttempts;

    public AccountNotificationServiceImpl(AccountNotificationRepository notifications, AccountRepository accounts,
            AccountEmailSender emailSender, PlatformTransactionManager transactionManager, Clock clock,
            @Value("${atlas.account.notification.lease-duration:PT2M}") Duration leaseDuration,
            @Value("${atlas.account.notification.retry.initial-backoff:PT5S}") Duration initialBackoff,
            @Value("${atlas.account.notification.retry.max-backoff:PT5M}") Duration maxBackoff,
            @Value("${atlas.account.notification.retry.max-attempts:10}") int maxAttempts) {
        if (leaseDuration.isNegative() || leaseDuration.isZero() || initialBackoff.isNegative()
                || maxBackoff.compareTo(initialBackoff) < 0 || maxAttempts < 1) {
            throw new IllegalArgumentException("account notification retry settings are invalid");
        }
        this.notifications = Objects.requireNonNull(notifications);
        this.emailSender = Objects.requireNonNull(emailSender);
        this.actionTokens = new ActionTokenIssuer(accounts, clock);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.clock = Objects.requireNonNull(clock);
        this.leaseDuration = leaseDuration;
        this.initialBackoff = initialBackoff;
        this.maxBackoff = maxBackoff;
        this.maxAttempts = maxAttempts;
    }

    @Override
    public List<AccountResponse.NotificationDelivery> deliverDue(int limit) {
        List<AccountResponse.NotificationDelivery> deliveries = new ArrayList<>();
        for (int processed = 0; processed < limit; processed++) {
            Claim claim = transactions.execute(status -> claimAndIssue());
            if (claim == null) break;
            AccountNotificationOutcome outcome = send(claim);
            deliveries.add(new AccountResponse.NotificationDelivery(outcome.name().toLowerCase(Locale.ROOT),
                    outcome == AccountNotificationOutcome.SENT,
                    Duration.between(claim.row().requestedAt(), clock.instant())));
        }
        return deliveries;
    }

    @Override
    public int relayDue(int limit, AccountNotificationPublisher publisher) {
        List<ClaimedAccountNotification> claimed = new ArrayList<>();
        for (int count = 0; count < limit; count++) {
            ClaimedAccountNotification row = transactions.execute(status ->
                    notifications.claimNext(UUID.randomUUID(), leaseDuration).orElse(null));
            if (row == null) break;
            claimed.add(row);
        }
        if (claimed.isEmpty()) return 0;
        try {
            publisher.publish(claimed.stream().map(AccountNotificationServiceImpl::toRequest).toList());
        } catch (RuntimeException failure) {
            // Kafka publish 실패는 SMTP 전달 실패가 아니다. claimNext가 올린 attempts를 되돌려 행을 재대기시킨다.
            // 전달 여부를 알 수 없는 행을 지우지 않으므로 브로커 복구 뒤 다시 relay되고 inbox가 중복을 거른다.
            claimed.forEach(row -> {
                if (!notifications.requeueAfterPublishFailure(row.accountId(), row.purpose(), row.leaseOwner(),
                        backoff(row.attempts()), failure.getClass().getSimpleName())) {
                    LOGGER.warn("Account notification publish requeue lost lease; purpose={}, accountId={}",
                            row.purpose(), row.accountId());
                }
            });
            throw failure;
        }
        // complete가 false이면 임대가 끝나 다른 relay가 같은 행을 다시 청구한 것이다. 같은 eventId라 중복은 inbox가 거른다.
        claimed.forEach(row -> notifications.complete(row.accountId(), row.purpose(), row.leaseOwner()));
        return claimed.size();
    }

    @Override
    public AccountResponse.NotificationDelivery deliver(UUID accountId, String purposeName, Instant requestedAt) {
        AccountActionTokenPurpose purpose;
        try {
            purpose = AccountActionTokenPurpose.valueOf(purposeName);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new IllegalArgumentException("account notification purpose is invalid");
        }
        DeliveryClaim claim = transactions.execute(status -> {
            AccountNotificationRecipient recipient = notifications.findRecipient(accountId)
                    .orElseThrow(() -> new IllegalArgumentException("account notification target does not exist"));
            if (!stillWanted(recipient.active(), recipient.emailVerified(), purpose)) return null;
            String token = actionTokens.issueForRequest(accountId, purpose, requestedAt);
            return token == null ? null : new DeliveryClaim(recipient.email(), token);
        });
        AccountNotificationOutcome outcome = AccountNotificationOutcome.SKIPPED;
        if (claim != null) {
            try {
                ActionTokenIssuer.send(emailSender, purpose, claim.email(), claim.token());
                outcome = AccountNotificationOutcome.SENT;
            } catch (RuntimeException failure) {
                discardFailureToken(accountId, purpose, claim.token(), failure);
                throw failure;
            }
        }
        return new AccountResponse.NotificationDelivery(outcome.name().toLowerCase(Locale.ROOT),
                outcome == AccountNotificationOutcome.SENT, Duration.between(requestedAt, clock.instant()));
    }

    private static AccountResponse.NotificationRequest toRequest(ClaimedAccountNotification row) {
        long micros = ChronoUnit.MICROS.between(Instant.EPOCH, row.requestedAt());
        return new AccountResponse.NotificationRequest(row.accountId() + ":" + row.purpose() + ":" + micros,
                row.accountId(), row.purpose().name(), row.requestedAt());
    }

    @Override
    public AccountResponse.NotificationBacklog backlog() {
        Instant now = clock.instant();
        Duration oldest = notifications.oldestPendingRequestedAt()
                .map(requestedAt -> Duration.between(requestedAt, now))
                .filter(age -> !age.isNegative())
                .orElse(Duration.ZERO);
        return new AccountResponse.NotificationBacklog(notifications.countByStatus(AccountNotificationStatus.PENDING),
                notifications.countByStatus(AccountNotificationStatus.FAILED), oldest);
    }

    @Override
    public AccountResponse.NotificationOutboxStats outboxTableStats() {
        var stats = notifications.outboxTableStats();
        return new AccountResponse.NotificationOutboxStats(stats.deadTuples(), stats.liveTuples());
    }

    private Claim claimAndIssue() {
        ClaimedAccountNotification row = notifications.claimNext(UUID.randomUUID(), leaseDuration)
                .orElse(null);
        if (row == null) return null;
        if (!stillWanted(row)) return new Claim(row, null);
        return new Claim(row, actionTokens.issueForRequest(row.accountId(), row.purpose(), row.requestedAt()));
    }

    /** 요청 뒤 계정이 비활성이 됐거나 확인 상태가 바뀌어 메일이 더는 의미 없으면 보내지 않는다. */
    private static boolean stillWanted(ClaimedAccountNotification row) {
        return stillWanted(row.active(), row.emailVerified(), row.purpose());
    }

    private static boolean stillWanted(boolean active, boolean emailVerified, AccountActionTokenPurpose purpose) {
        if (!active) return false;
        return purpose == AccountActionTokenPurpose.PASSWORD_RESET ? emailVerified : !emailVerified;
    }

    private AccountNotificationOutcome send(Claim claim) {
        ClaimedAccountNotification row = claim.row();
        if (claim.token() == null) {
            return notifications.complete(row.accountId(), row.purpose(), row.leaseOwner())
                    ? AccountNotificationOutcome.SKIPPED : AccountNotificationOutcome.STALE_CLAIM;
        }
        try {
            ActionTokenIssuer.send(emailSender, row.purpose(), row.email(), claim.token());
        } catch (RuntimeException failure) {
            discardFailureToken(row.accountId(), row.purpose(), claim.token(), failure);
            return recordFailure(row, failure);
        }
        return notifications.complete(row.accountId(), row.purpose(), row.leaseOwner())
                ? AccountNotificationOutcome.SENT : AccountNotificationOutcome.STALE_CLAIM;
    }

    private void discardFailureToken(UUID accountId, AccountActionTokenPurpose purpose, String token,
            RuntimeException failure) {
        try {
            actionTokens.discard(accountId, purpose, token);
        } catch (RuntimeException discardFailure) {
            failure.addSuppressed(discardFailure);
        }
    }

    private AccountNotificationOutcome recordFailure(ClaimedAccountNotification row, RuntimeException failure) {
        // 메시지에는 수신 주소가 섞일 수 있어 예외 종류만 남긴다.
        String failureType = failure.getClass().getSimpleName();
        LOGGER.warn("Account notification delivery failed; purpose={}, attempt={}, failureType={}",
                row.purpose(), row.attempts(), failureType);
        if (row.attempts() >= maxAttempts) {
            return notifications.markFailed(row.accountId(), row.purpose(), row.leaseOwner(), failureType)
                    ? AccountNotificationOutcome.FAILED : AccountNotificationOutcome.STALE_CLAIM;
        }
        return notifications.reschedule(row.accountId(), row.purpose(), row.leaseOwner(),
                backoff(row.attempts()), failureType)
                ? AccountNotificationOutcome.RETRY_SCHEDULED : AccountNotificationOutcome.STALE_CLAIM;
    }

    /** 1회 실패 뒤 initial, 이후 두 배씩, max에서 멈춘다. */
    Duration backoff(int attempts) {
        Duration delay = initialBackoff;
        for (int attempt = 1; attempt < attempts && delay.compareTo(maxBackoff) < 0; attempt++) {
            delay = delay.multipliedBy(2);
        }
        return delay.compareTo(maxBackoff) > 0 ? maxBackoff : delay;
    }

    /** Kafka 경로에서 보낼 메일의 수신 주소와 이번에 발급한 평문 토큰(메모리에만 있다). */
    private record DeliveryClaim(String email, String token) {
        @Override
        public String toString() {
            return "DeliveryClaim[email=[REDACTED], token=[REDACTED]]";
        }
    }

    /** 청구한 행과, 보낼 경우 이번에 발급한 평문 토큰(메모리에만 있다). */
    private record Claim(ClaimedAccountNotification row, String token) {
        @Override
        public String toString() {
            return "Claim[accountId=" + row.accountId() + ", purpose=" + row.purpose() + ", token=[REDACTED]]";
        }
    }
}
