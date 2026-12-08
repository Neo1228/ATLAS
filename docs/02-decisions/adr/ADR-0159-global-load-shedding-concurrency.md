# ADR-0159: Redis global load shedding

- 상태: Accepted
- 날짜: 2026-12-08
- 관련 결정: [ADR-0157](ADR-0157-prioritized-load-shedding.md), [ADR-0066](ADR-0066-redis-admission-gate.md), [ADR-0119](ADR-0119-redis-sentinel-failover.md)
- 추적: [Issue #1165](https://github.com/Neo1228/ATLAS/issues/1165)
- 외부 참고: [AWS Builders' Library, Using load shedding to avoid overload](https://aws.amazon.com/builders-library/using-load-shedding-to-avoid-overload), [Redis sorted sets](https://redis.io/docs/latest/develop/data-types/sorted-sets/), [Netflix, Service-Level Prioritized Load Shedding](https://netflixtechblog.com/enhancing-netflix-reliability-with-service-level-prioritized-load-shedding-e735e6ce8f7d)

## 문제

| 항목 | 현재 |
|---|---|
| local limit | replica마다 8/12/12/6/2 |
| replica 2 | CRITICAL 허용량 16 |
| shared DB | Hikari pool 10은 replica 사이 공유 |
| global budget | instance 경계를 넘는 priority 예산 0건 |
| Redis | admission gate에서 이미 Lettuce 사용 |
| 실패 | Redis 장애 시 정책 명시 필요 |

## 결정

- global gate는 선택형, 기본 비활성
- CRITICAL과 HIGH만 global budget 사용
- NORMAL, LOW, BACKGROUND는 local filter만 사용
- Redis sorted set에 lease token과 만료 score 저장
- acquire Lua 한 번으로 만료 정리, ZCARD, ZADD 실행
- release는 token ZREM
- process crash lease는 TTL score로 회수
- Redis 오류는 fail-open 또는 fail-closed 설정 준수
- global gate는 local gate 뒤에 적용
- global 거절은 즉시 503, local permit 반납
- local filter와 ProblemDetail, Retry-After 계약 유지

## Budget

| priority | local default | global default | 의미 |
|---|---:|---:|---|
| CRITICAL | 8 per replica | 4 total | webhook, payment, payout approve |
| HIGH | 12 per replica | 6 total | checkout, cart, auth, seller write |
| NORMAL | 12 per replica | 미사용 | local only |
| LOW | 6 per replica | 미사용 | local only |
| BACKGROUND | 2 per replica | 미사용 | local only |

- global limit는 replica 수와 무관한 상한
- local limit는 instance 안 공정성과 thread 보호 담당
- global limit는 공유 Hikari와 DB 보호
- 두 limit는 곱이 아닌 교집합
- 동시 허용 요청은 `min(local available, global available)`

## Lua acquire

```lua
local now = tonumber(ARGV[1])
local lease = tonumber(ARGV[2])
local limit = tonumber(ARGV[3])
redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
if redis.call('ZCARD', KEYS[1]) >= limit then return 0 end
redis.call('ZADD', KEYS[1], now + lease, ARGV[4])
redis.call('PEXPIRE', KEYS[1], lease * 2)
return 1
```

| 항목 | 값 |
|---|---|
| key | `atlas:load-shedding:global:<priority>` |
| member | UUID lease token |
| score | `client now + lease` |
| limit | priority global limit |
| key TTL | `lease × 2` |
| release | `ZREM key token` |
| expired cleanup | `ZREMRANGEBYSCORE -inf now` |

- score는 request 시작 시각 기준
- lease 기본값 30초
- 요청이 30초를 넘으면 lease 만료 시 global budget 일시 초과 허용
- key TTL은 orphan key 정리용
- release 실패는 request 실패 아님, TTL 회수

## Failure policy

| 상황 | fail-open=true | fail-open=false |
|---|---|---|
| Redis connect 실패 | local filter만, admitted | 503 |
| Redis timeout | local filter만, admitted | 503 |
| Lua error | local filter만, admitted | 503 |
| breaker open | local filter만, admitted | 503 |
| lease 만료 | 새 acquire 가능 | 새 acquire 가능 |
| release 실패 | TTL 회수 | TTL 회수 |

- breaker cooldown 기본값 2초
- fail-open은 가용성 우선, shared DB 보호 포기
- fail-closed는 shared DB 보호, Redis 장애 503 확대
- 운영 기본값 fail-open=true. shared DB 포화 위험이 더 크면 fail-closed 변경

## 적용 순서

| 순서 | 단계 |
|---:|---|
| 1 | local `AdaptiveConcurrencyLimiter.tryAcquire` |
| 2 | global `RedisGlobalConcurrencyGate.tryAcquire` (CRITICAL/HIGH) |
| 3 | global REJECTED/UNAVAILABLE이면 local release, 503 |
| 4 | global ADMITTED면 chain 실행 |
| 5 | finally에서 local release |
| 6 | global token이 있으면 global release |

- global gate는 local permit 선점 후 호출
- global 거절 시 local permit 반납 필수
- fail-open ADMITTED는 token null, release 대상 제외
- dry-run도 global 판정 기록, 503 미발생

## Metric

| metric | tag | 의미 |
|---|---|---|
| `atlas.http.load_shedding.global` | priority, result | admitted, rejected |
| `atlas.http.load_shedding.global.failure` | result | fail_open, fail_closed |
| `atlas.http.load_shedding.global` | priority | global budget |
| `atlas.http.load_shedding.in_flight` | priority | local in-flight |
| `atlas.http.load_shedding.limit` | priority | local adaptive limit |

- sellerId, buyerRef, requestId, token tag 미사용
- global rejected가 critical 발생 시 `AtlasCriticalRequestShed`와 함께 확인
- fail_open이 지속되면 Redis latency, breaker, DNS 확인

## 대안과 trade-off

| 대안 | 판단 |
|---|---|
| local limit만 | replica 수만큼 총량 증가 |
| PostgreSQL advisory counter | DB 자체를 보호 대상으로 사용, 추가 부하 |
| Redis fixed counter | crash 시 counter 누수, TTL만으로 복구 어려움 |
| Redis sorted set lease | crash TTL 회수, token release, 구현 복잡 |
| global only | local thread 공정성 상실 |
| global + local | 두 계층 비용, shared DB 보호 |
| fail-closed default | Redis 장애가 전체 결제 503 |
| fail-open default | Redis 장애 시 shared DB 보호 약화 |

## 배포 형태

| replica | local limits | global limits | 판단 |
|---:|---|---|---|
| 1 | 8/12/12/6/2 | 비활성 | local로 충분 |
| 2 | 8/12/12/6/2 | 4/6 | shared DB 보호 |
| 3 | 8/12/12/6/2 | 4/6 | global 고정, local은 instance 공정성 |
| 3+ | 8/12/12/6/2 | 측정 후 조정 | Hikari·lock wait 기준 |

- global limit는 replica 수와 함께 증가 금지
- replica 증가 시 local 총량 증가, global limit가 실질 상한
- global limit는 Hikari pool 이하
- global limit 변경은 Redis key TTL과 무관, 즉시 적용

## Config example

```yaml
atlas:
  load-shedding:
    global:
      enabled: true
      redis-uri: redis://redis:6379
      command-timeout: PT0.2S
      lease-duration: PT30S
      critical-limit: 4
      high-limit: 6
      fail-open: true
      breaker-cooldown: PT2S
```

## Failure matrix

| 실패 | local | global | 응답 |
|---|---|---|---|
| local limit | 거절 | 미호출 | 503 LOAD_SHED |
| global limit | 통과 | 거절 | 503 LOAD_SHED |
| Redis timeout fail-open | 통과 | 미적용 | local result |
| Redis timeout fail-closed | 통과 | unavailable | 503 LOAD_SHED |
| lease release 실패 | 정상 | TTL 회수 | 200 계속 |
| process crash | 정상 | TTL 회수 | 새 요청 허용 |
| Redis key 삭제 | 정상 | budget 초기화 | 재구축 |
| clock skew | 정상 | score 오차 | TTL 여유 필요 |

## Security

| 항목 | 기준 |
|---|---|
| Redis ACL | load shedding key prefix만 허용 |
| TLS | 원격 Redis는 TLS URI |
| credential | 환경 변수/secret, 저장소 미기록 |
| token | UUID, log·metric 미노출 |
| key | seller/buyer 식별자 미포함 |
| network | application에서 Redis만 접근 |
| 운영자 | Redis flush는 gate 비활성 중에만 |
| failure | fail-open/closed를 ADR에 명시 |

## 검증 예시

| 시나리오 | 기대 |
|---|---|
| gate A 2 permits, gate B 1 permit | limit 2에서 B 거절 |
| A release 1 | B 재시도 admitted |
| lease 100ms, 250ms sleep | 새 permit admitted |
| Redis down, fail-open | local only admitted |
| Redis down, fail-closed | 503 |
| LOW/NORMAL global | NOT_APPLICABLE |
| filter global reject | local permit released |
| fail-open token null | global release 미호출 |
| two replicas same Redis | budget 공유 |

## 운영 체크리스트

| 순서 | 확인 |
|---:|---|
| 1 | replica 수와 global limit |
| 2 | Hikari pool과 global critical/high 합계 |
| 3 | Redis ACL, TLS, timeout |
| 4 | fail-open 정책과 alert |
| 5 | local limit 합계 |
| 6 | dashboard global reject/fail metric |
| 7 | rollback flag |
| 8 | key TTL과 lease duration |

## Rollout

| 단계 | 작업 |
|---|---|
| 1 | global disabled, local dashboard 기준선 |
| 2 | Redis 연결과 ACL 확인 |
| 3 | replica 1에서 global enabled, canary |
| 4 | replica 2에서 shared budget 확인 |
| 5 | critical global reject alert |
| 6 | fail-open과 fail-closed 비교 |
| 7 | limit 조정 |

## Code map

| class | 역할 |
|---|---|
| `GlobalConcurrencyGate` | 계약 |
| `RedisGlobalConcurrencyGate` | Lua acquire, release |
| `GlobalLoadSheddingProperties` | 설정, 검증 |
| `GlobalLoadSheddingConfiguration` | RedisClient, gate bean |
| `LoadSheddingFilter` | local + global 순서 |
| `RedisGlobalConcurrencyGateTest` | shared budget, TTL, failure |

## 의사결정 기록

| 날짜 | 결정 |
|---|---|
| 2026-12-08 | global gate opt-in, default false |
| 2026-12-08 | CRITICAL/HIGH only |
| 2026-12-08 | sorted set lease with TTL |
| 2026-12-08 | fail-open default |
| 2026-12-08 | local + global two-stage |

## 확인 질문

| 질문 | 답 |
|---|---|
| replica 1에도 필요한가 | local로 충분, 기본 비활성 |
| global limit를 replica 수에 곱하는가 | 아니다, 고정 총량 |
| Redis 장애가 결제를 멈추는가 | fail-open이면 local only |
| lease는 언제 사라지는가 | release 또는 TTL score |
| token은 어디에 남는가 | Redis member, log·metric 미노출 |
| NORMAL도 global인가 | 아니다, local only |
| dry-run은 global을 기록하는가 | 기록, 503 미발생 |

## Example

| 단계 | CRITICAL 요청 |
|---:|---|
| local acquire | 8 중 1 |
| global acquire | 4 중 1 |
| chain | 결제 처리 |
| local release | 8 중 0 |
| global release | 4 중 0 |

| 단계 | global limit 도달 |
|---:|---|
| local acquire | 성공 |
| global acquire | REJECTED |
| local release | 반환 |
| response | 503 LOAD_SHED |

## Change log

| 날짜 | 변경 |
|---|---|
| 2026-12-08 | ADR 신설, opt-in |
| 2026-12-08 | sorted set lease |
| 2026-12-08 | fail-open default |

## Summary

| 항목 | 결정 |
|---|---|
| 범위 | CRITICAL, HIGH |
| 저장소 | Redis sorted set |
| 회수 | token ZREM + TTL |
| 장애 | fail-open 기본 |
| 계층 | local + global |
| 기본값 | disabled |
| 검증 | Redis Testcontainers |
| rollback | flag |

| 금지 | 이유 |
|---|---|
| replica 수 × global limit | 총량 무제한 |
| Redis key 수동 flush | budget 초기화 |
| token log | 추적 권한 오남용 |
| NORMAL global | 비용 대비 이득 0건 |

## 설정 검증

| 설정 | 검증 |
|---|---|
| enabled=false | gate bean 미생성 |
| redis-uri blank | startup 실패 |
| command-timeout 0 | startup 실패 |
| lease-duration 0 | startup 실패 |
| critical-limit 0 | startup 실패 |
| high-limit 0 | startup 실패 |
| fail-open true | failure metric fail_open |
| fail-open false | failure metric fail_closed |
| breaker cooldown 0 | 즉시 재시도 |
| limit normal | NOT_APPLICABLE |

## References

| 자료 | 사용 |
|---|---|
| ADR-0157 | local priority filter |
| ADR-0066 | Redis admission gate |
| ADR-0119 | Sentinel failover |
| Redis sorted set | lease score |
| AWS load shedding | early reject |
| Netflix prioritized shedding | user priority |
| Lettuce | Redis client |
| Testcontainers | Redis integration test |

## Metric label

| label | 금지/허용 |
|---|---|
| priority | 허용 |
| result | 허용 |
| sellerId | 금지 |
| buyerRef | 금지 |
| token | 금지 |

## 한계

| 한계 | 내용 |
|---|---|
| clock | instance clock skew가 lease score에 영향 |
| request time | 30초 초과 요청은 lease 만료 가능 |
| Redis SPOF | fail-open/closed 정책으로만 완화 |
| cluster | 단일 key sorted set, Redis Cluster hash tag 미설계 |
| fairness | global은 priority별 FIFO 보장 0건 |
| local | local limit와 global limit 합산은 보장 아님 |
| 측정 | multi-instance 실제 부하 측정은 후속 |
| security | Redis ACL/TLS는 배포 설정 |

## 검증

| test | 확인 |
|---|---|
| `RedisGlobalConcurrencyGateTest` | shared budget, release, TTL, fail-open, fail-closed |
| `GlobalLoadSheddingPropertiesTest` | limit mapping, validation |
| `LoadSheddingFilterTest` | global reject, local release, 503 |
| `ModuleBoundaryTest` | application filter·config 경계 |
| `./gradlew check` | 전체 |
| [EXP-159](../../03-experiments/EXP-159-two-replica-global-load-shedding.md) | replica 2, global 4 |
| Redis integration | Testcontainers redis:7.4-alpine |

## Rollback

| 방법 | 결과 |
|---|---|
| `ATLAS_LOAD_SHEDDING_GLOBAL_ENABLED=false` | global gate 미생성 |
| `ATLAS_LOAD_SHEDDING_GLOBAL_FAIL_OPEN=true` | Redis 장애 시 local only |
| class rollback | local filter 유지 |
| Redis key | TTL로 자연 소멸 |

## 후속

| 항목 | 기준 |
|---|---|
| multi-instance load test | replica 2, global limit sweep |
| Redis Cluster | hash tag와 cross-slot 회피 |
| fair queue | priority starvation 증거 |
| global fairness | token per instance quota |
| alert | fail_open 지속과 critical global reject |
