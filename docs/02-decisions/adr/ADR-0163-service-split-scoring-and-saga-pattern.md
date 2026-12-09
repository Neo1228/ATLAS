# ADR-0163: 서비스 분리 후보 채점 결과와 saga 패턴 유지

- 상태: Accepted
- 날짜: 2026-12-10
- 관련 결정: [ADR-0160](ADR-0160-capacity-model-and-saga-boundaries.md), [ADR-0059](ADR-0059-independent-inventory-location-service.md), [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md), [ADR-0067](ADR-0067-event-log-kafka-relay.md), [ADR-0075](ADR-0075-keep-payment-in-process.md), [ADR-0098](ADR-0098-paypal-call-bulkhead-opt-in.md)
- 관련 실험: [EXP-183](../../03-experiments/EXP-183-saga-pattern-and-service-split-study.md)
- 추적: [Issue #1234](https://github.com/Neo1228/ATLAS/issues/1234)

## 문제

- ADR-0160은 서비스 분리를 네 조건 중 둘 이상이 성립할 때만 후보로 올리도록 정했지만 조건별 수치 정의와 후보별 점수는 기록 0건
- ADR-0075(payment in-process)의 근거는 2026-11-25 import 계수와 EXP-050 한 조건이며 Redis 레버(admission gate, catalog cache, load shedding)와 Kafka 이후 재채점 0건
- 돈과 재고 흐름의 saga는 DB 오케스트레이션이지만 Kafka 기반 대안과 같은 장애 주입 조건의 비교 0건
- 가정 인프라는 PostgreSQL, Redis, Kafka, Docker Compose, Grafana/Prometheus/Jaeger이고 Temporal, Camunda, service mesh는 범위 밖

## 결정

1. **서비스 분리 구현 0건.** 후보 6개(settlement, notification+audit, catalog search, admission, refund/return, payment)가 모두 점수 1이고 점수 2 이상 후보 0개. modular monolith 유지
2. **ADR-0160 결정 4 보강**: 네 조건 중 둘 이상에 더해 C1(데이터 소유권 분리, transaction 공유 0건)을 필요 조건으로 명시. C1 없는 분리는 분산 transaction을 요구해 새 플랫폼 금지 전제와 충돌
3. **채점 수치 정의를 정본으로 채택**: EXP-183 "채점 rubric"의 m1.1~m4.1과 기준값. 대조군(이미 분리된 inventory-location)이 점수 3을 받아 rubric이 유효함을 확인
4. **saga 패턴은 (a) DB 오케스트레이션 유지**(변경 근거 0건, 우월 증명 아님). 비동기 경계가 필요해지면 소비자 중복 방어가 있는 (d) outbox+inbox만 허용. (b)(c)는 소비자 중복 방어가 설계에 없으므로 채택 0건. 행렬 재측정(123 run 중 54 run 부분집합)이 위 판정과 어긋나면 이 항목을 개정
5. **재검토 트리거를 수치로 고정**(아래 표). 관측 지표 추가 0건. 트리거 값의 출처는 `scripts/coupling-audit.py` 재실행과 기존 EXP 하네스

## 채점 결과

| 후보 | C1 | C2 | C3 | C4 | 점수 | 결정적 수치 |
|---|---|---|---|---|---:|---|
| K0 inventory-location(대조군) | 성립 | 성립(모델값) | 불성립 | 성립 | 3 | 별도 database, import 0, `L_c` 80 |
| K1 settlement | 불성립 | 불성립 | 불성립 | 성립 | 1 | 공유 transaction 모양 4, 쓰기 p95 A/B 0.986~0.994 |
| K2 notification+audit | 불성립 | 불성립 | 불성립 | 성립 | 1 | 공유 transaction 모양 2, `L_c` 3.5 |
| K3 catalog search | 불성립 | 불성립 | 불성립 | 성립 | 1 | cross FK 12, 권장 구성 p95 비 0.82와 1.09 |
| K4 admission | 불성립 | 불성립 | 불성립 | 성립 | 1 | cross FK 4, gate service time 미측정 |
| K5 refund/return | 불성립 | 불성립 | 불성립 | 성립 | 1 | 공유 transaction 모양 4, `L_c` 0.14 |
| K6 payment | 불성립 | 불성립 | 불성립 | 성립 | 1 | 공유 transaction 모양 6, bulkhead 켜면 `D` 0.000 |

- C1 성립 후보는 대조군뿐. 후보 6개 모두 m1.1(cross FK 1~12) 또는 m1.2(order, payment, settlement를 한 transaction에서 쓰는 모양)가 0 초과
- 배포 주기(C3) m3.1과 m3.2를 모두 만족한 후보 0개. settlement 2.43배/독립 변경 59%, payment 2.57배/53%, catalog 1.14배/81%(이력 43일, 714 commit)
- 점수 2 이상이면서 C1이 성립한 후보 0개라 판정 규칙 2 미해당. K6은 기본 구성에서 C2가 성립해 점수 2이지만 C1이 불성립이라 결정 2의 보강 근거로 기록
- 측정 한계: 간섭 측정 유효 run 11/18(권장 구성 쌍 2개), 근거와 n은 EXP-183 결과 절

## saga 패턴 비교 (EXP-183)

측정 범위는 smoke 2 run(n=1)이라 대안 간 우열을 수치로 판정하지 않음. 설계상 차이와 SPOF 분석(코드와 기존 EXP에서 읽은 값)만 결정 근거로 사용.

| 항목 | (a) DB 오케스트레이션 | (b) Kafka command/reply 단순 | (c) choreography | (d) outbox+inbox |
|---|---|---|---|---|
| 현재 사용 | 예 | 0건 | 0건 | 0건(event log relay는 outbox 방식) |
| broker 장애 영향 | 0 | saga 중단 | saga 중단 | saga 중단, 복구 뒤 재개 |
| 소비자 중복 방어 | 자연 키 UNIQUE | 자연 키만 | 자연 키만 | inbox + 자연 키 |
| X1 smoke `T_conv` | 5.03 s(n=1) | 6.2~8.8 s(보고, 원자료 없음) | 보고 | 6.21 s(n=1) |
| statement/saga | 30.2 | 미측정 | 미측정 | 40.9(비 1.36, X1 run) |

- 패턴 변경 판정 규칙 3(소비자 3개 이상): Kafka producer 1개, topic 1개, `@KafkaListener` 0개라 fanout 1, 불성립
- 규칙 1과 2는 측정 범위가 좁아 변경 근거를 찾지 못했다는 뜻이며 (a)의 우월 증명이 아님

## 재검토 트리거 (수치)

모든 행은 `✓ 결정(가정)`. 아래 수치는 현재값에서 트리거로 넘어가는 선이며 측정 명령은 `python3 scripts/coupling-audit.py <fk|trace|cadence>`와 `load-tests/interference/run.py`.

| 후보 | 현재값 | 재검토 트리거(둘 모두 만족 시 분리 후보로 재채점) |
|---|---|---|
| K1 settlement | 공유 transaction 모양 4, 독립 변경 59% | 공유 transaction 모양 0이고 독립 변경 비율 70% 이상 |
| K2 notification+audit | 모양 2(outbox와 audit 트리거) | 모양 0이고 가장 오래된 PENDING 행 나이 300 s 초과가 10분 지속 |
| K3 catalog search | cross FK 12, 권장 구성 p95 비 0.82~1.09(30 rps) | cross FK 0(읽기 모델 복제본 전제)이고 권장 구성에서 300 rps(EXP-140 가정)의 A0c→A2 p95가 1.30배와 +20 ms 이상 |
| K4 admission | cross FK 4, gate service time 미측정 | cross FK 0이고 2,000/s에서 gate 호출 p95 6 ms 이상(`L_c ≥ 12`) |
| K5 refund/return | 모양 4, `λ_c` 0.0139/s | 모양 0이고 환불 1.2/s 이상(103,680건/일, 현재 가정의 약 86배) |
| K6 payment | 모양 6, bulkhead 켠 `D` 0.000 | 모양 0이고 bulkhead를 켠 상태에서도 비결제 API p95가 +30%와 +20 ms 이상 악화 |
| 서비스 일반 | 도메인 모듈 간 양방향 import 0쌍 | 한 쌍이라도 양방향이면 해당 쌍 먼저 정리 |
| saga 패턴 | 소비자 fanout 1 | 경계 하나의 소비자 3개 이상(`K = λ × fanout`로 DB polling 비용이 broker 비용을 초과) |

## 대안

| 대안 | 기각 이유 |
|---|---|
| payment 서비스 분리 | C1 불성립(공유 transaction 모양 6), bulkhead가 같은 증상 제거. ADR-0075 유지 |
| catalog search 분리 | cache on에서 `L_c` 0.49, 쌍 2개 p95 비 0.82와 1.09. C1 불성립 |
| settlement worker 분리 | 공유 transaction 모양 4. 분개는 capture 확정 transaction 안에서 기록 |
| saga를 Kafka command/reply로 이전 | fanout 1이라 규칙 3 불성립, 수렴 시간 이득 0건(n=1) |
| 새 플랫폼(Temporal 등) | 범위 밖 |

## 결과

- 코드 변경 0건. `ModuleBoundaryTest` 영향 0건
- 이후 서비스 분리 제안은 EXP-183 rubric으로 채점하고 C1을 먼저 확인
- 하네스 재사용: `scripts/coupling-audit.py`, `load-tests/saga-patterns/`, `load-tests/interference/`

## 한계

- 단일 노트북 로컬 측정, saga 대안 (b)(c)(d)는 합성 단계 서비스 위의 프로토콜 수준 구현이며 운영 broker 구성이 아님
- 간섭 측정의 유효 쌍 n 1~2(규칙은 3)
- saga 행렬 실행 0/123(smoke 2 run), 판정은 설계 차이와 규칙 3 계산에 의존
- K4의 gate service time, K1, K2, K4, K5, K6의 m3.3은 미측정
- 이력 43일로 배포 주기 비율의 창이 짧은 한계
