# EXP-183: saga 패턴 비교와 서비스 분리 후보 채점

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `saga 100/s 고정 도착 12s; checkout 2.78 sessions/s + search 30 rps`, VU `saga worker 8; checkout k6 fixed 6; search 8`, S/P `S2/P2`
- 상태: 채점, 간섭 측정, saga 행렬 54/54 run과 #1245 재개 69/69 run 완료(전체 123 run, #1245에서 (a)(d) 기준 구현 교체). 범위는 결과 절
- 날짜: 2026-12-10
- 관련: [#1234](https://github.com/Neo1228/ATLAS/issues/1234), [ADR-0160](../02-decisions/adr/ADR-0160-capacity-model-and-saga-boundaries.md), [ADR-0059](../02-decisions/adr/ADR-0059-independent-inventory-location-service.md), [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md), [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [ADR-0075](../02-decisions/adr/ADR-0075-keep-payment-in-process.md), [EXP-108](EXP-108-dependency-slowness-thread-saturation.md), [EXP-137](EXP-137-statement-parallel-query-vs-writes.md), [EXP-160](EXP-160-location-cell-isolation.md), [EXP-161](EXP-161-catalog-search-redis-cache.md), [EXP-177](EXP-177-split-location-remote-e2e.md), [EXP-182](EXP-182-post-shipment-split-location-return-e2e.md)

## 문제

- ADR-0160은 서비스 분리를 네 조건 중 둘 이상 성립할 때만 후보로 올리도록 정했지만 조건별 판정 수치와 후보별 점수는 기록 0건
- ADR-0075(payment in-process)의 근거는 2026-11-25 한 번의 import 계수와 EXP-050 한 조건이며, 이후 Redis(admission gate, catalog cache, load shedding), Kafka(event log relay, HA)와 용량 실험이 쌓였지만 재채점 0건
- 돈·재고 흐름의 saga 패턴은 DB 오케스트레이션으로 구현되어 있으나 Kafka 기반 대안과 같은 장애 주입 조건의 비교 0건
- 질문 1: 어떤 후보 경계가 ADR-0160 조건 둘 이상을 수치로 만족하는가
- 질문 2: 현재 DB 오케스트레이션 saga를 Kafka command/reply, choreography, outbox+inbox로 바꾸면 장애 수렴, 중복 효과, 비용이 어떻게 달라지는가
- 부정 결과("분리가 정당화되지 않는다")도 데이터가 그렇게 말하면 기록

## 실험 의미 (#1259)

- 이 실험은 서비스별 DB로 가상 분리한 합성 구성에서 어떤 패턴이 맞는지 고르는 시험이며 현재 코드 변경이 아님
- 현재 코드: 단일 app DB 구간은 로컬 ACID transaction(`CheckoutPaymentServiceImpl.java:517` `applyPaymentResult`)이고 saga 보상은 외부 PayPal과 교차 DB location 경계에 한정
- 용어: "saga (a) DB 오케스트레이션"의 본체는 다단계 durable workflow(process manager). 정의와 경계 표는 [ADR-0163 saga 용어 정의](../02-decisions/adr/ADR-0163-service-split-scoring-and-saga-pattern.md#saga-용어-정의-1259)
- 과거 문서, 디렉터리(`load-tests/saga-patterns/`), 파일명의 "saga"는 개명 0건(historical)

### 외부 근거

| 출처 | 유형 | 열람한 문장 | 신뢰 근거 |
|---|---|---|---|
| [microservices.io, Saga](https://microservices.io/patterns/data/saga.html) | 사설(패턴 정의 저자 Chris Richardson의 사이트) | "Since Orders and Customers are in different databases owned by different services the application cannot simply use a local ACID transaction." | 패턴 카탈로그의 정의 출처 |
| [Azure Architecture Center, Saga](https://learn.microsoft.com/en-us/azure/architecture/patterns/saga) | 공식(Microsoft) | "Maintain data consistency in distributed systems by coordinating a sequence of local transactions across multiple services." | 벤더 공식 아키텍처 가이드 |
| [AWS Prescriptive Guidance, Saga orchestration](https://docs.aws.amazon.com/prescriptive-guidance/latest/cloud-design-patterns/saga-orchestration.html) | 공식(AWS) | "In distributed systems that follow a database-per-service design pattern, the two-phase commit is not an option." | 벤더 공식 설계 패턴 문서 |
| [Enterprise Integration Patterns, Process Manager](https://www.enterpriseintegrationpatterns.com/patterns/messaging/ProcessManager.html) | 사설(Hohpe, Woolf 저서의 패턴 사이트) | "Use a central processing unit, a Process Manager, to maintain the state of the sequence and determine the next processing step based on intermediate results." | 메시징 패턴 표준 참고서, 영속 상태 기반 단계 진행의 일반명 |
| [NServiceBus, Sagas](https://docs.particular.net/nservicebus/sagas/) | 공식(제품 문서) | "Design processes with multiple remote calls to use sagas." | 상용 메시징 프레임워크, 영속 상태 기계에도 saga 명칭 사용 |
| [MassTransit, Saga](https://masstransit.io/documentation/patterns/saga) | 공식(제품 문서) | "MassTransit supports this with consumer sagas and saga state machines." | 오픈소스 프레임워크, 같은 용례 |
| [Azure Architecture Center, Idempotent Consumer](https://learn.microsoft.com/en-us/azure/architecture/patterns/idempotent-consumer) | 공식(Microsoft) | "Avoid this failure window by writing the deduplication marker and the business side effects in the same transaction." / "Record the key with an in-progress state, and then perform the external action." | inbox(중복 제거 표식)의 설계 기준, 외부 호출은 in-progress, 외부 호출, completed 순서 |

- 열람 방법: `fetch-doc.py`로 본문을 열어 위 문장을 확인(2026-12-13). Garcia-Molina, Salem 1987은 초록만 확인해 본문 인용 0건
- 한계: 출처 문장은 패턴의 일반 정의이며 ATLAS 수치의 근거가 아님. 수치 판정은 이 문서의 사전 등록 규칙이 유지

## 범위 밖

- Temporal, Camunda, service mesh 등 새 플랫폼. 가정 인프라는 PostgreSQL, Redis, Kafka, Docker Compose, Grafana/Prometheus/Jaeger
- 운영 SLO 주장, 다중 host 측정, PayPal Sandbox 지연 분포 일반화
- 다른 에이전트의 진행 중 작업: checkout crash point 열거(CrashPointEnumeration), online migration 안전성, 변이 테스트, Idempotency 계약 차등 검증, 10M 규모·인덱스 비용. 이 연구는 해당 파일을 수정하지 않고 결과를 상호 참조만 함

## 사전 등록 시점에 알고 있던 것

- 문서에서 읽은 사실(측정 스크립트 실행 전)
  - ADR-0075: 결제 모듈이 다른 도메인 모듈을 import한 횟수 0, order 5개 클래스·application 16개 클래스가 결제를 호출(2026-11-25 `95519599` 기준)
  - `ModularDataOwnershipTest`: 도메인 모듈의 타 모듈 table 직접 읽기·쓰기를 금지. `application`은 조립 계층이라 app table 읽기 허용, 쓰기 예외 3개(`admission_ticket`, `payment_provider_reconciliation_checkpoint`, `order_inventory_webhook_outbox`)
  - `application.yml`: Tomcat max threads 40, Hikari 풀 10, catalog cache 기본 꺼짐(`atlas.catalog.cache.enabled=false`), TTL 30s
  - Kafka는 `order_inventory_event` relay(opt-in)에만 사용. 다른 topic 0건
  - EXP-137: settlement statement 병렬 쿼리의 쓰기 p95 악화 0건(A/B 0.986, 0.994)
  - EXP-108: PayPal 10s·4/s에서 스레드 40개 점유는 성립, 무관 요청 지연은 `λ×h > 40`에서만 성립
  - EXP-161(catalog): cache off 9.9/s, p95 11.0s, drop 587, cache on 30.0/s, p95 16.3ms
  - EXP-131: 단일 재고 row 한계 772.7/s
- 이 연구의 측정 run, 결합 계수 스크립트 실행, saga 하네스 smoke는 사전 등록 시점에 0건

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S2/P2: saga 비교는 합성 단계 서비스, 간섭 측정은 실제 앱 |
| rate | saga 하네스 100 saga/s 고정 도착 12s(D6, 200/s는 Python 서비스 포화 위험으로 하향); 간섭 측정 checkout 2.78 sessions/s(EXP-016 비율) + 검색 30 rps(P3, EXP-161) |
| VU/thread | saga worker 8; k6 pre-allocated 20 / max 50; 앱 Tomcat 40 threads, Hikari 10 |
| duration | saga 하네스 run당 부하 12s + 수렴 대기(약 25s); 간섭 run당 60s |
| dataset | saga 하네스 saga 수 run당 약 1,200(100/s×12s); 간섭 측정 100k product(D2)와 200 seller |
| 공식 | ADR-0160 `L=λ×W`, `K=λ×fanout`, `B=ceil(peak_λ/measured_λ_per_instance×S)`; 수렴 시간 `T_conv=terminal_ts−kill_ts` |
| 판정 | 아래 "채점 rubric"과 "판정 규칙" |
| 한계 | 단일 노트북, n=3, saga 대안 (b)(c)(d)는 합성 단계 서비스 위의 프로토콜 수준 구현 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 후보 경계

경계는 `config/module-table-ownership.txt`의 table 소유와 코드 패키지로 고정한다. 측정 중 경계를 바꾸지 않는다.

| 후보 | 소유 table(manifest owner) | 코드 위치 | 상위 흐름(보호 대상) |
|---|---|---|---|
| K0 inventory-location(대조군) | location scope `inventory_location_*`, `inventory_reservation*` | `atlas-inventory-location` | checkout 예약 |
| K1 settlement | `settlement_*`, `seller_payout_profile*`, `paypal_balance_report_*`(owner settlement) | `atlas-settlement`와 application payout 조립 | capture 확정 |
| K2 notification+audit outbox | `account_notification_*`(owner account), `domain_audit_event`(platform) | `atlas-account` 알림, application audit 조립 | 모든 상태 전이 |
| K3 catalog search read path | `product`, `product_*`, `seller_sku`(owner catalog) 읽기 | `atlas-catalog` 검색, `GET /api/products/search` | checkout, 재고 예약 |
| K4 admission queue | `admission_*`, `campaign`(owner admission), Redis gate | `atlas-admission` | checkout 진입 |
| K5 order refund/return saga | `order_refund*`, `order_return*`, `order_inventory_restock`(owner order) | `atlas-order` 환불·반품 | 환불 합계 정합성 |
| K6 payment | `payment_*`, `paypal_webhook_retry*`(owner payment) | `atlas-payment` | checkout, 환불 |

- K0은 이미 분리된 대조군. 같은 rubric이 K0에 둘 이상을 주지 못하면 rubric 자체를 무효로 보고 수정 내역을 이탈 기록에 남김
- 후보 정의는 manifest glob의 table 집합이며 실제 table 목록은 결과 절에 스키마 쿼리 출력으로 기록

## 채점 rubric (ADR-0160 네 조건의 수치 정의)

### C1 데이터 소유권 분리와 transaction 공유 0건

세 지표를 모두 만족해야 성립

| 지표 | 정의 | 측정 | 성립 기준 |
|---|---|---|---|
| m1.1 | 경계를 가로지르는 FK 수 | Flyway 전 migration을 적용한 PostgreSQL 18.6의 `pg_constraint`(`contype='f'`)에서 후보 table과 후보 밖 table을 잇는 FK | 0 |
| m1.2 | 후보 table과 후보 밖 table을 같은 transaction에서 쓰는 transaction 모양 수 | 실제 스택 e2e(checkout→authorize→capture→ship→return→refund→restock)에서 `log_statement=mod`와 `%x`로 transaction별 쓰기 table 집합을 모아 owner 집합 크기 2 이상인 서로 다른 모양을 셈. 보조로 `@Transactional` 메서드가 다른 모듈 서비스를 호출하는 정적 호출 수 | 0 |
| m1.3 | 후보 table에 대한 후보 밖 모듈의 SQL 쓰기 지점 수(읽기는 보고만) | Java SQL literal 정적 대조(`ModularDataOwnershipTest`와 같은 정규식) | 쓰기 0 |

- outbox/event 경유 값 전달은 경계 횡단 transaction 제외(값 복사이며 FK·쓰기 공유 0건)
- 후보가 outbox row를 상위 transaction 안에서 써야 하는 경우는 m1.2로 계수

### C2 장애 격리로 보호할 상위 흐름 격리

m2.1 또는 m2.2 중 하나 만족 시 성립, 측정값은 모델값보다 우선

| 지표 | 정의 | 성립 기준 |
|---|---|---|
| m2.1 | Little 점유 `L_c=λ_c×W_c`(후보의 피크 도착률 × SLO 대상 p95 service time) | `L_c ≥ 12`(Tomcat max 40의 30%. ADR-0160 payment 분리 조건의 30% 규칙) |
| m2.2 | 측정 간섭: 후보를 피크 `λ_c`로 자극할 때 보호 대상 흐름(checkout)의 p95 상승 | 기준선 대비 +30% 이상 그리고 절대 +20ms 이상, 또는 오류·drop이 +0.1%p 이상. 쌍 n=3 중 중앙값 |

- 평가 구성 두 가지
  - (i) 기본 구성
  - (ii) 문서화된 권장 구성(기존 레버 켜짐: catalog cache, 우선순위 load shedding)
  -> 성립 요구는 (ii) 기준
- modular monolith 안의 기존 레버가 같은 증상을 없애면 분리 근거 아님(ADR-0160 결정 5)
- m2.2를 측정한 후보는 모델 m2.1이 성립해도 m2.2가 불성립이면 C2 불성립
- 측정하지 못한 후보는 m2.1만 적용하고 `모델값`이라고 표시. 입력(`λ_c`, `W_c`)은 출처 EXP와 조건을 함께 기록

### C3 배포 주기 또는 자원 프로필 상이

m3.1과 m3.2를 모두 만족(주기)하거나 m3.3을 만족(자원)하면 성립

| 지표 | 정의 | 측정 | 성립 기준 |
|---|---|---|---|
| m3.1 | 주당 commit 수 비 | `origin/main` HEAD 기준 최근 90일, 후보 코드·migration 경로를 건드린 commit 수 ÷ 나머지 도메인 모듈의 중앙값(주당) | ≥ 2.0 또는 ≤ 0.5 |
| m3.2 | 독립 변경 비율 | 후보를 건드린 commit 중 다른 도메인 모듈 main 코드를 함께 건드리지 않은 비율 | ≥ 70% |
| m3.3 | CPU 비용 편중 | 간섭 측정 mixed run의 JFR에서 후보 경로 CPU 표본 점유 ÷ 후보 요청 점유(`ρ_c`) | `ρ_c ≥ 3` 그리고 CPU 점유 ≥ 10% |

- 문서·테스트만 바꾼 commit은 main 코드 commit 제외(제외 규칙은 스크립트에 고정)

### C4 보상과 멱등 계약을 기존 모듈이 소유

| 지표 | 정의 | 성립 기준 |
|---|---|---|
| m4.1 | 후보 경계를 넘는 쓰기 연산(코드 호출 지점)마다 (i) 멱등 키 (ii) 보상 또는 전진 복구 소유자 (iii) 결과 불명(UNKNOWN) 재확인 경로가 있는 비율 | 100% |

- 연산 목록은 호출 지점의 file:line 인용으로 결과 절에 표로 기록. 손으로 센 항목은 `수동 점검`으로 표시

## 판정 규칙 (측정 전 고정)

1. 후보 점수 = 성립한 조건 수(C1~C4)
2. **분리 구현 조건**: 대조군 K0 점수 ≥ 2, 그리고 어떤 후보 K1~K6이 점수 ≥ 2이면서 C1이 성립
   - C1 요구는 ADR-0160 문구보다 엄격한 이 연구의 안전 게이트 G1: C1 없는 분리는 분산 transaction이 필요하고 새 플랫폼 금지 전제와 충돌
   - 점수 ≥ 2이지만 C1이 불성립한 후보가 나오면 구현하지 않고 "ADR-0160 문구 보강"을 결정 항목으로 기록
3. 조건을 만족한 후보가 여럿이면 점수가 높은 것, 같으면 변경 호출 지점이 적은 것 하나만 구현
4. 구현 조건 불충족 시 구조 변경 0건
   - 후보별 수치 재검토 트리거를 ADR에 기록
   - 값싸고 정당하면 트리거 관측 지표 추가
5. 측정이 사전 등록 예측과 다르면 예측을 고치지 않고 "예측 대 결과" 표에 불일치로 기록

## 사전 예측 (측정 전 고정)

| ID | 예측 | 확신도 |
|---|---|---|
| P1 | K0 대조군: C1, C2, C4 성립(점수 ≥ 3) | 높은 편 |
| P2 | K6 payment: m1.2 > 0(같은 transaction에서 order/payment/ledger 갱신)로 C1 불성립. C2는 `4/s×10s=40` 입력으로 m2.1 성립. C3 불성립 | 중간 |
| P3 | K1 settlement: ledger를 capture 확정 transaction 안에서 쓰므로 C1 불성립. C2 불성립(EXP-137). 점수 ≤ 1 | 중간 |
| P4 | K2 notification+audit: audit·outbox가 상태 변경과 같은 transaction이라 m1.2 > 0, C1 불성립 | 중간 |
| P5 | K3 catalog search: C1 성립(읽기 전용). C2는 기본 구성(cache off)에서 m2.2 성립, 권장 구성(cache on)에서 불성립. 권장 구성 점수 ≤ 1 | 중간 |
| P6 | K4 admission, K5 refund saga: C1 불성립(checkout·환불 transaction이 같은 DB 행을 갱신) | 중간 |
| P7 | 종합: 구현 조건을 만족하는 후보 0개 → 구조 변경 없이 ADR 기록. 대안 가설 H_alt: K3가 권장 구성에서도 점수 ≥ 2 | 65% / 35% |

## saga 패턴 비교 설계

### 현재 패턴 문서화 (코드 읽기)

- 흐름 둘: M(checkout→reservation→authorize→capture→ledger), R(return→refund→ledger reverse→restock)
- 단계마다 현재 구현(DB 오케스트레이션, lease claim worker, outbox/event log), 보상, 멱등 키, 순서 가정을 file:line과 함께 결과 절에 표로 기록. 기존 ADR-0160 "Saga 경계" 표의 네 칸(로컬 transaction, provider call, 보상, 복구)을 모두 채움

### 비교 대상 패턴

| 패턴 | 상태 저장 | 단계 호출 | 이중 쓰기 방어 | 소비자 중복 방어 |
|---|---|---|---|---|
| (a) DB 오케스트레이션 | 오케스트레이터 DB row(상태, lease, attempt) | 워커가 `FOR UPDATE SKIP LOCKED`로 claim 후 단계 서비스 직접 호출 | 불필요(broker 미사용) | 단계 효과의 자연 키 UNIQUE |
| (b) Kafka command/reply 오케스트레이션(단순) | 오케스트레이터 DB row | command/reply topic. commit 뒤 직접 produce, 타임아웃 sweeper가 재전송 | 방어 0건(commit과 produce 사이 유실 허용) | 단계 효과의 자연 키 UNIQUE |
| (c) choreography(Kafka event log + 멱등 소비자) | 중앙 상태 0건, 서비스별 상태 | 서비스가 이전 이벤트를 구독해 자기 단계 수행, 다음 이벤트 발행 | 서비스별 outbox + relay(ADR-0067 방식) | 효과 자연 키 UNIQUE, inbox 없음, 효과 뒤 offset commit |
| (d) outbox + inbox 오케스트레이션 | 오케스트레이터 DB row | command/reply topic | 오케스트레이터와 서비스 양쪽 outbox + relay | 양쪽 inbox(`processed_message`) 선행 중복 제거 + 효과 UNIQUE |

### 합성 saga와 단계 서비스

- 단계 서비스 3개, 각자 별도 PostgreSQL database: location(예약, 보상=release tombstone), payment(provider 중복, 멱등 키=`saga_id`, 보상=refund), ledger(journal, UNIQUE `(saga_id, kind)`)
- provider 이중 서비스는 호출마다 지정 지연을 주고 멱등 키로 같은 응답을 재생. 거절 비율 5%(보상 경로를 일정하게 통과)
- 효과 장부(`effect_log`): 각 서비스의 실제 효과를 append-only 행으로 기록, 중복 효과 계수에 사용
- 완료 상태 = `COMPLETED`(예약 1, capture 1, ledger 1) 또는 `COMPENSATED`(예약 순 0, capture 순 0, ledger 0 또는 역분개)
- 금전 불변식: 모든 saga가 위 둘 중 하나로 끝나고 효과 중복 0

### 장애 주입 지점 (패턴마다 같은 지점)

[EXP-186](EXP-186-saga-crash-point-enumeration.md)이 병합됨(2026-12-10). 그 문서의 지점은 ATLAS 코드의 전수 열거이고 아래 X1~X10은 패턴 넷에 같은 지점을 걸기 위한 합성 하네스 지점이라 표를 교체하지 않고 대응만 기록(이탈은 D12). 대응: X1 ↔ EXP-186의 DB 경계 뒤(R1, P4 뒤), X2 ↔ 외부 호출 뒤 응답 유실(R3), X3 ↔ P10(provider capture 존재, 저장 0건), X4 ↔ P11~P12, X5 ↔ P13. EXP-186의 X1~X5는 취소 단계 ID이며 이 문서의 X1~X5와 무관

| ID | 주입 | 의미 |
|---|---|---|
| X1 | 오케스트레이터(또는 다음 단계 소비자)가 상태 commit 뒤 다음 단계 발송 전에 SIGKILL | commit 뒤 발송 유실 |
| X2 | 단계 서비스가 효과 commit 뒤 응답·reply 전에 SIGKILL | 응답 유실, 재시도 |
| X3 | provider capture 성공 뒤 로컬 기록 전 SIGKILL | UNKNOWN, 중복 capture 위험 |
| X4 | capture 기록 뒤 ledger 단계 발송 전 SIGKILL | pivot 이후 전진 복구 |
| X5 | ledger 효과 뒤 saga 종료 표시 전 SIGKILL | 종료 표시 유실 |
| X6 | 모든 command/event 2회 전달(중복 전달) | 소비자 멱등 |
| X7 | 한 saga의 단계 reply/event를 같은 파티션 순서와 다르게 지연(역전) | 순서 가정 |
| X8 | Kafka broker `docker pause` 20s | broker 장애 |
| X9 | 오케스트레이터 DB `docker pause` 10s | 상태 저장소 장애 |
| X10 | provider 응답 지연 > timeout(결과 불명) | UNKNOWN 재확인 |

- X1~X5: 프로세스 kill, 고정 지연 2s 뒤 재시작, run당 한 지점. 주입 시점 in-flight saga는 약 200/s × 평균 지연
- (a)는 broker 미사용이라 X6~X8을 `N/A`로 표시, 0 계수 0건
- 반복: 패턴 4 × 지점 10(해당 칸) × n=3, 순서 무작위(시드 고정, 시드 기록)

### 지표

| 지표 | 정의 |
|---|---|
| T_conv p50, p95 | 주입 시각 이후 비종료였던 saga의 `terminal_ts − kill_ts` 분포 |
| 중복 효과 수 | `effect_log`에서 saga 한 건당 같은 (단계, kind) 효과가 2회 이상인 saga 수와 초과 효과 건수 |
| stuck | 주입 후 120s에 비종료인 saga 수 |
| 불일치 | 불변식 위반 saga 수(예: capture 1, 예약 release, 환불 없음) |
| 평시 지연 | 주입 없는 run의 saga 완료 지연 p50/p95/p99, 처리량 |
| 메시지·바이트 | saga당 Kafka 메시지 수와 value bytes, `K=λ×fanout`, 파티션 수식 `ceil(bytes/s ÷ 목표)` |
| DB 비용 | saga당 DB statement 수와 transaction 수(서비스 합계) |
| 운영 구성 요소 | 상시 구성 요소 수(broker, relay, sweeper, 오케스트레이터)와 SPOF별 저하·실패(Kafka, Redis, DB) |

### 가설과 반증 기준

| 가설 | 반증 기준 |
|---|---|
| S1 (a)는 모든 주입 지점에서 중복 0, stuck 0, 불일치 0이고 `T_conv p95 ≤ 재시작 2s + lease 5s + poll 0.5s + 여유 2s = 9.5s` | 어느 지점이든 위반 |
| S2 (b)는 X1에서 command 유실로 stuck이 발생하고 sweeper 타임아웃(10s)에서야 수렴(`T_conv p50 ≥ 10s`) | X1 stuck 0이고 `T_conv p50 < 10s` |
| S3 (c)는 X7(역전)에서 불일치가 1건 이상(순서를 `aggregate_version`으로 거르지 않는 소비자) | X7 불일치 0 |
| S4 (d)는 모든 지점 중복 0, stuck 0, 불일치 0. 평시 DB statement가 (a)의 1.4배 이상 | 위반 또는 1.4배 미만 |
| S5 평시 지연 p50은 (a)가 (b), (c), (d)의 0.5배 이하(broker 왕복 없음) | 0.5배 초과 |
| S6 X8(broker 장애)에서 (a)는 영향 0, (b)(c)(d)는 20s 동안 진행 0건이고 복구 뒤 전부 수렴 | (a) 영향 있음 또는 (b)(c)(d) 복구 뒤 stuck |

### 패턴 변경 판정 규칙 (측정 전 고정)

- 현재 패턴 (a)를 유지하는 것이 기본
- 아래 중 하나가 성립하면 해당 경계에서 대안으로 바꾸는 근거로 인정
  1. (a)가 어느 주입 지점에서 중복, stuck, 불일치 > 0이고 같은 지점에서 대안은 0
  2. 대안이 `T_conv p95`를 (a) 대비 50% 이상 줄이면서 중복, stuck, 불일치 0
  3. 한 경계의 소비자(fanout)가 3개 이상이라 DB polling 비용이 `K=λ×fanout` 계산상 broker 비용보다 큼(ADR-0067 재검토 조건)
- 위 규칙은 K로 산출한 값과 측정 값을 모두 표에 적은 뒤 적용

## 간섭 측정 설계 (C2 m2.2, C3 m3.3)

- 목적: K3 catalog search와 K1 settlement 읽기가 같은 JVM·DB pool을 쓰는 checkout을 느리게 하는가
- 스택: `load-tests/evidence/stack.sh`의 app+PostgreSQL+Redis(권장 구성용), 100k product 시드(`load-tests/catalog-search/product-search-scale.sql`), `VACUUM ANALYZE`
- 보호 대상 흐름: `load-tests/buyer-checkout.js`(`PAYMENT_MODE=checkout-only`)의 checkout. 보호 지표는 checkout p95와 오류율
- 조건

| 조건 | 자극 | 구성 |
|---|---|---|
| A0 | checkout만 | 기본 |
| A1 | + 검색 30 rps(P3 모양) | 기본(cache off) |
| A2 | + 검색 30 rps | 권장(cache on, TTL 30s) |
| A3 | + settlement statement·ledger 읽기 | 기본 |

- 팔마다 n=3, 블록(반복)마다 조건 순서 무작위, 조건당 60s, 앞 10s는 warm-up 제외
- 같은 run에서 JFR 실행 표본을 모듈 패키지(`com.atlas.<module>`의 가장 깊은 도메인 프레임)로 귀속해 m3.3 입력으로 사용
- 위생
  - `.omp/scripts/measure-lock.sh` 짧은 획득 반복
  - VM `load1 < 4`, host `load1 < 12`일 때만 시작, 시작·종료 값 기록
  - aiops 컨테이너 기동 0건
  - 기준 초과 run은 `오염` 표시, 결론 제외, 표에는 유지

## 결합 측정 방법

- 정적 결합: `scripts/coupling-audit.py`(표준 라이브러리만). 모듈 쌍별 import 수와 fan-in/out, 타 모듈 클래스 호출을 포함하는 `@Transactional` 메서드, 타 모듈 table SQL 지점
- 스키마: 전 migration 적용 DB에서 FK, owner 대조
- 실행 중 transaction: 실제 스택 e2e(`load-tests/split-location-e2e`)에 `log_statement=mod`, `log_line_prefix`에 `%x`와 `%p` 포함, transaction별 쓰기 table 집합
- 쓰기 비율: transaction 모양별 table 쓰기 건수/요청 × 트래픽 가정의 요청 rate
- 배포 주기 proxy: `git log --since=90.days origin/main` 경로별 commit 수
- 원자료는 저장소 밖 임시 폴더에 두고 집계 표는 이 문서에 옮김(experiment-artifacts 규칙). 스크립트 `scripts/coupling-audit.py`와 saga 하네스 `load-tests/saga-patterns/`는 재사용 하네스라 저장소에 올림

## 구현 분기 (판정 규칙 2에 해당할 때만)

- inventory-location 패턴을 따라 별도 bootable runtime과 별도 database, 기존 HTTP 계약 또는 Kafka event log와 outbox+inbox, 멱등 키, fencing
- 기본 경로는 monolith, 분리는 opt-in. ArchUnit/`ModuleBoundaryTest`, 실제 PostgreSQL 통합 테스트
- 같은 시나리오로 monolith와 분리를 비교(p50/p95/p99, 처리량, 분리 서비스 정지/지연, 중복 전달, 역전, broker 장애), n≥3 무작위, measure-lock

## 관측 계획과 GUI 증거

- 실제 Grafana 패널(공식 grafana-image-renderer, 1600×720)과 Jaeger trace, 증거는 `evidence` 브랜치 `pr-<N>/`에 게시하고 raw URL, sha256, 시간 범위를 이 문서와 PR 본문에 기록
- 구현 0건이면 saga 장애·수렴 시나리오(실제 스택 run)를 같은 방식으로 캡처, HTML 표와 테스트 코드 화면 사용 0건
- JFR/flamegraph는 CPU 질문이 생길 때(m3.3)만

## 조건 변경 기록 (측정 중)

위 표는 고치지 않고 변경은 이 절에 시각과 이유를 추가, 아래 변경은 모두 간섭 측정 run과 saga 행렬 run보다 먼저 기록(결합 계측 일부는 실행 완료). D9 이후는 행렬과 간섭 run 뒤에 추가한 항목(시각 표기)

| ID | 시각 | 변경 | 이유 | 판정에 미치는 영향 |
|---|---|---|---|---|
| D1 | 2026-12-10 02:28 KST | 배포 주기 창: 요청 90일, 실제 이력 43일(첫 commit 2026-10-29). 로컬 clone이 shallow(99 commit)여서 `git fetch --unshallow` 후 측정 | 저장소 이력이 90일 미만, m3.1은 같은 창 안의 비율이라 정의 유지 | 0건(창 길이만 보고) |
| D2 | 02:28 KST | m1.2 실행 중 trace는 `%x` 대신 `%v`(virtual transaction id)로 transaction 묶음. 첫 파싱의 statement 첫 줄만 읽는 결함으로 모양 누락(`%x`는 첫 쓰기 시점에 0), 수정 전 표로 판정 규칙 변경 0건 | `log_statement=mod`에서 트리거 작성 행(`domain_audit_event`)은 statement 로그에 미표시 | K2는 트리거 6개를 정적 계수로 보충(m1.2 보조) |
| D3 | 02:28 KST | m1.2 실행 중 trace의 흐름은 `split-location-e2e`의 `flow.mjs`(split 출고 전 취소)와 `flow-return.mjs`(출고 후 반품) 한 run(실제 PayPal Sandbox, 105/105 통과). 기본 로컬 재고 경로(flag off)의 checkout transaction은 간섭 측정 스택의 checkout k6로 보충 | 원격 예약 경로만으로는 기본 경로의 `inventory_pool` 같은 transaction 쓰기를 못 봄 | K0·K4의 m1.2 입력이 두 trace의 합집합 |
| D4 | 02:28 KST | 간섭 측정: 조건 A3(settlement 읽기 자극) 제외, 조건 A0x/A1x(load shedding 끔, cache 끔)와 A0c(권장 구성 기준선) 추가. 보호 지표는 checkout 세션 지연(카트 2회 + checkout). 구성은 default(load shedding 켜짐, cache 끔), nosched, recommended(load shedding + cache 켜짐) 3개 | settlement 자극에 시드한 원장과 seller 소유 계정 오케스트레이션이 필요, EXP-137이 DB 수준 간섭 0건을 기측정. 기본 구성에 우선순위 load shedding이 기본 켜짐(LOW 한도 6)이라 무보호 참조 없이는 레버의 몫 분리 불가 | C2 판정은 (ii) 권장 구성 쌍(A0c→A2)으로만 함. K1은 m2.1 모델값(`모델값` 표시) |
| D5 | 02:28 KST | m3.3 CPU 귀속: JFR 대신 async-profiler `itimer` collapsed 스택을 모듈로 귀속. 요청 점유는 k6 요청 수 비 | 앱 이미지가 JRE라 `jcmd` 부재, 하네스(EXP-148 계열)가 async-profiler 기사용 | 0건 |
| D6 | 02:28 KST | saga 하네스: 단계 서비스에 자연 키 없는 4단계 NOTIFY(카운터 증가)를 추가. 관측 지표 `T_conv`의 시계는 같은 VM(runner 컨테이너)의 `time.time()`. 부하는 100 saga/s × 12s(run당 1,200건), 주입은 부하 시작 4s 뒤. Kafka consumer `session.timeout.ms=6000`, `heartbeat.interval.ms=2000`. (a)의 Idempotency-Key 테이블이 inbox 역할 | 등록한 3개 단계(예약, capture, ledger)는 모두 자연 키라 inbox 유무가 결과에 미반영. 200/s는 Python 서비스 프로세스 포화 위험이 있어 smoke에서 확인한 100/s로 하향. consumer 기본 `session.timeout.ms` 45s는 수렴 시간을 broker 설정이 결정 | S1~S6 판정 기준 불변. 중복 효과 지표가 NOTIFY에 대해서만 패턴을 가름 |
| D7 | 02:28 KST | 한 saga 지점 X1은 패턴마다 소유 role이 다름: (a)(b)(d) 오케스트레이터, (c) order 서비스의 relay. X4: (a)(b)(d) 오케스트레이터, (c) payment 서비스 | choreography에는 오케스트레이터 부재 | 0건 |
| D8 | 2026-12-10 02:32 KST | 간섭 측정의 보호 흐름: `buyer-checkout.js` 대신 `load-tests/interference/checkout-session.js`(카트 담기 2회, checkout, 취소). 지표는 세션 지연 p50/p95/p99와 checkout POST 지연 | smoke에서 `buyer-checkout.js`가 buyer당 두 번째 세션부터 409(미결제 checkout slot 규칙)라 반복 측정 불가. 세션 끝 취소가 slot을 반환하고 예약·보상 경로를 같이 지남 | 판정 기준 불변(보호 흐름의 p95 상승) |
| D9 | 2026-12-10 10:00 KST | saga 행렬 폐기 2 run(`045-d-X3-2`, `046-c-X6-1`)을 같은 인자로 재실행. 이유: 측정 잠금 없이 뜬 다른 에이전트의 idem GUI 스택과 시간이 겹침(09:46 KST 전후). `run.py`는 주입 전에 run이 끝나 `kill_ts`가 빈 파일일 때 실패하던 결함도 수정(`007-c-X3-3`) | 오염 run을 표에 넣지 않는다는 위생 규칙 | 판정에 쓰는 표는 폐기 2 run의 재실행값으로 교체. 폐기 값은 `results-discarded`에 보존 |
| D10 | 2026-12-10 10:38 KST | GUI 증거 도구를 질문에 맞춰 추가: compose profile `evidence`에 Kafka UI(`provectuslabs/kafka-ui:v0.7.2`)와 Jaeger(`jaegertracing/jaeger:2.23.0`)를 추가하고 `saga.py`에 `OTLP_URL`이 있을 때만 단계 span을 보내는 코드를 추가. 증거 run은 행렬과 별도 15 run(`--idx-base 100 --evidence --trace`, n=1, trace 전송 켜짐)으로 실행하고 행렬 54 run과 분리 | 중복 전달·메시지는 Kafka topic에서, 단계 사이 gap은 trace waterfall로만 확인 가능. 행렬 run은 `OTLP_URL`이 비어 있어 코드 경로가 동일 | 행렬 결과 불변. 증거 run의 지연은 trace 전송 때문에 행렬보다 느릴 수 있어 표에 넣지 않고 GUI 증거 절에만 사용 |
| D11 | 2026-12-10 11:00 KST | 간섭 GUI 패널 3개를 같은 팔로 다시 실행(`--arms A1x,A0c,A2`, rep 1, n=1 각각)해 창 가장자리 빈 구간 제거. 앱·DB를 새로 만든 run이라 위 간섭 결과 표(18 run)와 합산 제외. checkout 패널은 p95 한 계열로 축소 | 기존 패널은 Prometheus 데이터가 내려간 스택에서 렌더링되어 창에 최대 약 20 s의 빈 가장자리 존재 | 간섭 판정 불변 |
| D12 | 2026-12-10 11:10 KST | 장애 주입 지점 표를 EXP-186 지점으로 교체하지 않고 대응표만 추가(위 "장애 주입 지점" 절). 병합 확인 시점은 마지막 rebase | 사전 등록 문구는 병합 시 교체였으나 EXP-186 지점은 ATLAS 클래스 경계이고 이 하네스의 지점은 패턴 사이 동일 위치가 목적. 교체하면 (a)~(d)에 대응 지점이 없는 칸이 생김 | 판정 불변 |
| D13 | 2026-12-10 KST (#1245 측정 전) | #1245 재개 조건: (1) X9의 S1 시간 기준을 `T_conv p95 ≤ 17.5 s`(정지 10 s + lease 5 s + poll 0.5 s + 여유 2 s)로 고정. X7, X10은 `T_conv` 정의 불가라 stuck, 불일치, 중복으로만 판정. (2) (d)의 개선 변형 d2(inbox 삽입을 효과·reply outbox와 같은 transaction으로 이동, 구현 환경 변수 `INBOX_LATE=1`)를 `run.py` 패턴 이름 `d2`로 추가하고 X3, X5, X6, X9 × n=3 = 12 run. (3) 재개 run은 `--idx-base 200`, d2 run은 `--idx-base 300`. (4) `analyze`에 `last_terminal_after_start`(부하 시작 기준 마지막 종료 시각) 추가: kill 또는 정지 기준이 없는 X7, X10의 지연 꼬리 비교용 | 기존 S1 기준 9.5 s는 kill 지점용이라 X9의 10 s 정지와 구조적 불일치. d2는 X3 stuck 원인 가설(H-d)을 A/B로 확인. idx 분리는 run 폴더와 topic 접두사의 충돌 방지 | 기존 54 run의 값과 판정 불변. 새 칸의 기준만 추가 |
| D14 | 2026-12-10 13:27 KST (69 run 본 행렬 66 run 확정 뒤, 3 run 재실행 전) | (1) `saga.py` `crash()`의 `kill_ts` 쓰기 경쟁 수정: 원인 추정은 같은 process의 consumer thread 여러 개가 동시에 도달해 한 thread가 파일을 연 직후 다른 thread의 `os._exit`로 빈 파일 발생(재현 0건, 영향 3 run 모두 thread 여럿인 role). 락 안에서 한 번만 쓰도록 변경. 영향 run 3개(`220-d-X2-1`, `245-d-X4-3`, `262-d-X2-2`, 주입은 발생했으나 `T_conv` 기준 시각 소실)는 `results-discarded-1245`로 옮기고 같은 인자로 재실행. (2) 패턴 a2(아래 추가 사전 등록)와 진단 run 추가, `analyze`에 `dup_kinds`(초과 효과 종류별 건수) 추가 | (1) 주입 시각이 없으면 `T_conv` 산출 불가; D9에서 이미 한 번 드러난 결함. (2) 본 행렬에서 (a)의 X9 중복이 나와 원인 종류 확인과 수정 후보 A/B가 판정 규칙 1 해석의 선행 조건 | 기존 66 run의 값은 불변. 재실행 3 run은 새 값 |
| D15 | 2026-12-10 13:38 KST (chunk 3의 d2, a2, 진단 21 run을 본 뒤, 추가 run 전) | (a)와 a2의 X9를 각 6 run 더 실행(`--idx-base 600`, `--idx-base 700`, 각 rep 1~6, 총 (a) X9 12 run, a2 X9 9 run). 추가는 이 한 번으로 고정, 결과에 따른 추가 확대 0건 | 위 추가 사전 등록의 n=3은 (a)의 X9 중복 발생률(본 행렬 2/3, 진단 1/3)이 중간이라 a2가 3/3 무중복이어도 우연일 확률이 높아 변별력 부족. 6 run씩 더하면 발생률 약 40%일 때 a2의 9/9 무중복이 우연일 확률이 약 1%(0.6의 9제곱) | 본 행렬 판정 불변. a2 채택 기준은 a2 X9 전체 9 run의 중복 0 |
| D16 | 2026-12-10 13:44 KST (d2 12 run, a2 X3, X9, X10 15 run과 (a) X9 12 run을 본 뒤, 회귀 run 전) | 하네스 기준 구현을 d2와 a2로 바꾸기 전에 나머지 지점의 회귀를 확인: a2는 base, X1, X2, X4, X5 × n=3 = 15 run(`--idx-base 800`), d2는 base, X1, X2, X4, X7, X8, X10 × n=3 = 21 run(`--idx-base 900`). 예측은 "회귀 사전 등록" 단락 | 기준 구현 교체는 이전에 측정한 지점 밖에서 stuck, 중복, 지연을 키우지 않는다는 근거가 있어야 함 | 판정 불변. 교체 결정만 이 run에 의존 |

## 결과

아래 결합 계측 수치는 `scripts/coupling-audit.py`의 출력이며 원자료는 저장소 밖 임시 폴더

### m1.1 cross-boundary FK

- 전 migration V1~V40 적용 PostgreSQL 18.6, table 91개, FK 96개, cross-owner FK 23개

| 후보 | table 수 | cross FK 수 |
|---|---:|---:|
| K1 settlement | 14 | 6 |
| K2 notification+audit | 2 | 1 |
| K3 catalog search | 6 | 12 |
| K4 admission | 3 | 4 |
| K5 refund/return | 7 | 8 |
| K6 payment | 11 | 2 |

### m1.2 실제 스택 e2e transaction 모양

- 실제 PayPal Sandbox, `flow.mjs`와 `flow-return.mjs` 105/105 통과, 쓰기 transaction 13,445건, 모양 46개 중 owner 2개 이상 8개

| 후보 | 후보 밖 table도 쓴 모양 수 | 대표 모양 |
|---|---:|---|
| K1 settlement | 4 | `buyer_checkout, order_fulfillment, purchase_order, settlement_entry, settlement_journal, settlement_seller_allocation` 한 transaction |
| K5 refund/return | 4 | `order_refund_request, payment_refund_operation, settlement_payout, settlement_refund_reservation` 한 transaction |
| K6 payment | 6 | 위 두 모양과 `buyer_checkout, payment_attempt, purchase_order` |
| K2 notification+audit | 2 | `account_notification_outbox`와 `user_account, buyer` 같은 transaction. `domain_audit_event`는 트리거 6개(account 1, payment 2, settlement 3)가 같은 transaction에서 작성 |
| K3 catalog search | 2 | seller 온보딩, SKU 등록(inventory 풀 생성) |
| K4 admission | 0 | e2e 미경유(checkout 경로의 `admission_*` 쓰기는 정적 호출로 확인) |

- 한계 1: 트리거 작성 행은 statement 로그에 미표시
- 한계 2: 기본 로컬 재고 경로(flag off)는 이 trace에 부재(D3)

### m1.2 정적 보조와 m1.3

- `@Transactional`/`TransactionTemplate` 영역 중 타 모듈 서비스를 호출하는 영역: payment 14, settlement 12, catalog 10, inventory 8, account 5, order 3, admission 2(호출된 모듈 기준)
- 타 모듈 소유 table SQL: 도메인 모듈 0건(`ModularDataOwnershipTest`), application만 접근(쓰기 3 = ADR-0141 예외 3개, 읽기 14)
- K1 쓰기 0 읽기 1, K4 쓰기 1 읽기 2, K5 쓰기 0 읽기 2, K6 쓰기 1 읽기 6, K2·K3 0

### 모듈 쌍 import

- 도메인 모듈 사이 양방향 import 0쌍. payment, settlement, inventory, account는 fan-out 0인 leaf
- 주요 쌍: order→payment 19(클래스 6), order→settlement 6, order→inventory 15, order→catalog 22, application→order 110, application→settlement 70, application→payment 67
- `inventory-location`은 in/out import 0(HTTP 계약만)

### m3.1과 m3.2 배포 주기

- origin/main, 이력 43일, non-merge commit 714건

| 후보 | commit 수 | 도메인 중앙값 대비 비 | 독립 변경 비율 | m3.1 | m3.2 |
|---|---:|---:|---:|---|---|
| K0 inventory-location | 9 | 0.64 | 33% | 미성립 | 미성립 |
| K1 settlement | 34 | 2.43 | 59% | 성립 | 미성립 |
| K2 notification+audit | 10 | 0.71 | 60% | 미성립 | 미성립 |
| K3 catalog search | 16 | 1.14 | 81% | 미성립 | 성립 |
| K4 admission | 14 | 1.00 | 36% | 미성립 | 미성립 |
| K5 refund/return | 26 | 1.86 | 54% | 미성립 | 미성립 |
| K6 payment | 36 | 2.57 | 53% | 성립 | 미성립 |

- C3 주기 조건(m3.1과 m3.2 동시) 성립 후보 0개

### C2 장애 격리 (m2.1 모델값과 m2.2 측정)

- 입력은 모두 기존 EXP의 값이며 이 연구가 새로 잰 것은 K3의 m2.2 뿐
- 성립 요구는 권장 구성 (ii) 기준. 기본 구성 (i)은 참고

| 후보 | `λ_c` | `W_c` | `L_c` | 출처 | 권장 구성 (ii) 판정 |
|---|---:|---:|---:|---|---|
| K0 inventory-location | 40/s | 2 s | 80 | EXP-108 위치 칸 | 성립(모델값). 같은 칸 카탈로그 p95 7.3~7.5 s(대조 7~10 ms) |
| K6 payment | 4/s | 10 s | 40 | EXP-108 PayPal 칸 | 불성립. 기본 구성은 성립이나 bulkhead 20/30(ADR-0098) 켜면 카탈로그 p95 6~8 ms, 포화 `D` 0.000 |
| K3 catalog search | 30/s | 0.0163 s(cache on) | 0.49 | EXP-161, ADR-0160 | 불성립. 모델 `L<12`, 측정 m2.2 쌍 2개의 p95 비 0.82와 1.09 |
| K1 settlement | 4 reader | 0.858 s | 3.4 | EXP-137 1m 판매자 | 불성립. 쓰기 p95 A/B 0.986~0.994, 요청 p95 B/A 1.011~1.032 |
| K2 notification+audit | 0.116/s | 30 s | 3.5 | EXP-113 가정 | 불성립. outbox worker(A2) 안에서 탐침 10/10, p95 389 ms |
| K5 refund/return | 0.0139/s | 10 s | 0.14 | EXP-128(20,000 captures/day)에 EXP-114 환불 비율 6% | 불성립 |
| K4 admission | 2,000/s | 미측정 | 계산 불가 | EXP-060, EXP-138 | 불성립(gate 호출의 p95 service time 입력 0건) |

- K0의 `λ_c`, `W_c`는 위치 서비스 호출이 동기일 때의 값. 분리해도 동기 호출의 스레드 점유가 남는다는 점이 EXP-108에서 측정된 사실이고 `RemoteLocationClient.CellGuard`(EXP-160)가 그 완화 장치
- K6은 기본 구성에서 성립하지만 같은 증상을 modular monolith 안의 기존 레버가 없애므로 ADR-0160 결정 5에 따라 분리 근거 아님

### C3 자원 프로필 m3.3과 간섭 측정 결과 (K3)

- 간섭 측정: 3 구성 × 조건 6개 × rep 3 = 18 run 계획, 18 run 실행, 세션 0건으로 무효인 run 7개(아래 표에 표시), 유효 run 11개
- 호스트 오염 run 0개(시작 VM load1 0.46~3.98, host load1 2.1~6.6, 게이트 VM 4, host 12)
- 무효 run 7개의 원인은 k6 stdout을 저장하지 않아 확인 못 함(같은 스택의 5 s 재현 run은 세션 14/14 정상), `run.py`가 이후 무효 run의 k6 꼬리를 결과에 기록하도록 수정

| 조건 | 구성 | 유효 run | checkout 세션 p95 ms(run별) | 오류 | 검색 p95 ms | 검색 오류율 |
|---|---|---:|---|---|---|---|
| A0 | default | 2 | 89.1, 75.7 | 0 | - | - |
| A1 | default | 2 | 86.7, 114 | 0 | 1,005~1,044(3 run) | 0.388~0.397 |
| A0x | nosched | 1 | 72.7 | 0 | - | - |
| A1x | nosched | 1 | 1,593 | 113/164 세션 | 1,201~1,356(3 run) | 0~0.012 |
| A0c | recommended | 2 | 84.7, 75.7 | 0 | - | - |
| A2 | recommended | 3 | 69.7, 82.4, 79.4 | 0 | 9.3~9.8(3 run) | 0.006~0.010 |

| 쌍 | 유효 쌍 | p95 비(쌍별) | p95 차 ms(쌍별) | m2.2 |
|---|---:|---|---|---|
| (ii) A0c→A2 권장 | 2 | 0.82, 1.09 | -15.0, +6.7 | 불성립 |
| (i) A0→A1 기본 | 1 | 1.15 | +11.0 | 불성립. 검색 오류율 0.39는 load shedding이 검색을 쳐낸 값 |
| 무보호 A0x→A1x | 1 | 21.91 | +1,520.3 | 성립(n=1, 오류+drop 69.5%p 증가, 재캡처 A1x 199 ms로 미재현) |

- m2.2 규칙은 쌍 n=3 중앙값이지만 유효 쌍은 권장 구성 2, 기본 1, 무보호 1(방향 일관, 판정 후보 K3가 C1에서 먼저 탈락하므로 결정 불변, n 부족은 한계에 기록)
- 해석: 무보호 구성에서 검색 30 rps가 checkout 세션 p95를 21.9배(n=1)로 키운 결과. 기존 레버 둘(load shedding, catalog cache)이 각각 그 증상을 제거하므로 분리 근거 아님
- 재현성: GUI 재캡처 run(D11)의 무보호 A1x는 세션 p95 199 ms, 오류 0으로 위 1,593 ms와 불일치(GUI 증거 절). 무보호 21.9배는 n=1이고 재현 0건이라 확신 낮음, C2 판정(권장 구성 쌍)에는 영향 0건
- DB 자원 편중(`docker stats` 시점 값): A1 postgres CPU 502~936%, A2 3.3~8.2%, A0 3.3~7.6%. 검색 cache off의 DB 코어 사용 5~9개, cache on은 0.1개 미만
- m3.3(JVM 표본, 사전 등록 정의): catalog 점유 A1 10.5~15.9%, 검색 요청 점유 82~100% → `ρ_c` 0.13~0.19로 기준 3 미달. DB CPU 편중은 사전 등록 m3.3 정의 밖이므로 판정 입력 0건
- K1, K2, K4, K5, K6의 m3.3은 `checkout-only` 흐름에 해당 경로가 없어 미측정이므로 C3 불인정

### C4 보상과 멱등 계약 m4.1 (수동 점검)

- 경계를 넘는 쓰기 호출 지점마다 (i) 멱등 키 (ii) 보상 또는 전진 복구 소유자 (iii) UNKNOWN 재확인을 확인
- K1의 (iii)은 in-process 호출이라 미해당. 분리 시 신규 항목이므로 충족으로 세지 않고 "분리 시 신규"로 표시

| 후보 | 호출 지점 | (i) 멱등 키 | (ii) 소유자 | (iii) UNKNOWN | m4.1 |
|---|---|---|---|---|---|
| K0 | `LocationClient` 7개 연산 | `idempotencyKey`, `reservationId`, `restockKey` | `ReservationTransitions`(`:92` RETRYABLE_UNKNOWN, `:33` CLAIM_RESULT_UNKNOWN) | 재시도와 NEEDS_REVIEW(`LocationRestockServiceImpl:185`) | 7/7 |
| K1 | order에서 10개(`OrderServiceImpl:497`, `CheckoutPaymentServiceImpl:569`, `OrderRefundServiceImpl:291,452,506,823,894,902,903,1033`) | `ON CONFLICT`(source_attempt_id, source_refund_id, source_credit_back_id, refund_id: `SettlementJournalRepository:45,72,100`, `SettlementRefundReservationRepository:35`) | order 환불 상태 기계, `releaseRefundReservation`(`:291,:506`) | 분리 시 신규(in-process라 미해당) | 10/10(iii 제외) |
| K2 | `AccountServiceImpl:571` 1개 | `ON CONFLICT (account_id, purpose)`(`AccountNotificationRepository:35`) | account 알림 worker의 lease와 attempts | at-least-once 재전송 허용(EXP-113 A2) | 1/1 |
| K3 | 쓰기 0개(읽기 전용) | 미해당 | 미해당 | 미해당 | 0/0(공허하게 성립) |
| K4 | order의 `releaseCheckoutSlot` 5개(`OrderServiceImpl:125,149,445,503,511`)와 `releaseSellerSkuCheckoutSlot` 1개(`CartCheckoutServiceImpl:344`) | 상태 가드 `checkoutSlotHeld()`(`AdmissionServiceImpl:436`) | order 취소 경로와 expiry sweeper(ADR-0146) | sweeper가 누수 slot 회수 | 6/6 |
| K5 | `OrderRefundServiceImpl`의 payment 쓰기성 호출 10개(`:275,276,447,448,511,828` 포함), settlement, location restock | `paymentKey`, `refund_id`, `restockKey(refundId)`(`LocationRestockServiceImpl:70`) | order 환불 요청과 `retryRefundOperation`(`PaymentService:87`) | `resolveExpiredRefund`(`:103`), restock NEEDS_REVIEW | 연산 종류 전수 |
| K6 | order에서 payment 쓰기성 호출 41개(전체 60개 중 `find*`와 `matches*` 제외. 예 `CheckoutPaymentServiceImpl:171,172,202,256,278,408,467,643`, `OrderServiceImpl:227,272`) | `idempotencyKey`, 자연 키 `checkoutId` | payment `reconcile*`(`PaymentService:24-41`), `markOwnerApplied` | `reconcile*`, `resolveExpiredApproval`(`:64`) | 연산 종류 전수 |

- 수동 점검 범위: K0, K1, K2, K4는 호출 지점 전수. K5, K6은 payment 연산 종류별로 확인하고 같은 연산을 쓰는 호출 지점은 연산 결과를 재사용(호출 지점 전수 대조 0건)
- C4는 7개 후보 모두 성립. modular monolith가 이미 계약을 소유하므로 후보를 가르지 못하는 조건

### 채점표와 판정

| 후보 | C1 | C2 | C3 | C4 | 점수 | 구현 조건(점수 2 이상이면서 C1) |
|---|---|---|---|---|---:|---|
| K0 inventory-location(대조군) | 성립 | 성립(모델값) | 불성립 | 성립 | 3 | 대조군 |
| K1 settlement | 불성립 | 불성립 | 불성립 | 성립 | 1 | 아니오 |
| K2 notification+audit | 불성립 | 불성립 | 불성립 | 성립 | 1 | 아니오 |
| K3 catalog search | 불성립 | 불성립 | 불성립 | 성립 | 1 | 아니오 |
| K4 admission | 불성립 | 불성립 | 불성립 | 성립 | 1 | 아니오 |
| K5 refund/return | 불성립 | 불성립 | 불성립 | 성립 | 1 | 아니오 |
| K6 payment | 불성립 | 불성립 | 불성립 | 성립 | 1 | 아니오 |

- K0 C1: 별도 database(FK 불가), 도메인 모듈 import 입출력 0, 두 FK(`V1:40`, `V4:5`)는 location database 안쪽. 정의상 m1.2 0 (공유 transaction 불가)
- K0 점수 3 ≥ 2이므로 rubric 유효(예측 P1 일치)
- 판정 규칙 2: K1~K6 중 점수 2 이상 후보 0개 → 분리 구현 0건, 구조 변경 0건
- K6 점수는 기본 구성 (i)에서 2(C2 성립). 단 C1이 불성립이므로 규칙 2에 해당하지 않고 "ADR-0160 문구 보강"(C1을 필요 조건으로 명시)을 결정 항목으로 기록

### 예측 대 결과

| ID | 결과 | 일치 |
|---|---|---|
| P1 | K0 점수 3(C1, C2, C4) | 일치 |
| P2 | K6 C1 불성립 일치, C3 불성립 일치, C2는 기본 구성 성립이나 권장 구성(bulkhead)에서 불성립 | 부분 불일치: C2를 구성 무관하게 성립으로 예측 |
| P3 | K1 C1 불성립, C2 불성립, 점수 1 | 일치 |
| P4 | K2 C1 불성립(`account_notification_outbox`와 `user_account`, `buyer` 같은 transaction) | 일치 |
| P5 | K3 C1 성립 예측, 실제 m1.1 12로 불성립. 기본 구성 m2.2 성립 예측, 실제 불성립(load shedding이 보호). 권장 구성 점수 1 | 불일치 2건, 점수 ≤1은 일치 |
| P6 | K4, K5 C1 불성립 | 일치 |
| P7 | 구현 후보 0개, H_alt(K3 권장 구성 점수 2 이상) 기각 | 일치 |

### saga 패턴 비교 결과 (행렬 54/54 run 실행)

- 계획 우선순위 부분집합: (a)는 base, X1, X3, (b)(c)(d)는 base, X1, X3, X6, X8, 칸 18개 × n=3 = 54 run. 전체 계획 123 run 중 54 실행, 69는 범위 밖으로 닫았다가 #1245에서 실행(아래 "#1245 재개 결과")
- 실행 54/54, 순서 무작위(`--seed 183`), 합성 saga 100/s × 12 s(run당 약 1,200건), 주입은 부하 시작 4 s 뒤, 오염 run 0개. 원자료는 저장소 밖 `~/.cache/atlas-saga-patterns/results`
- 폐기 2 run: `045-d-X3-2`(09:43:14 KST 시작)와 `046-c-X6-1`(09:45:34 KST 시작)은 측정 잠금 없이 뜬 다른 에이전트의 idem GUI 스택(09:46 KST 전후)과 시간이 겹쳐 폐기(`results-discarded`로 이동, 표 제외). 같은 인자로 재실행(09:52:03~10:00:18 KST 시작)해 54/54를 채움
- 부하 공변량: 행렬 전체의 시작 VM load1 최대 3.88, 시작 host load1 최대 11.21(`040-c-X1-1`, 게이트 host 12 미만이라 오염 0으로 집계). 재실행 구간(`045`~`054`)의 시작 VM load1 1.18~3.88, host load1 4.0~8.3
- 한계: run 1회가 약 25 s(합성 saga 1,200건)이고 p95는 run 안의 분위수; run 사이 분산이 커서(예: (a) X1 `T_conv` p50 5.05/5.02/2.73) n=3 값을 모두 표기; 단일 노트북, 단일 broker, Python 합성 서비스(JVM 아님)라 절대 시간이 아니라 패턴 사이 상대 비교용

지점별 결과(run별 값은 rep 1/2/3 순서, `T_conv`는 주입 시각에 비종료였던 saga의 종료까지 시간, `-`는 값 없음)

| 패턴 | 지점 | run | stuck(run별) | 불일치 | 중복 효과 saga(run별) | 초과 효과(run별) | `T_conv` p50 s(run별) | `T_conv` p95 s(run별) | 주입 후 마지막 종료 s(최대) | 주입 시 in-flight(run별) |
|---|---|---:|---|---|---|---|---|---|---|---|
| (a) | X1 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 5.05/5.02/2.73 | 5.05/5.07/5.04 | 11.72 | 6/9/58 |
| (a) | X3 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | -/4.10/4.18 | -/4.18/4.19 | 9.54 | 0/7/8 |
| (b) | X1 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 12.00/10.35/6.16 | 12.06/12.38/12.56 | 12.56 | 10/13/12 |
| (b) | X3 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 6.61/6.59/6.64 | 6.62/6.60/6.65 | 12.80 | 13/18/13 |
| (b) | X6 | 3 | 0/0/0 | 0/0/0 | 1144/1152/1130 | 1144/1152/1130 | -/-/- | -/-/- | - | 0/0/0 |
| (b) | X8 | 3 | 0/0/0 | 0/0/0 | 2/2/0 | 4/4/0 | 26.89/0.07/27.03 | 32.42/27.68/27.13 | 38.96 | 14/10/14 |
| (c) | X1 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 5.99/6.03/6.14 | 6.14/6.09/6.26 | 9.50 | 57/36/34 |
| (c) | X3 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 6.61/6.58/6.61 | 6.62/6.61/6.63 | 13.18 | 39/37/35 |
| (c) | X6 | 3 | 0/0/0 | 0/0/0 | 1140/1147/1136 | 1140/1147/1136 | -/-/- | -/-/- | - | 0/0/0 |
| (c) | X8 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 26.39/27.56/26.41 | 26.55/27.88/26.58 | 34.09 | 30/36/35 |
| (d) | X1 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 6.40/6.46/6.33 | 6.46/6.53/6.38 | 12.83 | 25/24/25 |
| (d) | X3 | 3 | 2/2/1 | 0/0/0 | 0/4/0 | 0/4/0 | 6.64/6.20/2.69 | 6.66/6.30/6.20 | 12.75 | 29/29/26 |
| (d) | X6 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | -/-/- | -/-/- | - | 0/0/0 |
| (d) | X8 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 26.25/26.54/26.99 | 27.33/26.74/27.04 | 33.43 | 33/23/41 |

- `-`: X6는 주입 시각이 없어(중복 전달은 상시) `T_conv` 정의 불가. `(a) X3` rep 1은 주입 시점 in-flight saga가 0개
- 주입 시점 in-flight 수가 run마다 달라 같은 지점의 `T_conv` p50이 run 사이에서 다름. (a) X1 rep 3(in-flight 58)의 p50 2.73 s는 lease 만료(5 s)까지 남은 시간이 짧은 saga가 많은 run
- 중복 효과는 모두 자연 키 없는 NOTIFY 단계의 카운터 증가(D6); X6에서 (b)(c)는 소비자 중복 방어가 없어 1,130~1,152건, (d)는 inbox가 막아 0건(`dup_skipped` 9,368~9,496); (a)는 broker 미사용이라 미해당
- (b) X8 중복 2 saga(rep 1, 2)는 broker pause 뒤 sweeper 재전송(`resend` 1,315~1,518)이 겹친 NOTIFY 중복
- (b)(c) X3의 provider 재호출은 `provider_replayed` 1~3건이고 멱등 키가 같은 응답을 재생해 capture 효과 중복 0

평시(base) 지연, 처리량, 비용

| 패턴 | run | 완료(run별) | 지연 p50 s(run별) | p95 s(run별) | p99 s | 처리량 saga/s | statement/saga | tx/saga | msg/saga | bytes/saga |
|---|---:|---|---|---|---|---|---|---|---|---|
| (a) | 3 | 1196/1198/1198 | 0.096/0.088/0.090 | 0.137/0.116/0.117 | 0.141 | 99.4 | 25.8 | 11.2 | 0.0 | 0 |
| (b) | 3 | 1197/1198/1197 | 0.135/0.143/0.132 | 1.536/1.527/1.573 | 2.040 | 98.7 | 20.3 | 9.6 | 7.9 | 483 |
| (c) | 3 | 1195/1195/1195 | 0.255/0.171/0.179 | 2.115/2.144/2.275 | 2.662 | 98.6 | 21.0 | 9.4 | 4.9 | 327 |
| (d) | 3 | 1196/1196/1196 | 0.305/0.306/0.439 | 1.809/1.781/1.945 | 2.259 | 97.5 | 39.8 | 13.3 | 7.9 | 484 |

- msg/saga, bytes/saga는 producer가 보낸 Kafka 메시지와 value bytes를 saga 수로 나눈 값, (a)는 broker 미사용. `K = λ × fanout`에 λ = 100/s를 대입하면 (b) 약 790 msg/s, (c) 약 490 msg/s, (d) 약 790 msg/s
- statement/saga 비: (d)/(a) = 39.8/25.8 = 1.54, (b)/(a) = 0.79, (c)/(a) = 0.81. 파티션 수식 `ceil(bytes/s ÷ 목표)`는 합성 하네스에 목표 처리량 입력이 없어 계산 제외

#### X3의 (d) stuck 원인 (증거 run 121로 확인)

- 같은 지점을 다시 실행한 `121-d-X3-1`에서 비종료 saga 2개를 DB 행으로 대조: payment 서비스 `inbox`에 `<saga>:capture`가 있고, `payment` 행과 payment 쪽 outbox reply가 없고, provider(`provider_capture`)는 `CAPTURED calls=1`
- 원인(코드 읽기와 위 행 대조): `step_capture`의 provider 효과 commit(X3 지점)이 같은 transaction의 inbox 삽입까지 확정. kill 뒤 orchestrator가 재전송한 capture command를 inbox가 중복으로 판정해 reply 없이 폐기, saga는 `CAPTURING`에 정체
- #1245 검증: inbox 삽입을 효과·reply outbox와 같은 transaction의 끝으로 옮긴 d2는 같은 인자에서 stuck 0/0/0(아래 "#1245 재개 결과")
- 의미: inbox 중복 제거는 "효과와 reply outbox를 같은 transaction에 넣는다"는 조건 아래에서만 성립; 이 하네스의 (d)는 provider commit이 그 조건을 깨 stuck 5건(3 run 합)이 나옴; 설계 결함이 아니라 provider를 먼저 확정해야 하는 단계의 모델링 결과이고, 실제 구현이 provider 호출을 transaction 밖에 두면 같은 위험이 생김

### 가설 판정

| 가설 | 관측 | 판정 |
|---|---|---|
| S1 (a) 전 지점 중복, stuck, 불일치 0, `T_conv` p95 ≤ 9.5 s | X1, X3 모두 0, 0, 0. `T_conv` p95 최대 5.07 s(X1), 4.19 s(X3). #1245: X2, X4, X5, X10도 0, 0, 0이고 `T_conv` p95 최대 5.08 s, X9는 중복 5/12 run(초과 9건, 효과 `notify`) | ✗ 반증(#1245의 X9 중복. 이전 판정 "X1, X3 한정 지지"는 대체). X9 시간 기준 17.5 s는 충족(10.47 s) |
| S2 (b) X1 stuck 발생 또는 `T_conv` p50 ≥ 10 s | stuck 0(120 s 기준), `T_conv` p50 12.00/10.35/6.16 s, p95 최대 12.56 s | ✓ 지지(중앙값 10.35 s ≥ 10 s이고 반증 조건 "p50 < 10 s" 불성립. 3 run 중 rep 3은 6.16 s) |
| S3 (c) X7 불일치 1건 이상 | #1245: X7 3 run 불일치 0, 중복 0, stuck 0((b)(d)도 0) | ✗ 반증(불일치 0). 한계: X7은 오래된 첫 메시지의 늦은 재도착 한 모양이라 역전한 쌍은 미검증 |
| S4 (d) 전 지점 중복, stuck, 불일치 0이고 평시 statement ≥ 1.4배 | X1, X6, X8은 0, 0, 0. X3는 stuck 5(2/2/1), 중복 4(rep 2). statement 비 1.54 | ✗ 반증(X3 stuck). 1.4배 이상은 지지. #1245: 구 (d)는 X2, X4, X5, X7, X9, X10에서 0, 0, 0; inbox 삽입 위치를 옮긴 d2는 X3 stuck 0으로 소멸해 d2 기준으로는 지지 |
| S5 평시 지연 p50 (a) ≤ (b), (c), (d)의 0.5배 | p50 (a) 0.090, (b) 0.135, (c) 0.179, (d) 0.306 s(run 중앙값). 비 0.67, 0.50, 0.29 | ✗ 반증((a)/(b) 0.67 > 0.5, (a)/(c)는 0.503) |
| S6 X8에서 (a) 영향 0, (b)(c)(d)는 20 s 동안 진행 0건이고 복구 뒤 전부 수렴 | (b)(c)(d) 9/9 run stuck 0. 증거 run에서 pause 20 s 동안 종료 3(b), 7(c), 6(d)건(총 약 1,200건의 0.6% 이하), 재개 뒤 마지막 종료 +33.2(b), +33.0(c), +46.6(d) s | ✗ 엄격 기준 반증(20 s 동안 진행 3~7건). 복구 뒤 수렴은 지지. (a)는 broker 미사용이라 X8 미해당(정의상 영향 0) |

### 패턴 변경 판정 규칙 적용

| 규칙 | 적용 | 결과 |
|---|---|---|
| 1 (a)에서 중복, stuck, 불일치 > 0이고 같은 지점에서 대안 0 | (a)는 X1, X3에서 0건. #1245: X9에서 (a) 중복 5/12 run, (b)(c)(d) 0 | X1, X3 성립 0건, X9 성립(a2 수정으로 해소, 아래 "#1245 재개 결과") |
| 2 대안이 `T_conv` p95를 (a) 대비 50% 이상 줄이면서 0건 | X1 p95 최대: (a) 5.07, (b) 12.56, (c) 6.26, (d) 6.53 s. X3: (a) 4.19, (b) 6.65, (c) 6.63, (d) 6.66 s. 모든 대안이 (a)보다 느림 | 성립 0건 |
| 3 소비자 fanout 3개 이상으로 `K=λ×fanout`이 DB polling 비용 초과 | 코드의 Kafka 사용: topic 1개(`atlas.order-inventory.events`, `application.yml:459`), `@KafkaListener` 0개, producer 1개 | fanout 1이라 불성립. `K = λ × 1` |

- 판정(54 run 시점): 기본값 (a) 유지(변경 근거 0건). 측정 범위 밖 지점이 있으므로 (a)의 우월 증명은 아님
- 판정 갱신(#1245): (a) 유지에 구현 조건 추가; 규칙 1이 X9에서 성립했으나 a2가 0/9라 교체 아닌 수정으로 해소
- 대안의 소비자 중복 방어: (b)(c)는 X6에서 중복 효과 1,130~1,152건, (d)는 0건이지만 X3에서 stuck. 비동기 경계가 필요해지면 (d)를 쓰되 효과, inbox, reply outbox를 한 transaction에 넣는 조건과 provider 호출 위치 점검이 선행 조건
- SPOF 분석(코드와 기존 EXP에서 읽은 값 + 이번 X8 측정)

| 장애 | (a) DB 오케스트레이션 | (b)(c)(d) Kafka 기반 |
|---|---|---|
| Kafka broker | 영향 0(saga 경로에 broker 없음, relay는 opt-in. EXP-155 pause 20 s 후 DB event 2,000 / distinct 2,000 / lost 0) | X8 측정: pause 20 s 동안 진행 3~7건, 복구 뒤 stuck 0, `T_conv` p50 26.4~26.9 s, p95 최대 (b) 32.4, (c) 27.9, (d) 27.3 s |
| Redis | saga 영향 0. admission gate는 `fail-open` 명시 때만 통과(ADR-0066), catalog cache는 miss fallback, load shedding global budget은 정책 명시(ADR-0159) | 동일 |
| 오케스트레이터 DB | 전체 중단. X9 pause 10 s: stuck 0, `T_conv` p95 최대 10.47 s | 같은 지점에서 stuck 0, `T_conv` p95 10.14~10.41 s로 (a)와 4% 이내; (c)의 서비스별 단계 진행은 이 지표(종료 표시 시각)로 구분 불가 |
| 상시 구성 요소 수 | 오케스트레이터 worker 1 | broker, relay, sweeper, 오케스트레이터 + (d)는 양쪽 outbox relay |

### 범위 밖 결정과 재개 (saga 행렬 69 run)

- 범위 밖: 지점 X2, X4, X5, X9, X10((a)(b)(c)(d)), X7((b)(c)(d)) × n=3 = 69 run. 이유: 우선순위 부분집합(base, X1, X3, X6, X8)이 판정 규칙 1~3과 가설 S1~S6 중 5개를 결정하고, 나머지 지점은 판정 규칙의 방향을 바꾸기 어렵다고 보고 54 run에서 멈춤(이 판단은 예측이며 측정이 아님)
- 대안: 부분집합 결과가 판정과 어긋나지 않아 54 run으로 종결. 불일치가 있었다면 해당 지점을 즉시 추가
- 후속: [#1245](https://github.com/Neo1228/ATLAS/issues/1245)에서 69 run을 실행 완료(아래 "#1245 재개 사전 등록"과 "#1245 재개 결과"); 이 절의 판단은 사전 예측이며 측정과 다른 부분은 결과 절 Q1~Q14에 기록
- 재검토 조건: (d)를 채택 후보로 올리거나 (c)의 순서 가정(S3)을 판단해야 할 때. 재개 명령은 `SAGA_RESULTS=$HOME/.cache/atlas-saga-patterns/results python3 load-tests/saga-patterns/run.py run --reps 3 --seed 183 --rate 100 --duration 12 --crash-at 4 --scenarios X2,X4,X5,X7,X9,X10 --budget-min 22 --evidence --idx-base 200`(측정 잠금 안에서); 실행 완료
- 간섭 측정 무효 run 7개(세션 0건)의 원인 미확인. `run.py`는 무효 run의 k6 꼬리를 결과에 기록하도록 수정되어 있고 이번 재캡처 run 3개는 모두 세션 > 0

### #1245 재개 사전 등록(2026-12-10 KST)

이 절은 69 run과 d2 run 실행 전에 커밋하고 push. 아래 예측은 `saga.py` 코드 읽기(주입 지점별 commit 위치, 소비자 offset commit 시점, sweeper 조건)로 도출. 측정 0건 시점의 값이며 틀려도 고치지 않고 "예측 대 결과"에 불일치로 기록(판정 규칙 5)

#### 지점별 구현 정의 (코드 읽기)

| 지점 | 하네스 구현 | 패턴별 주입 process |
|---|---|---|
| X2 | location 서비스가 reserve 효과를 commit한 직후, 응답·reply 전에 `os._exit(137)` | (a) HTTP 서비스, (b)(d) 메시지 서비스, (c) 메시지 서비스. 모두 location |
| X4 | capture 기록 뒤 ledger 단계 발송 전 | (a)(b)(d) 오케스트레이터(`POSTING` 상태 commit 뒤), (c) payment(capture commit 뒤 다음 이벤트 발송 전) |
| X5 | 마지막 reply·이벤트 수신 뒤, 종료 표시 전 | (a)(b)(d) 오케스트레이터, (c) order 서비스 |
| X7 | 각 saga의 첫 메시지(reserve command, (c)는 `ev.placed`)를 3 s 뒤 한 번 더 전달 | 주입 process 0개, kill 0건이라 `T_conv` 정의 불가 |
| X9 | 오케스트레이터 DB 컨테이너(`pg-orch`)를 부하 시작 4 s 뒤 `docker pause` 10 s | kill 0건. `T_conv`는 pause 시작 시각 기준 |
| X10 | 부하 시작 3~8 s 사이 saga의 10%는 provider commit 뒤 3.0 s 지연(호출자 timeout 1.0 s보다 늦음) | kill 0건, `T_conv` 정의 불가 |

- X7은 순서가 바뀐 메시지 쌍이 아니라 오래된 첫 메시지가 saga 진행 뒤 늦게 재도착하는 모양(declined saga는 tombstone이 있는 상태에서 reserve가 다시 들어옴); 이 한계는 S3 판정에 그대로 적용(역전한 쌍이 아닌 늦은 중복 판정)
- X10은 모든 패턴에서 같은 효과(provider commit 뒤 3 s 지연)를 주입. (a)는 호출자 HTTP timeout 1 s로 재시도하고, (b)(c)(d)는 호출 timeout이 없어 소비자 thread가 3 s 막힘(합성 서비스 모델의 선택이라 실제 구현의 timeout 설정과 다름 가능)
- S1의 `T_conv p95 ≤ 9.5 s`는 kill 지점(재시작 2 s + lease 5 s + poll 0.5 s + 여유 2 s)에서 유도한 값; X9는 주입 자체가 10 s 정지라 `pause 10 s + lease 5 s + poll 0.5 s + 여유 2 s = 17.5 s`를 X9 기준으로 고정(D13)
- X7, X10은 `T_conv`가 없어 stuck, 불일치, 중복 효과로만 S1 판정

#### 지점별 예측

| 지점 | (a) DB 오케스트레이션 | (b) command/reply 단순 | (c) choreography | (d) outbox+inbox |
|---|---|---|---|---|
| X2 | 0/0/0. `T_conv` p50 3~5 s, p95 ≤ 7 s. 재시작 2 s 뒤 같은 Idempotency-Key로 재시도해 저장된 결과를 재생 | 0/0/0. p50 7~10 s, p95 ≤ 12.5 s. offset 미commit이라 consumer group 재할당(session 6 s) 뒤 재전달, reserve는 자연 키라 효과 1 | 0/0/0. p50 6~7 s, p95 ≤ 7.5 s. 효과와 outbox가 같은 transaction이라 relay가 재시작 뒤 발송 | 0/0/0. p50 6~7 s, p95 ≤ 7.5 s. inbox, 효과, reply outbox가 한 transaction(reserve는 중간 commit 0건) |
| X4 | 0/0/0. p50 4~6 s, p95 ≤ 7 s. lease 5 s 만료 뒤 `CAPTURED` 상태에서 ledger 호출 | 0/0/0. p50 10~12 s, p95 ≤ 12.8 s. ledger command 유실, sweeper 10 s 재전송(X1과 같은 모양). 중복 saga 0~2건/run 가능(NOTIFY 재전송 경합) | 0/0/0. p50 6~7 s, p95 ≤ 7.5 s. 이벤트가 같은 transaction으로 outbox에 기록 | 0/0/0. p50 6~7 s, p95 ≤ 7.5 s. 오케스트레이터 outbox에 command가 있어 relay가 재전송 |
| X5 | 0/0/0. p50 4~6 s, p95 ≤ 7 s. notify를 같은 Idempotency-Key로 재호출해 효과 1 | 0/0/중복 0~5건/run. p50 7~9 s. 종료 표시가 빠진 saga의 reply 재전달(약 8 s)과 sweeper 재전송(10 s)이 경합하면 NOTIFY(자연 키 없음) 중복. 3 run 중 1 run 이상 중복 > 0은 50% | 0/0/0. p50 7~8 s. 종료 갱신이 상태 가드 UPDATE라 재전달해도 한 번 | 0/0/0. p50 7~8 s. inbox 행이 상태 갱신과 같은 transaction이라 rollback되어 재전달 후 정상 처리 |
| X7 | 미해당(broker 미사용) | 0/0/0. stale reply는 상태 CAS로 무시(`stale_ignored` ≈ saga 수) | 0/0/0. 늦은 `ev.placed`는 reserve가 자연 키와 tombstone으로 거절해 다음 이벤트 발행 0건 | 0/0/0. inbox가 중복 command를 건너뜀(`dup_skipped` ≈ saga 수) |
| X9 | 0/0/중복 0~2건/run. p50 10~12 s, p95 ≤ 17.5 s. lease가 10 s 정지 동안 만료되어 풀린 뒤 두 worker가 같은 saga의 notify를 동시에 호출하면 효과 2. 3 run 중 1 run 이상 중복 > 0은 40% | 0/0/중복 ≥ 1건/run(70%). p50 10~13 s, p95 ≤ 17.5 s. 정지 동안 `last_cmd_at`이 10 s를 넘겨 sweeper가 진행 중 saga에 command를 재전송 | 0/0/0. p50 8~10 s, p95 ≤ 12 s. 단계 서비스는 자기 DB로 계속 진행하고 order의 종료 표시와 client만 정지에 막힘 | 0/0/0. p50 10~13 s, p95 ≤ 17.5 s. sweeper 재전송 command는 inbox가 건너뜀 |
| X10 | 0/0/0. 중복 0, `provider_replayed` > 0. 지연 p99 ≤ 20 s | 0/0/0(stuck 0은 70%, 120 s 초과 stuck이 생길 확률 30%). 지연 p99 ≥ 30 s. 느린 saga 약 50개가 소비자 thread 3개를 막고 sweeper가 command를 반복 재전송 | 0/0/0. 지연 p99 ≥ 30 s. 같은 소비자 정체, 재전송 0건 | 0/0/0. 지연 p99 ≥ 30 s. 재전송 command는 같은 partition에서 순차 처리되어 inbox가 건너뜀 |

- (d)가 X3에서 겪은 stuck과 같은 유형(provider 효과 commit이 inbox 삽입까지 확정)은 provider commit을 transaction 중간에 두는 capture 단계에서만 발생. 새 지점 중 payment 서비스에서 kill하는 지점은 X4의 (c)뿐이고 (c)는 inbox가 없음 → (d)의 새 지점 stuck은 모두 0 예측
- 예측 근거가 약한 칸: (b) X5와 (a), (b) X9의 중복(경합 시점이 `last_cmd_at`, lease 만료, redelivery 시각의 우연에 의존), (b) X10의 stuck(drain 약 50~90 s 대 deadline 120 s)

#### 가설과 규칙의 예측

| 대상 | 예측 | 확신도 |
|---|---|---|
| S1 (a 나머지 지점) | X2, X4, X5, X10은 지지. X9는 stuck, 불일치 0이지만 중복 가능성이 있어 반증 위험이 있는 지점(40%). X9의 시간 기준은 17.5 s | 지지 60% / 반증 40% |
| S3 (c X7 순서 가정) | 불일치 0이어서 **반증**(S3은 불일치 ≥ 1을 예측하는 가설). 이유는 reserve가 자연 키(`ON CONFLICT DO NOTHING`)와 tombstone으로 순서에 무관하고, (c)는 새 효과가 없을 때 다음 이벤트를 발행하지 않기 때문. 이 하네스의 X7은 늦은 중복 한 종류만 주입(위 한계) | 반증 70% / 지지 30% |
| 규칙 1 (a에서 중복, stuck, 불일치 > 0이고 같은 지점의 대안 0) | 성립 0건. 성립 가능한 칸은 X9에서 (a)에 중복이 나오고 (c)가 0인 경우뿐 | 성립 0건 75% |
| 규칙 2 (대안이 `T_conv` p95를 (a) 대비 50% 이상 줄이고 0건) | 성립 0건. 재시작 2 s와 session 6 s가 있는 대안이 (a) 5 s의 절반(2.5 s 이하)에 도달 불가. X9의 `T_conv`는 정지 10 s가 하한이라 비교 의미 0 | 성립 0건 90% |
| ADR-0163 결정 4 | 개정 불필요(규칙 1, 2 모두 불성립일 때). 규칙 1이 X9에서 성립하면 그 지점 한정으로 개정 검토 | |

#### (d) X3 stuck 원인 가설과 d2 변형

- 가설 H-d: X3의 (d) stuck(5건/3 run)은 `step_capture`가 provider 효과를 중간 commit할 때 같은 transaction의 inbox 행도 확정되기 때문. kill 뒤 재전달된 capture command는 inbox 중복으로 판정되어 reply 없이 폐기되고 saga의 `CAPTURING` 정체(증거 run 121 행 대조 관측의 일반화)
- d2 정의: 단계 서비스가 inbox를 먼저 SELECT로 확인(읽기만)하고 inbox 삽입은 최종 효과 기록, reply outbox와 같은 transaction에서 commit(provider 효과 중간 commit과 분리); 오케스트레이터 쪽 inbox는 이미 상태 갱신, outbox와 같은 transaction이라 변경 0건
- d2 예측
  - X3: stuck 0/0/0, 불일치 0, 중복 효과 0(`T_conv` p95 ≤ 7 s, (b)(c)의 X3 6.6 s와 같은 범위); (d) 기존 stuck 5건의 원인이 H-d라면 d2에서 0건으로 소멸 예측; d2에서 stuck > 0이면 H-d 기각
  - X5, X9: (d)와 같은 결과(0/0/0, `T_conv`도 같은 범위). d2가 회귀를 만들면 중복 > 0 또는 stuck > 0으로 드러남
  - X6(중복 전달) 보호: d2도 중복 효과 0, `dup_skipped` ≥ 8,000(기존 (d) 9,368~9,496). inbox 확인이 SELECT로 바뀌어도 같은 partition 순차 처리라 막아냄
  - 기존 (d) X3의 중복 4건(rep 2)은 원인 미확인. d2에서 0이면 같은 원인의 이차 증상으로 해석
- 채택 기준(측정 전 고정): d2의 X3 stuck 0이고, X3, X5, X6, X9 어느 지점에서도 중복 효과 saga가 0일 때만 하네스 (d) 기준 구현을 d2로 바꿈. 하나라도 중복 > 0이면 바꾸지 않고 d2는 결과 표에만 기록
- 규모: d2 X3, X5, X6, X9 × n=3 = 12 run. 과업 범위(X3, X5, X9)에 X6를 보호 지표로 추가(inbox 변경이 소비자 중복 방어를 깨는지 확인하는 유일한 지점)

#### 실행 계획

- 본 행렬: 지점 X2, X4, X5, X9, X10 × (a)(b)(c)(d) + X7 × (b)(c)(d), n=3 = 69 run; 인자는 이슈 #1245의 명령과 같은 `--reps 3 --seed 183 --rate 100 --duration 12 --crash-at 4 --scenarios X2,X4,X5,X7,X9,X10`. 기존 54 run과 run 폴더, Kafka topic 접두사가 겹치지 않도록 `--idx-base 200`을 추가(결과 JSON 이름은 `idx-pattern-scenario-rep` 형식이라 충돌 0건)
- d2: `--patterns d2 --scenarios X3,X5,X6,X9 --idx-base 300`
- 측정 잠금: `measure-lock.sh acquire <tag> 30`을 chunk마다 잡고 chunk 사이 3분 휴식; 시작 전 VM load1 < 4, host load1 < 12를 확인해 두 값을 run마다 기록; 다른 스택과 시간이 겹친 run은 폐기 후 재실행

#### 추가 사전 등록: (a) X9 중복과 a2 변형

- 사후 추가분: 본 행렬 66 run에서 `(a) X9` 중복 효과 saga가 3/0/1(초과 효과 3/0/1)로 나온 것을 본 뒤 작성한 절이므로 이 관측의 예측이 아니라 원인 가설과 수정 후보의 A/B 예측만 고정
- 가설 H-a: 오케스트레이터 DB `pause` 10 s 동안 lease(5 s)가 만료되어 해제 직후 이전 worker와 lease를 재획득한 새 worker가 같은 saga의 `notify`를 같은 `Idempotency-Key`로 동시에 호출; `(a)`의 서비스는 key를 SELECT로 확인한 뒤 효과와 같은 transaction에서 key를 INSERT하므로 두 호출이 모두 SELECT를 통과해 효과 2회 실행(check-then-act); 초과 효과 종류는 자연 키가 없는 `notify` 하나여야 하며 `reserve`, `capture`, `ledger`는 자연 키 UNIQUE가 차단
- 진단 run: `(a) X9` n=3(`--idx-base 400`, 새 코드의 `dup_kinds` 기록); 예측은 3 run 중 1 run 이상 중복 > 0(본 행렬 2/3 발생)이고 초과 효과 종류는 `notify`만; `reserve`, `capture`, `ledger` 초과가 나오면 H-a 기각
- a2 정의: `(a)`의 단계 서비스가 효과 실행 전에 `INSERT INTO idempotency ... ON CONFLICT DO NOTHING`으로 key를 먼저 점유하고 효과 실행 뒤 결과를 UPDATE(같은 key를 쥔 transaction이 있으면 그쪽 commit까지 INSERT가 대기). `capture`의 provider 중간 commit이 빈 점유를 확정하면 빈 결과는 미완료로 보고 단계를 재실행(provider는 멱등 키로 재생)
- a2 예측(n=3)
  - X9: 중복 0/0/0, stuck 0, 불일치 0. `T_conv` p95 ≤ 17.5 s
  - X3: 0/0/0, `T_conv` p95 ≤ 9.5 s(`(a)`의 4.19 s 범위), `provider_replayed` > 0
  - X10: 중복 0, stuck 0. 지연 p99는 `(a)`와 같은 범위(3.8~4.4 s)
- 채택 기준: a2가 X9, X3, X10 어디서도 stuck, 불일치, 중복 효과 saga가 0이고 `T_conv` p95가 `(a)` 본 행렬 값의 1.5배 이내일 때만 하네스 (a) 기준 구현을 a2로 바꿈
- 판정 규칙 1의 해석(측정 전 고정): 본 행렬에서 `(a) X9` 중복 > 0이고 (b)(c)(d)가 0이면 규칙 1은 문자 그대로 성립; a2가 중복을 0으로 만들면 패턴 교체가 아니라 (a)의 멱등 키 점유 순서 수정으로 해소된 것으로 보고 ADR-0163 결정 4에 수정 조건만 추가하고 패턴 유지; a2도 중복 > 0이면 ADR 결정 4를 X9 한정으로 개정
- 실행: a2 X3, X9, X10 × n=3 = 9 run(`--patterns a2 --idx-base 500`), 진단 3 run. d2 12 run, 재실행 3 run과 같은 lock chunk

#### 회귀 사전 등록: a2와 d2 나머지 지점

- 예측: 모든 지점에서 stuck 0, 불일치 0, 중복 효과 0(d2 X6는 inbox가 막아 0 유지). `T_conv` p95는 기존 (a), (d) 본 행렬 값의 1.2배 이내
- 평시 비용 예측: a2는 효과 전에 key를 INSERT하고 효과 뒤 UPDATE하므로 statement/saga가 (a) 25.8의 ±1 안. d2는 inbox를 SELECT로 확인하고 INSERT를 따로 하므로 단계마다 statement 1개가 늘어 단계 서비스 4개 기준 saga당 약 +4(43.8, (a) 대비 1.7배, 기존 (d) 대비 1.10배)
- 반증: 어느 지점이든 위 값을 벗어나면 교체하지 않고 변형 표에만 기록

### #1245 재개 결과(2026-12-10 KST)

#### 실행 요약

| 구분 | 계획 | 실행 | 유효 | 시작 KST | 시작 VM load1 | 시작 host load1 | 오염 |
|---|---:|---:|---:|---|---|---|---:|
| 본 행렬(X2, X4, X5, X9, X10 × (a)(b)(c)(d), X7 × (b)(c)(d), n=3) | 69 | 72 | 69 | 12:55:34~13:29:00 | 0.11~2.77 | 2.59~10.57 | 0 |
| d2(X3, X5, X6, X9, n=3) | 12 | 12 | 12 | 13:29:25~13:33:35 | 1.77~2.99 | 3.25~6.80 | 0 |
| a1 X9 진단(3)과 확대(6) | 9 | 9 | 9 | 13:34:00~13:41:03 | 0.66~1.74 | 2.06~3.73 | 0 |
| a2(X3, X9, X10, n=3) | 9 | 9 | 9 | 같은 구간 | 같은 구간 | 같은 구간 | 0 |
| a2 X9 확대 | 6 | 6 | 6 | 13:41:25~13:43:12 | 0.47~0.78 | 2.73~3.88 | 0 |
| a2 회귀(base, X1, X2, X4, X5, n=3) | 15 | 15 | 15 | 13:47:17~13:52:11 | 0.04~1.91 | 2.17~3.02 | 0 |
| d2 회귀(base, X1, X2, X4, X7, X8, X10, n=3) | 21 | 21 | 21 | 13:52:31~14:01:29 | 1.21~2.87 | 2.39~4.00 | 0 |
| 증거 run(trace 켜짐, n=1) | 14 | 14 | 별도 | 14:03:44~14:15:39 | 0.74~2.85 | 2.74~7.38 | 0 |

- 계획 열은 사전 등록(`D13`~`D16`) 기준; 본 행렬 69 + d2 12가 이슈 범위, 나머지는 원인 확인과 기준 구현 교체 검증용 추가 run
- 본 행렬 폐기 3 run: `220-d-X2-1`, `245-d-X4-3`, `262-d-X2-2`는 주입은 발생했으나 `kill_ts` 파일이 비어 `T_conv` 기준 시각 소실(D14); `saga.py`의 `crash()` 락 추가 뒤 같은 인자로 재실행해 표에는 재실행값만 포함
- 측정 잠금 8회(각 30분 이하): 스모크 12:54:07~12:55:01, 본 행렬 12:55:12~13:18:05와 13:21:06~13:25:22, 재실행, d2, 진단, a2 13:27:46~13:38:25, 확대 13:38:56~13:43:39, 회귀 13:46:54~14:02:00, 증거 14:03:23~14:10:30과 14:14:13~14:16:52
- 잠금 사이 휴식은 3분 규칙을 4회 못 지킴: 12:55:01→12:55:12(11초), 13:25:22→13:27:46(2분 24초), 13:38:25→13:38:56(31초), 14:02:00→14:03:23(1분 23초); 잠금은 매번 해제했고 그 사이 다른 에이전트의 획득은 0건(다음 획득이 즉시 성공)
- 겹침 점검: 12:55:10~14:13:15 10초 간격 표본 464개에서 `atlas-saga-*` 외 컨테이너는 기존 `buildx_buildkit_pax-deploy0` 하나뿐이고 aiops 컨테이너 0개; 겹친 run 0개라 폐기 0개; 컨테이너 밖 호스트 프로세스는 점검 불가
- 부하 게이트: 시작 VM load1 최대 2.99(기준 4 미만), 시작 host load1 최대 10.57(`(b) X9` rep 2, 기준 12 미만); 이 run의 `T_conv` p95는 10.17 s로 같은 칸의 다른 run과 같은 범위라 결론 제외 0건
- 표의 (a)는 `a1`(Idempotency-Key SELECT 뒤 효과 실행), (d)는 `d1`(inbox를 효과 전에 삽입)과 같은 구현; 하네스 기준 구현은 아래 판정에 따라 a2(claim-first), d2(late-inbox)로 교체

#### 본 행렬 지점별 결과(69 run)

`T_conv`는 주입 시각에 비종료였던 saga의 종료까지 시간, X7과 X10은 주입 시각이 없어 `-`, X9는 pause 시작 시각 기준

| 패턴 | 지점 | run | stuck(run별) | 불일치 | 중복 효과 saga(run별) | 초과 효과(run별) | `T_conv` p50 s(run별) | `T_conv` p95 s(run별) | 주입 후 마지막 종료 s(최대) | 주입 시 in-flight(run별) |
|---|---|---:|---|---|---|---|---|---|---|---|
| (a) | X2 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 3.64/0.07/3.63 | 4.13/3.67/3.67 | 9.65 | 8/9/9 |
| (b) | X2 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0.05/6.71/6.74 | 6.67/10.19/6.76 | 12.89 | 12/17/16 |
| (c) | X2 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0.34/0.20/0.19 | 6.08/6.03/6.13 | 12.56 | 93/41/35 |
| (d) | X2 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0.26/0.14/0.17 | 6.28/2.90/6.16 | 13.50 | 52/28/38 |
| (a) | X4 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 5.00/5.00/5.03 | 5.08/5.06/5.07 | 9.71 | 13/10/11 |
| (b) | X4 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 6.21/6.20/6.21 | 10.20/10.16/10.20 | 12.62 | 13/13/10 |
| (c) | X4 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 6.15/6.26/6.13 | 6.57/6.62/6.20 | 12.97 | 43/54/25 |
| (d) | X4 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 6.43/6.44/6.44 | 6.69/6.70/6.90 | 13.24 | 30/36/35 |
| (a) | X5 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 4.94/4.98/5.00 | 5.08/5.03/5.01 | 10.04 | 11/10/10 |
| (b) | X5 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 6.17/6.15/6.17 | 10.38/6.70/6.19 | 12.56 | 16/15/14 |
| (c) | X5 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 6.03/6.15/6.01 | 6.08/6.28/6.06 | 9.52 | 49/65/44 |
| (d) | X5 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 6.27/6.31/6.04 | 6.37/6.57/6.35 | 12.78 | 32/34/33 |
| (b) | X7 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | -/-/- | -/-/- | - | 0/0/0 |
| (c) | X7 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | -/-/- | -/-/- | - | 0/0/0 |
| (d) | X7 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | -/-/- | -/-/- | - | 0/0/0 |
| (a) | X9 | 3 | 0/0/0 | 0/0/0 | 3/0/1 | 3/0/1 | 10.29/10.12/10.09 | 10.47/10.19/10.19 | 10.88 | 45/9/12 |
| (b) | X9 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 10.13/10.16/10.11 | 10.14/10.17/10.13 | 10.28 | 13/13/11 |
| (c) | X9 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 10.13/10.13/10.13 | 10.14/10.24/10.13 | 10.46 | 38/43/33 |
| (d) | X9 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 10.19/10.17/10.20 | 10.34/10.23/10.41 | 10.46 | 27/31/35 |
| (a) | X10 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | -/-/- | -/-/- | - | 0/0/0 |
| (b) | X10 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | -/-/- | -/-/- | - | 0/0/0 |
| (c) | X10 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | -/-/- | -/-/- | - | 0/0/0 |
| (d) | X10 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | -/-/- | -/-/- | - | 0/0/0 |

- X2에서 (b)(c)(d)의 p50이 낮은 값(0.05~0.34 s)은 비종료 saga 집합에 kill 영향이 없는 새 saga가 섞인 결과로 추정(검증 0건); p95는 재시작 2 s + consumer session 6 s에 가까운 6.03~6.28 s, (b)는 sweeper 10 s 때문에 최대 10.19 s
- X9는 모든 패턴에서 `T_conv` p50이 10.1~10.3 s(pause 10 s가 하한); (a)(b)(c)(d)의 차이는 p95 10.14~10.47 s로 4% 이내
- (b) X9의 `resend` 0건: sweeper도 같은 orchestrator DB를 읽어 pause 동안 같이 정지, 해제 뒤 `last_cmd_at` 10 s 조건은 command가 이미 처리된 saga에만 해당

지연 꼬리와 보조 계수(run별, 순서는 rep 1/2/3)

| 패턴 | 지점 | 지연 p50 s(run별) | 지연 p95 s(run별) | 지연 p99 s(run별) | 부하 시작 후 마지막 종료 s(run별) | 완료/제안(run별) | `dup_skipped`(run별) | `stale_ignored`(run별) | `resend`(run별) | `retry`(run별) | `provider_replayed`(run별) |
|---|---|---|---|---|---|---|---|---|---|---|---|
| (a) | X2 | 1.652/1.455/1.651 | 3.662/3.627/3.654 | 3.708/3.682/3.697 | 13.7/13.5/13.6 | 1199/1197/1195 | 0/0/0 | 0/0/0 | 0/0/0 | 501/437/483 | 0/0/0 |
| (b) | X2 | 5.057/5.111/5.013 | 6.625/6.567/6.447 | 6.727/6.736/6.712 | 16.9/16.9/16.8 | 1195/1198/1198 | 0/0/0 | 0/0/0 | 0/1/0 | 0/0/0 | 0/0/0 |
| (c) | X2 | 4.644/4.578/4.523 | 6.022/6.039/5.936 | 6.126/6.194/6.118 | 16.6/16.5/16.5 | 1198/1198/1196 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (d) | X2 | 5.473/4.678/4.663 | 6.805/6.115/6.038 | 7.026/6.287/6.207 | 17.6/16.4/16.6 | 1197/1195/1196 | 3/1/3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (a) | X4 | 1.640/1.856/1.808 | 2.167/2.279/2.396 | 2.245/2.324/2.465 | 13.5/13.7/13.6 | 1195/1196/1194 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (b) | X4 | 4.620/4.558/4.646 | 6.005/5.967/5.956 | 6.250/6.194/6.217 | 16.2/16.4/16.6 | 1199/1199/1198 | 0/0/0 | 1/1/2 | 2/2/2 | 0/0/0 | 0/0/0 |
| (c) | X4 | 4.938/5.004/4.675 | 6.358/6.371/6.161 | 6.618/6.733/6.278 | 16.9/17.0/16.7 | 1198/1197/1194 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 1/2/1 |
| (d) | X4 | 4.849/5.054/5.211 | 6.417/6.495/6.449 | 6.703/6.704/6.744 | 16.6/16.8/17.3 | 1196/1195/1196 | 3/3/2 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (a) | X5 | 2.153/1.775/2.100 | 2.453/2.362/2.457 | 2.507/2.432/2.493 | 14.1/13.7/13.9 | 1196/1199/1198 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (b) | X5 | 4.681/4.575/4.637 | 5.982/6.122/6.031 | 6.204/6.417/6.154 | 16.3/16.6/16.3 | 1195/1198/1199 | 0/0/0 | 0/0/0 | 1/0/0 | 0/0/0 | 0/0/0 |
| (c) | X5 | 1.893/1.963/1.921 | 5.872/6.146/5.864 | 6.390/6.794/6.428 | 13.4/13.5/13.3 | 1196/1198/1199 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (d) | X5 | 4.815/4.862/4.733 | 6.176/6.365/6.155 | 6.425/6.627/6.399 | 16.4/16.8/16.5 | 1195/1197/1195 | 0/1/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (b) | X7 | 0.131/0.133/0.125 | 1.490/1.566/1.530 | 1.991/2.039/1.999 | 12.4/12.3/12.3 | 1199/1199/1197 | 0/0/0 | 897/895/899 | 0/0/0 | 0/0/0 | 0/0/0 |
| (c) | X7 | 0.190/0.207/0.215 | 2.176/2.148/2.191 | 2.627/2.610/2.700 | 12.2/12.3/12.4 | 1195/1197/1196 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (d) | X7 | 0.411/0.303/0.306 | 1.830/1.789/1.717 | 2.285/2.255/2.217 | 12.5/12.4/12.5 | 1198/1196/1196 | 996/991/1001 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (a) | X9 | 0.101/0.089/0.089 | 10.774/0.143/0.127 | 10.823/10.180/10.153 | 14.9/14.2/14.2 | 399/391/391 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/2/2 |
| (b) | X9 | 0.419/0.428/0.351 | 2.089/2.164/2.089 | 10.237/10.218/10.187 | 14.3/14.3/14.3 | 387/393/392 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (c) | X9 | 1.237/1.338/1.135 | 10.283/10.393/10.247 | 10.688/10.703/10.612 | 14.5/14.3/14.4 | 391/390/388 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (d) | X9 | 0.703/0.834/0.739 | 10.317/10.291/10.361 | 10.418/10.378/10.456 | 14.4/14.4/14.5 | 393/390/392 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (a) | X10 | 3.839/3.313/3.785 | 4.354/3.831/4.305 | 4.409/3.874/4.351 | 15.8/15.2/15.7 | 1198/1199/1196 | 0/0/0 | 0/0/0 | 0/0/0 | 12/9/13 | 26/23/26 |
| (b) | X10 | 4.675/4.494/4.485 | 5.884/5.925/5.952 | 6.039/6.169/6.090 | 16.4/16.3/16.1 | 1199/1198/1197 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (c) | X10 | 4.872/4.974/5.078 | 6.304/6.447/6.473 | 6.439/6.587/6.549 | 16.3/16.6/16.4 | 1198/1195/1195 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (d) | X10 | 4.702/4.628/4.556 | 6.325/6.052/6.021 | 6.408/6.248/6.171 | 16.1/16.5/16.5 | 1197/1199/1199 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |

- X7 (b): `stale_ignored` 895~899(상태 CAS가 늦게 온 첫 command의 reply를 무시); (d): `dup_skipped` 991~1,001(inbox가 중복 command를 건너뜀); (c): 두 계수 모두 0건(늦은 `ev.placed`가 reserve의 자연 키와 tombstone에 걸려 새 효과와 다음 이벤트 발행 0건)
- X10에서 (a)는 호출 timeout 1 s 초과로 `retry` 9~13건과 `provider_replayed` 23~26건; 멱등 키가 같은 응답을 재생해 capture 효과 중복 0건; (b)(c)(d)는 호출 timeout이 없어 재시도 0건이고 소비자 thread가 3 s 막힘(p99 6.0~6.6 s)
- X9의 완료 saga 수가 약 390개인 이유: pause 시작(부하 4 s 뒤)부터 client의 `INSERT`가 막혀 해제 시점에 부하 12 s가 이미 지나 제안 saga가 약 400개로 제한(추정; `offered` 값 미기록)

부하 공변량(패턴, 지점별 시작 값)

| 패턴 | 지점 | 시작 VM load1(run별) | 시작 host load1(run별) | 종료 host load1 최대 | 시작 KST(run별) |
|---|---|---|---|---|---|
| (a) | X2 | 1.26/1.55/1.34 | 5.43/4.78/4.64 | 4.78 | 13:24:09/13:01:21/13:16:05 |
| (b) | X2 | 2.50/2.43/1.21 | 4.45/4.15/3.35 | 5.53 | 12:58:18/12:56:22/13:04:49 |
| (c) | X2 | 0.41/1.48/1.88 | 2.60/4.81/3.80 | 4.24 | 13:21:29/13:13:07/13:07:11 |
| (d) | X2 | 0.11/2.01/1.14 | 3.54/7.91/3.86 | 7.71 | 13:28:09/13:29:00/13:00:56 |
| (a) | X4 | 1.24/1.21/0.87 | 3.60/5.31/2.59 | 4.64 | 13:09:27/13:15:43/13:21:53 |
| (b) | X4 | 2.43/1.35/1.26 | 4.87/4.55/3.73 | 4.62 | 12:55:58/13:01:41/13:08:18 |
| (c) | X4 | 2.20/2.02/1.45 | 3.41/6.19/9.04 | 7.35 | 13:10:45/13:14:37/13:23:22 |
| (d) | X4 | 2.76/2.64/2.08 | 3.28/4.36/7.50 | 7.91 | 13:11:34/13:17:32/13:28:34 |
| (a) | X5 | 1.61/1.69/1.22 | 3.65/4.62/4.02 | 3.83 | 13:08:42/13:02:06/13:06:25 |
| (b) | X5 | 2.10/1.61/1.84 | 3.78/4.83/5.53 | 4.86 | 12:57:54/13:06:00/12:56:46 |
| (c) | X5 | 2.07/1.44/1.23 | 6.14/6.82/4.34 | 7.30 | 13:15:01/13:13:55/13:16:27 |
| (d) | X5 | 1.79/2.77/1.62 | 4.11/3.14/4.24 | 4.31 | 12:59:25/13:11:09/13:03:16 |
| (b) | X7 | 1.08/1.62/1.60 | 4.04/4.06/4.12 | 4.12 | 13:09:47/13:07:58/13:10:07 |
| (c) | X7 | 1.72/2.20/1.33 | 3.98/4.16/7.30 | 6.19 | 13:10:26/12:57:35/13:14:16 |
| (d) | X7 | 2.15/2.06/2.20 | 3.41/4.60/4.66 | 10.57 | 13:22:39/12:58:43/13:17:12 |
| (a) | X9 | 1.46/1.74/0.97 | 3.50/4.63/4.78 | 4.34 | 13:09:04/13:00:11/13:24:31 |
| (b) | X9 | 1.67/1.76/1.63 | 6.61/10.57/3.23 | 9.04 | 13:15:22/13:23:00/13:03:40 |
| (c) | X9 | 1.60/1.62/1.26 | 7.35/4.98/4.31 | 5.43 | 13:23:46/12:59:03/12:59:49 |
| (d) | X9 | 2.74/1.41/1.59 | 4.06/5.29/4.82 | 4.83 | 13:11:58/13:05:38/13:12:45 |
| (a) | X10 | 1.37/0.84/1.28 | 3.13/4.01/4.24 | 6.82 | 13:04:02/13:24:53/13:13:32 |
| (b) | X10 | 1.25/1.54/1.64 | 3.72/3.50/4.19 | 5.29 | 13:05:13/13:06:47/13:07:35 |
| (c) | X10 | 1.31/1.29/1.94 | 4.48/4.02/4.86 | 4.16 | 13:00:32/13:04:25/12:57:11 |
| (d) | X10 | 1.08/1.14/1.64 | 4.34/4.09/3.83 | 4.87 | 13:16:48/12:55:34/13:02:28 |

#### (a) X9 중복 진단과 a2

- 가설 H-a의 진단: `(a) X9` 12 run(본 행렬 3 + 진단 3 + 확대 6) 중 5 run에서 중복 효과 saga > 0, 초과 효과 합 9건
- 초과 효과 종류를 기록한 run 중 중복이 난 3 run(진단 1, 확대 2)은 모두 `notify` 하나; 본 행렬 2 run은 종류 필드 추가 전이라 미기록

| 구분 | run | 중복 saga > 0 run | 초과 효과 합 | 효과 종류 |
|---|---:|---:|---:|---|
| (a) 본 행렬 | 3 | 2(3/0/1) | 4 | 미기록 |
| (a) 진단 | 3 | 1 | 1 | `notify` |
| (a) 확대 | 6 | 2 | 4 | `notify` |
| (a) 합 | 12 | 5 | 9 | `notify`(종류를 기록한 3 run) |
| a2 첫 3 run | 3 | 0 | 0 | - |
| a2 확대 | 6 | 0 | 0 | - |
| a2 합 | 9 | 0 | 0 | - |
| (b)(c)(d) 본 행렬 | 9 | 0 | 0 | - |
| d2 | 3 | 0 | 0 | - |

- 5/12 대 0/9의 Fisher 정확 검정 단측 p는 C(12,5)/C(21,5) = 792/20,349 = 0.039; 표본이 작아 방향성 근거이며 a2가 중복을 0으로 만든다는 단정이 아님
- 원인 증거: GUI 증거 run `1104-a1-X9-1`(중복 saga 3개, 모두 `notify`)에서 saga마다 `post` 뒤 `notify` span 둘이 1.8~5.0 ms 간격으로 시작(Jaeger 화면은 GUI 증거 절); 한 saga를 두 worker가 같은 `Idempotency-Key`로 동시에 호출해 SELECT를 둘 다 통과한 모양
- 원인 코드(`saga.py`의 구 (a) HTTP 서비스): key SELECT 뒤 효과를 실행하고 효과와 같은 transaction에서 key를 INSERT; 같은 key의 동시 호출 둘이 모두 SELECT 미존재를 보고 효과를 두 번 실행(check-then-act)
- lease 5 s가 pause 10 s 동안 만료되어 재획득한 worker가 이전 worker와 같은 saga를 동시에 진행하는 경쟁이 발생 조건; `reserve`, `capture`, `ledger`는 자연 키 UNIQUE가 막고 자연 키 없는 `notify`만 중복
- a2: key를 효과 전에 `INSERT ... ON CONFLICT DO NOTHING`으로 먼저 점유하고 효과 뒤 UPDATE; 같은 key의 동시 호출은 INSERT 단계에서 앞선 transaction commit까지 대기
- a2 X3: stuck 0/0/0, 중복 0/0/0, `T_conv` p95 4.18/4.17/4.24 s(구 (a) 4.18/4.19 s와 같은 범위), `provider_replayed` 1/1/1
- a2 X10: stuck 0, 중복 0, 지연 p99 3.63~4.26 s, `provider_replayed` 23~26건(구 (a)와 같은 범위)
- a2 X9: stuck 0, 불일치 0, 중복 0, `T_conv` p95 10.11~10.20 s(구 (a) 10.10~10.47 s)

#### d2 결과(X3 stuck 원인 검증)

| 패턴 | 지점 | run | stuck(run별) | 불일치 | 중복 효과 saga(run별) | 초과 효과(run별) | `T_conv` p50 s(run별) | `T_conv` p95 s(run별) | 주입 후 마지막 종료 s(최대) | 주입 시 in-flight(run별) |
|---|---|---:|---|---|---|---|---|---|---|---|
| (d2) | X3 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 6.18/6.70/6.15 | 6.24/6.70/6.26 | 12.57 | 23/30/23 |
| (d2) | X5 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 6.34/6.28/6.29 | 6.74/6.41/6.38 | 12.55 | 33/34/32 |
| (d2) | X6 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | -/-/- | -/-/- | - | 0/0/0 |
| (d2) | X9 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 10.18/10.14/10.23 | 10.33/10.29/10.36 | 10.44 | 33/34/26 |

| 패턴 | 지점 | 지연 p50 s(run별) | 지연 p95 s(run별) | 지연 p99 s(run별) | 부하 시작 후 마지막 종료 s(run별) | 완료/제안(run별) | `dup_skipped`(run별) | `stale_ignored`(run별) | `resend`(run별) | `retry`(run별) | `provider_replayed`(run별) |
|---|---|---|---|---|---|---|---|---|---|---|---|
| (d2) | X3 | 4.785/4.820/4.735 | 6.181/6.265/6.217 | 6.284/6.766/6.306 | 16.6/16.5/16.6 | 1199/1196/1195 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 1/2/1 |
| (d2) | X5 | 4.674/4.756/4.628 | 6.360/6.210/6.208 | 6.556/6.426/6.467 | 16.6/16.5/16.6 | 1196/1196/1199 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (d2) | X6 | 0.318/0.315/0.315 | 1.662/1.686/1.791 | 2.212/2.185/2.249 | 12.4/12.5/12.4 | 1195/1195/1199 | 9432/9432/9342 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (d2) | X9 | 0.744/0.744/0.675 | 10.307/10.310/10.327 | 10.363/10.467/10.381 | 14.4/14.4/14.4 | 384/390/390 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |

- 가설 H-d 지지: 구 (d)가 X3에서 stuck 5건(2/2/1)이던 같은 인자에서 d2는 stuck 0/0/0, 불일치 0, 중복 효과 0(구 (d) rep 2의 중복 4건도 0); 변경은 inbox 삽입 위치(효과 실행 전 → 효과와 reply outbox와 같은 transaction의 끝)뿐
- d2 X3의 `T_conv` p95 6.24/6.70/6.26 s로 (b)(c) X3 6.60~6.65 s와 같은 범위; `provider_replayed` 1/2/1(provider는 멱등 키로 재생, 효과 중복 0)
- X6 보호 지표: 중복 효과 0건, `dup_skipped` 9,432/9,432/9,342(구 (d) 9,368~9,496)로 inbox 삽입 위치를 옮겨도 중복 전달 방어 유지
- X5, X9: stuck 0, 불일치 0, 중복 0, `T_conv` p95 X5 6.38~6.74 s, X9 10.29~10.36 s로 구 (d)(X5 6.35~6.57 s, X9 10.23~10.41 s)와 같은 범위

#### a2, d2 회귀 결과(나머지 지점)

| 패턴 | 지점 | run | stuck(run별) | 불일치 | 중복 효과 saga(run별) | 초과 효과(run별) | `T_conv` p50 s(run별) | `T_conv` p95 s(run별) | 주입 후 마지막 종료 s(최대) | 주입 시 in-flight(run별) |
|---|---|---:|---|---|---|---|---|---|---|---|
| (a2) | base | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | -/-/- | -/-/- | - | 0/0/0 |
| (d2) | base | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | -/-/- | -/-/- | - | 0/0/0 |
| (a2) | X1 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 4.99/5.03/5.07 | 5.09/5.08/5.08 | 9.75 | 12/8/7 |
| (d2) | X1 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 6.29/6.32/6.45 | 6.35/6.43/6.60 | 12.76 | 25/29/24 |
| (a2) | X2 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 3.60/3.64/3.62 | 3.61/3.66/3.67 | 9.61 | 9/9/10 |
| (d2) | X2 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0.16/0.19/0.11 | 6.23/6.29/6.44 | 12.84 | 31/36/28 |
| (a2) | X4 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 5.00/4.99/4.99 | 5.01/5.06/5.10 | 9.72 | 10/10/11 |
| (d2) | X4 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 6.27/6.33/6.33 | 6.38/6.41/6.41 | 12.88 | 30/28/32 |
| (a2) | X5 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 4.96/4.99/5.03 | 5.02/5.09/5.07 | 9.73 | 10/9/8 |
| (d2) | X7 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | -/-/- | -/-/- | - | 0/0/0 |
| (d2) | X8 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 26.62/26.25/26.64 | 27.74/26.82/27.30 | 45.11 | 33/32/30 |
| (d2) | X10 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | -/-/- | -/-/- | - | 0/0/0 |

| 패턴 | 지점 | 지연 p50 s(run별) | 지연 p95 s(run별) | 지연 p99 s(run별) | 부하 시작 후 마지막 종료 s(run별) | 완료/제안(run별) | `dup_skipped`(run별) | `stale_ignored`(run별) | `resend`(run별) | `retry`(run별) | `provider_replayed`(run별) |
|---|---|---|---|---|---|---|---|---|---|---|---|
| (a2) | base | 0.088/0.091/0.088 | 0.117/0.122/0.119 | 0.140/0.147/0.142 | 12.2/12.2/12.3 | 1199/1199/1198 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (d2) | base | 0.286/0.308/0.299 | 1.793/1.763/1.597 | 2.266/2.277/2.074 | 12.3/12.6/12.4 | 1195/1199/1198 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (a2) | X1 | 1.626/1.650/1.872 | 2.124/2.175/2.346 | 2.189/2.245/2.409 | 13.5/13.4/13.8 | 1199/1196/1198 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (d2) | X1 | 4.810/4.848/4.851 | 6.289/6.370/6.257 | 6.406/6.592/6.591 | 16.8/16.6/16.5 | 1197/1196/1196 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (a2) | X2 | 1.674/1.605/1.548 | 3.651/3.665/1.989 | 3.693/3.720/3.718 | 13.6/13.6/13.5 | 1197/1198/1197 | 0/0/0 | 0/0/0 | 0/0/0 | 496/477/427 | 0/0/0 |
| (d2) | X2 | 4.740/4.802/4.609 | 6.139/6.140/6.152 | 6.245/6.293/6.326 | 16.7/16.8/16.5 | 1199/1199/1199 | 5/2/2 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (a2) | X4 | 1.848/1.632/1.533 | 2.398/2.176/2.124 | 2.461/2.243/2.194 | 13.7/13.5/13.4 | 1197/1195/1196 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (d2) | X4 | 4.678/4.683/4.838 | 6.131/6.339/6.171 | 6.443/6.589/6.465 | 16.3/16.6/16.9 | 1199/1196/1199 | 3/3/3 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (a2) | X5 | 1.704/1.589/1.865 | 2.301/2.137/2.218 | 2.370/2.202/2.263 | 13.6/13.4/13.7 | 1198/1199/1195 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (d2) | X7 | 0.312/0.297/0.299 | 1.700/1.756/1.736 | 2.202/2.257/2.258 | 12.4/12.5/12.4 | 1194/1198/1198 | 989/992/992 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |
| (d2) | X8 | 26.964/29.552/25.153 | 30.261/36.496/26.933 | 30.828/37.090/27.307 | 42.9/49.1/37.2 | 1197/1194/1198 | 1725/1767/1499 | 0/0/0 | 1495/1765/1499 | 0/0/0 | 0/0/0 |
| (d2) | X10 | 4.625/4.706/4.531 | 6.054/6.174/6.116 | 6.256/6.331/6.246 | 16.4/16.5/16.6 | 1199/1195/1196 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 | 0/0/0 |

- a2 X1, X2, X4, X5와 base 15 run, d2 base, X1, X2, X4, X7, X8, X10 21 run 모두 stuck 0, 불일치 0, 중복 효과 0
- 평시 비용: a2 `stmt_per_saga` 25.7/25.8/25.8(구 (a) 25.8), d2 43.4/43.8/44.0(구 (d) 39.8); d2는 단계마다 inbox SELECT가 늘어 구 (d) 대비 1.10배, (a) 대비 1.70배
- 평시 지연 p50: a2 0.091/0.088/0.088 s(구 (a) 0.090 s), d2 0.299/0.286/0.308 s(구 (d) 0.306 s 중앙값)
- d2 X8: `T_conv` p95 27.74/26.82/27.30 s(rep 1/2/3)로 구 (d) 27.33/26.74/27.04 s의 1.02배 이내; 주입 후 마지막 종료는 38.9/45.1/33.2 s(구 (d) 32.7/32.9/33.4 s)로 두 run이 더 긴 값이며 사전 등록 지표가 아니라 원인 확인 0건

#### 가설과 판정 규칙 재적용

| 대상 | 관측 | 판정 |
|---|---|---|
| S1 (a) 전 지점 중복, stuck, 불일치 0, `T_conv` p95 ≤ 9.5 s(X9는 17.5 s) | X2, X4, X5, X10, X1, X3은 0, 0, 0이고 `T_conv` p95 최대 5.08 s(X2~X5), X9는 중복 5/12 run(초과 9건)이고 stuck, 불일치 0, `T_conv` p95 최대 10.47 s | ✗ 반증(X9 중복). X9의 시간 기준 17.5 s는 충족 |
| S3 (c) X7 불일치 1건 이상 | (c) X7 3 run 불일치 0, 중복 0, stuck 0; (b)(d)도 0 | ✗ 반증(불일치 0). 한계: 이 하네스의 X7은 오래된 첫 메시지가 늦게 재도착하는 한 모양이라 역전한 쌍의 순서는 미검증 |
| S4 (d) 전 지점 중복, stuck, 불일치 0, 평시 statement ≥ 1.4배 | 구 (d)는 X2, X4, X5, X7, X9, X10 0, 0, 0이고 X3만 stuck 5; d2는 X3, X5, X6, X9와 회귀 6개 지점 모두 0, statement 비 1.70 | 구 (d) ✗ 반증 유지, d2는 지지 |

| 규칙 | 적용 | 결과 |
|---|---|---|
| 1 (a)에서 중복, stuck, 불일치 > 0이고 같은 지점에서 대안은 0 | X9에서 (a) 중복 5/12 run, (b)(c)(d) 9 run 0 | 문자 그대로 성립. 사전 등록 해석: a2(같은 (a) 안에서 멱등 키 점유 순서만 수정)가 0/9라 패턴 교체 근거가 아니라 수정 조건으로 해소 |
| 2 대안이 `T_conv` p95를 (a) 대비 50% 이상 줄이고 0건 | X2: (a) 4.13, (b) 10.19, (c) 6.13, (d) 6.28 s. X4: 5.08, 10.20, 6.62, 6.90 s. X5: 5.08, 10.38, 6.28, 6.57 s. X9: 10.47, 10.17, 10.24, 10.41 s(최대 3% 단축). d2 X3 6.70 s 대 (a) 4.19 s | 성립 0건 |
| 3 소비자 fanout 3개 이상 | 변경 0건(fanout 1) | 불성립 |

- 판정: 패턴은 (a) 유지, 단 구현 조건 추가(Idempotency-Key를 효과 전에 점유); 대안 (d)는 inbox 삽입을 효과와 reply outbox와 같은 transaction에 두는 조건
- 설계 교훈 1: inbox 중복 제거 행은 단계 효과와 reply 발행(outbox)을 확정하는 transaction에서 함께 commit해야 함; provider 호출처럼 중간에 commit해야 하는 효과 뒤에 같은 transaction의 inbox 삽입이 끼면, 재전달된 command가 reply 없이 폐기되어 saga가 정체(구 (d) X3 stuck 5건)
- 설계 교훈 2: 멱등 키는 "조회 뒤 실행"이 아니라 "점유 뒤 실행"이어야 함; 동시 호출을 key 행 잠금으로 직렬화하지 않으면 자연 키 없는 효과가 lease 만료 경쟁에서 중복(구 (a) X9 5/12 run)
- 한계: n=3과 12~9 run의 합성 하네스(Python 서비스, 단일 broker, 단일 노트북); X7은 역전 쌍이 아닌 늦은 중복, X10은 호출자 timeout 모델이 패턴마다 다름((a) HTTP 1 s, (b)(c)(d) 없음)이라 지연 비교가 아닌 효과 중복·stuck 점검용

#### 예측 대 결과(#1245)

| ID | 예측(사전 등록) | 결과 | 일치 |
|---|---|---|---|
| Q1 | 새 지점 stuck, 불일치 0 | 69/69 run 0, 0 | 일치 |
| Q2 | `T_conv` p95 상한(16개 칸) | 16/16 칸 이내 | 일치 |
| Q3 | `T_conv` p50 범위(16개 칸) | 8/16 칸 범위 밖: (b)(c)(d) X2의 6.71, 0.20, 0.17 s, (b) X4 6.21 s, (b)(c)(d) X5의 6.17, 6.03, 6.27 s, (c) X9 10.13 s; 앞 7칸은 예측 미만, (c) X9만 예측 8~10 s 초과 | 부분 불일치 |
| Q4 | 중복: (a) X9 가능(40%) | 2/3 run 발생 | 일치(위험 칸에서 발생) |
| Q5 | 중복: (b) X9 ≥ 1건(70%), (b) X5 ≥ 1건(50%) | 둘 다 0/3 run | 불일치 |
| Q6 | X10 지연 p99: (a) ≤ 20 s, (b)(c)(d) ≥ 30 s | (a) 3.87~4.41 s, (b)(c)(d) 6.04~6.59 s | (a) 일치, (b)(c)(d) 불일치 |
| Q7 | X7: (b) `stale_ignored` ≈ saga 수, (d) `dup_skipped` ≈ saga 수, (c) 불일치 0 | 895~899, 991~1,001, 0 | 일치 |
| Q8 | S1 반증 40%, S3 반증 70% | S1 반증, S3 반증 | 일치 |
| Q9 | 규칙 1 성립 0건(75%) | X9에서 문자 그대로 성립 | 불일치 |
| Q10 | 규칙 2 성립 0건(90%) | 0건 | 일치 |
| Q11 | H-a: `notify`만 초과, 진단 n=3 중 1 run 이상 중복 | 기록한 3 run 모두 `notify`, 진단 3 run 중 1 run | 일치 |
| Q12 | d2 X3 stuck 0, 중복 0, p95 ≤ 7 s; X6 중복 0, `dup_skipped` ≥ 8,000 | 0/0/0, 0, 6.70 s; 0, 9,342 이상 | 일치 |
| Q13 | a2 X3, X9, X10 stuck, 불일치, 중복 0 | 9 + 6 run 모두 0(X9 0/9) | 일치 |
| Q14 | 회귀: 36 run 모두 0, `T_conv` p95는 기존의 1.2배 이내, statement 25.8 ± 1(a2), 43.8(d2) | 모두 0, 최대 1.03배((d2) X2 6.44 s 대 (d) 6.28 s), 25.7~25.8, 43.4~44.0 | 일치 |

- Q3의 p50 불일치 원인은 추정(검증 0건): 예측은 kill된 process에 걸린 saga의 시간으로 계산했으나 측정 대상은 주입 시각에 비종료였던 saga 전체이며 예측 문구는 유지
- Q5, Q6의 불일치 원인: (b)의 sweeper는 pause 동안 orchestrator DB도 막혀 재전송이 0건이었고, X10의 3 s 지연은 부하 3~8 s 구간 saga의 10%에만 적용되어 소비자 thread 정체 시간이 짧은 결과

## GUI 증거

공통 조건: 모든 화면은 실제 도구 화면(Grafana 12.1.1 + grafana-image-renderer, Kafka UI v0.7.2, Jaeger 2.23.0)이며 HTML에 직접 그린 그래프나 표는 0건. 스택은 `load-tests/saga-patterns/compose.yaml`의 profile `evidence`. 시계열 창은 첫·마지막 표본에 맞추고 PNG를 열어 빈 plot과 No data가 없음을 확인. Grafana는 1600x720, Kafka UI와 Jaeger는 viewport 1600x720(캡처 2000x900, 배율 1.25). 증거 run은 행렬 54 run과 별도의 15 run(n=1, trace 전송 켜짐)이며 지연 값은 행렬 표를 쓴다(D10)

도구를 고른 이유: 수렴 시간과 in-flight는 하네스 결과가 DB 행이라 Grafana의 PostgreSQL 데이터소스로, 중복 전달과 메시지 수는 Kafka topic을 직접 봐야 하므로 Kafka UI, 단계 사이 gap과 재시도는 trace waterfall이 가장 직접적이라 Jaeger를 profile `evidence`에 추가(D10)

### saga 수렴, 중복, 단계 gap

| 화면 | 볼 것 | 조건 | 시간 창 | 파일 | sha256 |
|---|---|---|---|---|---|
| Grafana X1 in-flight | kill 직후 in-flight saga가 0으로 돌아오는 시점. (c) 약 +9.5 s, (a) +10.5 s(최대 250건), (b) +13 s, (d) +15.5 s(최대 약 730건) | 증거 run 105(a), 107(b), 112(c), 108(d), n=1, 100/s x 12 s, 주입은 부하 시작 4 s 뒤, trace 켜짐, 시작 VM load1 1.18~1.84, host 3.6~5.2 | 주입 -4~+16 s, 0.5 s 간격 41점(가상 시간축 2026-01-01 00:00:56~00:01:16 UTC, t=0은 00:01:00). 실제 run 시작 KST 10:40:25~10:46:20 | [exp183-saga-x1-inflight.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-saga-x1-inflight.png) | `da6868e4f54331313b367de529b79a768d844dac9342419db6636695747c73ac` |
| Grafana X8 in-flight | broker pause 20 s 동안 in-flight가 거의 변하지 않는 평탄 구간(+8~+26 s)과 재개 뒤 소진. (b)(c) +33 s, (d) +47 s에 0 | 증거 run 110(b), 114(c), 106(d), n=1, pause 20 s, 시작 VM load1 0.85~1.91, host 3.6~6.3 | 주입 -4~+56 s, 0.5 s 간격. 가상 시간축 00:00:56~00:01:56 UTC(t=0 00:01:00). run 시작 KST 10:40:50~10:47:09 | [exp183-saga-x8-inflight.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-saga-x8-inflight.png) | `4406f613789e907e7cee5f15d62260943bcabc4d6e3cfd07d5285819a47e173e` |
| Grafana X1 T_conv 막대 | 패턴별 `T_conv` p50(run 3개 중앙값)과 p95(run 3개 최대): (a) 5.02/5.07, (b) 10.3/12.6, (c) 6.03/6.26, (d) 6.40/6.53 s | 행렬 `evidence_result` 표(X1 9 run), 시간 축 0개 | 행렬 실행 KST 09:17:57~10:00:18 | [exp183-saga-x1-tconv.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-saga-x1-tconv.png) | `5941767266b192ecfc2489c7bc87a0f32a24922930db86c3cbe12f91e8f00a67` |
| Grafana X3 T_conv 막대 | (a) 4.14/4.19, (b) 6.61/6.65, (c) 6.61/6.63, (d) 6.20/6.66 s | 행렬 X3 12 run(`(a) rep 1`은 in-flight 0이라 값 없음) | 행렬 실행 KST 09:17:57~10:00:18 | [exp183-saga-x3-tconv.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-saga-x3-tconv.png) | `f11f04a86d344b8da86fff54a04e68d5f945d8ef9f40c7d3eb157e6abe03c8f8` |
| Grafana X8 T_conv 막대 | broker pause 20 s에서 (b) 26.9/32.4, (c) 26.4/27.9, (d) 26.5/27.3 s. 20 s pause에 6 s 안팎(consumer session 6 s)이 추가 | 행렬 X8 9 run, (a)는 broker 미사용 | 행렬 실행 KST 09:17:57~10:00:18 | [exp183-saga-x8-tconv.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-saga-x8-tconv.png) | `f2d326e85b84e5e6259d4793176ac102006fb399ee89abae99a15929110721a6` |
| Grafana X6 중복 효과 막대 | 2회 전달(X6)에서 (b) 1,142, (c) 1,141, (d) 0건. 평균은 run 3개 | 행렬 X6 9 run, 중복 효과는 NOTIFY 카운터(D6) | 행렬 실행 KST 09:17:57~10:00:18 | [exp183-saga-x6-duplicate-effects.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-saga-x6-duplicate-effects.png) | `27f821963b3309a4cea21d50013552702d62329b53283c901a2957b71bff01f1` |
| Grafana X3 stuck 막대 | provider capture 직후 kill 뒤 120 s에도 끝나지 않은 saga: (a)(b)(c) 0, (d) 5(run 3개 합) | 행렬 X3 12 run | 행렬 실행 KST 09:17:57~10:00:18 | [exp183-saga-x3-stuck.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-saga-x3-stuck.png) | `aa9a865db62dd442ced7e183fe36950c34ad750e9483cdbeecc38e817d62d715` |
| Jaeger (b) X1 가장 느린 saga | saga 생성 뒤 약 9.9 s 동안 단계 span 0건(command 유실, sweeper 대기), reserve가 약 9.9 s에, capture, post, notify가 약 12.7~12.8 s에 몰림 | 증거 run 107(b X1), trace `f7f39d5a3891cd6d1e87e0e19841677e`(saga `e818349779ef4af5a694defae7052b45`, 12.82 s, COMPLETED). 단계 span은 harness가 OTLP/HTTP로 전송, trace id는 saga id의 md5 | trace 시작 KST 10:41:54.588, 길이 12.8 s | [exp183-jaeger-b-x1-slowest-saga.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-jaeger-b-x1-slowest-saga.png) | `1f460ad61473914078988cdc100725eef40e6a624c66918271efacdd59438042` |
| Jaeger (d) X3 stuck saga | `reserve` 446 us 뒤 `capture` span이 없고 root `saga`가 2.2분 동안 열린 상태 유지. `capture`는 kill된 process 안에서 끝나지 못해 span 전송 0건(실패한 단계의 span은 이 harness에서 미표시) | 증거 run 121(d X3), trace `ca2a250bd5d875ec03dd63227c906c65`(saga `d8aa4110596642269cb53a05c4d64e98`, CAPTURING). root 길이는 `evidence` 수집 시각(약 2.2분)까지 | trace 시작 KST 10:48:20.933 | [exp183-jaeger-d-x3-stuck-saga.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-jaeger-d-x3-stuck-saga.png) | `0ea7f04039f57a1f46145e44311bb1b4565b7744f2067304a0463d5484d80092` |
| Kafka UI topic 목록 | `cmd.ledger` topic의 메시지 수: X6(2회 전달) run `r103`(d) 2,268, `r109`(b) 2,302가 같은 패턴의 비 X6 run(`r101` 1,138, `r107` 1,149, `r106` 1,128)의 약 2배 | Kafka UI v0.7.2(profile `evidence`), topic 이름의 `r<번호>`는 run 번호(증거 run 101~121), 목록은 주입 뒤 보존된 topic | 조회 시각 KST 10:52 전후(run 종료 뒤 topic 보존) | [exp183-kafkaui-cmd-ledger-topics.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-kafkaui-cmd-ledger-topics.png) | `12d6b43d3153a4917432115913038ab4368da5556699d2de30b62bbc692a67e7` |
| Kafka UI 메시지(b X6) | `r109.cmd.ledger` partition 0의 offset 0~9: 같은 key(saga id)가 연속 offset 두 개씩 중복. (b)는 소비자 중복 방어가 없어 NOTIFY 효과가 중복으로 반영(1,151건) | 증거 run 109(b X6), Seek Type Offset 0, partition 0, 최대 500건 표시 | 메시지 timestamp KST 10:42:46 | [exp183-kafkaui-b-x6-cmd-ledger-messages.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-kafkaui-b-x6-cmd-ledger-messages.png) | `53609c131350dd8308494fe2adde3e9928b44458d504fabdc4d27ac6aeadaf72` |
| Grafana X9 in-flight(#1245) | 오케스트레이터 DB pause 10 s 동안 in-flight 평탄 구간(눈금 기준 (a1)(a2)(b) 약 10~12건, (c)(d2) 약 34건)과 해제 뒤 소진(약 +10.5 s에 0) | 증거 run 1003(a1), 1004(a2), 1005(b), 1006(c), 1007(d2), X9, n=1, 100/s x 12 s, pause는 부하 시작 4 s 뒤, trace 켜짐, 시작 VM load1 0.76~1.50, host 3.26~4.00 | 주입 -4~+12 s, 0.5 s 간격 33점(가상 시간축 2026-01-01 00:00:56~00:01:12 UTC, t=0은 00:01:00). 실제 run 시작 KST 14:04:31~14:06:05 | [exp183-saga-x9-inflight.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1246/exp183-saga-x9-inflight.png) | `b2bd1ef743f0c2dfda78dab5be583a1645520ec0850bc328571364204acd4e22` |
| Grafana X9 중복 효과 막대(#1245) | 패턴별 run 평균 중복 효과: (a) 0.75(12 run, 합 9), (a2) 0(9 run), (b), (c), (d), (d2) 0(각 3 run) | 행렬 X9 전체 결과 표 `evidence_result`(본 행렬, 진단, 확대, d2, a2), 시간 축 0개 | 실행 KST 12:55:34~13:43:12 | [exp183-saga-x9-duplicate-effects.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1246/exp183-saga-x9-duplicate-effects.png) | `e4487468af65aeee00d5b06bf4cd809e09a061b9a6f6ffa96cf158b585284c73` |
| Grafana X3 stuck 막대(#1245) | provider capture 직후 kill 뒤 120 s에 비종료 saga 합계: (d) 5, (a), (a2), (b), (c), (d2) 0 | X3 18 run(패턴 6개 × n=3), `evidence_result` | 실행 KST 09:17:57~13:33:35 | [exp183-saga-x3-stuck.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1246/exp183-saga-x3-stuck.png) | `01770d3e361160b97f41e130224385882eb795f0ab4611d81641bc24a24e8e5b` |
| Jaeger (a1) X9 중복 `notify` | pause 10.2 s 뒤 `post` 직후 `notify` span 둘이 3.3 ms 간격으로 시작(2.6 ms와 1.3 ms); 같은 saga를 두 worker가 같은 `Idempotency-Key`로 동시에 호출 | 증거 run 1104(a1 X9, 중복 saga 3개), trace `790b674a362e81dbb3e92f410347dbd3`(saga `26f2298d33094de190502b25e84fdd94`, COMPLETED), 시작 VM load1 2.38, host 5.11 | trace 시작 KST 14:15:43.652, 길이 10.2 s. 상단 영역만 크롭(1600x430, 빈 아래쪽 제외) | [exp183-jaeger-a-x9-duplicate-notify.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1246/exp183-jaeger-a-x9-duplicate-notify.png) | `ecd2203d5fe90c9241637eb3e38984bebad2bd8b36c4a59cc1e9a8d98374703d` |
| Kafka UI (c) X7 topic 목록 | `r1101.ev.placed` 2,161건이 `r1101.ev.reserved` 1,199건의 약 1.8배: 늦은 재전달이 `ev.placed`만 늘리고 `ev.reserved`와 `ev.captured`(1,146) 등 하류 이벤트는 증가 0건 | 증거 run 1101(c X7), Kafka UI v0.7.2, topic 접두사 `r1101`, 시작 VM load1 1.02, host 3.32 | 조회 KST 14:16 전후(run 14:14:35 시작, topic 보존). 상단 영역만 크롭(1600x540) | [exp183-kafkaui-c-x7-placed-reserved.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1246/exp183-kafkaui-c-x7-placed-reserved.png) | `cf64fd27c0500903fa3c88c2fe6338ffa2544bba1abd7c3bb97f34b55aef27ed` |
| Kafka UI d2 X7 topic 목록 | `r1102.cmd.location` 2,331건이 `r1102.cmd.payment` 1,198건의 약 1.9배: 늦은 재전달 command를 inbox가 건너뛰어 하류 command 증가 0건 | 증거 run 1102(d2 X7), 시작 VM load1 2.55, host 7.38 | 조회 KST 14:16 전후(run 14:14:54 시작). 상단 영역만 크롭(1600x470) | [exp183-kafkaui-d2-x7-cmd-topics.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1246/exp183-kafkaui-d2-x7-cmd-topics.png) | `07c90916c84e8bdf946c3f336311c74b996aa3950f9298a934432952a5131df8` |

- 가상 시간축: 시계열 패널의 x축 시각 라벨은 주입 시각을 2026-01-01 00:01:00 UTC에 맞춘 값이라 실제 시각이 아님(여러 run을 t=0에 정렬하기 위함)
- Jaeger (b) trace는 root(saga 전체 구간)와 단계 span 4개, 단계 span은 서비스 4개(location, payment, ledger, notify)의 프로세스 안에서 전송; 한계: process가 kill되면 그 단계의 span 전송 0건; inbox가 중복 건너뜀으로 처리한 호출도 span 0건
- Kafka UI의 consumer lag: 조회 시점이 run 종료 뒤라 0이어서 증거 제외
- #1245 증거 run은 본 행렬과 별도 14개(trace 켜짐, 재생성 스택 두 번: 14:03:44 시작 10 run, 14:14:35 시작 4 run); Grafana 패널은 첫 번째 스택, Jaeger와 Kafka UI는 두 번째 스택 값이며 두 스택의 run 번호 중복 0건(1001~1010, 1101~1104)
- Grafana X9 시계열의 선 (a1)은 구 (a), 범례 (a2)는 claim-first; 막대 패널은 `evidence_result`에 적재한 전체 X9 run의 평균이라 (a) 막대가 12 run 평균

### 간섭 측정 rep 1 (Grafana + Prometheus)

checkout 서버 측 POST p95(15 s rate), 팔별 별도 run(D11). 데이터 출처는 같은 run의 Prometheus이며 창은 쿼리가 값을 낸 첫·마지막 표본(5 s 간격)

| 화면 | 볼 것 | 조건 | 시간 창 | 파일 | sha256 |
|---|---|---|---|---|---|
| Grafana A1x checkout p95 | 무보호(load shedding 끔, cache 끔)에서 검색 30 rps를 얹은 checkout POST p95. 21~119 ms에서 움직이고 10:59:15~20에 최대 약 119 ms | `nosched` 구성, 조건 A1x rep 1, checkout k6 고정 6 VU 60 s + 검색 30 rps 100 s, 시작 VM load1 1.0, host 3.2. 같은 run의 세션 p95 199 ms, 오류 0, drop 0 | KST 10:58:38~11:00:08(앞 약 10 s는 측정 제외 warm-up 구간). 5 s 간격 19점 | [exp183-interference-rep1-a1x-checkout-p95.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-interference-rep1-a1x-checkout-p95.png) | `d129e3a843c83a10261e2e367a88ea5b4e7a7a0d95d9d702df4f8b71f5e0d756` |
| Grafana A2 checkout p95 | 권장 구성(load shedding 켜짐, cache 켜짐)에서 검색 30 rps를 얹은 checkout POST p95. 첫 표본 42.8 ms에서 내려와 21~27 ms에 머묾 | `recommended` 구성, 조건 A2 rep 1, 시작 VM load1 3.87, host 6.6. 세션 p95 72.7 ms, 오류 0, drop 0 | KST 11:01:01~11:02:26(앞 약 10 s는 warm-up). 5 s 간격 18점 | [exp183-interference-rep1-a2-checkout-p95.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-interference-rep1-a2-checkout-p95.png) | `2e060bb9a2bf6b2c3b748def0f257b3ff9f9112b6b526cd2f9828110a453d9a9` |
| Grafana A0c checkout p95 | 권장 구성 기준선(검색 없음)의 checkout POST p95. 22~26 ms | `recommended` 구성, 조건 A0c rep 1, 시작 VM load1 1.24, host 3.6. 세션 p95 72.0 ms, 오류 0, drop 0 | KST 11:03:08~11:04:08. 5 s 간격 13점 | [exp183-interference-rep1-a0c-checkout-p95.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-interference-rep1-a0c-checkout-p95.png) | `42cade50b1024db151919aa237a41dab97e678b1b9dcb19a6ac2885436a39db5` |
| Grafana A1x 검색 p95 | cache 끈 검색의 p95가 1.29~1.54 s로 높게 유지(검색 단독 지연) | A1x와 같은 run. 검색 오류율 0.0007 | KST 10:58:53~11:00:33. 5 s 간격 21점 | [exp183-interference-rep1-a1x-search-p95.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-interference-rep1-a1x-search-p95.png) | `a3f84f941767526698d53f2ea8e6ccc9a41a5d24774e3d521dca413a96e94b23` |
| Grafana A2 검색 p95 | cache 켠 검색 p95: 첫 표본 약 1.0 s(cache 채우기) 뒤 6~17 ms | A2와 같은 run. 검색 오류율 0.0087 | KST 11:01:16~11:03:01. 5 s 간격 22점 | [exp183-interference-rep1-a2-search-p95.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-interference-rep1-a2-search-p95.png) | `60b4353d5f25474233cea9d92f08d399eec1b6e042cc11c2dd9fd109165427f8` |

- 같은 조건을 새 스택으로 1회씩 다시 실행한 run(D11); 데이터 출처는 같은 run의 Prometheus이며 앱·DB를 새로 만들어 위 표의 18 run과 합산 제외; 시작 VM load1 1.0~3.87, host 3.2~6.6으로 게이트(VM 4, host 12) 미만, 오염 0
- 이 재캡처 A1x는 세션 p95 199 ms, 오류 0이라 앞선 A1x run(1,593 ms, 오류 113/164 세션)과 불일치; 같은 구성·시드에서 run 사이 변동이 큼; 기준선 A0x가 이 재캡처에 없어 비율 계산 제외, "무보호 21.9배"는 재현 0건이라 낮은 확신으로 취급; C2 판정은 권장 구성 쌍이라 결정 영향 0건
- 권장 구성 쌍 재캡처: A0c 72.0 ms → A2 72.7 ms, 비 1.01, 차 +0.7 ms(기존 쌍 0.82, 1.09와 같은 범위, m2.2 불성립 방향 유지)
- 제외한 화면: A0, A0x, A1(default)은 이번 재캡처 대상 밖(기준선 부족은 위 한계)
