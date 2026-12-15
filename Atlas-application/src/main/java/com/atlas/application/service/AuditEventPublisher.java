package com.atlas.application.service;

import java.util.List;
import java.util.Map;

/**
 * 감사 이벤트 묶음을 DB 밖(Kafka)으로 내보낸다. 항목은 (partition key, JSON payload)이고 payload 계약은 relay worker가
 * 만든다. 모든 이벤트가 전달됐을 때만 정상 반환해야 하고, 하나라도 실패하면 예외를 던져 relay가 cursor를 옮기지 못하게
 * 한다(최소 한 번 전달, 중복은 소비자 inbox가 거른다).
 */
public interface AuditEventPublisher {
    void publishAudit(List<Map.Entry<String, String>> keyedPayloads);
}
