package com.atlas.account.persistence.projection;

import com.atlas.account.model.AccountActionTokenPurpose;
import com.atlas.account.model.AccountSuspensionActionType;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class AccountProjections {
    private AccountProjections() {
    }

    public record AccountActionToken(UUID tokenId, UUID accountId, AccountActionTokenPurpose purpose,
            Instant expiresAt, Instant consumedAt) {
    }

    public record AccountMfaSecret(String encryptedSecret, Instant enabledAt) {
    }

    /** pg_stat_user_tables에서 읽은 알림 outbox dead/live tuple. */
    public record AccountNotificationOutboxStats(long deadTuples, long liveTuples) {
    }

    /** Kafka 경로의 소비 쪽이 전송 시점에 읽는 계정의 현재 상태. 수신 주소는 로그에 남지 않게 toString에서 가린다. */
    public record AccountNotificationRecipient(String email, boolean active, boolean emailVerified) {
        @Override
        public String toString() {
            return "AccountNotificationRecipient[email=[REDACTED], active=" + active + ", emailVerified="
                    + emailVerified + "]";
        }
    }

    public record AccountPrincipal(UUID accountId, String email, UUID buyerId, List<UUID> sellerIds) {
        public AccountPrincipal {
            sellerIds = List.copyOf(sellerIds);
        }

        public String buyerRef() {
            return buyerId == null ? null : buyerId.toString();
        }
    }

    /** 감사 기록 한 건입니다. */
    public record AccountSuspensionAction(AccountSuspensionActionType action, String idempotencyKey, String actor,
            String reason, Instant createdAt) {
    }

    /** 계정 소유의 아직 폐기되지 않은 refresh session family입니다. */
    public record ActiveRefreshFamily(UUID familyId, Instant createdAt, Instant expiresAt) {
    }

    /**
     * 임대를 잡은 알림 outbox 행과 전송 시점의 계정 상태.
     *
     * <p>수신 주소와 확인 여부는 outbox가 아니라 {@code user_account}에서 읽은 현재 값이다.
     */
    public record ClaimedAccountNotification(UUID accountId, AccountActionTokenPurpose purpose, UUID leaseOwner,
            int attempts, Instant requestedAt, String email, boolean active, boolean emailVerified) {
        @Override
        public String toString() {
            return "ClaimedAccountNotification[accountId=" + accountId + ", purpose=" + purpose + ", attempts="
                    + attempts + ", email=[REDACTED]]";
        }
    }

    public record RefreshTokenSession(UUID tokenId, UUID familyId, UUID accountId,
            Instant familyExpiresAt, Instant familyRevokedAt,
            Instant expiresAt, Instant consumedAt, Instant revokedAt) {
    }

    /** 이메일이 검증된 활성 Seller 계정을 조회한 값. 모듈 밖으로는 서비스가 응답 DTO로 바꿔 내보낸다. */
    public record VerifiedSellerAccount(UUID accountId, String email) {
    }
}
