package com.atlas.account.service.impl;

import com.atlas.account.model.AccountActionTokenPurpose;
import com.atlas.account.repository.AccountRepository;
import com.atlas.account.service.AccountEmailSender;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

/**
 * 이메일 확인·비밀번호 재설정 토큰을 발급하고 목적에 맞는 메일로 보낸다. 요청 경로(현행)와 outbox worker가 같이 쓴다.
 *
 * <p>평문 토큰은 반환값과 메일 본문에만 있고 DB에는 SHA-256 해시만 저장한다. 발급은 같은 목적의 이전 토큰을 소비 처리한다.
 */
final class ActionTokenIssuer {
    private static final Duration EMAIL_VERIFICATION_LIFETIME = Duration.ofHours(24);
    private static final Duration PASSWORD_RESET_LIFETIME = Duration.ofMinutes(30);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private final AccountRepository accounts;
    private final Clock clock;

    ActionTokenIssuer(AccountRepository accounts, Clock clock) {
        this.accounts = accounts;
        this.clock = clock;
    }

    /** 호출자의 transaction 안에서 새 토큰을 발급한다. */
    String issue(UUID accountId, AccountActionTokenPurpose purpose) {
        String token = newSecret();
        Instant now = clock.instant();
        accounts.replaceActionToken(accountId, purpose, sha256Hex(token), now, now.plus(lifetime(purpose)));
        return token;
    }

    /**
     * outbox·consumer가 받은 요청 시각을 기준으로 토큰을 발급한다. 더 최신 요청이 이미 토큰을
     * 만들었으면 null을 돌려준다. 메일 body·eventId에는 토큰을 넣지 않으므로 중복·역전 이벤트가
     * 새 토큰을 재발급해 최신 메일의 링크를 끊는 것을 막는다.
     */
    String issueForRequest(UUID accountId, AccountActionTokenPurpose purpose, Instant requestedAt) {
        if (requestedAt == null) throw new IllegalArgumentException("Notification requestedAt is required");
        String token = newSecret();
        Instant issuedAt = clock.instant();
        Instant expiresAt = issuedAt.plus(lifetime(purpose));
        return accounts.replaceActionTokenForRequest(accountId, purpose, sha256Hex(token), requestedAt, issuedAt,
                expiresAt) ? token : null;
    }

    /** SMTP 전송이 실패해 메일이 나가지 않은 토큰을 폐기한다. 같은 요청 재시도가 새 토큰을 발급하게 한다. */
    void discard(UUID accountId, AccountActionTokenPurpose purpose, String token) {
        if (token == null) return;
        accounts.discardActionToken(accountId, purpose, sha256Hex(token));
    }

    private static Duration lifetime(AccountActionTokenPurpose purpose) {
        return switch (purpose) {
            case EMAIL_VERIFICATION -> EMAIL_VERIFICATION_LIFETIME;
            case PASSWORD_RESET -> PASSWORD_RESET_LIFETIME;
        };
    }

    static void send(AccountEmailSender sender, AccountActionTokenPurpose purpose, String email, String token) {
        switch (purpose) {
            case EMAIL_VERIFICATION -> sender.sendVerification(email, token);
            case PASSWORD_RESET -> sender.sendPasswordReset(email, token);
        }
    }

    static String newSecret() {
        byte[] value = new byte[48];
        SECURE_RANDOM.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    static String sha256Hex(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }
}
