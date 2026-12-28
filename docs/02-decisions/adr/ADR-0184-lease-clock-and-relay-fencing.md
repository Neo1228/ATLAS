# ADR-0184: 분산 lease 시계 기준과 relay fencing

- 상태: 채택
- 날짜: 2026-12-16
- 관련: [distributed-readiness](../distributed-readiness.md), [ADR-0168](ADR-0168-catalog-search-read-model-event-sync.md), [ADR-0177](ADR-0177-event-outbox-fencing-and-over-split-consolidation.md), [EXP-206](../../03-experiments/EXP-206-eda-distributed-hardening.md), [#1297](https://github.com/Neo1228/ATLAS/issues/1297), [#1308](https://github.com/Neo1228/ATLAS/issues/1308)

## 문제

- 상품 변경 outbox relay가 DB transaction 안에서 Kafka publish를 실행해 브로커 지연 동안 행 lock과 connection 점유, lease token fencing 없음
- Redis 전역 동시성 gate와 광고 빈도 제한 Lua가 노드 `System.currentTimeMillis()`를 lease score로 사용해 노드 시계 skew가 다른 노드의 활성 lease 삭제 가능
- checkout finalizer는 claim에 Java `Clock`, 만료 확인에 DB `clock_timestamp()`를 섞었고 한 lease를 세 상태 loop에 재사용
- 예약 웹훅 outbox는 lease 최악 시간에 connect timeout을 빠뜨리고 due/lease 시각에 `Instant.now()`를 사용했으며, fencing 실패를 성공처럼 기록
- payment 승인 만료 판정은 Java `Instant.now()`와 SQL `CURRENT_TIMESTAMP`가 섞여 있었고, admission expiry cursor는 BUSY pair를 건너뛴 채 전진해 지속 backlog에서 만료 starvation 가능
- 남은 직접 벽시계 호출(`PayPalBalanceReportOperatorServiceImpl`, `ReservationEventServiceImpl`, `ProductChangeEventConsumer`)이 테스트 결정성과 노드 간 순서 비교 저해

## 결정

1. **상품 변경 relay fencing**
   - V63 `product_change_event`에 `lease_token`, `lease_until` 추가; claim은 짧은 transaction에서 DB 시각으로 lease하고, Kafka publish는 transaction 밖에서 실행; `markPublished`/`releaseLease`는 token 일치 시에만 갱신; `event-id` header도 추가
2. **Redis 서버 시각**
   - 전역 동시성 gate와 광고 빈도 제한 Lua가 `redis.call('TIME')`을 사용해 lease score와 정리를 같은 시계로 계산
3. **DB 시계와 fencing 일관성**
   - checkout finalizer claim/renew/holds를 DB 시각으로 통일하고 상태 loop마다 새 claim과 항목별 renew
   - 예약 웹훅 outbox의 due 판정·lease·재시도 시각을 DB 시각으로 계산하고, connect+read+여유 기준 lease를 잡으며, delivered/retry/defer 반환값으로 stale lease를 로그에 기록
   - payment 승인 만료 판정과 `resumeExpiredApprovalWaits`에 같은 `Clock` 시각 전달
4. **admission expiry cursor**
   - 다른 인스턴스가 counter를 잡아 BUSY인 후보를 만나면 같은 tick의 cursor를 초기화해 다음 tick에서 다시 시도; 후보 window가 가득 차도 BUSY pair가 영구히 건너뛰어지는 일 없음
5. **직접 벽시계 제거**
   - `PayPalBalanceReportOperatorServiceImpl`, `ReservationEventServiceImpl`, `ProductChangeEventConsumer`에 `Clock` 주입

## 대안과 한계

- checkout/웹훅 lease를 session advisory lock으로 대체하는 안은 transaction 범위 밖 원격 호출과 조합이 복잡해 기각하고 DB 컬럼 fencing 유지
- Redis 서버 시각은 지원 Redis 환경의 표준 `TIME` 명령에 의존; 관리형 Redis에서 `TIME`이 제한되면 배포 전 확인 필요
- admission cursor의 공유 DB cursor는 이번 범위에서 미도입; BUSY 재시도로 starvation은 제거했지만 replica별 중복 스캔 비용은 잔존
- FX provider 캐시는 노드별 캐시로 잔존; 금액 차이 영향은 provider 장애 시 stale 범위 안이며, 공유 캐시 도입은 별도 용량·정합성 결정 필요
- 분쟁·격리 이벤트 replay 동시성과 정산 투영 poison-event DLQ는 후속 범위

## 검증

- `ProductChangeEventIntegrationTest`: lease 중복 claim 0, stale token mark 0, publish의 transaction 비활성 확인.
- `PaymentRecoverySchedulerTest`, `ReservationWebhookSchedulerTest`, `AdmissionServiceTest`, `CheckoutBehaviorTest`, Redis gate/frequency 테스트와 관련 PostgreSQL 통합 테스트 통과.
- 상세 명령과 한계는 EXP-206 참고.
