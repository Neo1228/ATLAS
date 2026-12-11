package com.atlas.account.persistence.projection;

/** Kafka 경로의 소비 쪽이 전송 시점에 읽는 계정의 현재 상태. 수신 주소는 로그에 남지 않게 toString에서 가린다. */
public record AccountNotificationRecipient(String email, boolean active, boolean emailVerified) {
    @Override
    public String toString() {
        return "AccountNotificationRecipient[email=[REDACTED], active=" + active + ", emailVerified=" + emailVerified
                + "]";
    }
}
