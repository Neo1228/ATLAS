# ADR-0163: 서비스 분리 후보 채점 결과와 saga 패턴 유지

- 상태: 대체됨, 현재 결정은 [ADR-0206](ADR-0206-eda-transition-program-and-boundaries.md)
- 날짜: 2026-12-10
- 관련 결정: [ADR-0160](ADR-0160-capacity-model-and-saga-boundaries.md), [ADR-0059](ADR-0059-independent-inventory-location-service.md), [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md), [ADR-0067](ADR-0067-event-log-kafka-relay.md), [ADR-0075](ADR-0075-keep-payment-in-process.md), [ADR-0098](ADR-0098-paypal-call-bulkhead-opt-in.md)
- 관련 실험: [EXP-183](../../03-experiments/EXP-183-saga-pattern-and-service-split-study.md)
- 추적: [Issue #1234](https://github.com/Neo1228/ATLAS/issues/1234), [Issue #1245](https://github.com/Neo1228/ATLAS/issues/1245)

## 문제

- ADR-0160은 서비스 분리를 네 조건 중 둘 이상이 성립할 때만 후보로 올리도록 정했지만 조건별 수치 정의와 후보별 점수는 기록 0건
- ADR-0075(payment in-process)의 근거는 2026-11-25 import 계수와 EXP-050 한 조건이며 Redis 레버(admission gate, catalog cache, load shedding)와 Kafka 이후 재채점 0건
- 돈과 재고 흐름의 saga는 DB 오케스트레이션이지만 Kafka 기반 대안과 같은 장애 주입 조건의 비교 0건
- 가정 인프라는 PostgreSQL, Redis, Kafka, Docker Compose, Grafana/Prometheus/Jaeger이고 Temporal, Camunda, service mesh는 범위 밖

## 결정

1. **서비스 분리 구현 0건**: 후보 6개(settlement, notification+audit, catalog search, admission, refund/return, payment) 모두 점수 1, 점수 2 이상 후보 0개, modular monolith 유지
2. **ADR-0160 결정 4 보강**: 네 조건 중 둘 이상에 더해 C1(데이터 소유권 분리, transaction 공유 0건)을 필요 조건으로 명시. C1 없는 분리는 분산 transaction을 요구해 새 플랫폼 금지 전제와 충돌
3. **채점 수치 정의를 정본으로 채택**: EXP-183 "채점 rubric"의 m1.1~m4.1과 기준값. 대조군(이미 분리된 inventory-location)이 점수 3을 받아 rubric이 유효함을 확인
4. **saga 패턴은 (a) DB 오케스트레이션 유지, 구현 조건 추가**(변경 근거 0건, 우월 증명 아님). 행렬 123/123 run 실행 뒤 개정(2026-12-10, #1245): 지점 X1~X5, X10에서 (a)의 `T_conv` p95 최대 5.08 s이고 X2, X4, X5에서 (b)(c)(d)의 최대는 6.13 s 이상으로 (a) 대비 50% 이상 단축 0건, X9는 모든 패턴이 10.14~10.47 s(정지 10 s가 하한). 개정 이유: X9(오케스트레이터 DB pause 10 s)에서 Idempotency-Key를 SELECT한 뒤 효과를 실행하는 구 구현이 12 run 중 5 run에서 `notify`(자연 키 없는 효과)를 중복 실행(초과 9건), (b)(c)(d)는 0이라 판정 규칙 1이 성립. 해소: 효과 전에 key를 먼저 점유하는 a2가 9 run에서 0건이라 패턴 교체가 아닌 구현 조건으로 처리. **조건: 단계 서비스는 Idempotency-Key를 효과 실행 전에 점유하고 효과와 같은 transaction에서 결과를 확정**. 비동기 경계가 필요해지면 (d) outbox+inbox만 허용하되 inbox 중복 제거 행을 효과와 reply outbox를 확정하는 같은 transaction의 끝에서 commit하는 조건(d2)을 선행 조건으로 설정; 효과 실행 전에 inbox를 삽입한 구 (d)는 X3에서 stuck 5건, d2는 X3, X5, X6, X9와 회귀 6개 지점 모두 0건. (b)(c)는 X6 중복 전달에서 중복 효과 1,130~1,152건이라 채택 0건. (c)의 순서 가정 S3은 X7 불일치 0건으로 반증(한계: 늦은 중복 한 모양, 역전한 쌍은 미검증)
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

측정 범위는 행렬 54/54 run(패턴 (a) base, X1, X3, 패턴 (b)(c)(d) base, X1, X3, X6, X8, n=3, 오염 0)과 #1245 재개 69/69 run(X2, X4, X5, X9, X10 × (a)(b)(c)(d), X7 × (b)(c)(d), n=3, 오염 0)이며 합성 단계 서비스(Python, 단일 노트북, 단일 broker) 위의 상대 비교. 폐기 5 run(2 + 3)은 재실행. 지점별 run별 값과 가설 판정은 EXP-183 결과 절

| 항목 | (a) DB 오케스트레이션 | (b) Kafka command/reply 단순 | (c) choreography | (d) outbox+inbox |
|---|---|---|---|---|
| 현재 사용 | 예 | 0건 | 0건 | 0건(event_log relay는 outbox 방식) |
| consumer 중복 방어 | 자연 키 UNIQUE | 자연 키만 | 자연 키만 | inbox + 자연 키 |
| X1 `T_conv` p50 / p95 최대 | 5.02 / 5.07 s | 10.35 / 12.56 s | 6.03 / 6.26 s | 6.40 / 6.53 s |
| X3 `T_conv` p50 / p95 최대 | 4.14 / 4.19 s | 6.61 / 6.65 s | 6.61 / 6.63 s | 6.20 / 6.66 s |
| X3 stuck(3 run 합) | 0 | 0 | 0 | 5 |
| X6 중복 효과(run별) | 미해당 | 1,144 / 1,152 / 1,130 | 1,140 / 1,147 / 1,136 | 0 / 0 / 0 |
| X8 broker pause 20 s `T_conv` p50 / p95 최대 | 영향 0(broker 미사용) | 26.89 / 32.42 s | 26.39 / 27.88 s | 26.54 / 27.33 s |
| 평시 지연 p50 / p95 | 0.090 / 0.117 s | 0.135 / 1.536 s | 0.179 / 2.144 s | 0.306 / 1.809 s |
| statement/saga | 25.8 | 20.3 | 21.0 | 39.8(비 (d)/(a) 1.54) |
| msg/saga | 0 | 7.9 | 4.9 | 7.9 |

- 패턴 변경 판정 규칙 1(a가 위반하고 대안은 0): 성립 0건; 규칙 2(대안의 `T_conv` p95가 50% 이상 짧고 위반 0): 성립 0건, 모든 대안이 (a)보다 느림; 규칙 3(consumer 3개 이상): Kafka producer 1개, topic 1개, `@KafkaListener` 0개라 fanout 1, 불성립
- 가설: S2 지지, S1(X9 중복 5/12 run)과 S3(X7 불일치 0)과 S4(구 (d)의 X3 stuck)와 S5(평시 지연 (a)/(b) 0.67)와 S6 엄격 기준(pause 동안 진행 3~7건) 반증
- (d)의 X3 stuck 원인: provider 효과 commit이 같은 transaction의 inbox 삽입을 확정해, kill 뒤 재전송된 command를 inbox가 reply 없이 버림. 증거 run 121에서 inbox 행 있음, payment 행과 reply outbox 없음, provider `CAPTURED calls=1`을 DB 행으로 확인; inbox 삽입을 최종 commit으로 옮긴 d2가 같은 인자에서 stuck 0/0/0으로 확인(#1245)
- (a)의 X9 중복 원인: key를 SELECT한 뒤 효과를 실행하고 효과 transaction에서 INSERT해, lease 만료 경쟁의 동시 호출 둘이 모두 SELECT를 통과(check-then-act). 초과 효과는 `notify` 하나(종류를 기록한 3 run), Jaeger에서 `notify` span 둘이 1.8~5.0 ms 간격(#1245)
- 측정 한계: n=3의 run 사이 분산이 큼(예: (a) X1 `T_conv` p50 5.05/5.02/2.73 s); X9 중복 비교는 5/12 대 0/9(Fisher 단측 p 0.039)로 방향성 근거; X7은 늦은 중복 한 모양; X10은 호출자 timeout 모델이 패턴마다 다름

## saga 용어 정의 (#1259)

- 본체 명칭: 다단계 durable workflow(process manager, 중간 결과에 따라 다음 단계를 정하는 영속 상태 관리자). 이 ADR과 ADR-0170의 "saga (a) DB 오케스트레이션"은 이 본체를 가리킴
- saga 보상(compensating transaction)의 적용 범위: 외부 PayPal과 교차 DB location 경계에 한정
- 단일 app DB 안의 구간: 로컬 ACID transaction이며 saga 아님
- 과거 문서, 디렉터리(`load-tests/saga-patterns/`), 파일명의 "saga"는 개명 0건(historical)
- 정의 기준: 서비스별 DB를 가정하므로 로컬 ACID transaction 하나로 묶지 못하는 구간만 saga

### 경계 분류 (main b48e7956 기준, 직접 열어 확인한 파일:줄)

| 구간 | 위치 | 분류 |
|---|---|---|
| 결제 결과 반영(payment, settlement 기록, 재고 claim, order PAID) | `CheckoutPaymentServiceImpl.java:517`(`applyPaymentResult`), 한 `transactions.execute`가 `:525`에서 시작, `settlement.recordCheckoutCapture` `:569`, `inventory.claimAll` `:582`, 주문 PAID `:584`, checkout PAID `:588` | 단일 app DB 로컬 ACID, saga 아님 |
| claim 전 승인 확인과 거절 시 void | `CheckoutPaymentServiceImpl.java:267`(`claimBeforeCapture`), REJECTED 분기의 `voidCheckoutAuthorization` `:278` | 외부 PayPal과 location claim의 보상(saga 보상) |
| claim 거절 환불 준비 | `CheckoutPaymentServiceImpl.java:434`(`prepareClaimRejectedRefunds`) | 외부 PayPal 환불 보상 |
| 교차 DB location 예약과 보상 | `ReservationWorkflowProcessor.java:64`(`claim`), `:370`(`compensate`), `atlas-application/.../RemoteLocationClient.java:35`, 활성 조건 `:34`(`atlas.order-inventory-reservation.enabled=true`, 기본값 `application.yml:433` false) | 별도 DB runtime 호출의 보상(saga 보상), 기본 꺼짐 |
| durable workflow 상태(보상 아님) | `V1__baseline.sql:525`(`order_inventory_reservation_workflow`), `:780`(`payment_recovery_job`) | process manager의 영속 상태, 재시도와 lease 추적 |

### 정의의 외부 근거

| 출처 | 유형 | 열람한 문장 | 신뢰 근거 |
|---|---|---|---|
| [microservices.io, Saga](https://microservices.io/patterns/data/saga.html) | 사설(패턴 정의 저자 Chris Richardson의 사이트) | "Since Orders and Customers are in different databases owned by different services the application cannot simply use a local ACID transaction." | 패턴 카탈로그의 정의 출처, saga 용어의 전제가 서비스별 DB |
| [Azure Architecture Center, Saga](https://learn.microsoft.com/en-us/azure/architecture/patterns/saga) | 공식(Microsoft) | "Maintain data consistency in distributed systems by coordinating a sequence of local transactions across multiple services." | 벤더 공식 아키텍처 가이드 |
| [AWS Prescriptive Guidance, Saga orchestration](https://docs.aws.amazon.com/prescriptive-guidance/latest/cloud-design-patterns/saga-orchestration.html) | 공식(AWS) | "In distributed systems that follow a database-per-service design pattern, the two-phase commit is not an option." | 벤더 공식 설계 패턴 문서 |
| [Enterprise Integration Patterns, Process Manager](https://www.enterpriseintegrationpatterns.com/patterns/messaging/ProcessManager.html) | 사설(Hohpe, Woolf 저서의 패턴 사이트) | "Use a central processing unit, a Process Manager, to maintain the state of the sequence and determine the next processing step based on intermediate results." | 메시징 패턴의 표준 참고서, 영속 상태로 단계를 진행하는 구조의 일반명 |
| [NServiceBus, Sagas](https://docs.particular.net/nservicebus/sagas/) | 공식(제품 문서) | "Design processes with multiple remote calls to use sagas." | 상용 메시징 프레임워크의 saga 정의, 영속 상태 기계에도 saga 명칭을 사용하는 용례 확인 |
| [MassTransit, Saga](https://masstransit.io/documentation/patterns/saga) | 공식(제품 문서) | "MassTransit supports this with consumer sagas and saga state machines." | 오픈소스 프레임워크 문서, 같은 용례 확인 |
| Garcia-Molina, Salem, "Sagas", SIGMOD 1987 | 학술 원전 | 본문 열람 0건(초록만 확인) | 정의 문장 인용 0건 |

- 열람 방법: `fetch-doc.py`로 본문을 열어 위 문장을 확인(2026-12-13). Garcia-Molina, Salem 1987은 초록만 확인해 본문 인용 0건
- 해석: 공식 3건과 사설 2건이 모두 "서비스별 DB 또는 여러 서비스에 걸친 일관성"을 saga 전제로 설정. 프레임워크 2건은 영속 상태 기계에도 saga 명칭을 쓰므로 업계 용례는 혼재하며 정확한 일반명은 Process Manager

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
| saga 패턴 | consumer fanout 1 | 경계 하나의 consumer 3개 이상(`K = λ × fanout`로 DB polling 비용이 broker 비용을 초과) |

## 대안

| 대안 | 기각 이유 |
|---|---|
| payment 서비스 분리 | C1 불성립(공유 transaction 모양 6), bulkhead가 같은 증상 제거. ADR-0075 유지 |
| catalog search 분리 | cache on에서 `L_c` 0.49, 쌍 2개 p95 비 0.82와 1.09. C1 불성립 |
| settlement worker 분리 | 공유 transaction 모양 4. 분개는 capture 확정 transaction 안에서 기록 |
| saga를 Kafka command/reply로 이전 | fanout 1이라 규칙 3 불성립. X1 `T_conv` p95 최대 (a) 5.07 s 대 (b) 12.56 s로 수렴 시간 이득 0건(n=3) |
| (a)를 (d)로 교체 | X9 중복은 a2(claim-first)로 0/9 해소, `T_conv` p95 최대는 X2, X4, X5에서 (a) 5.08 s 대 (d) 6.90 s이고 평시 statement는 d2가 (a)의 1.70배 |
| 새 플랫폼(Temporal 등) | 범위 밖 |

## 결과

- 코드 변경 0건. `ModuleBoundaryTest` 영향 0건
- 이후 서비스 분리 제안은 EXP-183 rubric으로 채점하고 C1을 먼저 확인
- 하네스 재사용: `scripts/coupling-audit.py`, `load-tests/saga-patterns/`, `load-tests/interference/`

## 한계

- 단일 노트북 로컬 측정, saga 대안 (b)(c)(d)는 합성 단계 서비스 위의 프로토콜 수준 구현이며 운영 broker 구성이 아님
- 간섭 측정의 유효 쌍 n 1~2(규칙은 3)
- saga 행렬 실행 123/123(54 run과 #1245 69 run); 추가로 변형 a2 30 run, d2 33 run, 구 (a) 진단 9 run 실행(증거 run 14 별도)
- K4의 gate service time, K1, K2, K4, K5, K6의 m3.3은 미측정
- 이력 43일로 배포 주기 비율의 창이 짧은 한계
