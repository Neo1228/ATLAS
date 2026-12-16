# 스케일 아웃·내구성 시스템 디자인 점검

- 상태: 설계 기준, ADR-0189 반영
- 날짜: 2026-12-16
- 관련: [ADR-0189](adr/ADR-0189-scale-out-lifecycle-and-lease-durability.md), [scaling-bottleneck-map](scaling-bottleneck-map.md), [distributed-readiness](distributed-readiness.md), [high-load-system-design](high-load-system-design.md), [EXP-210](../03-experiments/EXP-210-scale-out-durability-verification.md)
- 외부 근거: REF-169~172, REF-140, REF-127~131, REF-137

## 면접형 질문으로 본 현재 구조

| 질문 | ATLAS 답변 | 근거·경계 |
|---|---|---|
| 앱 인스턴스를 늘리면 처리량이 선형으로 늘어나는가? | 무상태 HTTP/JWT라 앱 계층은 늘릴 수 있다. 실제 상한은 DB 연결 예산과 PostgreSQL CPU다. | scaling-bottleneck-map: 5 replica 640 it/s에서 DB 130~159%, pool 10·PgBouncer 50/52 |
| 서버를 on/off 하는 것 외에 scale-out에 특화된 장치는? | 작업을 DB `SKIP LOCKED`/lease로 claim하고, 정렬 로그는 xmin-safe cursor로 읽으며, 공개 읽기는 read model·cache·read pool로 보낸다. | ADR-0189, ADR-0168, ADR-0067 |
| 특정 tenant가 폭주하면 전체가 막히는가? | 요청 경로는 priority별 adaptive concurrency·Redis global gate·로드 셰딩으로 보호한다. 광고 예산은 bucket shard로 hot row를 분산한다. | ADR-0157, ADR-0172, EXP-197 |
| queue가 밀리면 무엇을 보는가? | 건수만 보지 않고 가장 오래된 작업의 나이, relay lag/stalled, inbox lease, DLQ count/timestamp를 본다. | ADR-0181, ADR-0187, ADR-0189 |
| rolling 배포 중 요청과 작업이 끊기는가? | graceful shutdown + readiness probe + scheduler in-flight 대기 + durable effect 뒤 offset commit. | application.yml, SchedulingConfiguration, ADR-0087 |
| 같은 작업이 두 replica에서 실행되면? | 업무 key unique, inbox, lease owner fencing, provider idempotency key, DLQ replay header가 중복을 흡수한다. | ADR-0107, ADR-0169, ADR-0187 |
| 데이터가 커지고 읽기가 병목이면? | 공개 검색은 별도 read model/read cache로 분리한다. 공개 목록·상세의 read replica routing은 replica lag를 명시적으로 허용할 때만 추가하고, 주문·재고·금전 read-after-write는 primary다. | ADR-0168, ADR-0189, ADR-0190 |
| 장애가 났을 때 복구 가능한가? | outbox·inbox·원장 append-only·journal guard·audit·DLQ·reconciler가 있고, xmin horizon·lease fencing·DB 시각 계약으로 복구 순서를 지킨다. | ADR-0046, ADR-0067, ADR-0176, ADR-0184, ADR-0188 |

## 설계 원칙

1. **Stateless compute, state owned by durable systems**: 앱은 JWT 세션과 로컬 캐시만 갖고, 상태는 PostgreSQL/Kafka/Redis 계약으로 공유한다.
2. **Claim, don't coordinate**: worker는 `FOR UPDATE SKIP LOCKED`로 행을 claim하고 lease token으로 stale write를 fence한다. 전역 leader가 꼭 필요하지 않으면 각 작업 행을 동적으로 나눈다.
3. **Order only where required**: 전역 로그는 `pg_snapshot_xmin`·`(tx_id, event_seq)`; aggregate 변경은 version-gated upsert; 그 외 합계·읽기 모델은 재전송에 멱등이면 충분하다.
4. **Read scale-out by staleness class**: 공개 검색/목록/상세는 read model·cache·read replica 후보, 주문 가능 판정/재고/결제/정산 쓰기 직후 읽기는 primary.
5. **Backpressure before collapse**: 우선순위별 동시성 제한, global budget, queue age 관측, bounded retry, DLQ로 격리한다. 오래된 backlog는 지연 자체가 장애다.
6. **Durable lifecycle**: graceful shutdown, readiness gate, consumer commit after durable effect, scheduler task wait, DB clock lease.
7. **Explicit ownership for hot shards**: 광고 예산 bucket처럼 이미 측정된 hot key만 shard한다. 정적 shard manager는 운영 부담·재분배 측정 없이 도입하지 않는다.
8. **Observability scales with replicas**: replica 수·instance label·queue age·DLQ age·read pool routing을 instance 증설과 함께 본다.

## 실패 시나리오별 동작

| 시나리오 | 기대 동작 | 확인 |
|---|---|---|
| replica 1대 종료/교체 | readiness 제거, graceful in-flight 완료, 남은 replica가 claim 계속 | application.yml, SchedulingConfiguration, EXP-210 |
| DB 시계와 앱 시계 차이 | lease claim·만료·retry는 DB `clock_timestamp()` | AccountNotificationRepository, ADR-0184 |
| 같은 이벤트 중복 전달 | inbox/unique key/version gated, DLQ replay header | ADR-0087, ADR-0169, ADR-0187 |
| queue 폭주 | 이전 backlog age 경보, backpressure/load shedding, DLQ isolation | ADR-0181, ADR-0189 |
| read replica lag | 검색만 기본 분리, 목록·상세는 운영자 명시 허용 시에만 stale, 주문·재고는 primary | ADR-0189, ADR-0190 |
| hot tenant 과부하 | 기존 priority/load shedding과 bucket shard, 필요 시 shuffle-sharding 후속 | REF-169, ADR-0172 |

## 이번 ADR에서 하지 않은 것

- PostgreSQL을 여러 쓰기 shard나 다른 DB로 쪼개지 않는다: 공유 transaction·cross FK·재고·원장 원자성을 유지하고, 측정상 DB CPU/쿼리 최적화가 먼저다.
- Kafka 외부 소비자가 없는 현재 구조에서 consumer group의 DB partition epoch 저장소를 새로 두지 않는다. 이미 unique/inbox/version-gated 멱등 키와 fencing이 있다.
- 운영 read replica lag·queue age·DLQ age의 장기 시계열은 아직 측정하지 않았다. EXP-210은 코드·설정·계약 검증이고 운영 SLO 달성 증거가 아니다.
