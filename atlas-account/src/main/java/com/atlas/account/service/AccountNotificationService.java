package com.atlas.account.service;

import com.atlas.account.dto.response.AccountResponse;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 알림 outbox(V9)에 기록된 인증 메일을 보낸다. worker 조립은 {@code atlas-application}이 맡는다(ADR-0102).
 *
 * <p>전달은 최소 한 번이다. SMTP가 받은 뒤 완료 기록 전에 프로세스가 죽으면 임대 만료 뒤 다시 보내고, 그때 새 토큰을
 * 발급하므로 앞 메일의 토큰은 무효가 된다(사용자가 재요청할 때와 같다).
 */
public interface AccountNotificationService {
    /** 기한이 된 행을 최대 {@code limit}건 처리한다. 처리할 행이 없으면 빈 목록이다. */
    List<AccountResponse.NotificationDelivery> deliverDue(int limit);

    /**
     * Kafka 경로(ADR-0169)의 생산 쪽. 기한이 된 행을 최대 {@code limit}건 청구해 {@code publisher}로 내보내고, 전부
     * 전달되면 행을 지운다. 전달이 실패하면 행은 남고 backoff로 다시 예약한다. 반환값은 내보낸 건수이고 실패는 예외로 알린다.
     */
    int relayDue(int limit, AccountNotificationPublisher publisher);

    /**
     * Kafka 경로의 소비 쪽. 계정의 현재 상태로 메일이 아직 필요한지 보고, 필요하면 새 토큰을 발급해 SMTP로 보낸다. 계정이 없거나
     * 목적이 잘못됐으면 {@link IllegalArgumentException}(재시도해도 같은 결과), 전송 실패는 그 예외를 그대로 던진다
     * (재시도 대상). 같은 요청을 두 번 부르면 메일이 두 통 나가므로 중복 제거는 호출자(inbox)의 몫이다.
     */
    AccountResponse.NotificationDelivery deliver(UUID accountId, String purpose, Instant requestedAt);

    AccountResponse.NotificationBacklog backlog();

    /** outbox 테이블의 autovacuum 판단용 dead/live 통계. */
    AccountResponse.NotificationOutboxStats outboxTableStats();
}
