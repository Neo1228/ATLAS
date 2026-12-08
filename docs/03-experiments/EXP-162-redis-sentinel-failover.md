# EXP-162: Redis Sentinel failover

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `S0/P0`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

- 상태: 측정 완료, 애플리케이션 e2e 제외
- 날짜: 2026-12-08
- 관련: [ADR-0144](../02-decisions/adr/ADR-0144-redis-sentinel-admission-gate.md), [#1132](https://github.com/Neo1228/ATLAS/issues/1132)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | Redis 1+1; Sentinel 3 |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | app e2e 0 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- Redis primary 1대, replica 1대, Sentinel 3대에서 수동 failover 후 새 primary와 replica 역할이 바뀌는가
- RedisInsight가 Sentinel 연결을 유지하는가

## 조건

- `infra/redis-ha/compose.yaml`
- Redis 7.4, primary 1대, replica 1대
- Sentinel 3대, quorum 2, master name `atlas-gate`
- 단일 호스트 Docker/Colima
- failover: `redis-cli -p 26379 sentinel failover atlas-gate`
- 애플리케이션 연결: 0건
- RedisInsight Sentinel 연결

## 결과

### 초기

- Sentinel master: `172.24.0.2:6379`
- replica: `172.24.0.3:6379`, link up
- RedisInsight: Connection Type `Sentinel`, host `sentinel-1:26379`

![RedisInsight Sentinel 연결](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1132/redisinsight-sentinel.png)

### failover

Sentinel log:

```text
+try-failover master atlas-gate 172.24.0.2 6379
+selected-slave slave 172.24.0.3:6379
+promoted-slave slave 172.24.0.3:6379
+switch-master atlas-gate 172.24.0.2 6379 172.24.0.3 6379
+slave slave 172.24.0.2:6379 @ atlas-gate 172.24.0.3 6379
```

- Sentinel 3대 master 응답: `172.24.0.3:6379`
- 새 primary: `.3`, connected replica 1대
- 이전 primary: `.2`, role slave, master `.3`
- RedisInsight: failover 후에도 `atlas-gate` database 로드

![RedisInsight Sentinel database](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1132/redisinsight-sentinel-detail.png)

![RedisInsight failover 후](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1132/redisinsight-after-failover.png)

## 해석

- Sentinel 3대가 같은 primary로 수렴
- 이전 primary의 replica 전환 확인
- RedisInsight Sentinel 등록과 failover 후 로드 확인
- 애플리케이션 gate가 새 primary를 따라가는지는 별도 측정 대상

## 한계

- 단일 호스트, app e2e 미연결: 실제 admission 판정과 503/fail-open 미측정
- RedisInsight 연결은 GUI 증거, 애플리케이션 Lettuce 연결 증거 아님
- failover 시간 분포 n=1, Sentinel down-after 2초
- Redis Cluster, 네트워크 분단, 2대 동시 손실 미측정

## 재현

```sh
docker compose -p atlas-redis-ha -f infra/redis-ha/compose.yaml up -d
docker exec atlas-redis-sentinel-1 redis-cli -p 26379 \
  sentinel get-master-addr-by-name atlas-gate
docker exec atlas-redis-sentinel-1 redis-cli -p 26379 \
  sentinel failover atlas-gate
docker exec atlas-redis-sentinel-1 redis-cli -p 26379 \
  sentinel get-master-addr-by-name atlas-gate
```

## 결론

- Sentinel failover와 replica 전환 성공
- RedisInsight Sentinel GUI 확인
- app e2e는 후속 측정
