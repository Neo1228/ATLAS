# ADR-0131: 예약 이벤트 격리와 relay poison 처리

- 상태: 결정
- 날짜: 2026-12-07
- 이슈: [Issue #1051](https://github.com/Neo1228/ATLAS/issues/1051)
- 관련 결정: [ADR-0067](ADR-0067-event-log-kafka-relay.md), [ADR-0086](ADR-0086-relay-chunked-send-for-first-delivery-order.md)
- 참고: [Razorpay outbox dual writes](https://engineering.razorpay.com/achieving-reliable-dual-writes-in-distributed-systems-cb9ff3b9bfc1), [Alibaba Cloud message idempotence](https://www.alibabacloud.com/help/en/apsaramq-for-rabbitmq/use-cases/message-idempotence)

## 문제

- 예약 이벤트 relay는 cursor를 읽고, Kafka에 보내고, 성공 뒤 cursor를 전진하는 at-least-once 흐름
- 한 이벤트가 직렬화·payload 계약 문제로 **영구 실패**하면 cursor가 그 이벤트에 고정
- lag와 stalled metric은 보이지만, 운영자의 다음 이벤트 skip 수단 부재
- cursor 임의 재설정 시 앞 이벤트 전체 유실

## 결정

1. 운영자 전용 `quarantine-next` 추가
   - relay cursor의 **바로 다음** 이벤트 하나만 격리
   - relay lease 생존 시 거절
   - 이벤트 payload와 actor, reason, 시각을 `order_inventory_event_quarantine`에 보존
   - 같은 transaction에서 cursor를 그 이벤트로 전진
2. 자동 skip 미도입
   - 일시 장애와 poison은 코드 구분 불가
   - 운영자가 `atlas.order.inventory.event.relay.lag_events`·`stalled_seconds`를 보고 명시 승인
3. 격리 이벤트 삭제 0건
   - payload JSONB 보존으로 원인 분석과 수동 재생 근거 확보
   - 운영자 `POST /quarantined/{eventSeq}/replay`로 재전송
   - `replay_actor`·`replayed_at`을 기록하고 재호출은 기존 결과 반환
4. 관측
   - `atlas.order.inventory.event.relay.quarantined` gauge
   - `GET /api/internal/order-inventory/events/quarantined?limit=20`

## 대안과 절충

| 대안 | 근거 | 결정 |
| --- | --- | --- |
| 실패 횟수 기반 자동 skip | 일시 Kafka 장애도 poison으로 오인 | 기각 |
| cursor 재설정 | 앞 이벤트 유실 | 기각 |
| 별도 Kafka DLQ만 사용 | 앱 cursor가 계속 막힘 | 기각 |
| 운영자 1건 격리 + payload 보존 | 유실 범위 최소, 원인 보존 | 채택 |

## 결과와 한계

- poison 이벤트 하나 skip 시 그 이벤트의 consumer 효과 적용 0건
  - 이벤트 로그와 격리 행 payload로 후속 처리 판단
- 운영자 인증: 기존 internal service token 경로에 `X-Operator` 감사 식별자 추가
- 자동 탐지 미도입, replay는 운영자 명시 호출
- replay의 cursor 복원 0건. 오래된 이벤트를 다시 보내면 consumer aggregateVersion 방어 전제
- 단위·PostgreSQL 통합 테스트로 다음 이벤트만 격리되고 cursor 전진하는지 확인
- 미측정: 실제 poison payload의 탐지 시간, 운영자 개입 빈도
