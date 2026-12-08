# ADR-0157: Priority별 load shedding

- 상태: Accepted
- 날짜: 2026-12-08
- 관련 결정: [ADR-0001](ADR-0001-architecture-style.md), [ADR-0066](ADR-0066-redis-admission-gate.md), [ADR-0103](ADR-0103-eda-read-projection-deferred-event-contract-and-signals.md), [ADR-0153](ADR-0153-service-layer-dependency-contract.md)
- 추적: [Issue #1159](https://github.com/Neo1228/ATLAS/issues/1159)
- 외부 참고: [AWS Builders' Library, Using load shedding to avoid overload](https://aws.amazon.com/builders-library/using-load-shedding-to-avoid-overload), [Netflix, Service-Level Prioritized Load Shedding](https://netflixtechblog.com/enhancing-netflix-reliability-with-service-level-prioritized-load-shedding-e735e6ce8f7d), [Google SRE, Handling Overload](https://sre.google/sre-book/handling-overload)

## 문제

| 항목 | 현재 |
|---|---|
| 상한 | Tomcat thread, Hikari connection, PayPal bulkhead의 정적 상한 |
| 낮은 priority | 검색, 목록, assistant가 결제 webhook thread 점유 가능 |
| accept queue | 포화 시 503 대신 TCP reset |
| 높은 priority | 자체 상한 초과 시에도 거절 필요 |
| 대기 | tail latency와 메모리 사용 증가 |

## 결정

- priority를 `CRITICAL`, `HIGH`, `NORMAL`, `LOW`, `BACKGROUND`로 구분
- priority별 in-flight 상한 설정
- 상한 도달 시 즉시 503 `LOAD_SHED`와 `Retry-After` 반환
- HIGH 아래 priority(NORMAL, LOW, BACKGROUND)는 `CRITICAL` 또는 `HIGH` 포화 중 신규 작업 미수용
- limit는 EWMA latency로 조정
- 판정 위치: Spring Security 이후 application filter의 HTTP 진입
- dry-run에서는 거절 대신 `would_shed` metric 기록
- actuator와 error path 제외

## Priority matrix

| priority | 대상 | 기본 limit | 이유 |
|---|---|---:|---|
| CRITICAL | PayPal webhook, checkout capture, payout approve, internal reservation | 8 | 금전·재고 상태 전이 |
| HIGH | checkout, payment prepare, auth, cart write, seller write | 12 | 사용자 거래 시작 |
| NORMAL | order read, settlement read, 기타 API | 12 | 일반 탐색·조회 |
| LOW | product search/list, assistant turn | 6 | 비용 큰 읽기, 후순위 |
| BACKGROUND | batch·보조 API | 2 | 최후순위 |

| 항목 | 기준 |
|---|---|
| limit 합계 | 40, Tomcat max-threads 기본값과 동일 |
| CRITICAL reserve | 8, LOW가 6을 모두 사용해도 유지 |
| DB 동시성 | Hikari pool 10 이하 |
| 금지 | limit 합계가 Tomcat thread보다 큰 설정 |
| 기동 검증 | `server.tomcat.threads.max` 초과 시 startup 실패 |

## Route matrix

| priority | method | path |
|---|---|---|
| CRITICAL | POST | `/api/webhooks/paypal` |
| CRITICAL | POST | `/api/checkouts/*/payment` |
| CRITICAL | GET | `/api/checkouts/*/payment/return` |
| CRITICAL | POST | `/api/orders/*/payment` |
| CRITICAL | GET | `/api/orders/*/payment/return` |
| CRITICAL | POST | `/api/campaigns/*/tickets/*/checkout` |
| CRITICAL | POST | `/api/internal/order-inventory/reservations` |
| CRITICAL | POST | `/api/internal/settlement/payouts/*/approve` |
| HIGH | POST | `/api/checkouts/*/reconcile` |
| HIGH | POST | `/api/checkouts/*/cancel` |
| HIGH | GET | `/api/checkouts/*/payment/cancel` |
| HIGH | GET | `/api/orders/*/payment/status` |
| HIGH | POST | `/api/orders/*/reconcile` |
| HIGH | POST | `/api/orders/*/cancel` |
| HIGH | GET | `/api/orders/*/payment/cancel` |
| HIGH | write | `/api/buyers/*/cart/**` |
| HIGH | POST | `/api/auth/**` |
| HIGH | write | `/api/sellers/**` |
| HIGH | POST | `/api/campaigns` |
| HIGH | POST | `/api/campaigns/*/open` |
| HIGH | POST | `/api/campaigns/*/tickets` |
| HIGH | POST | `/api/skus/*/*/queue-tickets` |
| HIGH | POST | `/api/internal/order-inventory/**` |
| HIGH | POST, DELETE | `/api/internal/accounts/*/suspension` |
| HIGH | POST | `/api/internal/settlement/paypal/balance-report/reconciliation` |
| HIGH | POST | `/api/internal/payment/paypal/webhook-retries/*/requeue` |
| HIGH | POST | `/api/internal/settlement/payouts/*/**` |
| HIGH | POST | `/api/internal/payment/recovery/**` |
| LOW | GET | `/api/products/**` |
| LOW | GET | `/api/assistant/tools` |
| LOW | any | `/api/buyers/*/assistant/**` |
| BACKGROUND | GET | `/api/internal/settlement/paypal/balance-report/operator/**` |
| BACKGROUND | GET | `/api/internal/payment/paypal/webhook-retries/**` |
| NORMAL | GET | `/api/orders/**` |
| NORMAL | GET | `/api/sellers/**` |
| NORMAL | GET | `/api/campaigns/**` |
| NORMAL | GET | `/api/skus/**` |
| NORMAL | any | `/api/buyers/**` |
| NORMAL | any | `/api/orders/**` |
| NORMAL | any | `/api/checkouts/**` |

| 항목 | 기준 |
|---|---|
| 규칙 순서 | 구체 규칙 우선 |
| 경로 판정 | `UrlPathHelper`의 decoded lookup path |
| path parameter | 분류에서 제거 |
| 미매핑 path | NORMAL |
| 비표준 method | NORMAL, 500 미발생 |
| route override | 배포 시 고정, 후속 결정 |

## Adaptive limit

| 항목 | 값 |
|---|---|
| 시작값 | priority별 기본 limit |
| latency 표본 | 완료 요청 EWMA |
| EWMA alpha | 0.2 |
| 조정 주기 | 1s |
| 최소 표본 | 20 |
| 감소 조건 | EWMA > 500ms |
| 감소식 | `floor(limit × 0.9)` |
| 증가 조건 | EWMA < 500ms × 0.7 |
| 증가식 | `limit + 1` |
| 최소 limit | `max(1, 기본 limit / 4)` |
| 최대 limit | 기본 limit |

| 항목 | 해석 |
|---|---|
| Little's Law | `L = λW` |
| 예 | 500ms에서 16/s 처리 시 동시 작업 상한 8 |
| 공식 역할 | 출발점, 실제 limit는 EWMA 조정 |
| 감소·증가 | 빠른 감소, 1씩 증가, 진동 억제 |

## 거절 계약

| 항목 | 값 |
|---|---|
| status | 503 Service Unavailable |
| content type | application/problem+json |
| code | LOAD_SHED |
| priority | 요청 priority |
| Retry-After | 1~3초 |
| body | ProblemDetail |
| queue | 0건 |

| 항목 | 기준 |
|---|---|
| Retry-After | 같은 순간 재시도 분산 |
| background worker | filter 미적용, HTTP 진입만 대상 |
| dry-run | 응답 불변, `result=would_shed` 기록 |

## Metric

| metric | tag | 의미 |
|---|---|---|
| `atlas.http.load_shedding.requests` | priority, result | admitted, shed, would_shed |
| `atlas.http.load_shedding.in_flight` | priority | 현재 처리 중 |
| `atlas.http.load_shedding.limit` | priority | 현재 adaptive limit |
| `atlas.http.load_shedding.duration` | priority | 완료 latency |

| 항목 | 기준 |
|---|---|
| 금지 tag | sellerId, buyerRef, requestId |
| limit 최소값 지속 | Tomcat, DB, provider 병목 별도 측정 |

## 대안과 trade-off

| 대안 | 판단 |
|---|---|
| Tomcat accept queue 증가 | 503 대신 reset, 메모리 증가, tail 악화 |
| 모든 요청 FIFO 대기 | 높은 priority가 낮은 priority 뒤에 고립 |
| Redis global concurrency | 다중 instance 공정성, network round trip·SPOF 추가 |
| priority별 static limit만 | 느린 downstream 변화 미대응 |
| adaptive only | 낮은 priority 보호 0건 |
| 이 결정 | per-instance, 즉시 거절, priority reserve, EWMA adaptive |

## 한계

| 한계 | 내용 |
|---|---|
| 범위 | limit는 instance별, 총량은 replica 수 × limit |
| route | mapping 정적 |
| tail | EWMA는 긴 tail 단독 증명 미지원 |
| burst | queue 없음, 순간 burst는 503으로 종료 |
| 검증 | load test·운영 p99는 이 변경 범위 밖 |
| 설정 | limit 합계가 Tomcat thread보다 크면 효과 미흡 |
| provider | external latency가 EWMA에 포함, provider 장애가 limit 감소로 이어질 가능성 |

## 검증

| test | 확인 |
|---|---|
| `RoutePriorityPolicyTest` | critical, high, low, fallback |
| `AdaptiveConcurrencyLimiterTest` | limit, release, 우선순위 보호, adaptive 감소, 최대 상한 |
| `LoadSheddingFilterTest` | 503, Retry-After, dry-run, actuator 제외 |
| Gradle | `:atlas-application:test` |
| 부하 | limit 산정은 별도 실험, [EXP-158](../../03-experiments/EXP-158-prioritized-load-shedding.md) |

## 되돌리기

| 방법 | 결과 |
|---|---|
| `ATLAS_LOAD_SHEDDING_ENABLED=false` | filter 판정 비활성화 |
| `ATLAS_LOAD_SHEDDING_DRY_RUN=true` | 거절 없이 관측 전용 |
| DB | 변경 0건 |
| class | 유지 가능 |

## 후속

| 항목 | 기준 |
|---|---|
| route override | 운영 중 mapping 변경 요구 확인 시 |
| global concurrency | instance별 합계가 SLO 초과, Redis 비용 측정 시 |
| queue deadline | 짧은 대기가 더 나은 workload 증거 존재 시 |
| load test | limit별 dropped, p95, p99, DB pending 비교 |
