# ADR-0067: xmin 안전 이벤트 로그와 Kafka relay

- 상태: Accepted(구현 완료), Kafka relay 옵트인, 기본 비활성
  - [EXP-061](../../03-experiments/EXP-061-event-log-fanout-and-replay.md) 손실 지적: 자체 재현 3,200건에서 현행 방식 1,013건 누락 확인
  - 구현: xmin 안전 로그(V75, 현재 `V1__baseline.sql`에 합쳐짐), lease 기반 Kafka relay
  - 확인: 통합 테스트 3건
- 날짜: 2026-11-23
- 관련 결정: [ADR-0053](ADR-0053-shared-infra-adoption-gates.md), [ADR-0046](ADR-0046-order-payment-transactional-outbox.md), [ADR-0066](ADR-0066-redis-admission-gate.md)
- 근거 실험: [EXP-061](../../03-experiments/EXP-061-event-log-fanout-and-replay.md)

## 정정(2026-11-23)

- 근거 [EXP-061](../../03-experiments/EXP-061-event-log-fanout-and-replay.md): lag만 측정, 손실 여부는 자체 재현(`load-tests/event-log-gap-check.sh`)으로 확인
- `event_seq > cursor` 방식 한계: 커밋 순서와 번호 순서 불일치 시 이벤트 누락
- 재현 실험: 쓰기 8개가 번호를 받은 뒤 0~150ms 임의 지연 후 커밋, 총 3,200건, 1회 실행
- 결과
  - 현행 방식: 3,200건 중 1,013건 누락
  - xmin 안전 방식: 0건 누락
  - 누락 비율 31.7%: 합성 지연 1회 값, 일반화 배제
- 올바른 PostgreSQL 설계
  - 필요 조건: `tx_id xid8`, `pg_snapshot_xmin` 상한(또는 PgQ식 snapshot tick)
  - 비용: 장기, idle-in-transaction 트랜잭션이 모든 consumer 정지
  - 방어: `idle_in_transaction_session_timeout`, lag 경보
  - Kafka 쪽 논거: 정확성 면에서 약간 강화
  - 처리량 면(500건/s, consumer 3개): PostgreSQL 한계 아래
- 정정 직후 재검증 기준
  - 쓰기 16개(5% 롤백, 가끔 2초 지연 커밋)
  - consumer 4개(1개 `kill -9` 후 재시작, 1개 offset 0 replay)
  - 저장소 테스트, 스크립트 미구현
  - 실제 확인: 정정 재현 스크립트(쓰기 8개), 아래 구현 절 통합 테스트 3건
  - consumer 재시작, replay 시나리오: `추가 검증`, EXP-061 범위 밖

## 구현(2026-11-23)

- V75(현재 `V1__baseline.sql`에 합쳐짐)
  - `order_inventory_event`(`tx_id xid8`), 전이마다 trigger가 같은 트랜잭션에서 1건 기록
  - `order_inventory_event_cursor`, consumer group별 cursor와 relay lease
- 읽기
  - 대상: `tx_id < pg_snapshot_xmin(pg_current_snapshot())` 아래만
  - 순서: `(tx_id, event_seq)`
  - DB 내 consumer: 이 cursor 사용
  - 외부 consumer: Kafka relay 사용
- relay(`atlas.order-inventory-reservation.event-relay.enabled`, 기본 비활성)
  - 단계: lease 선점
  - 단계: 짧은 읽기 트랜잭션
  - 단계: **트랜잭션 없이** Kafka 전송(acks=all)
  - 단계: 같은 lease일 때만 cursor 전진
  - 전송 실패: cursor 유지, 재시도 전달
  - 중복: `event-id`(`workflowId:aggregateVersion`) 헤더로 consumer 필터
  - 키: workflowId, workflow 내 순서 보존
  - 기본값
    - topic: `atlas.order-inventory.events`
    - batch-size 500, poll-interval PT0.2S
    - send-timeout PT10S, lease-duration PT30S
- 통합 테스트 3건
  - `ReservationEventReadIntegrationTest`: 쓰기 8개 × 40건 = 320건, 커밋 전 0~15ms 임의 지연, 열린 트랜잭션 1개를 둔 채 읽어 `consumed == committed` 확인
  - `ReservationEventReadIntegrationTest`: 열린 트랜잭션의 행 비노출 확인
  - `ReservationEventTriggerIntegrationTest`: 상태 변화당 정확히 1건, 연속 version
  - `ReservationEventKafkaIntegrationTest`: `apache/kafka:3.9.1` 컨테이너, 전송 실패 시 cursor 보존과 재시도 전달, stale lease 거부
  - 공통 한계: 정정 재현(1,013건 손실)과 같은 조건 아님
- 알려진 비용: 장기, idle-in-transaction 트랜잭션이 xmin을 붙잡으면 모든 consumer 정지
  - 관측: gauge `atlas.order.inventory.event.relay.stalled_seconds`/`lag_events`
  - 방어: `idle_in_transaction_session_timeout`
- 한계: 동일 workflow 이벤트 순서가 드물게 뒤집힘(낮은 xid가 행 잠금을 늦게 얻는 경우)
  - 대응: consumer가 `aggregate_version`으로 적용 순서 정렬

## 문제

- 가정한 요구
  - 예약 상태 변경을 settlement ledger, availability projection, audit 3개 consumer가 각자 offset으로 수신
  - consumer 버그 수정 후 과거부터 재읽기
  - consumer 3개, 초당 500건, 7일 재생(제안값)
- 기존 큐: [ADR-0053](ADR-0053-shared-infra-adoption-gates.md) 기준 작업 항목 큐, 한 작업을 한 worker가 가져감
- 독립 offset, 재생: 기존 큐에 없는 능력

## 결정

- 독립 offset, 재생이 필요한 consumer의 기본 경로
  - 로그: order DB append-only 이벤트 로그(V75 `order_inventory_event`)
  - append-only 강제: V11부터 DB가 UPDATE, DELETE, TRUNCATE 거절([ADR-0105](ADR-0105-audit-table-append-only-guards.md))
  - cursor: consumer group별 `order_inventory_event_cursor`
  - **cursor는 xmin 안전 방식**
  - 상태: 로그, trigger, cursor 구현 완료, 위 통합 테스트로 확인
- Kafka relay: 옵트인(`atlas.order-inventory-reservation.event-relay.enabled`, 기본 비활성)
  - 대상: consumer가 다른 서비스, DB 소속이어서 order DB 직접 읽기 불가한 경우(아래 조건 1)
  - 기본 구성: 브로커 의존 배제
- Kafka 비기본 경로 근거: 아래 측정
  - 재검토: 아래 세 조건 중 하나의 측정 확인 시
- 측정 하네스, 정정 재현: 저장소 보관
  - 하네스: `load-tests/run-event-log-fanout.sh`
  - 정정 재현: `load-tests/event-log-gap-check.sh`
- 이전 판: "Kafka 미도입, 로그 테이블과 trigger도 미생성(잠정)"
  - 변경: 같은 날 정정과 구현으로 로그, trigger, cursor, 옵트인 relay 확보([decision-log](../../00-governance/decision-log.md) D-132 → D-134)

## 근거

[EXP-061](../../03-experiments/EXP-061-event-log-fanout-and-replay.md) 조건

- 입력: 합성 이벤트
- 환경: 단일 호스트, 구성당 1~2회
- 쓰기: pgbench 연결 4개
- PostgreSQL: 2 CPU/2 GiB

- 500건/s, consumer 3개(batch 500, poll 200ms)
  - lag 최대: 98건, 104건(2회)
  - 종료 시 lag: 5건, 29건
- 10,000건/s, consumer 12개
  - batch 5,000, poll 100ms
  - lag 최대: 1,229건, 968건(약 0.12초치 이하)
  - 종료 시 lag: 951건, 90건
  - 같은 쓰기 속도, batch 500/poll 200ms: lag 226,209건
- 중간 측정(5,000건/s 이상) lag 증가: harness consumer 설정 한계
  - 연결당 상한: 500건/0.2초 = 2,500건/s
  - consumer 3개 → 12개: lag 75,276건, 76,284건으로 유사
  - PostgreSQL 한계 아님
- 재생: 행 수 기준 약 80만~330만 건/s
  - 성격: payload 전송 제외 상한 추정, 원본 출력 미보관
- 미포함: trigger, 앱 경로 오버헤드, Kafka relay 처리량과 지연

## 대안과 절충

| 대안 | 판단 |
| --- | --- |
| Kafka 기본 경로(outbox → relay → topic) | 옵트인 relay로만 구현 |
| 기존 `payment_recovery_job`식 큐 재사용 | 이벤트 이력 보존 불가 |
| PostgreSQL 이벤트 로그 + cursor | 선택, 측정 근거와 구현 완료 |

- Kafka 기본 경로
  - 요구 수준: PostgreSQL로 해결
  - 운영 부담 정당화 실패: 브로커, 파티션 키 설계, dual-write 방지 relay, DLQ
  - partition key 절충
    - order 기준: SKU 간 순서 약화
    - SKU 기준: 주문 단위 순서 약화
  - 결론: 옵트인 relay로만 구현
- `payment_recovery_job`식 큐 재사용
  - 구조: 한 행 상태 덮어쓰기, 완료 처리 작업 큐
  - 보존 불가: 이벤트 이력, aggregate version
- PostgreSQL 이벤트 로그 + cursor
  - 선택
  - 측정 근거 존재, 구현과 통합 테스트 완료

## Kafka가 필요해지는 조건

다음 중 하나가 **측정으로 확인될 때** Kafka 기본 경로 승격을 재검토

- 조건 1: consumer가 다른 서비스, DB 소속이어서 order DB 직접 읽기 불가
  - cursor 기반 pull API로 지연, 운영 요구 미충족 시
  - 5단계 이후 결제 등 독립 시스템 분리 포함
- 조건 2: 7일 이상 보관의 OLTP DB 부담
  - 이벤트당 약 171바이트, 7일×500건/s 약 52 GB(**추정**)
  - 계산: 500 × 86,400초 × 7일 × 171바이트 ≈ 51.7 GB
  - 판정: 파티션 삭제로도 vacuum, 백업 비용이 가용 범위 초과 측정 시
- 조건 3: 쓰기, 소비 규모 10,000건/s, 12개 초과로 단일 PostgreSQL 노드 CPU 한도 도달 측정 시

## 한계

- `설계상 제외`: 앱 경로(예약 상태 전이) 이벤트 적재 오버헤드, 실제 payload 크기 — EXP-061은 합성 이벤트 입력, 근거는 lag·재생 측정으로 한정
- `추가 검증`: consumer 장애, 재시작, replay
- `추가 검증`: Kafka relay 처리량과 지연, 다중 노드
- 근거: EXP-061 단일 호스트 조건, 통합 테스트 3건은 재시작·replay 미포함
- 유효 범위: "요구 수치와 합성 이벤트에서 충분" 범위 한정

## 검증 상태

- 이벤트 누락 재현: `측정`, 쓰기 8개(3,200건) 1회에서 현행 1,013건 대 xmin 0건
- lag / 재생 처리량: `측정`, EXP-061 단일 호스트, 구성당 1~2회
- 정렬 / 커밋 일관성: `측정`, 320건 시나리오와 통합 테스트 3건
- 앱 경로 오버헤드 / payload 크기: `설계상 제외`, 합성 이벤트 입력
- consumer 재시작, replay, 다중 노드: `추가 검증`, EXP-061
- Kafka 기본 경로 승격: `운영 게이트`, Kafka 필요 조건 1~3의 측정 확인 전 옵트인 유지
