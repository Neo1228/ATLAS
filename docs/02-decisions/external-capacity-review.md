# 외부 용량 / 과부하 기준 검토

- 상태: ✓ 1차 조사, 8개 격차
- 날짜: 2026-12-05
- 관련: [capacity-model](capacity-model.md), [sizing-envelope](sizing-envelope.md), [capacity-claim-register](capacity-claim-register.md), [ADR-0032](adr/ADR-0032-paypal-webhook-retry-queue.md), [ADR-0066](adr/ADR-0066-redis-admission-gate.md), [ADR-0084](adr/ADR-0084-checkout-ttl-authorize-slo-and-load-contract.md)

## 1. 방법

- Google SRE, AWS Builders' Library, Uber, Dean / Barroso, Stripe, GitHub의 1차 문서만 확인
- 외부 권고를 ATLAS 결정으로 복사하지 않고, 현재 문서 / 측정과의 격차만 기록
- 외부 수치는 ATLAS 측정값 대체 0. 인용은 [reference-register](../00-governance/reference-register.md) REF-127~REF-140

## 2. 외부 기준 요약

| REF | 출처 | 핵심 기준 | ATLAS 적용 |
| --- | --- | --- | --- |
| REF-127 | [Google SRE, Handling Overload](https://sre.google/sre-book/handling-overload) | 과부하 응답 구분, 재시도 예산, 클라이언트 측 조절 | gate 503와 재시도 정책 |
| REF-128 | [Google SRE, Addressing Cascading Failures](https://sre.google/sre-book/addressing-cascading-failures) | 재시도 증폭, timeout, 연쇄 장애 차단 | webhook / location 재시도 |
| REF-129 | [Google SRE, Service Best Practices](https://sre.google/sre-book/service-best-practices) | N+2 프로비저닝, 계획 / 비계획 장애 동시 대응 | T1–T3 용량 |
| REF-130 | [AWS, Timeouts, retries, and backoff with jitter](https://aws.amazon.com/builders-library/timeouts-retries-and-backoff-with-jitter/) | 지수 backoff / full jitter, idempotent 요청만 재시도, 시도 상한 | webhook retry |
| REF-131 | [AWS, Using load shedding to avoid overload](https://aws.amazon.com/builders-library/using-load-shedding-to-avoid-overload) | 초기 거절, 우선순위, 수용한 작업의 완료 보장 | bulkhead / gate |
| REF-132 | [AWS, Static stability using Availability Zones](https://aws.amazon.com/builders-library/static-stability-using-availability-zones) | 장애 전에 예비 용량 / 경로 고정, 복구 시 새 용량 의존 최소화 | T2/T3 / DB 장애 |
| REF-133 | [Dean / Barroso, The Tail at Scale](https://research.google/pubs/the-tail-at-scale/) | tail-tolerant, hedged request, fan-out tail 관리 | read p99 정책 |
| REF-134 | [Stripe, Webhook best practices](https://docs.stripe.com/webhooks/best-practices), [GitHub, Webhook deliveries](https://docs.github.com/en/webhooks/using-webhooks/handling-webhook-deliveries) | signature 검증, 2xx deadline, 재전송 계약 | reservation webhook |

### 2.1 추가 기준

- [Netflix Performance Under Load](https://netflixtechblog.com/performance-under-load-3e6fa9a60581): Little's Law 기반 adaptive concurrency limit. 정적 permit만으로는 부하 변화에 대응 불가
- [Netflix Service-Level Prioritized Load Shedding](https://netflixtechblog.com/enhancing-netflix-reliability-with-service-level-prioritized-load-shedding-e735e6ce8f7d): 사용자 요청과 백그라운드 작업의 우선순위 분리
- [Confluent consumer lag](https://docs.confluent.io/platform/current/monitor/monitor-consumer-lag.html): lag는 생산-소비 지연이며 consumer 처리량 부족의 직접 신호
- [PostgreSQL wiki connections](https://wiki.postgresql.org/wiki/Number_Of_Database_Connections): 연결 수보다 동시 실행 작업과 pool 크기 조정이 중요
- [Shopify BFCM readiness](https://shopify.engineering/bfcm-readiness-2025): 피크 전 반복 load test, game day, 병목 제거

## 3. ATLAS 격차

| 영역 | 외부 기준 | ATLAS 현재 | 격차 | 조치 |
| --- | --- | --- | --- | --- |
| 재시도 | full jitter, retry budget, 시도 상한 | 예약 outbox는 full jitter / per-poll `max(1, ceil(claimed × 0.1))`(claim 1~9는 100%) / `defer`, 최대 8회. PayPal 큐는 half jitter, budget 없음, 최대 8회 | PayPal 큐 budget·전역 상한 부재, 예약 outbox는 poll 단위 최소 1건이라 소량 claim에서 100%, PayPal fault e2e 측정 0건 | 예약 outbox 완료, PayPal 큐 budget 후보 |
| 과부하 | 초기 load shedding, 우선순위 | gate는 fail-closed, bulkhead는 opt-in 기본 0 | route별 concurrency / priority / `Retry-After` 부재 | P1/P2 요청 우선순위와 shed 기준 |
| tail | hedged request, tail-tolerant | 읽기 p99 목표만, hedging 정책 0 | fan-out tail / hedging 판단 부재 | idempotent read만 hedging 검토 |
| N+2 | 앱 N+2, 장애 중 용량 보존 | T1–T3 표는 목표, 단일 PG / 장애 용량은 운영 게이트 | AZ / DB failover 시 용량 미보장 | T2/T3에 N+2 / failover reserve 명시 |
| 사용률 | 피크 50% 목표, 여유 확보 | P2 app 302%/400%=75.5%, PG 13%, location 33% | 앱 여유 24.5%p, tail 위험 | target 50%, warning 70%, hard 80% |
| SLO | SLO / error budget / burn rate | Q-008 목표 0.5% 오류 예산, burn rate 0 | 용량 결정과 error budget 미연결 | capacity decision gate에 burn rate |
| webhook | 2xx deadline, signature, retry 계약 | 예약 outbox claim 200 정상 상태 전달 p95 1.235초(clean)·7.717초(fault, defer 1초 포함). claim 20 p95 50.58초는 EXP-153 역사값. PayPal 큐 fault p95 측정 0건 | claim 20 역사값은 60초 경계, PayPal fault, signature 계약 부재 | p95 60초 SLO, signature, PayPal fault e2e |
| batch | batch size / polling 주기 명시 | 100 ID/5초, p95 9.96ms | batch 실패 시 재시도 / 부분 성공 계약 부재 | partial result / retry 계약 |
| adaptive concurrency | Netflix concurrency limit, in-flight 기반 조절 | bulkhead 정적 permit, opt-in | 동시성 적응 한계 / priority shed 부재 | route concurrency / priority 실험 |
| Kafka lag | Confluent consumer lag | relay lag SLO / 경보 0 | lag가 처리량 / 정합성에 미연결 | lag SLO / relay batch 실험 |
| DB connections | PostgreSQL 연결 수 원칙 | Hikari 10, max_connections 60 | 연결 예산은 있으나 backend 동시성 측정 부족 | backend 동시성 / pool 실험 |
| game day | Shopify BFCM readiness | 단일 회차 실험 다수 | 반복 / game day / failover 훈련 부족 | 분기별 반복 run |

## 4. 정책 보강

### 4.1 사용률과 tail

M/M/1 근사 대기 배수:

```text
Wq / Ws ≈ ρ / (1 - ρ)
ρ=0.50 → 1.0
ρ=0.70 → 2.33
ρ=0.80 → 4.0
ρ=0.90 → 9.0
```

- P2 app 75.5%는 `0.755/(1-0.755)=3.08`로, 50% 대비 대기 배수 약 3배
- ATLAS 기준: 계획 peak 50%, 경고 70%, hard 80%. 80% 초과 시 용량 증설 또는 load shedding
- P2 2,000/s를 50%로 처리하려면 app CPU `3.02÷0.5≈6.04`, 70%면 `3.02÷0.7≈4.31`로 5 CPU 필요량
- 이 계산은 M/M/1 근사이며 실제 분포 / 동시성 / DB 병목으로 대체 검증 대상

### 4.2 재시도

```text
sleep = random(0, min(cap, base × 2^(attempt-1)))   # full jitter, attempts 1~7, attempt 8 DEAD
retry_budget_poll = max(1, ceil(claimed × 0.1))      # claim 1~9는 유효 비율 100%
retry_budget_ratio = retries / total_requests        # 시간창 평균, 코드는 poll 단위만 강제
```

- 예약 outbox 구현: full jitter, poll retry budget `max(1, ceil(claimed × 0.1))`, 최대 8회, 60초 상한. fault sink e2e는 EXP-154에서 측정(claim 200 p95 7.717초), 기본 budget 0.1, stock 10에서 첫 생성부터 마지막 DEAD 예약까지 129.0초
- claim 1~9는 `max(1, …)` 때문에 budget이 100%, claim 10에서 10%, claim 200에서 20건(10%). `retry_budget ≤ 0.1`은 시간창 서술이며 코드 강제값이 아님
- PayPal 큐 구현: `2^attempt` 기본 지연에 half jitter `[기본/2, 기본]`, retry budget 없음, 최대 8회
- PayPal 큐 fault e2e: `추가 검증`(ADR-0032)이며, 예약 outbox 수치의 PayPal 성능 인용 금지
- 원칙: idempotent 요청만 재시도, 전체 시도 상한, full jitter, poll retry budget `max(1, ceil(claimed × 0.1))`, `Retry-After` 우선
- 429/503 overload는 하위 계층에서 재시도 금지. 상위에서 예산 내 재시도

### 4.3 Load shedding과 우선순위

- 우선순위: health/metrics > checkout submit > status polling > batch > 운영 보조
- concurrency 한계 초과 시 work queue에 넣지 않고 즉시 503 + `Retry-After`
- 수용한 요청은 완료 보장. 거절은 싸게, 수용은 끝까지
- gate fail-closed는 입장 거절, bulkhead는 의존성 격리로 역할 분리
- route별 `active_requests`, `queue_wait`, `shed_total` 노출

### 4.4 N+2와 failure domain

- 앱은 `N+2` 프로비저닝. 계획 배포와 비계획 AZ 장애를 동시에 견디는 용량
- T2/T3 표에 app N+2, PG failover reserve, replica 부족 시 read shed를 명시
- failover 중 autoscaling을 새 capacity 의존 금지. 정적 예비 용량 우선
- 단일 PostgreSQL T1은 N+2 대상 아님. T2/T3 승격 전 검증 항목

### 4.5 webhook delivery SLO

- 목표: p95 ≤60초, p99 ≤120초, 최종 실패율 ≤0.1%
- EXP-153 claim 20 p95 50.58초, max 52.51초는 역사값. EXP-154 claim 200 clean p95 1.235초, fault p95 7.717초, attempts 0/1/2/3=918/65/16/1
- worker `claim_size ÷ poll_interval`: 20/s이면 1,000건 drain 50초, claim 200/poll 1초면 5 poll, claim 40/poll 0.5초면 20초
- clean p95 1.235초는 claim 200·poll 1초에서 관측된 정상 상태 전달 지연(queue wait + HTTP)이며 1,000건 drain 시간이 아님
- drain은 순차 HTTP와 `fixedDelay`를 더한 `capacity-model` §12 식으로 계산
- signature/HMAC, timestamp, replay window, receiver idempotency를 계약에 추가
- GitHub 2xx 10초 deadline처럼 수신 측 응답 deadline을 명시

### 4.6 SLO와 error budget

- Q-008: 오류 예산 0.5%, 읽기 p95/p99 100/300ms, checkout 300/1,000ms, 결제 제출 p95 1.5초
- error budget 소진율 burn rate가 2를 넘으면 용량 증설보다 load shedding / 기능 저하 우선
- capacity 변경 승인 기준: peak utilization, retry budget, burn rate, p99를 같은 window로 기록

## 5. 적용 우선순위

1. 예약 outbox full jitter / retry budget 완료. PayPal 큐 full jitter / retry budget / 서명 계약 (ADR-0032)
2. route별 concurrency / 우선순위 / Retry-After (ADR-0099, ADR-0066)
3. T2/T3 N+2 / failover reserve 표 (sizing-envelope)
4. PayPal 큐 fault e2e와 webhook p95 60초 SLO 검증 (ADR-0032)
5. idempotent read hedging은 read replica 도입 후 검토

## 6. 한계

- 외부 문서의 수치 / 권고는 해당 서비스 규모 / 구현 전제 보유. ATLAS TPS에 직접 복사 금지
- M/M/1 근사는 실제 도착 / 서비스 분포와 상이 가능성
- retry budget은 예약 outbox에 poll 단위 `max(1, ceil(claimed × 0.1))`로 구현·측정 완료(EXP-154), claim 1~9는 100%. PayPal 큐는 half jitter만 있고 budget/전역 시간창 상한은 미구현, fault e2e `추가 검증`(ADR-0032)
- N+2, static stability, hedging은 목표 / 검토이며 구현 / 측정 완료 아님

## 검증 상태

- 참조 범위: REF-127~REF-140, 기존 REF-135 포함

- 계산: M/M/1 대기 배수 ρ=0.5→1.0, 0.7→2.33, 0.8→4.0, 0.9→9.0, P2 app 75.5%→3.08배
- 가정: 계획 peak 50%. retry budget은 예약 outbox 구현값 `max(1, ceil(claimed × 0.1))`(claim 1~9는 100%), PayPal 큐는 정책 후보
- 측정: 예약 outbox claim 200 clean p95 1.235초·fault p95 7.717초, 기본 budget 0.1, stock 10에서 첫 생성부터 마지막 DEAD 예약까지 129.0초(EXP-154)
- 설계상 제외: N+2 / static stability / hedging은 구현 전 목표, 측정 완료 아님
- 운영 게이트: AZ/DB failover 용량은 외부 환경과 운영 승인 필요, T2/T3 reserve 명시 전 차단
- 추가 검증: PayPal 큐 fault e2e와 정책 수치(ADR-0032). 예약 outbox fault e2e는 EXP-154에서 측정 완료
