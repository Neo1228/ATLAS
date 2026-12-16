# ADR-0189: 스케일 아웃 지향 작업 분배, 읽기 경로와 lifecycle 내구성

- 상태: 채택(3번 읽기 routing 기본 목록은 ADR-0190에서 정정)
- 날짜: 2026-12-16
- 관련: [ADR-0042](ADR-0042-fixed-node-capacity-methodology.md), [ADR-0107](ADR-0107-multi-instance-shared-state-guards.md), [ADR-0168](ADR-0168-catalog-search-read-model-event-sync.md), [ADR-0184](ADR-0184-lease-clock-and-relay-fencing.md), [scaling-bottleneck-map](../scaling-bottleneck-map.md), [scalability-durability-system-design](../scalability-durability-system-design.md), [EXP-210](../../03-experiments/EXP-210-scale-out-durability-verification.md)
- 관련 결정: [D-282](../00-governance/decision-log.md)
- 외부 자료: REF-169~172

## 조사에서 확인한 스케일 아웃·내구성 공백

- `server.shutdown: graceful`와 readiness probe가 없어 rolling 교체 중 in-flight 요청·scheduler 작업이 끊길 수 있었다.
- 알림 outbox의 `available_at`·lease 만료와 retry 예약이 노드 `Clock`으로 계산돼 노드 시계 차이로 다른 replica가 활성 lease를 일찍 가져가거나 늦게 회수할 수 있었다(ADR-0184가 checkout·webhook·Redis에는 DB 시계를 적용했지만 이 경로는 남아 있었다).
- 검색 읽기 풀은 있었지만 기본 routed transaction이 `searchProducts` 하나라 공개 상품 목록·상세 읽기는 scale-out read replica 이득을 받지 못했다.
- 작업 분배는 일부 경로가 DB `SKIP LOCKED` claim을 쓰지만, 전체 작업을 한 눈으로 보는 scale-out/NOTE/기준과 lifecycle·backlog·DLQ 경계가 문서에 분산돼 있었다.

## 결정

1. **무상태 앱 계층 + 공유 상태는 DB 계약으로**
   - HTTP 세션은 JWT stateless 유지, 인스턴스 affinity 0.
   - background work는 인메모리 큐/락을 정합성 기준으로 쓰지 않는다. `FOR UPDATE SKIP LOCKED` claim, DB lease/fencing token, `(tx_id, event_seq)` cursor, inbox·idempotency unique key 중 경로에 맞는 계약을 사용한다.
   - outbox·worker lease의 비교·예약 시각은 DB `clock_timestamp()`를 기준으로 통일하고, 노드 `Clock`은 애플리케이션 도메인 시각과 테스트 결정성에만 쓴다.
2. **알림 outbox lease DB 시각화**
   - `AccountNotificationRepository.claimNext(leaseOwner, leaseDuration)`가 `available_at <= clock_timestamp()`로 claim하고 `available_at = clock_timestamp() + lease`로 임대를 건다.
   - `reschedule(..., delay, ...)`도 DB 시계로 retry 시각을 계산한다. 완료·재예약은 `lease_owner` 조건부 update라 늦은 owner의 쓰기를 fence한다.
3. **읽기 scale-out 기본 경로**
   - 기존 `atlas.catalog.search-read-pool`을 read replica/bulkhead로 확장한다. 기본 routed transaction은 검색 `searchProducts`만 둔다.
   - 공개 상품 목록·상세는 replica lag 중 오래된 가격·상태·노출 여부를 사용자에게 보여 줄 수 있으므로 기본 primary를 유지한다. 운영에서 lag를 명시적으로 허용할 때만 `routed-transactions`에 추가한다(ADR-0190 정정).
   - 상품 검색 read model(별도 DB)과 Redis read cache는 기존처럼 유지하고, 상품 목록 projection으로 DB 재스캔을 줄이는 방향을 유지한다.
4. **lifecycle·관측**
   - `server.shutdown: graceful`, `spring.lifecycle.timeout-per-shutdown-phase`, `management.endpoint.health.probes.enabled=true`를 추가해 readiness로 트래픽을 제거한 뒤 in-flight 요청·scheduler task를 제한 시간 안에 마친다.
   - scheduler pool은 종료 시 in-flight task를 기다리고, consumer는 durable effect 뒤 offset commit을 유지한다.
   - backlog는 크기보다 **가장 오래된 작업의 나이**(first-attempt age)와 DLQ count/timestamp를 본다. DLQ record timestamp를 운영자 API에 노출한다.
5. **backpressure와 isolation**
   - 요청 경로는 우선순위별 adaptive concurrency와 Redis global gate/로드 셰딩으로 보호한다.
   - 신규 hot-key/tenant 격리는 먼저 기존 shard·bucket(광고 예산 bucket, 공개 read model/cache) 안에서 해결하고, 측정으로 특정 tenant가 전체를 막는 것이 확인되면 shuffle sharding/queue 분리를 ADR로 도입한다.
   - 정산·예약·감사처럼 전역 순서가 필요한 로그는 현재 단일 xmin-safe cursor/relay를 유지한다. 처리량 벽이 측정되면 aggregate key 기준 파티션 relay로 확장한다.

## 외부 근거

- REF-169 AWS Builders' Library, Workload isolation using shuffle-sharding: 전용 shard 조합으로 실패·과부하 폭발 반경을 줄이고, 자원 추가 없이 격리 효과를 얻는 방식. ATLAS는 hot tenant 격리 후보로만 보관.
- REF-170 AWS Builders' Library, Avoiding insurmountable queue backlogs: queue backlog는 처리 지연을 누적해 복구 불가능한 상태가 될 수 있으므로 첫 시도 age·backpressure·우선순위·DLQ 관측이 필요. ATLAS의 queue age·DLQ timestamp·graceful drain 근거.
- REF-171 Google SRE, Distributed Periodic Scheduling with Cron: 분산 주기 작업은 ownership/leader 상태, failover 뒤 partial launch 해결, 외부 효과 idempotency 또는 상태 조회가 필수. ATLAS의 lease/fencing·idempotent job 원칙 근거.
- REF-172 Meta Engineering, Scaling services with Shard Manager: stateless web은 쉽게 scale out되고 상태 있는 shard는 명시적 ownership·failover·load balancing·shard scaling이 필요. ATLAS는 DB가 상태 소유자이고 앱은 claimable worker로 확장하는 경계를 선택.
- 기존 REF-140 Shopify BFCM readiness, REF-127~131 AWS/SRE overload·load shedding, REF-137 Confluent consumer lag, scaling-bottleneck-map의 로컬 실측은 같은 판단의 ATLAS 내부 근거다.

## 대안과 한계

- **Kubernetes leader election / 전용 shard manager 도입**: 현재 단일 배포·소규모 팀·Kafka/DB consumer fanout 1~2 조건에서 운영 복잡도가 이득보다 크다. background 작업은 DB claim/lease로 이미 replica 병렬화가 가능하다.
- **모든 작업에 정적 샤드 번호 부여**: replica 증감 때 재분배와 소유권 이관을 직접 운영해야 한다. 우선 DB `SKIP LOCKED`/lease로 동적 분배를 유지하고, hot shard 측정 시 명시적 shard ownership을 도입한다.
- **read replica 모든 읽기 노출**: read-after-write와 금전·재고 판정은 제외했다. replica lag p95와 stale read 오류율은 운영 replica 실측 전까지 0으로 주장하지 않는다.
- **settlement/audit/reservation 단일 relay**: 순서 보장과 cursor 단순성을 위해 유지. throughput 한계는 relay lag·oldest age 지표로 감시하고 측정 시 aggregate key shard relay를 검토한다.

## 결과

- `server.shutdown: graceful`, graceful timeout 30초 기본, readiness/liveness probe 활성화
- 알림 outbox claim·retry lease DB 시각 통일
- 공개 상품 검색 읽기의 read pool/read replica routing 기본 포함(목록·상세는 ADR-0190에서 기본 제외로 정정)
- 스케일 아웃·내구성 설계 점검표와 실패 시나리오를 [scalability-durability-system-design](../scalability-durability-system-design.md)에 정리
- EXP-210에 검증 명령·결과·한계 기록
