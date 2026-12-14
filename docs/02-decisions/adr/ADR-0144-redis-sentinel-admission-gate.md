# ADR-0144: Redis Sentinel admission gate

- 상태: 채택, opt-in
- 날짜: 2026-12-08
- 관련:
  - [ADR-0053](ADR-0053-shared-infra-adoption-gates.md)
  - [#1132](https://github.com/Neo1228/ATLAS/issues/1132)
  - [EXP-162](../03-experiments/EXP-162-redis-sentinel-failover.md)

## 맥락

- admission gate: SKU별 허용 수량의 Redis 사전 승인
- 정본: location PostgreSQL의 조건부 UPDATE
- 기존 연결: Redis 단일 URI, 단일 노드 SPOF
- 장애 정책: fail-closed 503, 명시적 fail-open은 PostgreSQL 경로 통과
- 결정 대상: 성능이 아니라 Redis 노드 장애와 primary 교체

## 결정

- standalone 기본 유지: `sentinel.enabled=false`
- Sentinel opt-in: primary 1, replica 1, sentinel 3, quorum 2
- `sentinel.nodes`와 `master-id`로 `RedisURI` 구성
- gate 연결: Lettuce `MasterReplica.connect`로 Sentinel primary 추적
- 데이터 경로: 기존 Lua script와 단일 primary 유지
- Redis Cluster: 도입 0건, 다중 key script의 hash tag 재설계 전 금지
- 분산 lock: 추가 0건

## 대안

| 대안 | 판정 |
|---|---|
| 단일 노드 유지 | SPOF 수용, 운영 단순 |
| Sentinel | primary 교체 자동화, 앱 연결 변경 필요 |
| Redis Cluster | 다중 key Lua hash tag 재설계 비용 |
| Redis 제거 | gate 이득이 측정된 구간에서만 가능, 정본 경로 부하 증가 |
| Redis 공유 circuit | 새 공유 장애면 추가, 이 결정 범위 밖 |

## 결과

- Sentinel URI에 3개 node와 master-id 포함
- Sentinel failover 중 새 primary 선택과 이전 primary replica 전환
- RedisInsight Connection Type Sentinel 표시
- app 기본 동작: standalone 유지, Sentinel은 설정 시에만 활성
- gate: 정본 아님, 정본은 location PostgreSQL. Redis 오류 시 fail-open/closed 계약 유지

## 검증

- [EXP-162](../03-experiments/EXP-162-redis-sentinel-failover.md): Sentinel 3대 failover, RedisInsight Sentinel 연결
- `StockAdmissionGateConfigurationTest`: sentinel URI 3 node, master-id, timeout
- 기존 `StockAdmissionGateTest`: standalone 경로 회귀 0건
- [EXP-163](../03-experiments/EXP-163-redis-sentinel-app-failover.md): app e2e fail-closed 443건, fail-open 442건, 복구 admitted 재개
- 한계: 단일 호스트, app 1대, network partition 제외

## 한계 (#1259)

- 도입 근거의 약점: Redis gate 자체가 no-infra precheck와 처리량으로 구분되지 않음을 [ADR-0066](ADR-0066-redis-admission-gate.md)이 이미 기록(1,000/s 비 중앙값 1.007, 범위 0.986~1.066, 2,000/s 1,964/s 대 1,974/s). Sentinel 도입의 성격: "Redis를 쓴다"를 전제로 한 가용성 결정, Redis 사용 자체의 이득 입증 0건
- 공식 문서의 일관성 한계: "Sentinel + Redis distributed system does not guarantee that acknowledged writes are retained during failures, since Redis uses asynchronous replication."([Sentinel](https://redis.io/docs/latest/operate/oss_and_stack/management/sentinel/), 2026-12-13 열람)
  - 영향: failover 직후 gate 수량이 되돌아가는 구간 발생
  - 정본이 location PostgreSQL이라 오버셀 차단, 오거절과 불필요한 통과 발생 여지
- fail-closed 기본값: 비정본 Redis가 주문 가용성의 의존성. Sentinel은 교체 시간을 줄이나 의존성 자체는 유지(EXP-163 failover 구간 fail-closed 443건, fail-open 442건)
- 재검토 조건 수치(규칙 밖 판단, 측정 0건): standalone 대비 failover 1회당 503 건수와 지속 시간이 오류 예산을 넘거나 ADR-0066의 짝 비교가 조건당 n ≥ 6에서 Redis/precheck 비 1.0을 포함하면 Sentinel 구성보다 precheck 단일 구성을 우선 검토
- 결정은 바뀌지 않음: standalone 기본, Sentinel 옵트인 유지

## 외부 기준

- Redis, [Sentinel](https://redis.io/docs/latest/operate/oss_and_stack/management/sentinel/): monitoring, failover, quorum
- Lettuce, [Master/Replica](https://lettuce.io/core/release/reference/#master-replica): Sentinel topology refresh
- AWS, [Redis replication](https://docs.aws.amazon.com/AmazonElastiCache/latest/red-ug/Replication.html): primary/replica failover
