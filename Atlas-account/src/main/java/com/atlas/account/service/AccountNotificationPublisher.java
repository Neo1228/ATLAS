package com.atlas.account.service;

import com.atlas.account.dto.response.AccountResponse;
import java.util.List;

/**
 * 청구한 알림 요청 묶음을 account 밖(Kafka 등)으로 내보낸다. account 모듈은 전송 수단을 모른다(ADR-0169).
 *
 * <p>모든 요청이 전달됐을 때만 정상 반환해야 한다. 하나라도 실패하면 예외를 던져야 하고, 그러면 서비스는 행을 지우지 않고
 * backoff로 다시 예약한다(최소 한 번 전달, 중복은 소비자 inbox가 거른다).
 */
public interface AccountNotificationPublisher {
    void publish(List<AccountResponse.NotificationRequest> batch);
}
