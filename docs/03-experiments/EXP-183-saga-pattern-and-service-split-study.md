# EXP-183: saga 패턴 비교와 서비스 분리 후보 채점

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `saga 200/s 고정 도착; checkout 2.78 sessions/s + search 30 rps`, VU `saga worker 8; k6 max 50`, S/P `S2/P2`
- 상태: 채점과 간섭 측정 완료, saga 행렬은 실행 0/123(smoke 2 run만 보존). 범위는 결과 절
- 날짜: 2026-12-10
- 관련: [#1234](https://github.com/Neo1228/ATLAS/issues/1234), [ADR-0160](../02-decisions/adr/ADR-0160-capacity-model-and-saga-boundaries.md), [ADR-0059](../02-decisions/adr/ADR-0059-independent-inventory-location-service.md), [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md), [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [ADR-0075](../02-decisions/adr/ADR-0075-keep-payment-in-process.md), [EXP-108](EXP-108-dependency-slowness-thread-saturation.md), [EXP-137](EXP-137-statement-parallel-query-vs-writes.md), [EXP-160](EXP-160-location-cell-isolation.md), [EXP-161](EXP-161-catalog-search-redis-cache.md), [EXP-177](EXP-177-split-location-remote-e2e.md), [EXP-182](EXP-182-post-shipment-split-location-return-e2e.md)

## 문제

- ADR-0160은 서비스 분리를 네 조건 중 둘 이상 성립할 때만 후보로 올리도록 정했지만 조건별 판정 수치와 후보별 점수는 기록 0건
- ADR-0075(payment in-process)의 근거는 2026-11-25 한 번의 import 계수와 EXP-050 한 조건이며, 이후 Redis(admission gate, catalog cache, load shedding), Kafka(event log relay, HA)와 용량 실험이 쌓였지만 재채점 0건
- 돈·재고 흐름의 saga 패턴은 DB 오케스트레이션으로 구현되어 있으나 Kafka 기반 대안과 같은 장애 주입 조건의 비교 0건
- 질문 1: 어떤 후보 경계가 ADR-0160 조건 둘 이상을 수치로 만족하는가
- 질문 2: 현재 DB 오케스트레이션 saga를 Kafka command/reply, choreography, outbox+inbox로 바꾸면 장애 수렴, 중복 효과, 비용이 어떻게 달라지는가
- 부정 결과("분리가 정당화되지 않는다")도 데이터가 그렇게 말하면 기록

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
| rate | saga 하네스 200 saga/s 고정 도착 30s; 간섭 측정 checkout 2.78 sessions/s(EXP-016 비율) + 검색 30 rps(P3, EXP-161) |
| VU/thread | saga worker 8; k6 pre-allocated 20 / max 50; 앱 Tomcat 40 threads, Hikari 10 |
| duration | saga 하네스 run당 60s(주입 포함); 간섭 run당 60s |
| dataset | saga 하네스 saga 수 run당 6,000(200/s×30s); 간섭 측정 100k product(D2)와 200 seller |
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

CrashPointEnumeration 결과가 병합되어 있으면 해당 문서의 지점을 재사용하고 이 표를 대응표로 교체(이탈 기록), 아니면 아래 지점을 직접 열거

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
- 팔

| 팔 | 자극 | 구성 |
|---|---|---|
| A0 | checkout만 | 기본 |
| A1 | + 검색 30 rps(P3 모양) | 기본(cache off) |
| A2 | + 검색 30 rps | 권장(cache on, TTL 30s) |
| A3 | + settlement statement·ledger 읽기 | 기본 |

- 팔마다 n=3, 블록(반복)마다 팔 순서 무작위, 팔당 60s, 앞 10s는 warm-up 제외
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
- 원자료는 저장소 밖(`/tmp`)에 두고 집계 표는 이 문서에 옮김(experiment-artifacts 규칙). 스크립트 `scripts/coupling-audit.py`와 saga 하네스 `load-tests/saga-patterns/`는 재사용 하네스라 저장소에 올림

## 구현 분기 (판정 규칙 2에 해당할 때만)

- inventory-location 패턴을 따라 별도 bootable runtime과 별도 database, 기존 HTTP 계약 또는 Kafka event log와 outbox+inbox, 멱등 키, fencing
- 기본 경로는 monolith, 분리는 opt-in. ArchUnit/`ModuleBoundaryTest`, 실제 PostgreSQL 통합 테스트
- 같은 시나리오로 monolith와 분리를 비교(p50/p95/p99, 처리량, 분리 서비스 정지/지연, 중복 전달, 역전, broker 장애), n≥3 무작위, measure-lock

## 관측 계획과 GUI 증거

- 실제 Grafana 패널(공식 grafana-image-renderer, 1600×720)과 Jaeger trace, 증거는 `evidence` 브랜치 `pr-<N>/`에 게시하고 raw URL, sha256, 시간 범위를 이 문서와 PR 본문에 기록
- 구현 0건이면 saga 장애·수렴 시나리오(실제 스택 run)를 같은 방식으로 캡처, HTML 표와 테스트 코드 화면 사용 0건
- JFR/flamegraph는 CPU 질문이 생길 때(m3.3)만

## 조건 변경 기록 (측정 중)

위 표는 고치지 않고 변경은 이 절에 시각과 이유를 추가, 아래 변경은 모두 간섭 측정 run과 saga 행렬 run보다 먼저 기록(결합 계측 일부는 실행 완료)

| ID | 시각 | 변경 | 이유 | 판정에 미치는 영향 |
|---|---|---|---|---|
| D1 | 2026-12-10 02:28 KST | 배포 주기 창: 요청 90일, 실제 이력 43일(첫 commit 2026-10-29). 로컬 clone이 shallow(99 commit)여서 `git fetch --unshallow` 후 측정 | 저장소 이력이 90일 미만, m3.1은 같은 창 안의 비율이라 정의 유지 | 0건(창 길이만 보고) |
| D2 | 02:28 KST | m1.2 실행 중 trace는 `%x` 대신 `%v`(virtual transaction id)로 transaction 묶음. 첫 파싱의 statement 첫 줄만 읽는 결함으로 모양 누락(`%x`는 첫 쓰기 시점에 0), 수정 전 표로 판정 규칙 변경 0건 | `log_statement=mod`에서 트리거 작성 행(`domain_audit_event`)은 statement 로그에 미표시 | K2는 트리거 6개를 정적 계수로 보충(m1.2 보조) |
| D3 | 02:28 KST | m1.2 실행 중 trace의 흐름은 `split-location-e2e`의 `flow.mjs`(split 출고 전 취소)와 `flow-return.mjs`(출고 후 반품) 한 run(실제 PayPal Sandbox, 105/105 통과). 기본 로컬 재고 경로(flag off)의 checkout transaction은 간섭 측정 스택의 checkout k6로 보충 | 원격 예약 경로만으로는 기본 경로의 `inventory_pool` 같은 transaction 쓰기를 못 봄 | K0·K4의 m1.2 입력이 두 trace의 합집합 |
| D4 | 02:28 KST | 간섭 측정: 팔 A3(settlement 읽기 자극) 제외, 팔 A0x/A1x(load shedding 끔, cache 끔)와 A0c(권장 구성 기준선) 추가. 보호 지표는 checkout 세션 지연(카트 2회 + checkout). 구성은 default(load shedding 켜짐, cache 끔), nosched, recommended(load shedding + cache 켜짐) 3개 | settlement 자극에 시드한 원장과 seller 소유 계정 오케스트레이션이 필요, EXP-137이 DB 수준 간섭 0건을 기측정. 기본 구성에 우선순위 load shedding이 기본 켜짐(LOW 한도 6)이라 무보호 참조 없이는 레버의 몫 분리 불가 | C2 판정은 (ii) 권장 구성 쌍(A0c→A2)으로만 함. K1은 m2.1 모델값(`모델값` 표시) |
| D5 | 02:28 KST | m3.3 CPU 귀속: JFR 대신 async-profiler `itimer` collapsed 스택을 모듈로 귀속. 요청 점유는 k6 요청 수 비 | 앱 이미지가 JRE라 `jcmd` 부재, 하네스(EXP-148 계열)가 async-profiler 기사용 | 0건 |
| D6 | 02:28 KST | saga 하네스: 단계 서비스에 자연 키 없는 4단계 NOTIFY(카운터 증가)를 추가. 관측 지표 `T_conv`의 시계는 같은 VM(runner 컨테이너)의 `time.time()`. 부하는 100 saga/s × 12s(run당 1,200건), 주입은 부하 시작 4s 뒤. Kafka consumer `session.timeout.ms=6000`, `heartbeat.interval.ms=2000`. (a)의 Idempotency-Key 테이블이 inbox 역할 | 등록한 3개 단계(예약, capture, ledger)는 모두 자연 키라 inbox 유무가 결과에 미반영. 200/s는 Python 서비스 프로세스 포화 위험이 있어 smoke에서 확인한 100/s로 하향. consumer 기본 `session.timeout.ms` 45s는 수렴 시간을 broker 설정이 결정 | S1~S6 판정 기준 불변. 중복 효과 지표가 NOTIFY에 대해서만 패턴을 가름 |
| D7 | 02:28 KST | 한 saga 지점 X1은 패턴마다 소유 role이 다름: (a)(b)(d) 오케스트레이터, (c) order 서비스의 relay. X4: (a)(b)(d) 오케스트레이터, (c) payment 서비스 | choreography에는 오케스트레이터 부재 | 0건 |
| D8 | 2026-12-10 02:32 KST | 간섭 측정의 보호 흐름: `buyer-checkout.js` 대신 `load-tests/interference/checkout-session.js`(카트 담기 2회, checkout, 취소). 지표는 세션 지연 p50/p95/p99와 checkout POST 지연 | smoke에서 `buyer-checkout.js`가 buyer당 두 번째 세션부터 409(미결제 checkout slot 규칙)라 반복 측정 불가. 세션 끝 취소가 slot을 반환하고 예약·보상 경로를 같이 지남 | 판정 기준 불변(보호 흐름의 p95 상승) |

## 결과

아래 결합 계측 수치는 `scripts/coupling-audit.py`의 출력이며 원자료는 저장소 밖 `/tmp`.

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

- K0의 `λ_c`, `W_c`는 위치 서비스 호출이 동기일 때의 값. 분리해도 동기 호출의 스레드 점유가 남는다는 점이 EXP-108에서 측정된 사실이고 `LocationCellGuard`(EXP-160)가 그 완화 장치
- K6은 기본 구성에서 성립하지만 같은 증상을 modular monolith 안의 기존 레버가 없애므로 ADR-0160 결정 5에 따라 분리 근거 아님

### C3 자원 프로필 m3.3과 간섭 측정 결과 (K3)

- 간섭 측정: 3 구성 × 팔 6개 × rep 3 = 18 run 계획, 18 run 실행, 세션 0건으로 무효인 run 7개(아래 표에 표시), 유효 run 11개
- 호스트 오염 run 0개(시작 VM load1 0.46~3.98, host load1 2.1~6.6, 게이트 VM 4, host 12)
- 무효 run 7개의 원인은 k6 stdout을 저장하지 않아 확인 못 함(같은 스택의 5 s 재현 run은 세션 14/14 정상), `run.py`가 이후 무효 run의 k6 꼬리를 결과에 기록하도록 수정

| 팔 | 구성 | 유효 run | checkout 세션 p95 ms(run별) | 오류 | 검색 p95 ms | 검색 오류율 |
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
| 무보호 A0x→A1x | 1 | 21.91 | +1,520.3 | 성립(n=1, 오류+drop 69.5%p 증가) |

- m2.2 규칙은 쌍 n=3 중앙값이지만 유효 쌍은 권장 구성 2, 기본 1, 무보호 1(방향 일관, 판정 후보 K3가 C1에서 먼저 탈락하므로 결정 불변, n 부족은 한계에 기록)
- 해석: 검색 30 rps는 checkout을 느리게 함(무보호 21.9배). 기존 레버 둘(load shedding, catalog cache)이 각각 그 증상을 제거하므로 분리 근거 아님
- DB 자원 편중(`docker stats` 시점 값): A1 postgres CPU 502~936%, A2 3.3~8.2%, A0 3.3~7.6%. 검색 cache off의 DB 코어 사용 5~9개, cache on은 0.1개 미만
- m3.3(JVM 표본, 사전 등록 정의): catalog 점유 A1 10.5~15.9%, 검색 요청 점유 82~100% → `ρ_c` 0.13~0.19로 기준 3 미달. DB CPU 편중은 사전 등록 m3.3 정의 밖이므로 판정 입력 0건
- K1, K2, K4, K5, K6의 m3.3은 `checkout-only` 흐름에 해당 경로가 없어 미측정이므로 C3 불인정

### C4 보상과 멱등 계약 m4.1 (수동 점검)

- 경계를 넘는 쓰기 호출 지점마다 (i) 멱등 키 (ii) 보상 또는 전진 복구 소유자 (iii) UNKNOWN 재확인을 확인
- K1의 (iii)은 in-process 호출이라 미해당. 분리 시 신규 항목이므로 충족으로 세지 않고 "분리 시 신규"로 표시

| 후보 | 호출 지점 | (i) 멱등 키 | (ii) 소유자 | (iii) UNKNOWN | m4.1 |
|---|---|---|---|---|---|
| K0 | `LocationClient` 7개 연산 | `idempotencyKey`, `reservationId`, `restockKey` | `ReservationWorkflowProcessor`(`:92` RETRYABLE_UNKNOWN, `:33` CLAIM_RESULT_UNKNOWN) | 재시도와 NEEDS_REVIEW(`LocationRestockServiceImpl:185`) | 7/7 |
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

### saga 패턴 비교 결과 (행렬 미실행, smoke 2 run)

- 계획 123 run(패턴 4 × 지점 × n=3) 중 실행한 행렬 run 0개. 측정 잠금(`measure-lock.sh`)을 호스트의 다른 측정이 05:48 KST까지 점유해 획득 실패
- 보존된 원자료: smoke 2 run(n=1, 판정 규칙의 n=3 미달). 이전 세션이 보고한 (b)(c)(d) X1과 X6 smoke는 원자료가 보존되지 않아 `local-only(에이전트 보고)`로만 표기
- 우선순위 부분집합(base, X1, X3, X6, X8 × (a)~(d) × n=3, 54 run)을 `/tmp` 구동 스크립트로 잠금 대기열에 올려 둠. 결과가 나오면 같은 PR에 추가 push(이 문서의 표만 교체)

| 패턴 | 지점 | n | stuck | 불일치 | 중복 효과 saga | `T_conv` p50 s | statement/saga | msg/saga | bytes/saga | 출처 |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|
| (a) | X1 | 1 | 0 | 0 | 0 | 5.03 | 30.2 | 0 | 0 | 보존 smoke `001-a-X1-1` |
| (d) | X1 | 1 | 0 | 0 | 0 | 6.21 | 40.9 | 6.78 | 417.6 | 보존 smoke `002-d-X1-1` |
| (b)(c)(d) | X1 | 1 | - | - | - | 6.2~8.8 | - | - | - | local-only(에이전트 보고) |
| (b)(c) | X6 | 1 | - | - | 142~143 | - | - | - | - | local-only(에이전트 보고) |
| (d) | X6 | 1 | - | - | 0 | - | - | - | - | local-only(에이전트 보고) |

- statement 비 (d)/(a) = 40.9/30.2 = 1.36. 이 값은 X1 run의 값이며 평시 base 측정이 아님
- 중복 효과 142~143건은 자연 키 없는 NOTIFY 단계의 카운터 증가(D6). (b)(c)는 소비자 중복 방어가 없어 2회 전달이 그대로 효과가 되고 (d)의 inbox가 차단한 값으로 보고

### 가설 판정

| 가설 | 관측 | 판정 |
|---|---|---|
| S1 (a) 전 지점 중복, stuck, 불일치 0, `T_conv` p95 ≤ 9.5 s | X1 1 run만 0, 0, 0, 5.03 s | 미측정(n=1, 나머지 지점 0 run) |
| S2 (b) X1 stuck, `T_conv` p50 ≥ 10 s | 보고값 6.2~8.8 s(원자료 미보존) | 미측정(원자료 없음) |
| S3 (c) X7 불일치 1건 이상 | X7 0 run | 미측정(범위 밖 결정) |
| S4 (d) 전 지점 0건, statement 1.4배 이상 | X1 1 run에서 1.36배, 0건 | 미측정(X1 외 지점 0 run) |
| S5 평시 지연 (a) ≤ 0.5배 | base 0 run | 미측정 |
| S6 X8 (a) 영향 0, 나머지 복구 뒤 수렴 | X8 0 run | 미측정 |

- 위 6개는 사전 등록 반증 기준의 측정이 0건 또는 n=1이므로 지지 판정 0건, 반증 판정 0건

### 패턴 변경 판정 규칙 적용

| 규칙 | 적용 | 결과 |
|---|---|---|
| 1 (a)에서 중복, stuck, 불일치 > 0이고 대안은 0 | X1 (a)는 0건. 나머지 지점 0 run | 성립 근거 0건 |
| 2 대안이 `T_conv` p95를 50% 이상 줄이면서 0건 | X1에서 (d) 6.21 s는 (a) 5.03 s보다 느림 | 성립 0건(n=1) |
| 3 소비자 fanout 3개 이상으로 `K=λ×fanout`이 DB polling 비용 초과 | 코드의 Kafka 사용: topic 1개(`atlas.order-inventory.events`, `application.yml:459`), `@KafkaListener` 0개, producer 1개 | fanout 1이라 불성립. `K = λ × 1` |

- 판정: 기본값 (a) 유지. 규칙 1과 2는 측정 범위가 좁아 변경 근거 0건은 약한 증거
- SPOF 분석(코드와 기존 EXP로 읽은 값, 이 연구의 측정 아님)

| 장애 | (a) DB 오케스트레이션 | (b)(c)(d) Kafka 기반 |
|---|---|---|
| Kafka broker | 영향 0(saga 경로에 broker 없음, relay는 opt-in. EXP-155 pause 20 s 후 DB event 2,000 / distinct 2,000 / lost 0) | 진행 중단. (d)는 outbox 행이 남아 복구 뒤 재개, (b)는 commit과 produce 사이 유실을 sweeper가 재전송, (c)는 서비스별 relay 의존 |
| Redis | saga 영향 0. admission gate는 `fail-open` 명시 때만 통과(ADR-0066), catalog cache는 miss fallback, load shedding global budget은 정책 명시(ADR-0159) | 동일 |
| 오케스트레이터 DB | 전체 중단(X9 0 run) | 오케스트레이터 중단, (c)는 서비스별 DB라 일부 단계는 계속 |
| 상시 구성 요소 수 | 오케스트레이터 worker 1 | broker, relay, sweeper, 오케스트레이터 + (d)는 양쪽 outbox relay |

### 미실행 항목과 재개

- saga 행렬: 실행 0/123 (우선순위 부분집합 54 run 대기). 재개 명령은 `SAGA_RESULTS=$HOME/.cache/atlas-saga-patterns/results python3 load-tests/saga-patterns/run.py run --reps 3 --seed 183 --rate 100 --duration 12 --crash-at 4 --scenarios base,X1,X3,X6,X8 --budget-min 22 --evidence`(측정 잠금 안에서)
- 재개 조건: 측정 잠금 획득. 재개하면 이 절과 ADR-0163의 saga 표만 갱신
- GUI: 아래 "GUI 증거" 절. saga 수렴 패널은 행렬 결과가 없어 N/A
- 간섭 측정 무효 run 7개(세션 0건)의 원인 미확인, `run.py`에 진단 기록 추가

## GUI 증거

실제 Grafana 패널(공식 grafana-image-renderer, 1600x720), 간섭 측정 rep 1의 checkout 서버 측 p95(15 s rate). 데이터 출처는 같은 run의 Prometheus이며 시간 범위는 run 시작과 종료 epoch ms로 고정. 창 가장자리에 최대 약 20 s의 빈 구간이 있음(k6 setup과 앱 지표 첫 표본 차이).

| 팔 | 구간(KST, 2026-12-10) | 파일 | sha256 |
|---|---|---|---|
| A1x 무보호 + 검색 30 rps | 03:14:15~03:15:56 | [A1x](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-interference-rep1-a1x-checkout-p95.png) | `b16c2a9407843d92c702cc9e861934794a9c291e53671d40c825635754c28047` |
| A0c 권장 구성 기준선 | 03:18:45~03:19:54 | [A0c](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-interference-rep1-a0c-checkout-p95.png) | `8ec217aa02d22c77f556bfc078c055d746859f1d9452b60fe99b6bc0e7a16acc` |
| A2 권장 구성 + 검색 30 rps | 03:19:54~03:21:35 | [A2](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1238/exp183-interference-rep1-a2-checkout-p95.png) | `bbbe3f8ccfc8361238bbd1065db06fc6c1c253733b8b7de76b500c92836e87db` |

- A1x: checkout POST p95가 1.3 s까지 상승, A2: 36 ms 이하. 표의 세션 p95(1,593 ms 대 69.7 ms)는 k6 측 값이며 이 패널은 서버 측 POST 값이라 수치가 다름
- 제외한 패널: 검색 p95 패널은 req/s를 같은 축에 섞어 그려 단위가 틀려 게시 제외(dashboard는 분리해 수정, 스택이 내려가 재렌더링 0회). A0, A0x는 run 앞쪽 빈 구간이 길어 제외. A1(default)의 rep 1은 세션 0건 무효 run이라 제외
- saga 수렴 패널과 Jaeger trace: 행렬과 위치 장애 e2e 실행 0회라 N/A

