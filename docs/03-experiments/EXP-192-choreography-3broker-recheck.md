# EXP-192: choreography 3 broker 재측정

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `saga 100/s 12 s, burst 300/s 60 s`, VU `서비스 컨테이너 role당 2 instance, consumer thread 6`, S/P `S2/P2`
- 상태: ✓ 결정(가정): 단계 1의 20 run, GUI 증거 창의 9 run, C1 재판정, clean 창 재측정 32 run(#1255), 교정 환경 재실행 18 run(#1255), 같은 ρ 비교와 (c2) 변형 61 run(#1259)으로 ADR-0163 결정 4 유지(#1255 재실행에서 올린 (c)의 개정 후보 상향은 #1259에서 같은 ρ 비교로 철회, 근거는 "#1259 재실행 결과" 절). 재측정 후 실행 0건 셀은 `범위 밖 결정(재측정 후)` 표에 재검토 조건 기록
- 날짜: 2026-12-11
- 관련:
  - [#1253](https://github.com/Neo1228/ATLAS/issues/1253), 상위 [#1249](https://github.com/Neo1228/ATLAS/issues/1249)
  - [ADR-0160](../02-decisions/adr/ADR-0160-capacity-model-and-saga-boundaries.md), [ADR-0163](../02-decisions/adr/ADR-0163-service-split-scoring-and-saga-pattern.md), [ADR-0170](../02-decisions/adr/ADR-0170-saga-pattern-recheck-3broker.md)
  - [EXP-183](EXP-183-saga-pattern-and-service-split-study.md), [EXP-186](EXP-186-saga-crash-point-enumeration.md)
  - [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [ADR-0143](../02-decisions/adr/ADR-0143-kafka-ha-and-buffer.md)

## 문제

- ADR-0163은 saga를 (a) DB 오케스트레이션으로 유지했고 그 근거인 EXP-183은 broker 1대(replication factor 1, partition 3)와 한 컨테이너 안의 서비스 process 위에서 측정
- 3 broker(replication factor 3, min.insync.replicas 2, partition 12)와 서비스별 컨테이너·PostgreSQL, 같은 consumer group의 instance 2개에서 같은 결론이 유지되는지 측정 이력 0건
- 가설(#1253): partition key를 orderId로 고정하면 순서 역전이 사라지고 (c) choreography의 stuck·중복이 (a) 수준으로 내려감
- 질문 1: (a), (c), (d)가 분산 구성에서 stuck 0, 중복 효과 0, `T_conv` p95 (a) 대비 +50% 이내를 만족하는가
- 질문 2: C1(데이터 소유권 분리, 분리 시 transaction 공유 0건)이 saga 세 서비스(reservation, payment, ledger)에서 성립하는가
- 부정 결과(도입 ✗)도 정상 결과로 기록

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
| [Schroeder 외, "Open Versus Closed", NSDI 2006](https://www.usenix.org/legacy/event/nsdi06/tech/full_papers/schroeder/schroeder.pdf) | 학술(USENIX NSDI) | "for a fixed load, the mean response time for an open system model can exceed that for a closed system model by an order of magnitude or more" | 동료 심사 논문, burst 셀의 open 도착 모델 선택 근거 |
| [Brendan Gregg, Active Benchmarking](https://www.brendangregg.com/activebenchmarking.html) | 사설(성능 분석 분야 저명 엔지니어) | "analyze the performance of all components involved using other tools, to identify the true limiter of the benchmark." | 벤치마크 중 실제 한계 요인 식별 기준, 포화 셀(ρ > 1)의 해석에 적용 |
| [Elastic, Seven tips for better Elasticsearch benchmarks](https://www.elastic.co/blog/seven-tips-for-better-elasticsearch-benchmarks) | 공식(벤더 블로그) | "you need to repeat the same experiment multiple times and conduct a statistical significance test." | 반복과 유의성 검정 요구, 조건당 n 판단에 적용 |

- 열람 방법: `fetch-doc.py`로 본문을 열어 위 문장을 확인(2026-12-13). Garcia-Molina, Salem 1987은 초록만 확인해 본문 인용 0건
- 한계: 출처 문장은 패턴의 일반 정의이며 ATLAS 수치의 근거가 아님. 수치 판정은 이 문서의 사전 등록 규칙이 유지

## 범위 밖

- 운영 SLO 주장, 다중 host 측정, 병합 전 운영 용량 산정
- ATLAS 운영 코드의 saga 이전: 이 실험은 합성 단계 서비스(Python, EXP-183 하네스)이며 서비스 프로세스가 JVM이 아님
- 이 시나리오 밖의 도메인 이벤트 추가, Temporal·Camunda 등 새 플랫폼
- PayPal Sandbox를 쓰는 실제 스택 e2e의 transaction 모양 재수집(자격 증명과 외부 호출이 필요). C1 m1.2는 EXP-183 수집값과 이후 변경 이력 비교로 대체하고 한계에 기록

## EXP-183이 측정한 것과 하지 않은 것

| 항목 | EXP-183 (#1234, #1245) | 이 실험(EXP-192) |
|---|---|---|
| broker | 1대, replication factor 1, partition 3 | 3대, replication factor 3, min.insync.replicas 2, partition 12([`compose.kafka.yaml`](../../load-tests/event-platform/compose.kafka.yaml)) |
| 서비스 배치 | 한 runner 컨테이너 안의 process 5개 | 컨테이너 9개(orchestrator, location, payment, ledger, notify 각 2 instance 중 role별 컨테이너) |
| PostgreSQL | 인스턴스 2개(오케스트레이터, 단계 서비스 4 database 공유) | 인스턴스 5개(orch, loc, pay, led, ntf) |
| consumer instance | role당 1 process, consumer thread 3 | role당 2 컨테이너, 컨테이너당 consumer thread 3(`CONSUMERS` 기본값), role당 member 6(같은 consumer group) |
| partition key | saga id(orderId) 고정, 변형 0건 | orderId 고정(기본)과 메시지마다 임의 key(대조군 `c0`, `d0`) |
| 부하 | 100 saga/s 12 s | 100 saga/s 12 s와 burst 300 saga/s 60 s |
| 주입 | X1~X10(process kill, `docker pause`) | X3, X6, X7, X9와 추가 3개(X7r 모든 메시지 지연 재전달, X8b broker 1대 SIGKILL, X11 rebalance 중 consumer kill) |
| outbox relay | 서비스당 1 process | 서비스당 2 instance, `FOR UPDATE SKIP LOCKED`로 batch 분할 |
| C1 | `coupling-audit.py` fk, trace, cadence(V1~V40, origin/main 2026-12-10) | 같은 도구 재실행(아래 방법) |
| 하지 않은 것 | 다중 broker, replication, 다중 consumer instance, rebalance, broker 1대 장애, 서비스별 컨테이너 | 운영 JVM 서비스(범위 밖), PayPal Sandbox 재수집 |

- EXP-183의 (c) X7 불일치 0, (d) 구 구현 X3 stuck 5, (a) 구 구현 X9 중복 5/12 run은 모두 단일 broker·단일 process 위 값
- 현재 기준 구현은 (a)=`a2`(Idempotency-Key 선점), (d)=`d2`(inbox 삽입을 효과와 같은 transaction 끝으로 이동). 이 실험의 (a), (d)는 그 구현

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S2/P2: 합성 단계 서비스, 실제 Kafka 3 broker와 PostgreSQL 18.6 5개 |
| rate | peak 100 saga/s 12 s(1,200 saga), burst 300 saga/s 60 s(18,000 saga). #1249 가정: peak 100/s, burst 300/s 60 s, 주문당 단계 3개(재고 예약, 결제 capture, 원장 기록) + notify |
| VU/thread | orchestrator worker 8(패턴 a), role당 consumer thread 6(2 컨테이너 × 3), 부하 생성기 1 |
| duration | run당 부하 12 s(burst 60 s) + 수렴 대기 최대 120 s(burst 180 s) |
| dataset | saga는 run마다 reset, 거절률 5%(`md5(saga) % 100 < 5`로 결정적) |
| 공식 | `T_conv = terminal_ts − 주입 시각`, `K = λ × fanout`(ADR-0160) |
| 판정 | 아래 "판정 규칙" |
| 한계 | 단일 노트북, 합성 서비스, 호스트를 다른 에이전트와 공유(load1을 공변량으로 기록) |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md), #1249 |

## 구성

- 서비스: `svc-orch`(패턴 a·d는 오케스트레이터, 패턴 c는 order 서비스, 부하 생성기 포함), `svc-location-{1,2}`, `svc-payment-{1,2}`, `svc-ledger-{1,2}`, `svc-notify-{1,2}`
- database: `pg-orch`, `pg-loc`, `pg-pay`, `pg-led`, `pg-ntf`. 서비스는 자기 database만 쓰고 서비스 사이 FK·transaction 공유 0건
- 패턴 (a)의 HTTP 호출 대상은 instance 1 한 곳(instance 2 유휴). (a)에는 broker가 없으므로 X8b, X11은 `미해당`으로 표시
- 주입 무장은 instance 1 한 곳. X11은 payment 두 instance를 차례로 kill해 consumer group이 한 번 더 rebalance 되는 동안 나머지 instance가 죽는 모양
- Kafka UI, kafka-exporter는 `compose.kafka.yaml`, Grafana, Image Renderer, Prometheus, Jaeger는 `evidence` profile
- 하네스 변경은 `saga.py`의 환경 변수 추가(기본값은 EXP-183과 같음), outbox relay claim의 `FOR UPDATE SKIP LOCKED`, `STALE_ALL`, consumer offset commit 실패(`UNKNOWN_MEMBER_ID` 등) 무시. 단일 instance 동작은 EXP-183과 동일

## 사전 등록

### 시나리오와 run 수

패턴: `a` DB 오케스트레이션, `c` choreography(partition key=orderId), `d` outbox+inbox(orderId), `c0`·`d0` 같은 패턴에서 key를 메시지마다 임의 값으로 둔 대조군. 모든 셀 n=3, 순서 무작위(seed 192), 한 run당 reset

| 단계 | 셀 | run 수 |
|---|---|---:|
| 1 (필수, #1253 범위) | (a) base, burst, X3, X9 / (c)(d) base, burst, X3, X7, X9, X8b, X11 | (4 + 7 + 7) × 3 = 54 |
| 2 (key 가설 대조) | (c)(d) X6, X7r / (c0)(d0) base, X7, X7r | (2 + 2 + 3 + 3) × 3 = 30 |
| 합 | 28 셀 | 84 |

- 단계 2를 시간 예산 안에 끝내지 못하면 남은 셀은 범위 밖 결정(이유, 재검토 조건)으로 기록하고 단계 1 판정만 산출
- 호스트 부하 공변량: run 시작 직전 VM load1과 호스트 load1을 run별로 기록. 호스트 load1 12 이상 또는 VM load1 4 이상으로 시작한 run은 오염 표시이며 가능하면 재실행(결과 표에 오염 run 수를 별도 표기)
- 측정은 `measure-lock.sh` 보유 구간에서만, 한 구간 40분 이하

### 주입

| ID | 주입 |
|---|---|
| base | 주입 0건 |
| burst | 300 saga/s 60 s, 주입 0건 |
| X3 | payment가 provider capture commit 뒤 로컬 기록 전 SIGKILL, 2 s 뒤 재시작(instance 1) |
| X6 | 모든 메시지 2회 전달 |
| X7 | 각 saga 첫 메시지를 3 s 뒤 한 번 더 전달(EXP-183과 같음) |
| X7r | 모든 메시지를 [0, 1.5) s 무작위 지연으로 한 번 더 전달(진행 중 saga에 이전 단계 메시지가 뒤늦게 도착) |
| X9 | 오케스트레이터 PostgreSQL `docker pause` 10 s |
| X8b | broker 1대(kafka-1) SIGKILL 20 s 뒤 재기동 |
| X11 | payment instance 1 kill, 3 s 뒤 재시작, 0.5 s 뒤 instance 2 kill(rebalance 중), 4 s 뒤 재시작 |

주입 시각은 부하 시작 4 s 뒤(EXP-183과 같음)

### 지표

- stuck: 수렴 대기 만료 뒤에도 `COMPLETED`·`COMPENSATED`가 아닌 saga 수(부하 생성 건수 대비 생성되지 않은 saga 포함)
- 중복 효과: `effect_log`에서 같은 (saga, 종류)가 2회 이상인 saga 수와 초과 건수(EXP-183 `analyze`와 같은 정의)
- 불일치: 종료 상태가 기대(거절 → `COMPENSATED`)와 다르거나 효과 개수가 불변식과 다른 saga 수
- 보상 결과: `COMPENSATED` saga 수와 그 중 순 효과가 0이 아닌 saga 수(`comp_bad`), 재고 누수 `stock_leak = (초기 재고 − 최종 재고) − COMPLETED 수`
- `T_conv`: 주입 시각 이후 비종료였던 saga의 `terminal_ts − 주입 시각` p50, p95. X6, X7, X7r, base, burst는 주입 시각이 없어 `T_conv` 대신 saga 지연(생성 → 종료) p50, p95

### 가설과 예측

| ID | 가설 | 반증 조건 | 예측 |
|---|---|---|---|
| H1 | (c) key=orderId는 X7과 X7r에서 불일치 0, stuck 0 | 한 run이라도 불일치 또는 stuck | 성립 예상. EXP-183 X7 불일치 0, reserve, capture, ledger가 자연 키라 지연 재전달이 새 효과 0건 |
| H2 | (c) key=orderId는 모든 주입에서 중복 효과 0 | 중복 효과 saga 1건 이상 | 반증 예상. notify는 자연 키가 없고 (c)에 inbox가 없어 X3, X8b, X11의 재전달이 notify를 중복(EXP-183 X6 (c) 1,140건과 같은 기제) |
| H3 | key 효과: (c0)의 X7r 불일치와 중복 건수가 (c)보다 큼 | (c0)와 (c)의 X7r 불일치와 중복 동일 | 차이 0 예상. 자연 키 단계는 partition 순서 비의존 |
| H4 | (d)는 모든 주입에서 stuck 0, 중복 0, 불일치 0 | 위반 | 성립. d2의 inbox가 notify 중복을 막고, X3 stuck은 EXP-183 d2에서 0 |
| H5 | (a)는 모든 주입에서 stuck 0, 중복 0, 불일치 0 | 위반 | 성립(a2) |
| H6 | (c), (d)의 `T_conv` p95(또는 saga 지연 p95)가 (a) 대비 +50% 이내 | (a)의 1.5배 초과 | 반증 예상. EXP-183에서 평시 지연 p95 (a) 0.117 s 대 (c) 2.144 s, (d) 1.809 s이고 broker 왕복과 commit이 3 broker에서 늘어남 |
| H7 | burst 300/s 60 s에서 (c), (d)는 stuck 0이고 saga 지연 p95가 수렴 대기 안에 끝남 | stuck 1건 이상 | 예측 불가. 서비스 process가 Python이라 포화 가능성(EXP-183 D6에서 200/s를 포화 위험으로 하향). 포화 시 하네스 한계로 기록하되 판정은 `✗` |
| H8 | C1: saga 서비스 3개 모두 cross-boundary FK 0, 공유 transaction 모양 0 | 하나라도 0 초과 | 불성립 예상(payment FK 2, 모양 6, settlement FK 6, 모양 4가 EXP-183 값). reservation(inventory-location)은 성립 |

### 판정 규칙 (측정 전 고정)

1. 패턴 P는 단계 1의 모든 셀에서 stuck 0, 불일치 0, `comp_bad` 0, `stock_leak` 0, 중복 효과 0이고 saga 지연·`T_conv` p95가 같은 셀 (a)의 1.5배 이내일 때만 `✓`. 한 셀이라도 어긋나면 `✗`이며 어긋난 셀을 표에 기록
2. 여기서 (a)의 해당 셀 값은 run별 p95 최대. (a)에 같은 주입이 없는 셀(X7, X8b, X11)은 `미해당`이므로 (c)(d)의 `T_conv`를 base의 (a) saga 지연 p95와 비교하지 않고 stuck, 불일치, 중복 0만 판정
3. ADR-0163 결정 4(패턴 (a) 유지)를 바꾸는 조건(EXP-183 판정 규칙과 같음): (가) (a)가 어느 주입에서 중복, stuck, 불일치 > 0이고 같은 주입에서 대안은 0, (나) 대안의 `T_conv` p95가 (a)보다 50% 이상 짧고 위반 0, (다) 한 경계의 consumer fanout 3개 이상. 하나도 성립하지 않으면 (a) 유지, 재검토 트리거 수치만 갱신
4. C1은 saga 세 서비스 각각 m1.1(cross FK) 0, m1.2(공유 transaction 모양) 0이 모두 성립해야 `성립`. 하나라도 어긋나면 `불성립`이고 서비스별 DB 분리는 분산 transaction 요구로 판정
5. 단계 1 셀 중 호스트 오염 run이 있으면 오염 run 제외 판정을 표에 병기

### 방법

- 구동: `load-tests/event-platform/d-choreography-recheck/run.py up`, `run.py run --patterns a,c,d --seed 192 --reps 3`, `run.py summary`. 결과 JSON은 저장소 밖(`~/.cache/atlas-ev-d192`)
- C1: PostgreSQL 18.6 컨테이너에 `atlas-application` Flyway migration을 번호순 적용한 뒤 `python3 scripts/coupling-audit.py fk --container <컨테이너>`, `cadence`, `tx-static`, `sql`
- 사전 등록 이전의 하네스 확인 run(base 1건씩, 판정 입력 0건)에서 (c) base의 중복 효과 215~1,064건과 (d) base의 stuck 1,186건이 관찰되어 consumer offset commit 실패 처리, fetch 대기·session timeout 설정, outbox relay claim을 차례로 수정. 수정별 효과 분리 0건(한 번에 하나씩 재측정하지 않음)이며 이 run의 값은 표에서 제외

## 관측 계획과 GUI 증거

| 질문 | 도구 | 화면 |
|---|---|---|
| X7r에서 순서 역전이 어디서 생기고 어떻게 무시되는가 | Jaeger | 한 saga의 단계 span과 늦게 도착한 재전달 span |
| 보상 경로(capture 거절 → release)가 완결되는가 | Jaeger | `COMPENSATED` saga trace |
| partition key별 분포, consumer group lag | Kafka UI | topic partition 분포, consumer group lag |
| X8b와 X11 동안 saga 진행 | Grafana(공식 Image Renderer) | in-flight saga 시계열, 패턴별 stuck과 중복 막대 |

원자료와 큰 산출물은 저장소에 올리지 않고 요약, sha256, 재생성 명령만 남긴다

## 결과

- 사전 등록 커밋(`61b0cc6c`) 이후 측정. 환경: macOS arm64 호스트의 Colima VM(CPU 10, 메모리 12.6 GiB), Kafka `apache/kafka:3.9.1` 3 broker, PostgreSQL 18.6 5개, 서비스 컨테이너 9개
- 실행 명령: `run.py up`, `run.py run --patterns a,c,d --scenarios base,X3,X7,X9,X8b,X11 --reps 3 --seed 192`(`--budget-min` 구간 단위로 재개). 결과 JSON은 저장소 밖(`~/.cache/atlas-ev-d192/results`)
- 호스트가 다른 에이전트·프로젝트(aiops 컨테이너 등)와 공유라 **모든 run이 사전 등록 게이트(시작 VM load1 4 미만, host load1 12 미만)를 넘어 시작**: VM load1 6.4~29.5, host load1 16.9~41.0, 게이트 초과 run의 재실행 시도는 측정 잠금 대기 1시간 45분 이상(앞 순번 에이전트가 연속 보유)에도 깨끗한 창을 얻지 못한 채 종료, 20 run 모두 오염이라 판정 규칙 5의 "오염 제외 판정"은 같은 집합이며 지연과 `T_conv` 절대값은 EXP-183(평시 (a) p95 0.117 s)보다 두 자릿수 크고 맥락용. **결론은 건수와 불변식으로만 냄**
- 폐기: 잠금 보유자가 바뀐 구간(11:08~11:12, 보유자 판정이 `c-m1`로 넘어간 시점과 겹침)의 3 run(021 (c) base, 022 (d) X9, 023 (c) base)은 규칙에 따라 폐기하고 `results-discarded`로 이동, 대체 run 0건. 사전 등록 전 하네스 확인 run(base 각 1건)은 표에서 제외

### 셀별 집계 (유효 20 run)

| 패턴 | 시나리오 | run(오염) | stuck | 불일치 | 중복 효과 saga | 초과 효과 합 | 보상 saga(불량) | 재고 누수 | T_conv p50 중앙값 | T_conv p95 최대 | 지연 p50 / p95 중앙값 | load1 시작(VM/host) 최대 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| (a) | base | 3(3) | 0/0/0 | 0/0/0 | 0/0/0 | 0 | 54(0)/66(0)/68(0) | 0/0/0 | - | - | 10.330 / 15.022 | 21.13/31.8 |
| (d) | base | 1(1) | 0 | 0 | 0 | 0 | 70(0) | 0 | - | - | 30.171 / 33.010 | 18.05/29.6 |
| (a) | X3 | 2(2) | 0/0 | 0/0 | 0/0 | 0 | 64(0)/58(0) | 0/0 | 6.27 | 10.36 | 7.579 / 10.503 | 17.03/25.4 |
| (c) | X3 | 2(2) | 0/0 | 0/0 | 0/0 | 0 | 76(0)/66(0) | 0/0 | 11.05 | 40.84 | 30.039 / 40.873 | 15.08/23.3 |
| (d) | X3 | 1(1) | 520 | 0 | 0 | 0 | 49(0) | 519 | 111.17 | 125.46 | 122.363 / 131.436 | 26.33/30.3 |
| (c) | X7 | 2(2) | 0/0 | 0/0 | 0/0 | 0 | 52(0)/45(0) | 0/0 | - | - | 38.396 / 41.165 | 18.25/26.8 |
| (d) | X7 | 1(1) | 0 | 0 | 0 | 0 | 58(0) | 0 | - | - | 50.920 / 55.060 | 29.50/41.0 |
| (a) | X9 | 1(1) | 0 | 0 | 0 | 0 | 30(0) | 0 | 10.39 | 10.58 | 0.409 / 10.625 | 14.14/23.9 |
| (c) | X9 | 1(1) | 0 | 0 | 0 | 0 | 21(0) | 0 | 14.50 | 21.15 | 17.185 / 21.463 | 12.50/23.7 |
| (d) | X9 | 1(1) | 0 | 0 | 0 | 0 | 26(0) | 0 | 22.22 | 26.59 | 24.360 / 27.848 | 15.03/23.6 |
| (c) | X8b | 1(1) | 0 | 0 | 0 | 0 | 67(0) | 0 | 45.62 | 65.92 | 50.462 / 64.517 | 15.75/28.0 |
| (d) | X8b | 2(2) | 0/0 | 0/0 | 0/0 | 0 | 43(0)/66(0) | 0/0 | 45.49 | 73.27 | 53.227 / 59.553 | 21.14/30.8 |
| (c) | X11 | 2(2) | 0/0 | 0/0 | 0/0 | 0 | 52(0)/52(0) | 0/0 | 15.24 | 49.69 | 36.152 / 49.936 | 24.73/38.9 |

- `run(오염)`: 오염 표기 run 수. 20 run 모두 오염
- 셀당 n: 목표 3 대비 (a) base 3, X3 2, X9 1 / (c) X3 2, X7 2, X9 1, X8b 1, X11 2 / (d) base 1, X3 1, X7 1, X9 1, X8b 2. 사전 등록 단계 1(54 run) 대비 20 run(37%)만 실행

### run별 값

| run | 패턴 | 시나리오 | 시작 | VM load1 시작 | host load1 시작 | stuck | 불일치 | 중복 효과 | 보상 saga(불량) | 재고 누수 | T_conv p95 s | 지연 p95 s |
|---|---|---|---|---:|---:|---:|---:|---:|---|---:|---:|---:|
| 001-c-X11-3 | (c) | X11 | 10:08:05 | 13.9 | 38.9 | 0 | 0 | 0 | 52(0) | 0 | 49.7 | 50.8 |
| 002-a-base-2 | (a) | base | 10:09:54 | 21.1 | 31.8 | 0 | 0 | 0 | 54(0) | 0 | - | 18.4 |
| 003-c-X8b-2 | (c) | X8b | 10:11:14 | 15.8 | 28.0 | 0 | 0 | 0 | 67(0) | 0 | 65.9 | 64.5 |
| 004-a-base-1 | (a) | base | 10:13:39 | 21.1 | 26.7 | 0 | 0 | 0 | 66(0) | 0 | - | 9.9 |
| 005-c-X11-1 | (c) | X11 | 10:14:54 | 24.7 | 24.7 | 0 | 0 | 0 | 52(0) | 0 | 47.7 | 49.1 |
| 006-c-X7-2 | (c) | X7 | 10:16:41 | 18.2 | 26.8 | 0 | 0 | 0 | 52(0) | 0 | - | 22.9 |
| 007-d-X3-2 | (d) | X3 | 10:18:12 | 26.3 | 30.3 | 520 | 0 | 0 | 49(0) | 519 | 125.5 | 131.4 |
| 008-d-X7-1 | (d) | X7 | 10:21:29 | 29.5 | 41.0 | 0 | 0 | 0 | 58(0) | 0 | - | 55.1 |
| 009-d-base-2 | (d) | base | 10:23:16 | 18.1 | 29.6 | 0 | 0 | 0 | 70(0) | 0 | - | 33.0 |
| 010-a-base-3 | (a) | base | 10:24:49 | 15.5 | 23.5 | 0 | 0 | 0 | 68(0) | 0 | - | 15.0 |
| 011-a-X3-2 | (a) | X3 | 10:26:07 | 17.0 | 25.4 | 0 | 0 | 0 | 64(0) | 0 | 10.4 | 14.6 |
| 012-c-X9-1 | (c) | X9 | 10:27:23 | 12.5 | 23.7 | 0 | 0 | 0 | 21(0) | 0 | 21.1 | 21.5 |
| 013-a-X3-1 | (a) | X3 | 10:28:37 | 16.4 | 24.3 | 0 | 0 | 0 | 58(0) | 0 | 4.7 | 6.4 |
| 014-d-X8b-2 | (d) | X8b | 10:29:43 | 12.3 | 16.9 | 0 | 0 | 0 | 43(0) | 0 | 43.3 | 43.4 |
| 015-c-X3-2 | (c) | X3 | 10:32:00 | 15.1 | 23.3 | 0 | 0 | 0 | 76(0) | 0 | 40.8 | 42.3 |
| 016-d-X8b-3 | (d) | X8b | 10:33:46 | 21.1 | 30.8 | 0 | 0 | 0 | 66(0) | 0 | 73.3 | 75.7 |
| 017-d-X9-1 | (d) | X9 | 10:36:15 | 15.0 | 23.6 | 0 | 0 | 0 | 26(0) | 0 | 26.6 | 27.8 |
| 018-a-X9-2 | (a) | X9 | 10:37:35 | 14.1 | 23.9 | 0 | 0 | 0 | 30(0) | 0 | 10.6 | 10.6 |
| 019-c-X3-1 | (c) | X3 | 10:38:34 | 8.5 | 17.7 | 0 | 0 | 0 | 66(0) | 0 | 39.5 | 39.4 |
| 020-c-X7-1 | (c) | X7 | 11:07:20 | 6.4 | 19.2 | 0 | 0 | 0 | 45(0) | 0 | - | 59.4 |

### 가설 판정

| ID | 판정 | 근거(건수) |
|---|---|---|
| H1 (c) key=orderId X7, X7r 불일치 0, stuck 0 | ✓ | (c) X7 2 run, X7r 1 run(`112-c-X7r-1`) 모두 stuck 0, 불일치 0 |
| H2 (c) 모든 주입에서 중복 효과 0 | ✗ | X7r(모든 메시지를 [0, 1.5) s 지연 재전달) 1 run에서 중복 효과 saga 1,144건(전부 `notify`, 완료 saga 1,196건 중). X3, X7, X9, X8b, X11 (c) 11 run(단계 1 8 + 증거 run 3)은 0. 기제는 `notify`에 자연 키가 없고 (c)에 inbox가 없어 지연 재전달된 `ev.ledgered`가 `notify`를 한 번 더 실행하는 것(Jaeger trace에서 `ledger post`, `notify` span 2개씩) |
| H3 key 효과(c0 대 c, d0 대 d) | (c) 차이 0, (d) 차이 1건(n=1) | X7r: (c) 1,144건 대 (c0) 1,140건으로 key 무관. (d) 0건 대 (d0) 6건: key를 임의로 두면 같은 saga의 메시지가 다른 partition·consumer로 가서 inbox 확인(SELECT)과 삽입 사이를 동시에 통과한 것으로 추정(분리 확인 0건, n=1이라 우연 배제 불가). base, X7의 대조군은 실행 0건 |
| H4 (d) 모든 주입에서 stuck 0, 중복 0, 불일치 0 | ✗ | X3 1 run에서 120 s 뒤 비종료 520 saga(`007-d-X3-2`, 시작 VM load1 26.3, 종료 시 40.0). 중복 0, 불일치 0. (d)의 나머지 5 run(base, X7, X9, X8b 2)은 0 |
| H5 (a) 모든 주입에서 stuck 0, 중복 0, 불일치 0 | ✓ (n<3) | (a) 6 run(base 3, X3 2, X9 1) 모두 0 |
| H6 (c), (d) `T_conv` p95 (a) 대비 +50% 이내 | ✗ | 같은 주입 쌍 비교: X3 `T_conv` p95 최대 (a) 10.4 s, (c) 40.8 s(3.9배), (d) 125.5 s(12.1배); X9 (a) 10.6 s, (c) 21.1 s(2.0배), (d) 26.6 s(2.5배). 모두 1.5배 초과. 오염 구간이지만 모든 쌍이 같은 방향이고 EXP-183(깨끗한 창)의 평시 지연 p95 (a) 0.117 s 대 (c) 2.144 s, (d) 1.809 s와 같은 순서 |
| H7 burst 300/s 60 s | 판정 입력 0건 | burst run 0건 |
| H8 C1 | ✗(불성립) | 아래 C1 절 |

- (d) X3의 stuck 520은 `drain_s`(수렴 대기 뒤 추가 120 s 동안 비종료 0 도달 시각)를 넣기 전의 run이라 영구 stuck인지 느린 수렴인지 구분 불가, 같은 조건 재실행 1건(진단 run, 표 제외)은 stuck 0, `T_conv` p95 34.2 s로 수렴, 원인 확정 불가(부하 포화(해당 run 지연 p50 122 s, 완료 saga 679/1,199)와 (d)의 X3 경로 결함의 분리 불가). 판정 규칙은 stuck 1건 이상이면 `✗`이므로 `✗`로 둠(재검토 조건은 범위 밖 결정 표)
- 보상 경로: `COMPENSATED` saga 합 1,083건(20 run, (a) 340건), 순 효과가 0이 아닌 saga(`comp_bad`) 0건, 재고 누수(`stock_leak`)는 (d) X3의 stuck run 519(stuck 520 중 예약만 반영된 saga)를 제외한 19 run에서 0건. 거절 saga(5%)의 capture 거절 → 재고 복원 경로와 "승인 후 서비스 kill 시 보상 완결"(X3, X11)이 (a), (c)에서 stuck 0, `comp_bad` 0

### C1 재판정(saga 세 서비스)

원자료는 저장소 밖(`/tmp`)이며 아래는 `c1-audit.sh`(migration 38개를 PostgreSQL 18.6에 번호순 적용, `coupling-audit.py fk`)와 `coupling-audit.py tx-static|cadence`의 출력

| saga 서비스 | 대응 모듈 | m1.1 cross FK | m1.2 공유 transaction 모양(EXP-183 e2e 수집값) | 정적 보조: 다른 모듈의 transaction 영역이 이 모듈을 호출한 수 | C1 |
|---|---|---:|---:|---:|---|
| reservation | inventory-location(이미 별도 DB, 대조군 K0) | 0 | 0 | 미해당(HTTP 계약) | 성립 |
| payment | payment(K6) | 2(`order_refund_request→payment_refund_operation`, `payment_attempt→buyer_checkout`) | 6 | 14 | 불성립 |
| ledger | settlement(K1) | 6 | 4 | 12 | 불성립 |

- 스키마 사실: table 91개, FK 96개, cross-owner FK 23개로 EXP-183(V1~V40)과 동일. origin/main의 EXP-183 이후 변경 3 commit 중 `atlas-*/src/main` 변경 0건
- m1.2는 이 실험에서 다시 수집하지 않음: 실제 PayPal Sandbox 자격 증명이 필요한 e2e(`flow.mjs`)가 필요하고 EXP-183 수집 시점 이후 transaction 경계를 바꾸는 `atlas-*/src/main` 변경이 0건. 정적 보조(`tx-static`)가 EXP-183 값(payment 14, settlement 12)과 같음을 확인
- 배포 주기 재계산(`cadence`, 최근 90일 이력 43일, non-merge commit 723건): payment 37 commit 단독 24%(application 동반 허용 51%), settlement 34 commit 단독 6%(동반 허용 59%). EXP-183(36 commit 53%, 34 commit 59%)과 같은 수준
- 결론: saga 세 서비스를 서비스별 DB로 나누면 transaction 공유 0건이 성립하는 서비스는 reservation 하나. payment와 ledger를 분리하면 `CheckoutPaymentServiceImpl.applyPaymentResult`(inventory, payment, settlement 세 모듈을 한 transaction에서 호출)와 `OrderRefundServiceImpl.finalizeRefund`가 분산 transaction이 되어 새 플랫폼 금지 전제와 충돌

### 판정 규칙 적용

1. 패턴별 `✓`/`✗`(규칙 1)

| 패턴 | 판정 | 어긋난 셀 |
|---|---|---|
| (a) DB 오케스트레이션(기준) | ✓ 결정(가정): n<3 | 0건. 재검토 조건: 셀당 n=3에서 stuck 1건 이상 또는 중복 1건 이상 |
| (c) choreography(key=orderId) | ✗ | X7r 1 run에서 `notify` 중복 1,144건. `T_conv` p95가 같은 주입 (a)의 2.0~3.9배(X3, X9). 그 외 주입의 불변식 위반 0건 |
| (d) outbox+inbox | ✗ | X3 stuck 520(1 run, 같은 조건 재실행 2 run은 0), `T_conv` p95 (a)의 2.5~12.1배(증거 run X3은 3.5배) |

1. (규칙 3) ADR-0163 결정 4를 바꾸는 조건: (가) (a)의 위반 0건이라 불성립, (나) 대안의 `T_conv` p95가 (a)보다 길어 불성립, (다) 한 경계의 consumer fanout은 1(`@KafkaListener` 0개, Kafka producer 1개)로 불성립, 세 조건 모두 불성립이라 (a) 유지
2. 가설 "partition key를 orderId로 고정하면 순서 역전이 사라지고 choreography의 stuck·중복이 (a) 수준으로 내려감": **절반 반증**. X7(첫 메시지 한 번 재전달)은 불변식 위반 0건이라 (a) 수준이지만 X7r(모든 메시지 지연 재전달)에서 (c)는 key를 orderId로 고정해도 `notify` 중복 1,144건(임의 key (c0) 1,140건과 동일). key 고정은 (c)의 중복을 줄이지 못하고, (d)에서만 임의 key가 중복 6건을 만듦(n=1). 지연은 (a) 대비 +50% 이내 기준을 넘어 도입 `✗`

### GUI 증거와 추가 run

- 측정 잠금 보유 구간 22:47~23:02(KST), 시작 VM load1 3.1~13.5, host load1 7.7~20.0. 단계 1 셀과 별개인 추가 run 9건(trace와 `evidence_saga` 적재 켬): 사전 등록 수치에 합산하지 않고 그림 근거와 H2, H3 판정에만 사용
- 추가 run 값(stuck 0, 불일치 0, `comp_bad` 0, `stock_leak` 0은 9건 공통)

| run | 패턴 | 시나리오 | 중복 효과 | T_conv p95 s | 지연 p95 s |
|---|---|---|---:|---:|---:|
| 101 | (c) | X3 | 0 | 13.5 | 13.4 |
| 102 | (d) | X3 | 0 | 14.8 | 14.6 |
| 103 | (a) | X3 | 0 | 4.2 | 3.3 |
| 111 | (c0) | X7r | 1,140 | - | 24.6 |
| 112 | (c) | X7r | 1,144 | - | 23.3 |
| 121 | (d0) | X7r | 6 | - | 33.1 |
| 122 | (d) | X7r | 0 | - | 41.3 |
| 131 | (c) | X11 | 0 | 9.1 | 22.2 |
| 141 | (c) | X11 | 0 | 23.7 | 22.7 |

- X3 같은 주입 쌍(깨끗한 편인 창): (c) 13.5 s, (d) 14.8 s는 (a) 4.2 s의 3.2배, 3.5배로 H6 `✗` 유지
- 화면(모두 실제 도구 화면, `evidence-check.py` 통과, 각 PNG를 열어 확인)

| 질문 | 화면 | sha256 |
|---|---|---|
| X7r에서 한 saga의 모든 단계가 재전달되는가 | ![Jaeger (c) X7r](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp192-jaeger-c-x7r-completed-replayed.png) | `46a1a26e61537a9fa5481810f2cdd3d3b9437afd34e30fafa637dfebadbbaf66` |
| (c)의 보상 경로(`capture` 거절 → `release`)가 payment kill 뒤 완결되는가 | ![Jaeger (c) X3 보상](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp192-jaeger-c-x3-compensated.png) | `700ee4eeab0eb1f13ad46dc3de101bde678cc80fd409d2aa46de267b2d1f7fef` |
| (a)의 같은 보상 경로 | ![Jaeger (a) X3 보상](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp192-jaeger-a-x3-compensated.png) | `16cb9690eff70ef7a3250a5f31077c6fbbbfe69a1a3105935f062b1a8aa3f560` |
| X11 중 consumer group lag | ![Kafka UI consumer group](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp192-kui-consumer-lag-x11.png) | `548900f0ae43e1b4e3891f3dd34000ab503d41b32576f3c2cf0aed6161e08c26` |
| topic partition 분포(partition 12, replication factor 3, ISR 36/36) | ![Kafka UI topic](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp192-kui-topic-overview.png) | `55693d6522ee9ebec78a17029fdb3160b4a6d37ac3656c52a178f7ac3198f436` |
| X11 in-flight saga 시계열 | ![Grafana X11](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp192-grafana-x11-inflight.png) | `55364465bd9609b5cf92690c2f81aae83c6f08d324f6a23f375a706e19b8aa92` |
| 시나리오별 중복 효과 초과 건수 | ![Grafana 중복](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp192-grafana-duplicate-effects.png) | `116c67718ce6e1e048306ce9bd38928ecde7794be8274c586b72043e5276508d` |
| 시나리오별 stuck | ![Grafana stuck](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp192-grafana-stuck.png) | `4e8ed6a7674cf19f86d40084d8c701ef2c577a20fb7960162fd9c32077b3709f` |
| 시나리오별 saga 지연 p95 | ![Grafana 지연](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp192-grafana-saga-latency-p95.png) | `dc692f5bc68535d526fc99fb8e61146ce49202368d428f45ca0b594542555e35` |

- 보는 법: Jaeger X7r trace는 8 span이며 `location reserve`, `payment capture`, `ledger post`, `notify`가 각 2개(재전달 뒤 `notify`가 2번 실행), 보상 trace는 `reserve` → `capture`(거절) → `release` 3 span이 10.7 s 구간에 걸쳐 있고 사이 간격이 payment kill과 재시작 구간, Kafka UI consumer group은 `r141.svc.payment` Members 6, Assigned Partitions 12, Total lag 133(X11 실행 중 캡처). Grafana 막대는 단계 1 유효 20 run과 추가 9 run의 모든 JSON(29 run)을 시나리오별로 합친 값
- Grafana 패널 시간 창: X11 시계열은 절대 epoch 1767225656~1767225700(쿼리 t=0 기준 -4 s ~ +40 s). 막대 패널은 시간 축 0개
- Jaeger trace 시계는 호스트 시각(2026-12-11 22:48~22:50 KST)이며 Grafana의 2026-01-01 시각은 쿼리의 합성 기준 시각이며 두 시각의 대응 0건

### 범위 밖 결정

| 셀 | run 수 | 이유 | 재검토 조건 |
|---|---:|---|---|
| burst 300/s 60 s (H7) | 0 / 9 | 측정 잠금 확보 지연으로 단계 1 셀을 우선하고 남은 창 0개 | 연속 25분 이상 호스트 단독 확보 시 `run.py run --scenarios burst` |
| X6, X7r n=3, c0, d0 base·X7 (H3) | X7r 4 / 30 | X7r는 증거 창에서 (c), (c0), (d), (d0) 각 1 run만 실행 | (c) 또는 (d)를 도입 후보로 다시 올릴 때 선행 필수. 특히 (d0) 중복 6건의 n=3 재현 |
| 단계 1 나머지 34 run | 0 / 34 | 위 행과 동일 | (c) 또는 (d)를 후보로 다시 올릴 때 n=3 완성 |
| (d) X3 stuck 520의 영구 여부 | 0 | `drain_s` 도입 전 run 1건뿐. 이후 같은 조건 2 run(진단 301, 증거 102)은 stuck 0 | `run.py run --patterns d --scenarios X3 --reps 3`에서 `drain_s` 기록 |

## 재측정 사전 등록

[#1255](https://github.com/Neo1228/ATLAS/issues/1255)의 재측정. 이 절은 아래 재측정 run을 실행하기 전에 고정한다. 앞 절의 결과·판정은 그대로 두고, 재측정 결과는 같은 문서의 "clean 창 재측정 결과" 절에 따로 적는다

### 유효 run 정의와 run 수

- 유효 run: 시작 직전 VM load1 8 미만이고 호스트 load1 8 미만(`run.py run --strict-gate --vm-gate 8 --host-gate 8 --gate-wait 120`). 게이트를 넘으면 run을 시작하지 않고(결과 파일 0건) 같은 명령으로 재개해 다시 시도, 시작한 뒤 잠금 보유자가 바뀌었거나 run 도중 호스트 오염이 확인된 run은 폐기하고 같은 셀을 재실행
- 결과 JSON은 저장소 밖 `~/.cache/atlas-ev-d192/results-1255`. 앞 절의 20 run, 추가 9 run과 합산하지 않고 재측정 표를 따로 둠(앞 run은 모두 게이트 초과)
- 하네스 변경 1건: `--strict-gate` 플래그 추가(측정 로직 변경 0건)
- 시나리오 순서는 `run.py`의 seed 192 무작위 순서, 창마다 `--idx-base` 값 분리(run 이름 중복 방지)

| 질문 | 셀 | run 수 |
|---|---|---:|
| 1 (d) X3 stuck 영구 여부 | (d) X3 | 6 |
| 2 key=orderId 인과 | (c)(d)(c0)(d0) X7r 각 3 | 12 |
| 2 보조 | (c0)(d0) base 각 3, (c0)(d0) X7 각 3 | 12 |
| 3 X6 | (c)(d) X6 각 3 | 6 |
| 4 burst 300/s 60 s | (a)(c)(d) burst 각 3 | 9 |
| 5 base 대조 | (c)(d) base 각 3 | 6 |
| 합 | 17 셀 | 51 |

- 한 창은 25~35분(`--budget-min 26`), 창 순서는 질문 1, 2, 3·5, 4, 창마다 스택 down + 측정 잠금 release. 예산 안에 끝나지 않은 셀은 실행 0건으로 두고 이유와 재검토 조건 갱신
- (c0), (d0)는 앞 절과 같이 partition key만 메시지마다 임의 값으로 바꾼 대조군(`KEY_MODE=rand`)이고 (c), (d)는 key=orderId

### 가설과 판정 규칙

| ID | 가설 | 판정 |
|---|---|---|
| R1 | (d) X3 stuck 520은 영구 stuck이 아니라 부하 포화(느린 수렴)다 | run마다 수렴 대기 120 s 만료 뒤 stuck > 0이면 추가 120 s 동안 비종료 0 도달 여부(`drain_s`)를 봄. 6 run 중 stuck > 0이 0건이면 "재현 0건, 영구 stuck 근거 0건". stuck > 0이면서 `drain_s` 기록이 있으면 "느린 수렴", `drain_s`가 비어 있으면(240 s 뒤에도 비종료) "영구 stuck 의심". 포화 공변량은 같은 run의 지연 p50과 완료 saga 수. 판정 규칙 1은 변경 없음: 수렴 대기 만료 시점에 stuck 1건 이상이면 그 셀은 `✗` |
| R2 | (d)에서 key=orderId 고정이 중복 효과를 막는 원인 | (d0) X7r 3 run 중 중복 효과 saga가 1건 이상인 run이 2 run 이상이고 (d) X7r 3 run이 모두 0이면 인과 `성립`. (d0)가 0인 run이 2 run 이상이면 `기각`(앞 절의 6건은 우연 또는 부하 효과). 정확히 1 run이면 `판정 불가`(규칙 밖, n 확대 필요) |
| R3 | (c)에서 key의 중복 영향 0건 | 쌍(c, c0)의 X7r run별 중복 saga 수 중앙값 차이가 큰 쪽의 10% 이내이면 `key 무관`. 아니면 `key 영향`. (c), (c0) X7, base는 불변식 위반 0건 기대 |
| R4 | (c0), (d0)의 임의 key가 X7과 base에서 위반 0건 | 각 3 run에서 stuck 0, 불일치 0, 중복 0이면 `성립`. 1건이라도 있으면 key 의존 기제가 평시에도 있다고 기록하고 R2 판정에 병기 |
| R5 | X6(모든 메시지 2회 전달)에서 (d)는 위반 0, (c)는 `notify` 중복 > 0 | (d) 3 run 모두 stuck 0, 불일치 0, 중복 0이면 성립. (c)는 중복 효과 saga 1건 이상인 run이 있으면 EXP-183 X6 기제와 같다고 기록 |
| R6 | burst 300/s 60 s(18,000 saga): (a)는 위반 0, (c), (d)는 수렴 대기 180 s 안에 stuck 0 | 위반 기준은 H7과 동일하며 stuck 1건 이상이면 `✗`. (a)와 (c), (d)의 saga 지연 p95 비교는 규칙 2(대안이 50% 이상 짧고 위반 0)용 입력 |
| R7 | ADR-0163 결정 4 유지 | 판정 규칙 3 그대로: (가) (a)가 어느 주입(burst 포함)에서 위반 > 0이고 같은 주입에서 대안은 0, (나) 대안의 saga 지연(또는 `T_conv`) p95가 (a)보다 50% 이상 짧고 위반 0, (다) fanout 3 이상. 하나라도 성립하면 ADR-0163 결정 4 개정 후보로 올려 ADR-0170과 D-224를 수정. 하나도 성립하지 않으면 유지하고 재검토 트리거 수치만 갱신 |

- 판정을 바꾸는 입력은 유효 run(시작 load1 8 미만)만. 건수와 불변식이 우선이고 시간 값은 같은 창 안의 (a) 대비 비율로만 해석
- 이 규칙에 없는 분기(예: 한 셀 n이 3 미만, burst 중 하네스 한계)는 결과 절에 "규칙 밖 판단"으로 표기

## 재측정 결과

[#1255](https://github.com/Neo1228/ATLAS/issues/1255)의 재측정 결과

- 환경: 앞 절과 같은 3 broker 스택, 측정 잠금 창 10개(창마다 스택 down + release), 결과 JSON은 저장소 밖 `~/.cache/atlas-ev-d192/results-1255`
- 유효 run 32건(계획 51건의 63%), 전부 시작 VM load1 7.76 이하, 호스트 load1 7.23~7.996, 게이트 초과로 시작하지 않은 시도 43건(결과 파일 0건, 폐기 run 0건)
- 호스트를 다른 프로젝트 컨테이너(aiops 등)가 공유해 호스트 load1이 8 미만인 순간이 드물었고, 이 때문에 계획한 run의 37%가 실행 0건
- run 종료 시점(`post`) VM load1은 (c), (d) burst에서 17.8~32.6, 부하 생성과 서비스가 만든 값이며 시작 게이트와 별개

### 셀별 집계(유효 run만)

| 패턴 | 시나리오 | run | stuck(run별) | 중복 효과 saga(run별) | 불일치 | `comp_bad` | 재고 누수(run별) | 지연 p95 s(run별) |
|---|---|---:|---|---|---:|---:|---|---|
| (d) | X3 | 3 | 0/0/0 | 0/0/0 | 0 | 0 | 0/0/0 | 18.7/26.0/33.5 |
| (c) | X6 | 3 | 0/0/0 | 1,132/1,145/1,133 | 0 | 0 | 0/0/0 | 21.2/17.6/29.3 |
| (d) | X6 | 2 | 0/0 | 0/0 | 0 | 0 | 0/0 | 51.2/42.4 |
| (c) | X7r | 3 | 0/0/0 | 1,128/1,139/1,129 | 0 | 0 | 0/0/0 | 29.8/25.9/19.2 |
| (c0) | X7r | 3 | 0/0/0 | 1,128/1,138/1,149 | 0 | 0 | 0/0/0 | 32.6/17.4/15.1 |
| (d) | X7r | 3 | 0/0/0 | 0/0/0 | 0 | 0 | 0/0/0 | 31.7/30.6/39.8 |
| (d0) | X7r | 3 | 0/0/0 | 3/2/3 | 0 | 0 | 0/0/0 | 31.2/40.5/115.0 |
| (c0) | X7 | 1 | 0 | 0 | 0 | 0 | 0 | 18.8 |
| (d0) | X7 | 2 | 0/0 | 0/0 | 0 | 0 | 0/0 | 49.7/56.3 |
| (a) | burst | 4 | 0/0/0/0 | 0/0/0/0 | 0 | 0 | 0/0/0/0 | 120.1/131.0/104.1/114.5 |
| (c) | burst | 3 | 583/7,015/0 | 0/0/0 | 0 | 0 | 557/6,260/0 | 184.1/202.0/165.9 |
| (d) | burst | 2 | 17,070/0 | 0/0 | 0 | 0 | 16,936/0 | 231.0/174.3 |

- 실행 0건 셀: (c)(d) base, (c0)(d0) base 각 0/3, (c0) X7 1/3, (d0) X7 2/3, (d) X6 2/3, (d) X3 3/6, (d) burst 2/3
- 중복 효과는 전부 `notify`의 초과 실행. burst의 stuck 수는 수렴 대기 180 s 만료 시점 값이고 `drain_s`(부하 종료 시각 기준 비종료 0 도달 시각)는 (c) 185 s, 202 s(stuck 583, 7,015 run), (d) 17,070 run은 추가 120 s 뒤에도 비종료
- 같은 burst에서 완료 saga 수: (a) 17,051~17,127, (c) 10,797~17,087, (d) 913(stuck run), 17,113

### 재측정 가설 판정

| ID | 판정 | 근거(건수) |
|---|---|---|
| R1 (d) X3 stuck 520은 부하 포화 | ✓ 결정(가정): 영구 stuck 근거 0건, 재현 0건 | 유효 X3 3 run 모두 stuck 0, `drain_s` 기록 대상 0건(계획 6 중 3 run). 앞 절의 520건 run은 시작 VM load1 26.3이었고 이번 burst에서 같은 모양이 재현: (c) stuck 583, 7,015는 `drain_s` 185 s, 202 s에 수렴(느린 수렴), (d) 17,070은 완료 913건에서 정체. 포화가 stuck의 충분 조건이라는 근거이며 X3 자체의 결함 근거 0건. X3 조건의 영구 여부 직접 분리는 불가(stuck 재현 0건, 계획 6 run 중 3 run) |
| R2 (d)에서 key=orderId가 중복의 원인 | ✓ 인과 성립(n=3) | (d0) X7r 3 run 모두 중복 효과 saga 3, 2, 3건(합 8건), (d) X7r 3 run 모두 0건. 효과 크기는 saga 1,123~1,142건 중 2~3건 |
| R3 (c)에서 key의 중복 영향 0건 | ✓ key 무관 | (c) 1,128/1,139/1,129 대 (c0) 1,128/1,138/1,149, 중앙값 1,129 대 1,138로 차이 0.8% (기준 10% 이내) |
| R4 (c0)(d0)의 X7, base에서 위반 0건 | 부분 성립(n<3) | (c0) X7 1 run, (d0) X7 2 run 모두 0건. base는 실행 0건 |
| R5 X6에서 (d) 위반 0, (c) `notify` 중복 > 0 | ✓ (d)는 n=2 | (d) X6 2 run 모두 0건, (c) X6 3 run 모두 중복 1,132~1,145건 |
| R6 burst 300/s 60 s | ✗ (c), (d), ✓ (a) | (a) 4 run 모두 stuck 0, 중복 0. (c) 3 run 중 2 run, (d) 2 run 중 1 run이 수렴 대기 180 s 만료 시점에 stuck 1건 이상. 지연 p95는 (a) 104.1~131.0 s, (c) 165.9~202.0 s, (d) 174.3~231.0 s로 (a)가 최단 |
| R7 ADR-0163 결정 4 유지 | ✓ 유지 | (가) (a) 위반 0건(burst 포함 8 run 유효 구간 전부 0건)이라 불성립. (나) 대안의 지연 p95가 (a)보다 길어 불성립. (다) fanout 1이라 불성립 |

- 규칙 밖 판단: (d)의 R2는 3 run 3건 재현으로 ADR-0170 재검토 트리거("(d0) X7r n=3에서 중복 1건 이상이 2 run 이상")를 충족하므로 key=orderId를 (d)의 필수 조건으로 기록. 효과 크기가 작아 key 고정이 중복을 0으로 만드는지(충분 조건)는 (d) 3 run 0건이라는 근거에 한정
- 규칙 밖 판단: R1의 "계획 6 run" 중 3 run만 실행했고 모두 stuck 0이므로 사전 등록 문구 "6 run 중 stuck > 0이 0건"에 해당하지 않고 "3 run 중 0건"으로 표기
- 판정 변화: ADR-0163 결정 4는 변경 0건. ADR-0170 결정 4(key=orderId 필수 조건 기록, (d) X3 stuck 재현 0건)와 D-224 행 수치를 수정

### GUI 증거(재측정 run)

Grafana(공식 Image Renderer, 대시보드 `saga-recheck-192`)의 막대 패널 3개이며 입력은 유효 32 run의 결과 JSON. 막대 패널이라 시간 축 0개. 패널 제목의 "run 3개 합"은 셀에 적재된 run 전체의 합(셀당 n은 위 표)이고 "120 s 뒤"는 burst에서는 180 s

| 질문 | 화면 | sha256 |
|---|---|---|
| burst와 X7r에서 stuck이 어디에 몰리는가 | ![Grafana stuck 재측정](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/exp192r-grafana-stuck.png) | `75e9e6acc03d1648ac33f401a904ab4ed86ebe25781a22ed3cd4708e3a55627e` |
| key 고정과 임의 key의 중복 효과 차이 | ![Grafana 중복 효과 재측정](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/exp192r-grafana-duplicate-effects.png) | `921b86e44dde5b75c7ec939786264d7de517af1f0d626064e7ee0ee9e6a6df30` |
| burst에서 (a) 대비 지연 | ![Grafana 지연 재측정](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/exp192r-grafana-saga-latency-p95.png) | `7cd9474989fdd7bfe3fab9f51908cca4872580c9e60eb7fe943a1f4e7037482f` |

- 보는 법: stuck 패널은 burst에서 (c) 7,598(2 run 합)과 (d) 17,070(1 run), 그 외 시나리오 0, 중복 패널은 (c) X6 3,410, (c) X7r 3,396, (c0) X7r 3,415, (d0) X7r 8이고 (d)는 모두 0, 지연 패널의 burst는 (a)가 가장 짧은 막대
- Jaeger, Kafka UI, flamegraph 미사용 사유: 재측정의 질문이 건수 비교라 막대 패널로 충분하고 trace 단위 질문은 앞 절의 화면(X7r 재전달, 보상 경로)이 담당

### 범위 밖 결정(재측정 후)

| 셀 | run 수 | 이유 | 재검토 조건 |
|---|---:|---|---|
| (c)(d) base, (c0)(d0) base | 0 / 12 | 호스트 load1 8 미만 시작을 얻은 시도가 43건 대비 32건뿐이라 우선순위가 낮은 셀 | key 인과 판정에 base 대조가 필요해질 때 |
| (c0) X7 2건, (d0) X7 1건, (d) X6 1건 | 3 / 6 | 같은 이유 | n=3 완성 |
| (d) X3 3건 | 3 / 6 | 같은 이유. 유효 3 run 모두 stuck 0 | 6 run |
| (d) burst 1건 | 2 / 3 | 같은 이유. 2 run 판정이 갈림(17,070 대 0)이라 n=3 필요 | (d) 도입 재검토 시 선행 |

## 측정 환경 교정(규칙 밖 판단)

[#1255](https://github.com/Neo1228/ATLAS/issues/1255) 후속 교정. 사용자 지시("잘못된 가상환경이나 리소스 설정으로 진행됐거나 오염된 측정을 전부 교정하고 재실행")에 따라 이 절과 아래 "재측정 계획"을 재측정 run 전에 고정한다. 앞 절의 값과 판정은 변경하지 않고, 새 환경의 재측정이 끝난 뒤에만 갱신한다

- 교정 근거와 컨테이너별 전수 표, 산식, 외부 출처: [load-tests/event-platform/README.md](../../load-tests/event-platform/README.md)
- 교정 대상: 컨테이너 17개(Kafka 3, PostgreSQL 5, 서비스 9)의 한도 0건, Kafka 힙 기본 1 GiB, 시작 게이트의 호스트와 VM load1 의존
- 관측된 영향: 재측정 유효 32 run 중 20 run이 시작 VM load1 4 이상(4.04~7.76, 직전 run의 잔여 부하 의심), run 종료 시점 VM load1이 burst에서 17.8~32.6, burst 셀의 stuck이 한도 0건 포화에서 갈림((c) 583과 7,015 대 0, (d) 17,070 대 0)

### 자원 한도 교정(이전 → 이후)

| 컨테이너 | 이전 | 이후 | 이유 |
|---|---|---|---|
| Kafka broker 3대 | 한도 0건, 힙 기본 1 GiB | 힙 512 MiB, 960m, CFS quota 0건, cpuset 0-7 | 17개 컨테이너에 `cpus` 0.4~0.5를 나눈 구성의 throttle 혼입 |
| PostgreSQL 5개 | 한도 0건 | 각 512m, CFS quota 0건, cpuset 0-7 | 사용량 관측 0건이라 첫 run에서 `docker stats`로 확인 |
| svc-orch | 한도 0건, 오케스트레이터와 부하 생성기가 한 컨테이너 | 512m, cpuset 0-7, 오케스트레이터만 | 부하 생성기와 SUT 분리 |
| svc-client(신규) | 0개 | 384m, cpuset 8-9, 부하 생성기만 | 생성기와 SUT의 CPU 경쟁 제거 |
| svc-location, payment, ledger, notify 각 2개 | 한도 0건 | 각 384m, CFS quota 0건, cpuset 0-7 | 위와 동일 |
| kafka-ui | 상시 기동 | profile `evidence`로 분리 | 측정 중 544 MiB 절감, `run.py up --evidence` 때만 기동 |

- 서비스 instance 수 축소 대안 미채택: X11(rebalance 중 kill)의 서비스당 2 instance 전제
- 스택 한도 합: 메모리 9,408 MiB(예산 10,547 MiB의 89.2%), CPU는 quota 합 0건이고 SUT가 cpuset 0-7(VM CPU의 80%)을 공유
- 검증 범위: `docker compose config -q`와 `run.py` 컴파일까지, 컨테이너 기동과 run 실행은 0건이라 `svc-client` 분리의 동작은 D-1의 `run.py warmup`에서 처음 확인

### 시작 게이트 교정(사전 등록 규칙 변경)

| 항목 | 이전 | 이후 | 바꾼 이유 |
|---|---|---|---|
| 폐기 기준 | 재측정: 시작 VM load1 8 미만과 호스트 load1 8 미만(`--strict-gate --vm-gate 8 --host-gate 8`), 단계 1: VM 4 미만과 호스트 12 미만 | (가) `run.py up` 전 호스트 load1 기준선 8 미만과 guard, (나) `run.py warmup`(부하 하의 (d) base 윈도 반복, 첫 윈도 폐기, 3 윈도 안정), (다) run 시작 시 guard 종료코드 0과 스택 유휴 CPU 합이 VM CPU의 25% 미만(`--strict-gate`는 같은 의미로 유지) | VM load1은 직전 run의 잔여 부하와 부하 생성기를 포함, 재측정 32 run 중 20 run이 시작 VM load1 4 이상 |
| 호스트와 VM load1 | 폐기 기준 | 기록만(`pre`, `post`와 새 `gate` 줄) | 위와 동일 |
| 워밍업 | 워밍업 기록 0건 | 부하 하에서 15초 윈도 반복, 첫 윈도 폐기, 3 윈도 p95 안정(범위 0.15 이하, 기울기 0.05/윈도 이하), 안정 판정의 범위값이 그 창의 A/A 노이즈 하한 | 고정 시간 대기는 부하가 없어 JIT, cache, connection pool 미가열 |
| CPU throttle | 기록 0건 | run마다 컨테이너 `cpu.stat`의 `nr_throttled` 증가량 기록(`run-gate.sh end`), 비율 0.05 초과 시 THROTTLED 표기 | `--cpus`는 CFS quota라 throttle이 꼬리 지연을 만듦 |
| CPU 분리 | SUT 17개와 부하 생성기가 `svc-orch` 한 컨테이너 안에서 `orch+client` | SUT cpuset 0-7, 부하 생성기를 `svc-client` 컨테이너로 분리해 cpuset 8-9 | 부하 생성기와 SUT의 CPU 경쟁 제거 |
| `--vm-gate`, `--host-gate` | 판정 인자 | 기록 전용(이전 명령줄과 호환) | |
| `contaminated` 필드 | load1 비교 결과 | 게이트 결과(`not gate_ok`) | |
| 구현 | `run.py` 내부 반복문 | `run-gate.sh`(정본) 호출 | |

- 한계: guard는 컨테이너만 보므로 호스트 쪽 프로세스의 부하는 관측 밖, 재측정 32 run의 호스트 load1 7.23~7.996, 이 한계의 영향은 제한적

### 이전 결과에 주는 영향

| run 집합 | 이전 환경 | 분류 | 조치 |
|---|---|---|---|
| 단계 1 유효 20 run, 증거 창 9 run | 게이트 전부 초과(VM 6.4~29.5, 호스트 16.9~41.0), 한도 0건 | 오염 | 재측정(#1255) 32 run이 부분 대체, 남은 칸은 재측정 계획 |
| 재측정 burst (c) 3, (d) 2, (a) 4 run(run 종료 VM load1 (c) 19.3~21.6, (d) 17.8~32.6) | 한도 0건, 포화 | 재실행 대상(필수): stuck이 포화에 의존((c) 583, 7,015 대 0, (d) 17,070 대 0) | D-1(그리고 조건부 D-4) |
| 재측정 (d) X3 3 run(stuck 0) | 한도 0건 | 재실행 대상: R1 결론("영구 stuck 근거 0건")과 포화 조건의 분리 0건 | D-1 |
| 재측정 X7r (c), (c0), (d), (d0) 각 3 run | 한도 0건, 시작 VM load1 4 이상인 run 포함 | 재실행 대상(권장): 재전달 타이밍의 CPU 의존 가능성, R2 인과(n=3)와 R3 | (d)(d0)는 D-2와 D-3, (c)(c0)는 생략(범위 밖 결정) |
| 재측정 X6 (c) 3, (d) 2 run | 한도 0건 | 재실행 대상(권장) | 생략(범위 밖 결정) |
| 재측정 (c0) X7 1, (d0) X7 2 run | 한도 0건 | 재실행 대상(낮음): 위반 0건 | 생략(범위 밖 결정) |
| 시작 VM load1 4 이상인 재측정 20 run | 직전 run 잔여 부하 의심 | 위 분류에 포함 | |
| 앞 절의 20 run, 추가 9 run | 전부 게이트 초과 | 오염 유지 | 대체 대상 아님(건수와 불변식 맥락) |
| 실행 0건 셀 20건((c)(d)(c0)(d0) base 12, (c0) X7 2, (d0) X7 1, (d) X6 1, (d) X3 3, (d) burst 1) | 게이트 초과로 시작 0건 | 새 게이트로 실행 가능성 증가 | 생략(범위 밖 결정), 단 (d) X3는 D-1 |
| C1 audit(`coupling-audit.py`) | 정적 분석 | 유지(환경 비의존) | 재실행 0건 |

## 재측정 계획

앞 절 "재측정 사전 등록"의 셀, 판정 규칙(R1~R7)을 기본으로 하되 R2의 표본 크기는 아래로 바꾼다. 결과 JSON은 저장소 밖 `~/.cache/atlas-ev-d192/results-1255-env`(`EV_D_RESULTS=results-1255-env`, 앞 절 값과 합산하지 않음). 정확한 명령, 잠금 tag, 25분마다 `measure-lock.sh heartbeat`, 캡처 목록은 [load-tests/event-platform/README.md](../../load-tests/event-platform/README.md)의 "재실행 창 순서" 절이 정본. 비판 검토 결과 약 10개 창, 402분으로 축소(이전 14개 창, 725분)

| 창 | 항목 | run 수 | 예상 소요(분) | 우선순위 | 근거 |
|---|---|---:|---:|---|---|
| D-1 | burst (a)(c)(d) 각 1, (d) X3 3, 기동 5, 부하 워밍업 6 | 6 | 51 | P0 | run당 6.1분(재측정 32 run의 인접 run 간격 25건 중앙값 368초) × 6 = 37 + 8 |
| D-2 | X7r (d)(d0) 각 2 | 4 | 37 | P0 | 4 × 6.1 = 24 + 기동 5 + 부하 워밍업 5 + 캡처 3 |
| D-3 | X7r (d)(d0) 각 2(조건당 누적 4) | 4 | 38 | P0 | 위와 동일, 창은 배치 변수로 기록 |
| D-4(조건부) | burst (c)(d) 각 2 추가: D-1에서 stuck 0이면 실행 | 4 | 38 | P1 | 4 × 6.1 + 14 |

- 필요한 창: 필수 3개 126분(영역 기본 110 + 신규 16), 조건부 1개 38분
- 표본 크기 정정: 사전 등록 R2의 기준은 "(d0) 3 run 중 2 이상, (d) 3 run 모두 0", 3 대 3 완전 분리의 Fisher 정확 검정은 양측 p=0.10으로 유의수준 0.05 미달
- 정정안: 조건당 n=4(4 대 4 완전 분리의 양측 p=0.029)로 올리고 "(d0) 4 run 중 2 이상, (d) 4 run 모두 0"을 인과 성립 기준으로 사용(규칙 밖 판단)
- 0건 해석: (d) X3 3 run과 burst (c)(d) 추가 2회에서 stuck 0이어도 사건률 95% 상한은 n=3에서 63.2%, n=1에서 95%와 양립. "영구 stuck 근거 0건", "재발 0건"은 이 상한 안의 관측
- 구성 변경: 부하 생성기를 `svc-orch`에서 `svc-client`로 분리(cpuset 8-9), SUT는 CFS quota 0건에 cpuset 0-7, run마다 `throttle` 필드(`nr_throttled` 비율)를 기록, THROTTLED run의 꼬리 지연은 quota 효과로 분리, 앞 절의 지연 값(패턴 비교의 H6 비율)은 17개 컨테이너 quota 0.4~0.5가 만든 throttle 차이일 가능성이 있어 직접 비교 불가
- 도착 모델 한계: 부하 생성기가 고정 간격이라 포아송 도착보다 대기열 지연이 낮게 나옴
- 판정 변화 가능성: burst에서 stuck 분포가 바뀌면 R6과 ADR-0170, D-224의 burst 행을 갱신, X7r에서 (d0)의 중복 재현이 사라지면 R2 인과를 `✗`로 환원
- 생략(범위 밖 결정): (c)(c0) X7r(key 무관 판정 R3는 앞 절에서 1,129 대 1,138로 차이 0.8%), X6, (c) X3, X8b, X11 반복, (c0)(d0) base와 X7. 재검토 조건은 (d)(d0) X7r 결과가 앞 절과 반대로 나올 때 (c)(c0) X7r, burst 재측정에서 (c) 결과가 뒤집힐 때 (c) 반복 셀, R4 판정이 필요해질 때 base와 X7
- 검증: `docker compose config -q`로 D 스택 구문 통과(evidence profile 포함, 실행 0건), `run.py` 컴파일과 게이트 스크립트 스텁 시험 통과, 스택 기동과 측정 run 0건, 위 소요 시간은 재측정 32 run의 결과 JSON 시각에서 환산한 예상값

## 재실행 결과(교정된 환경)

[#1255](https://github.com/Neo1228/ATLAS/issues/1255) 재실행. 앞 절들의 값과 판정은 그대로 두고 이 절에 추가. 위 "측정 환경 교정"과 "재측정 계획"의 환경(cpuset 분리, 메모리 한도, Kafka 힙 512 MiB, 부하 워밍업, 새 시작 게이트)에서 측정, 결과 JSON은 저장소 밖 `~/.cache/atlas-ev-d192/results-1255-env`

### 창과 실행

- 잠금 tag `d192` 한 번 획득(07:00~07:43 KST, 43분, 신청 70분)에 창 D-1, D-2, D-3, 조건부 D-4를 이어서 실행. 창 사이에 스택을 `down`하고 다시 `up`한 것은 D-2와 D-3 사이 1회(D-3의 배치 변수), D-4는 D-1의 burst (c)(d) stuck 0 조건이 충족되어 D-1 스택에서 바로 실행
- 실행 18 run(계획 D-1 6 + D-2 4 + D-3 4 + D-4 4 = 18 중 18), 전부 게이트 CLEAN(guard 0, 스택 유휴 CPU 합 VM CPU의 25% 미만), 폐기 0건, DIRTY 재시도 0건
- 증거용 별도 run 1건(`9101-d-burst-1`, 결과 디렉터리 `results-1255-env-evrun`, Kafka UI 캡처용 `--keep-topics`)은 판정에 쓰지 않음, stuck 0
- THROTTLED 표기 run 0건: `run-gate.sh end`는 전 run `THROTTLE_OK nr_throttled=0 nr_periods=0`. SUT가 CFS quota 없이 cpuset만 쓰므로 `nr_periods`가 0이고 throttle 비율은 정의상 0(quota 효과 부재의 확인이며 CPU 포화 부재의 근거는 아님)
- 호스트 load1(run 시작, 결과 JSON의 `pre`, 기록만): 6.51~10.08, 18 run 중 11 run이 8 이상이고 VM load1은 2.48~11.20. 이슈 #1255 본문의 "시작 load1 8 미만" 기준이 아니라 README 시작 게이트(스택 기동 전 호스트 기준선 8 미만 + guard + 유휴 CPU 25% 미만)를 적용했기 때문이며, 호스트 load1에는 직전 run의 자기 스택 부하가 포함되며, 이 11 run을 별도 표기로 구분하지 않고 값만 기록
- 부하 워밍업(`run.py warmup`): 1회차 스택 4 윈도에서 STABLE(윈도 2~4의 지연 p95 1.944, 1.878, 1.943 s, 범위 0.035), 2회차 스택(D-3) 5 윈도(4 윈도째 범위 0.202, 기울기 0.101로 UNSTABLE, 5 윈도째 STABLE, 범위 0.008), 첫 윈도 p95 5.9 s는 폐기 윈도, 이 창의 A/A 노이즈 하한은 0.008~0.035, 윈도당 약 35 s

### 첫 기동 확인과 하네스 수정

- 분리 구성의 동작 확인(D-1 초반): `docker inspect`로 `svc-client` cpuset 8-9와 SUT 17개 컨테이너(broker 3, PostgreSQL 5, 서비스 9) cpuset 0-7, 전 컨테이너 `CpuQuota=0`, 메모리 한도 `svc-orch` 512m, 단계 서비스 384m, `svc-client` 384m, broker 960m 확인. `svc-orch`의 PID 1 `entry.py`는 `ROLES=orch`만, `svc-client`는 `ROLES=client`만 실행하고 `run.py warmup`과 18 run 전부 완주(오류와 재시작 0건)
- 하네스 수정: 0건. `run.py warmup`, cpuset 분리, `svc-client` 분리, `run-gate.sh start/end`에서 결함이 나오지 않아 코드 변경 0건
- 관찰: 이 구성에서 kafka-1~3의 유휴 샘플 CPU가 run 직전 100% 안팎으로 보이는 구간이 있었고(`run-gate.sh start` 로그의 `top:` 줄) 기준 25%를 넘어 재샘플 대기 18~30 s가 발생한 판정 run 4건(2001, 4001, 4002, 4003)과 워밍업 1 윈도. 대기 안에 CLEAN이 되어 폐기 0건

### 셀별 집계(유효 18 run)

| 패턴 | 시나리오 | run | stuck(run별) | 중복 효과 saga(run별) | 불일치 | `comp_bad` | 재고 누수 | 지연 p95 s(run별) | `T_conv` p95 s |
|---|---|---:|---|---|---:|---:|---|---|---|
| (a) | burst | 1 | 0 | 0 | 0 | 0 | 0 | 96.7 | - |
| (c) | burst | 3 | 0/0/0 | 0/0/0 | 0 | 0 | 0/0/0 | 18.3/18.8/19.6 | - |
| (d) | burst | 3 | 0/0/0 | 0/0/0 | 0 | 0 | 0/0/0 | 61.4/72.0/59.2 | - |
| (d) | X3 | 3 | 0/0/0 | 0/0/0 | 0 | 0 | 0/0/0 | 10.3/10.5/10.3 | 12.2/12.3/12.1 |
| (d) | X7r | 4 | 0/0/0/0 | 0/0/0/0 | 0 | 0 | 0/0/0/0 | 4.2/5.0/2.5/2.8 | - |
| (d0) | X7r | 4 | 0/0/0/0 | 2/2/0/1 | 0 | 0 | 0/0/0/0 | 4.2/4.4/4.2/2.0 | - |

- 시나리오 순서: 창별 `seed 192`(D-1), `192`(D-2), `193`(D-3), `194`(D-4)의 무작위 순서. 배치(창)별 (d0) X7r 중복 saga: D-2 2/2, D-3 0/1
- burst 부하 18,000 saga 중 `COMPLETED` 수: (a) 17,119, (c) 17,049/17,089/17,083, (d) 17,076/17,095/17,065(나머지는 거절률 5%의 `COMPENSATED`)
- `drain_s`: burst와 X3 전 run에서 수렴 대기 안에 비종료 0 도달이라 기록 대상 0건
- 중복 효과는 전부 `notify`의 초과 실행(d0의 초과 합 5건)
- 앞 절(한도 0건)과의 비교: burst stuck (c) 583/7,015/0 → 0/0/0, (d) 17,070/0 → 0/0/0, 지연 p95 (a) 104.1~131.0 → 96.7 s, (c) 165.9~202.0 → 18.3~19.6 s, (d) 174.3~231.0 → 59.2~72.0 s. (d0) X7r 중복 3/2/3 → 2/2/0/1(합 8 → 5, run당 평균 2.7 → 1.25)
- 달라진 이유: 확정 불가, 환경 교정 항목(cpuset 분리와 quota 제거, 메모리 한도, Kafka 힙 512 MiB, 부하 생성기 분리, 워밍업)을 한 번에 바꿨고 항목별 분리 실험 0건이라 어느 항목의 효과인지 구분 불가. burst의 stuck이 한도 0건의 포화에 의존했다는 앞 절의 추정과 같은 방향이나 이 run들로 그 추정을 검정한 것은 아님

### 재실행 가설 판정(사전 등록 규칙 그대로)

| ID | 판정 | 근거(건수) |
|---|---|---|
| R1 (d) X3 stuck 520은 부하 포화 | ✓ 결정(가정): 영구 stuck 근거 0건, 재현 0건 | (d) X3 3 run(계획 6 중 3) 모두 stuck 0, `drain_s` 대상 0건. 사건률 95% 상한 63.2%(3/n)와 양립. 규칙 밖 판단: 이전 3 run(한도 0건 환경)과 합산하지 않음, 합 6 run은 별개 환경 |
| R2 (d)에서 key=orderId가 중복의 원인 | ✓ 인과 성립(규칙 문구 기준, 통계 근거 약함) | 재정의 기준 "(d0) 4 run 중 2 이상, (d) 4 run 모두 0": (d0) 중복 run 3/4(2, 2, 0, 1건), (d) 0/4. Fisher 정확 검정 단측 p=0.071, 양측 p=0.143(3 대 0 분리, 4 대 4 완전 분리가 아님)이라 유의수준 0.05 미달. 앞 절 3 대 3(3/2/3건)보다 효과가 작고 창 사이 편차 존재(D-2 2/2, D-3 0/1). 규칙 밖 판단: 규칙은 성립이나 인과의 통계적 확정은 아님 |
| R6 burst 300/s 60 s | ✓ (c), (d), (a) | (a) 1 run stuck 0, (c) 3 run, (d) 3 run 모두 수렴 대기 180 s 안에 stuck 0. 사건률 95% 상한: (c), (d) 각각 0/3이라 63.2%, (a) 0/1이라 95%와 양립. 앞 절의 stuck 583/7,015/17,070은 이 환경에서 재현 0건 |
| R7 ADR-0163 결정 4 유지 | ✓ 유지(규칙 밖 판단 병기) | (가) (a) 위반 0건이라 불성립. (나) burst 셀에서 (c) 지연 p95 18.3~19.6 s는 (a) 96.7 s보다 80~81% 짧고 위반 0이라 **성립**, (d) 59.2~72.0 s는 26~39% 짧아 불성립. (다) fanout 1이라 불성립. 규칙 7은 하나라도 성립하면 개정 후보 상향이므로 (c)를 개정 후보로 상향. 규칙 밖 판단: (나)는 burst 한 셀에서만 성립했고 (a) burst가 n=1, (c)의 X6와 X7r `notify` 중복 1,128~1,145건(앞 절, 이 환경에서 재측정 0건)이 남아 결정 4 변경은 보류 |

- R3, R4, R5: 이 재실행에서 실행 0건(범위 밖 결정, 앞 절 판정 유지)
- 판정 변화: ADR-0163 결정 4는 변경 0건. ADR-0170의 burst 근거와 (c)(d) 재검토 트리거 수치, D-224 행을 수정

### GUI 증거(재실행 run)

Grafana(공식 Image Renderer, 대시보드 `saga-recheck-192`)의 막대 패널과 Kafka UI. 막대 패널이라 시간 축 0개이고 입력은 `evidence_result` 표에 적재한 결과 JSON. 패널 제목의 "run 3개"는 적재된 run 전체(셀당 n은 위 표)이고 "120 s"는 burst에서는 180 s

![Grafana stuck 재실행](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/d1-stuck.png)

시나리오별 stuck: burst (a), (c), (d)와 X3 (d), X7r (d), (d0) 모두 0

sha256 `93fae18018a6c339933cb18dc689d3d632ea78a36bffd3390a353cce4b977ab2`

![Grafana 지연 재실행](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/d1-latency-p95.png)

시나리오별 saga 지연 p95 최대: burst에서 (a)가 가장 길고(약 97 s), (c) 약 20 s, (d) 약 72 s. 이 패널은 D-3 종료 뒤 적재 시점의 18 run 기준과 D-2 종료 뒤 적재(14 run)가 같은 그림이라 한 장만 실음

sha256 `4a6828a378519b369907e7062bb3f8ceebc308c684008c3c9d86a1a090199c27`

![Grafana 중복 효과 D-2](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/d2-duplicate-effects.png)

D-2 종료 시점 X7r 중복 초과 건수: (d0) 4(2 run 합), (d) 0

sha256 `3824956cb2cad1043ceb9c75794bbc19fd63e8e02b79afcd54690e955a2ee7fd`

![Grafana 중복 효과 D-3](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/d3-duplicate-effects.png)

D-3 종료 시점(D-2와 D-3 누적) X7r 중복 초과 건수: (d0) 5(4 run 합), (d) 0(4 run 합)

sha256 `afa6a3a0a3e290bf7ecdb242119e5f449c25ef022284ea527f0159928df83548`

![Kafka UI consumer group](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/d1-kafkaui-groups.png)

증거 run(`r9101`, (d) burst 진행 중 캡처): 서비스 role별 consumer group의 Members 6(2 컨테이너 × thread 3), orchestrator group Members 3, Consumer Lag은 orch 5,618, payment 405, location 161, ledger 2, notify 1이고 상태 STABLE. 이전 run `r4004`의 group은 EMPTY

sha256 `4b869129daf313ccb46b01472835fb8f584254f3d54ad79a382b622dbe42b602`

- `T_conv` p95 패널은 `evidence-check.py`가 플롯 좌우 빈 구간(데이터가 (d) X3 한 칸뿐)으로 거부해 게재 0건, 값은 위 표의 (d) X3 `T_conv` p95 12.1~12.3 s, 재캡처는 스택 종료 뒤라 실행 0건
- Jaeger, flamegraph 미사용: 질문이 건수 비교이고 trace 단위 질문은 앞 절 화면이 담당

### 범위 밖 결정(재실행 후)

| 셀 | run 수 | 이유 | 재검토 조건 |
|---|---:|---|---|
| (c)(c0) X7r, X6, (c) X3, X8b, X11, base, X7 | 0 | 재실행 계획의 생략 항목. 이 환경에서 (c)의 `notify` 중복(X6, X7r 1,128~1,145건)은 재측정 0건 | (c)를 도입 후보로 다시 올릴 때 선행, 규칙 7(나)의 (c) burst 셀 성립이 근거가 되면 즉시 |
| (d) X3 계획 6 중 | 3 | 예산 안 3 run만 계획(D-1 명세) | R1을 n=6으로 올릴 때 |
| (a) burst n=1 | 1 / 3 | D-1 명세가 (a)를 1 run으로 한정 | (c) 도입 재검토 때 (a) burst n=3 |
| (d0) X7r 중복의 인과 확정 | 4 대 4 | Fisher 양측 p=0.143으로 0.05 미달 | (d0) 조건 n 확대(양측 0.05 이하는 4 대 4 완전 분리) 또는 창 편차 원인 분리 |

## #1259 사전 등록: c2 셀과 같은 ρ burst

[#1259](https://github.com/Neo1228/ATLAS/issues/1259)의 시나리오 D 재실행. 이 절은 측정 전에 고정하고, 결과 JSON은 저장소 밖 `~/.cache/atlas-ev-d192/results-1259`(`EV_D_RESULTS=results-1259`, 앞 절 값과 합산하지 않음)

### 외부 근거(열람해 확인한 문장만)

| 근거 | 출처 유형, 신뢰 근거 | 확인한 문장 | 이 실험의 용도 |
|---|---|---|---|
| [Azure Architecture Center, Idempotent Consumer](https://learn.microsoft.com/en-us/azure/architecture/patterns/idempotent-consumer) | 공식 문서, 클라우드 벤더의 아키텍처 가이드 | "writing the deduplication marker and the business side effects in the same transaction", 외부 처리는 "Record the key with an in-progress state, and then perform the external action"과 "Update the record to completed and store the outcome", in-progress 기록은 "a previous attempt might be partially completed or is being processed by another consumer" | (c2) inbox 구현 규칙. 같은 transaction 규칙은 reserve, release, ledger, notify, in-progress 규칙은 외부 provider를 호출하는 capture에 적용 |
| 같은 문서 | 같은 문서 | "Prefer naturally idempotent operations"와 자연 멱등 연산에는 중복 제거 장부가 필요 없다는 취지의 문장 | notify 자연 키 (orderId, 단계)의 근거. reserve, capture, ledger는 이미 자연 키 |
| [microservices.io, Idempotent Consumer](https://microservices.io/patterns/communication-style/idempotent-consumer.html) | 실무자 사설(Chris Richardson, 서적 Microservices Patterns 저자의 패턴 카탈로그) | "Make a consumer idempotent by having it record the IDs of processed messages in the database", 트랜잭션 안에서 message ID를 삽입하고 중복이면 롤백 후 무시 | (c2)의 "마커를 먼저 삽입, 충돌이면 rollback" 구조. 공식 문서와 같은 결론이라 교차 확인 |
| [Enterprise Integration Patterns, Idempotent Receiver](https://www.enterpriseintegrationpatterns.com/patterns/messaging/IdempotentReceiver.html) | 서적 저자 사이트(Hohpe, Woolf), 패턴 이름의 원전 | "How can a message receiver deal with duplicate messages?" | (c)가 중복을 받는 구성이라는 문제 정의 |
| [Schroeder, Wierman, Harchol-Balter, NSDI 2006, Open Versus Closed](https://www.usenix.org/legacy/event/nsdi06/tech/full_papers/schroeder/schroeder.pdf) | 동료 심사 학술 논문 | "for a fixed load, the mean response time for an open system model can exceed that for a closed system model by an order of magnitude or more", 비교는 두 모델의 load ρ를 같게 두고 수행, open 모델의 도착은 Poisson | 같은 ρ에서 비교하는 근거와 도착 모델 선택. 논문의 값은 평균 응답 시간이고 이 실험의 p95와 직접 대응하는 값 0건 |
| [Marc Brooker, Open and closed, omission and collapse](https://brooker.co.za/blog/2023/05/10/open-closed.html) | 실무자 사설(AWS 엔지니어), 위 논문을 인용한 해설 | "a closed benchmark running against a system which will be open in production could significantly under estimate the tail latency", 예시에서 p99 1 ms 미만 대 25 ms 초과 | 등간격 도착(고정 간격)이 꼬리 지연을 낮게 만든다는 한계 서술 |
| [Brendan Gregg, Active Benchmarking](https://www.brendangregg.com/activebenchmarking.html) | 실무자 사설(성능 분석 분야에서 널리 인용), 방법론 | "analyze the performance of all components involved using other tools, to identify the true limiter of the benchmark" | 패턴 차이가 아니라 워커 용량 차이인지 분리하기 위해 μ를 먼저 재고 실제 한계 요인(`docker stats`, throttle)을 run과 함께 기록 |
| [Wikipedia, M/D/1 queue](https://en.wikipedia.org/wiki/M/D/1_queue) | 백과사전(2차 자료, 교과서 공식 요약) | M/M/1의 평균 대기열 길이는 M/D/1의 2배 | 변동성이 큰 쪽의 대기가 길다는 방향만 사용(수치 예측에는 쓰지 않음) |
| [microservices.io, Saga](https://microservices.io/patterns/data/saga.html)와 [Enterprise Integration Patterns, Process Manager](https://www.enterpriseintegrationpatterns.com/patterns/messaging/ProcessManager.html) | 실무자 사설과 서적 저자 사이트 | "Since Orders and Customers are in different databases owned by different services the application cannot simply use a local ACID transaction", Process Manager는 "Use a central processing unit, a Process Manager, to maintain the state of the sequence" | 용어 정의는 ADR 보정 항목의 범위이며 이 절은 열람 사실만 기록. 이 하네스의 (a)는 중앙 상태를 둔 오케스트레이션 |

- 열람 0건: Garcia-Molina와 Salem 1987 본문(초록만), AWS saga-orchestration 규범 문서의 해당 문장 확인은 이 절에서 수행 0건
- 한계: 공식 문서의 in-progress 규칙은 "reconcile stale records"를 요구하지만 이 하네스는 stale 판정 시간 규칙 없이 "in-progress가 남아 있으면 단계를 다시 실행"(provider는 Request-Id로 재생, 로컬 효과는 자연 키)으로 단순화

### 토폴로지(서비스, 서버, database 배치)

| 구성 | EXP-183 하네스 | 이 하네스(EXP-192, #1259) | ATLAS 운영 코드(참고) |
|---|---|---|---|
| 서비스 process 실행 환경 | Python process 5개를 runner 컨테이너 1개에 모음 | Python 컨테이너 10개(orch 1, client 1, location, payment, ledger, notify 각 2 instance), JVM 0개 | JVM 1개(`atlas-application`), `atlas-inventory-location`을 켜면 JVM 2개(기본은 꺼짐) |
| PostgreSQL 인스턴스 | 2(오케스트레이터 1, 단계 서비스 4 database 공유 1) | 5(`pg-orch`, `pg-loc`, `pg-pay`, `pg-led`, `pg-ntf`), 인스턴스마다 database 1개 | 1(`atlas` database에 order, payment, settlement, inventory 모두), location을 켜면 `atlas_inventory` 별도 database 추가 |
| 같은 database를 쓰는 쌍 | 단계 서비스 4개는 같은 인스턴스의 다른 database라 연결과 transaction은 분리 | 0쌍(모든 서비스가 자기 인스턴스). 예외: (am) 변형에서 payment와 ledger가 `pg-pay` 하나를 씀(`pg-led`는 유휴) | order, payment, settlement, inventory가 같은 database. `applyPaymentResult`가 한 `transactions.execute`로 payment, 정산 기록, 재고 확정, 주문 PAID를 처리 |
| 오케스트레이터 | runner 안 process | `svc-orch` 1개(패턴 a, d), 패턴 c는 order 서비스 역할로 같은 컨테이너 | `ReservationWorkflowProcessor`와 `payment_recovery_job`이 같은 application JVM 안 durable workflow |
| 부하 생성기 | 서비스와 같은 컨테이너 | `svc-client`(cpuset 8-9) | k6 등 외부 |
| Kafka | broker 1대 | broker 3대 | 이벤트 로그 relay용 3 broker(ADR-0143) |

- 서비스 사이 FK와 transaction 공유는 이 하네스에서 (am) 외 0건
- 서비스 JVM 수는 하네스가 Python이라 0, 운영 코드의 JVM 수는 위 표의 코드 경계(`RemoteLocationClient`는 기본 꺼짐)를 읽은 값, 이 실험의 실행 0건

### 변형 (c2)와 하네스 변경

| 항목 | (c) | (c2) |
|---|---|---|
| inbox | 0개 | 소비자마다 `inbox(msg_id, state)`, msg_id는 `saga:이벤트 이름` |
| 마커와 효과 | 해당 0건 | reserve, release, ledger, notify는 마커 삽입(`ON CONFLICT DO NOTHING`)을 효과와 outbox 기록과 같은 transaction 첫머리에 둠. 충돌이면 commit만 하고 건너뜀 |
| 외부 호출(capture) | 해당 0건 | in-progress 마커 commit, provider 호출(provider는 Request-Id 멱등), 로컬 기록과 outbox와 같은 transaction에서 `DONE` |
| notify | 호출마다 카운터 증가, 자연 키 0건 | `notify_key(saga_id, step)` 고유 키를 먼저 삽입, 충돌이면 효과 0건 |
| partition key | orderId | orderId |

- 코드: `load-tests/saga-patterns/saga.py`의 환경 변수 `C_IDEMPOTENT`, `NOTIFY_KEY`(기본 0이라 EXP-183, (c) 동작 불변), `run.py`의 패턴 이름 `c2`
- notify의 한계: 이 하네스의 notify 효과는 로컬 DB 카운터라 효과와 키가 같은 transaction에 들어감. 실제 메일 발송 같은 외부 호출이면 capture와 같은 in-progress 규칙이 필요하고 이 하네스의 모델링 대상 0건
- 부하 생성기: 환경 변수 `ARRIVAL=poisson`(지수 분포 도착 간격, open 모델)과 `ARRIVAL_TICK_S`, 기본값 `fixed`는 기존 등간격 그대로
- 도착 시각 기록: 생성기가 늦어도 "도착해야 했던 시각"을 `created_at`에 적어 생성기 지연이 응답 시간에서 빠지지 않게 하고(coordinated omission 방지) 최대 지연을 `gen_lag_max`로 기록
- 한계: 도착은 10 ms 단위 tick마다 묶어 commit하므로 도착 시각 해상도가 약 10 ms, 생성기는 Python 단일 process, 서비스 시간이 일정하지 않은 점은 변동성(Kingman 공식의 변동 항)에 포함

### 측정 설계

| 단계 | 셀 | run 수 | 목적 |
|---|---|---:|---|
| S1 포화 처리율 `sat` | (a), (c), (c2), (d) 각 1(맨 앞), D-6에서 (a), (c2) 각 1(재현성) | 4 + 2 | 800 saga/s를 8 s 주입해 대기열을 비우지 않은 상태의 처리율 μ를 잼. μ = 완료 시각 10~90 분위 구간의 처리율, `sat_valid` = 그 구간의 모든 완료 시점에 도착한 수 − 완료한 수가 0 초과 |
| S2 같은 ρ burst `rho` | (a), (c), (c2), (d) 각 3 | 12 | Poisson 도착 λ = 0.5 × 앞 S1의 μ(앞 run 값, 재현성 run 제외), 60 s, 수렴 대기 180 s |
| S3 (d) X3 잔여 | (d) X3 | 3 | 교정 환경 누적 6(앞 절 3 + 3) |
| S4 c2 불변식 | (c2) X6, X7r, X3, X9 각 4 | 16 | 조건당 n=4 |
| S5 대조와 기준 | (c) X6, X7r 각 2, (a) X3, X9 각 2 | 8 | (c)의 중복 기제가 이 환경에서 재현되는지(대조), (a)의 T_conv 기준 |
| S6 경계 비교 | (a) 대 (am) X4, X5 각 3, base 각 2 | 16 | payment와 ledger 사이의 경계가 분리 database일 때와 같은 database 한 transaction일 때의 재시도와 복구 비용 |
| 합 | | 61 | |

- 창: D-5(S1 앞 4, S2, S3, S5의 (a) X3, X9, 약 39분), D-6(S4, S5의 (c) 대조, S6, S1 재현성 2, 약 39분). 각 창은 `acquire d192 55`로 창 전체를 한 번에 잡고, 창마다 스택 `down`과 release
- 순번: 호스트 잠금 순번 D → B → C → A 중 D. 다른 에이전트가 먼저 잡고 있으면 그 release 뒤에 acquire
- 생략(범위 밖 결정): 같은 절대 도착률의 Poisson 비교(`abs` 시나리오는 구현만, 실행 0건), (c2) X7, X8b, X11, burst 300/s. 재검토 조건은 같은 ρ 비교에서 (a)와 (c2)의 μ 차이가 2배 이상이라 절대 부하 차이가 결론을 가를 때
- 게이트: `run-gate.sh pre/warmup/start/end`와 `--strict-gate --gate-wait 120`. DIRTY 또는 DISCARD는 폐기 후 같은 셀 재시도(최대 3회)

### 가설과 판정 규칙(측정 전 고정)

| ID | 가설 | 판정 규칙 |
|---|---|---|
| Q1 | (c2)는 X6, X7r, X3, X9 모든 run에서 중복 효과 0, stuck 0, 불일치 0, `comp_bad` 0, `stock_leak` 0 | 16 run 모두 충족하면 ✓, 한 run이라도 어긋나면 ✗(어긋난 셀 기록). 0건이 n=4이면 run 단위 95% 상한은 정확식 1 − 0.05^(1/4) = 52.7%, saga 단위는 약 3/(4 × 완료 saga 수)이며 둘 다 함께 기재 |
| Q2 | (c)의 X6, X7r 중복(앞 절 1,128~1,145건)이 이 교정 환경에서도 재현되고 (c2)에서 사라짐 | (c) 대조 4 run 중 중복 saga가 1 이상인 run이 있으면 "재현", (c2) Q1 ✓이면 중복 제거 효과는 inbox와 notify 키 두 변경의 합(분리 실험 0건). (c) 대조에서 중복 0이면 Q1의 0건은 기제 부재로도 설명되어 인과 서술 금지 |
| Q3 | (c2)의 X3, X9 `T_conv` p95가 (a)의 1.5배 이내 | (a) X3, X9 각 2 run의 p95 최대 대비 (c2) 4 run의 p95 최대가 1.5 이하이면 ✓. X6, X7r은 (a)에 같은 주입이 없어 `미해당`(EXP-192 규칙 2 그대로) |
| Q4 | 같은 ρ=0.5 Poisson 도착에서 (c2)의 p95가 (a)의 0.5배 이하이고 위반 0 | (1) 각 run의 `inflight_growth`(부하 마지막 10 s 평균 in-flight − 앞 10 s 평균) ≤ 0.5 × λ이면 ρ < 1 확인, 초과하면 그 run은 ρ ≥ 1 인공물로 표기하고 λ × 0.7로 같은 셀 재실행. (2) 각 패턴 3 run 모두 stuck 0, 중복 0, 불일치 0. (3) 지연 p95의 (c2)/(a): run별 p95 중앙값의 비 ≤ 0.5이고 최악 비(c2 최대 대 (a) 최소) ≤ 0.5이면 ✓, 아니면 ✗. (c)와 (d)도 같은 식으로 계산해 기록, 판정 대상은 중복 0이 가능한 (c2) |
| Q5 | 규칙 2(대안의 `T_conv` p95가 (a)보다 50% 이상 짧고 위반 0)는 Q1, Q3, Q4가 모두 ✓일 때만 성립 | 하나라도 ✗면 불성립. 성립하면 ADR-0163 결정 4를 개정 후보로 올리고 ADR-0170 결정 1과 D-224를 수정, 단 ADR-0163 결정 2(C1 필요 조건)가 payment, ledger 서비스 분리를 막으므로 개정 확정이 아니라 후보 상향이며 확정 조건은 C1 트리거 충족. 불성립이면 결정 4 유지, ADR-0170과 D-224는 이 재실행의 수치만 갱신 |
| Q6 | (d) X3 stuck 0 | 교정 환경 누적 6 run 모두 stuck 0이면 R1 "재현 0건"을 6 run으로 갱신(상한 정확식 1 − 0.05^(1/6) = 39.3%). 1 run이라도 stuck이면 그 run의 `drain_s`, 시작 조건을 기록하고 R1을 `✗` |
| Q7 | μ 재현성 | 같은 패턴의 앞과 뒤 μ가 20% 이내면 "재현", 넘으면 λ는 앞 값 그대로 두고 비교 결과에 μ 변동을 병기(규칙 밖 판단) |
| Q8 | 어느 경계를 분리하면 saga 보상이 필요해지는가 | 판정 입력은 (a)와 (am)의 X4, X5(각 3 run)와 모든 run의 `release` 효과 수. (1) 불변식(stuck, 불일치, 중복) 0이면 두 변형 모두 복구, (2) `T_conv` p95와 statement, transaction, 재시도 횟수의 차이는 run별 값으로 표기(두 변형의 p95 범위가 겹치면 "차이 0건", A/A 하한은 같은 창의 워밍업 값), (3) 보상(`release`)이 일어나는 경계는 capture 거절(5%)이 reserve 이후에 오는 location와 payment 사이이며, ledger 경계는 capture 이후에 거절이 없어 보상 호출 0건인지 `release` 효과 수와 단계별 효과로 확인. 이 규칙은 숫자를 표기하는 것이며 ✓ 또는 ✗ 판정 대상이 아님 |

- 판정을 바꾸는 입력은 게이트 CLEAN run만. THROTTLED 표기 run은 꼬리 지연을 quota 효과로 분리해 표기
- 이 규칙에 없는 분기는 결과 절에 "규칙 밖 판단"으로 표기
- 도착 모델 한계: S2는 Poisson(open 모델), 앞 절의 burst 300/s는 등간격이라 직접 비교 대상 0건, 앞 절의 (a) burst 포화(완료 17,05x/18,000)는 이 설계가 분리하려는 요인

## #1259 재실행 결과

[#1259](https://github.com/Neo1228/ATLAS/issues/1259) 재실행. 앞 절들의 값과 판정은 그대로 두고 이 절에 추가. 위 "#1259 사전 등록" 절의 규칙을 그대로 적용, 결과 JSON은 저장소 밖 `~/.cache/atlas-ev-d192/results-1259`

### 창과 실행(#1259)

- 유효 run 61건(계획 61건 중 61건), 전부 게이트 CLEAN, 폐기 0건, `THROTTLED` 0건(`nr_throttled=0`, `nr_periods`가 0인 구성이라 quota 효과 부재의 확인이며 CPU 포화 부재의 근거는 아님)
- 측정 창 2개: 창 D-5(2026-12-13 17:52 시작, 1,977 s)에 S1 앞 4, S2 12, S3 3, S5 (a) 4 = 23 run, 창 D-6(20:18 시작)에 S4 16, S5 (c) 4, S6 16, S1 재현성 2 = 38 run
- 증거 전용 잠금 1회(측정 0 run, GUI 캡처 전용)는 아래 GUI 증거 절
- 창에 이르기까지: 측정 창 취득 6회 중 4회가 측정 0 run으로 끝남, 15:50 창은 기준선 호스트 load1 23.3으로 300 s 대기 후 `BASELINE_FAIL`, 16:12 창은 28.8로 900 s 대기 후 `BASELINE_FAIL`, 17:17 창은 기준선 통과(7.73) 뒤 부하 워밍업 8 윈도가 모두 UNSTABLE(`base` p95 28.8 → 7.6 s)이라 스택 정지, 19:36 창은 다른 실험의 컨테이너(`atlasexp=evb`)가 남아 `guard` 종료코드 6
- 규칙 밖 판단: 부하 워밍업 상한을 8에서 14 윈도로 올림(첫 윈도 폐기 후 3 윈도 안정은 그대로), D-5 창은 윈도 7에서 STABLE(범위 0.106, 기울기 0.004), D-6 창은 윈도 4에서 STABLE(범위 0.145, 기울기 0.041)
- 호스트 load1(run 시작, 기록만): 5.27~11.59, 61 run 중 29 run이 8 이상, VM load1 2.08~9.66. 워밍업 시작 시점의 CPU 상위 프로세스는 Colima VM(`com.apple.Virtualization.VirtualMachine`) 외에 보안 소프트웨어(`com.trendmicro.icore.es.systemextension`, `iCoreService`)가 각각 41.5~55.5%(합 약 100%)였고, 이 프로세스 부하는 창 시작 직후 워밍업 윈도 4개 지연의 변동과 같은 시간대에 관측(인과 확정 불가)
- 워밍업 B 창 윈도별 p95: 7.9, 1.9, 2.2, 2.1 s, D-5 창: 25.4, 5.5, 2.5, 2.3, 2.2, 2.0, 2.3 s

### S1 포화 처리율 μ

| 패턴 | run(idx) | μ saga/s(run별) | 유효(대기열 비지 않음) | 완료/주입 | 종료까지 s |
|---|---|---|---|---|---|
| (a) | 2(6002, 7402) | 109.4/104.1 | True/True | 6,388/6,388 ; 6,396/6,396 | 58.6/61.8 |
| (c) | 1(6001) | 233.5 | True | 6,371/6,371 | 31.6 |
| (c2) | 2(6003, 7401) | 222.2/150.9 | True/True | 6,370/6,370 ; 6,375/6,375 | 34.1/45.8 |
| (d) | 1(6004) | 255.5 | True | 6,394/6,394 | 42.8 |

- (a)의 μ는 앞과 뒤가 4.8% 차이로 재현, (c2)는 222.2 대 150.9로 32.1% 차이라 Q7 기준(20% 이내) 초과이며 λ는 앞 값(222.2)으로 고정(규칙대로), 두 run의 호스트 load1은 6.1과 10.2(기록만)이고 원인 확정 불가
- 앞 절 burst 300/s에 대입: 300/109.4 = ρ 2.7이라 (a)는 포화, (c) 300/233.5 = ρ 1.3, (d) 300/255.5 = ρ 1.2
- 말단 지연 산식: 부하 60 s 동안 쌓이는 양 ÷ 처리율로 구한 값은 (a) 약 105 s, (c) 약 17 s이고 재실행의 burst 지연 p95 (a) 96.7 s, (c) 18.3~19.6 s와 같은 크기. 앞 절 "(c) 지연이 (a)보다 80% 짧다"는 패턴 차이가 아니라 (a)만 ρ > 1이었던 차이로 설명(분리 시험이 아니라 산식 대조)
- (d)는 같은 산식으로 약 10 s가 기대되지만 관측 59~72 s라 이 산식으로 설명되지 않음, 원인 확정 불가

### S2 같은 ρ=0.5 Poisson burst

| 패턴 | λ saga/s | 완료/주입(run별) | stuck | 중복 saga | 불일치 | 지연 p50 s(run별) | 지연 p95 s(run별) | 지연 p99 s(run별) | in-flight 평균 | 증가량(마지막 10 s − 앞 10 s) | 생성기 지연 최대 s |
|---|---|---|---|---|---|---|---|---|---|---|---|
| (a) | 54.7 | 3,174 ; 3,236 ; 3,314 | 0/0/0 | 0/0/0 | 0/0/0 | 0.050/0.051/0.049 | 0.092/0.097/0.092 | 0.115/0.120/0.118 | 3/3/3 | 1/−1/−2 | 0.005/0.010/0.008 |
| (c) | 116.8 | 6,962 ; 7,059 ; 6,932 | 0/0/0 | 0/0/0 | 0/0/0 | 0.158/0.157/0.160 | 0.551/0.510/0.570 | 2.384/2.366/2.353 | 27/27/28 | 2/2/1 | 0.039/0.095/0.050 |
| (c2) | 111.1 | 6,626 ; 6,629 ; 6,662 | 0/0/0 | 0/0/0 | 0/0/0 | 0.160/0.163/0.158 | 0.465/1.303/1.054 | 2.399/2.473/2.896 | 24/31/29 | 0/1/−2 | 0.048/0.031/0.067 |
| (d) | 127.7 | 7,709 ; 7,678 ; 7,580 | 0/0/0 | 0/0/0 | 0/0/0 | 0.443/0.455/0.399 | 1.359/2.071/1.140 | 2.058/3.238/2.011 | 73/88/62 | −2/−54/8 | 0.031/0.040/0.032 |

- ρ < 1 확인: 12 run 모두 in-flight 증가량이 0.5 × λ 이하(최대 증가 (d) +8.2, 기준 63.9), 재실행 0건
- p95 비 (c)/(a): 중앙값 대 중앙값 5.98, 최악 6.21, 최선 5.28, (c2)/(a): 중앙값 11.43, 최악 14.19, 최선 4.82, (d)/(a): 중앙값 14.74
- 같은 ρ에서 (a)의 p95가 가장 짧고 (c)와 (c2)는 p50이 0.16 s로 (a) 0.05 s의 3배, 꼬리(p99)는 2.4~2.9 s로 (a) 0.12 s의 약 20배
- 한계: 같은 ρ 비교는 λ가 패턴마다 다름((a) 54.7, (c) 116.8), 같은 절대 도착률 비교(`abs`)는 실행 0건
- 생성기 지연: 생성기 지연 최대 95 ms는 (c)의 p95 0.55 s의 17%라 꼬리 지연의 일부일 수 있고 (a)의 최대 10 ms는 p95 0.09 s의 11%

### S4와 S5: (c2)의 불변식과 대조

| 패턴 | 시나리오 | run | stuck | 불일치 | 중복 효과 saga | 초과 효과 합 | `comp_bad` | 재고 누수 | `dup_skipped`(run별) | T_conv p95 s(run별) | 지연 p95 s(run별) |
|---|---|---:|---|---|---|---|---|---|---|---|---|
| (c2) | X3 | 4 | 0/0/0/0 | 0/0/0/0 | 0/0/0/0 | 0 | 0/0/0/0 | 0/0/0/0 | 0/0/0/0 | 11.74/11.63/12.08/11.89 | 9.96/10.40/10.01/10.51 |
| (c2) | X6 | 4 | 0/0/0/0 | 0/0/0/0 | 0/0/0/0 | 0 | 0/0/0/0 | 0/0/0/0 | 4,722/4,731/4,740/4,724 | - | 2.76/2.43/2.54/2.53 |
| (c2) | X7r | 4 | 0/0/0/0 | 0/0/0/0 | 0/0/0/0 | 0 | 0/0/0/0 | 0/0/0/0 | 4,514/4,551/4,513/4,541 | - | 2.78/2.40/2.62/2.39 |
| (c2) | X9 | 4 | 0/0/0/0 | 0/0/0/0 | 0/0/0/0 | 0 | 0/0/0/0 | 0/0/0/0 | 0/0/0/0 | 10.39/10.24/10.25/10.30 | 11.12/2.92/2.75/10.50 |
| (c) 대조 | X6 | 2 | 0/0 | 0/0 | 1,129/1,136 | 2,265 | 0/0 | 0/0 | 0/0 | - | 10.87/6.72 |
| (c) 대조 | X7r | 2 | 0/0 | 0/0 | 1,141/1,130 | 2,271 | 0/0 | 0/0 | 0/0 | - | 12.50/9.44 |
| (a) 기준 | X3 | 2 | 0/0 | 0/0 | 0/0 | 0 | 0/0 | 0/0 | 0/0 | 4.19/4.16 | 2.20/2.19 |
| (a) 기준 | X9 | 2 | 0/0 | 0/0 | 0/0 | 0 | 0/0 | 0/0 | 0/0 | 10.22/10.57 | 0.19/10.56 |
| (d) | X3 | 3 | 0/0/0 | 0/0/0 | 0/0/0 | 0 | 0/0/0 | 0/0/0 | 43/41/60 | 12.20/12.33/12.46 | 10.23/10.07/10.38 |

- 중복은 전부 `notify`의 초과 실행, (c) 대조 4 run 모두 1,129~1,141 saga(완료 saga의 94.2~95.5%)에서 재현, (c2) 16 run은 0건
- (c2) 0건의 상한: run 단위 0/4의 95% 상한 52.7%(정확식), saga 단위로는 셀당 완료 saga 합 X6 4,790, X7r 4,782, X3 4,783, X9 1,645이므로 3/n이 각각 약 0.063%, 0.063%, 0.063%, 0.18%
- 변경 효과의 분리: (c2)는 inbox와 notify 자연 키를 한 번에 넣은 구성이라 두 변경 중 어느 쪽이 중복을 없앴는지 분리 0건. notify 자연 키만 넣은 조건과 inbox만 넣은 조건은 실행 0건
- (d) X3: 교정 환경 누적 6 run(앞 3 + 이번 3) 모두 stuck 0, 95% 상한 39.3%

### S6 경계 비교: payment와 ledger의 database 분리

| 패턴 | 시나리오 | run | stuck/불일치/중복 | T_conv p95 s(run별) | statement/saga(run별) | transaction/saga(run별) | `release` 효과/saga(run별) |
|---|---|---:|---|---|---|---|---|
| (a) 분리 | base | 2 | 0/0/0 | - | 26.2/26.1 | 11.55/11.47 | 0.0418/0.0642 |
| (am) 합침 | base | 2 | 0/0/0 | - | 23.4/23.4 | 9.65/9.64 | 0.0434/0.0577 |
| (a) 분리 | X4 | 3 | 0/0/0 | 5.06/5.03/5.08 | 25.6/25.9/25.8 | 10.97/11.19/11.11 | 0.0567/0.0601/0.0501 |
| (am) 합침 | X4 | 3 | 0/0/0 | 5.01/5.07/5.10 | 23.1/23.1/23.2 | 9.35/9.42/9.43 | 0.0484/0.0544/0.0469 |
| (a) 분리 | X5 | 3 | 0/0/0 | 5.07/5.07/5.04 | 25.8/25.7/25.8 | 11.16/11.09/11.11 | 0.0475/0.0502/0.0467 |
| (am) 합침 | X5 | 3 | 0/0/0 | 5.03/5.06/5.05 | 23.1/23.1/23.0 | 9.36/9.34/9.31 | 0.0459/0.0418/0.0351 |

- 두 변형의 X4, X5 `T_conv` p95는 5.01~5.10 s로 겹쳐 차이 0건, 값은 `LEASE_S` 5 s(오케스트레이터 lease 만료)와 같은 크기라 복구 시간의 지배 요인은 경계가 아니라 lease
- 비용 차이는 한 번의 commit과 호출: (am)은 saga당 transaction 약 15%(11.1 → 9.4), statement 약 10%(25.8 → 23.1) 적음, base와 X4, X5 모두 같은 방향
- 보상(`release`)은 두 변형에서 saga당 0.035~0.064로 같은 크기이고 이는 capture 거절률 5% 전후(`md5(saga) % 100 < 5`)와 같은 값. 즉 보상 호출은 reserve(location)와 capture(payment) 경계에서만 생기고 payment와 ledger 경계는 합쳐도 분리해도 보상 호출 0건(ledger 단계에 거절 경로가 없는 하네스의 가정)
- 한계: (am)은 ledger 단계에 거절이 없다는 가정, 합친 쪽의 `X3`(provider capture 직후 kill)은 실행 0건, 분리 쪽 X3 2 run은 HTTP 재시도 `retry` 559~568건(합친 쪽 X3는 실행 0건)

### 가설 판정(사전 등록 규칙 그대로)

| ID | 판정 | 근거(건수) |
|---|---|---|
| Q1 (c2) 불변식 | ✓ | 16 run 모두 stuck, 불일치, 중복, `comp_bad`, 재고 누수 0. 상한은 위 S4 절 |
| Q2 (c) 중복의 재현과 (c2)에서 소멸 | ✓ (인과 분리 0건) | (c) 대조 4 run 모두 중복 1,129~1,141 saga, (c2) 16 run 0건. inbox와 notify 키 두 변경의 합 |
| Q3 (c2) `T_conv` p95가 (a)의 1.5배 이내 | ✗ | X3: (c2) 최대 12.08 s 대 (a) 최대 4.19 s, 비 2.89. X9: 10.39 s 대 10.57 s, 비 0.98(충족). X3 한 셀이 어긋나 불성립 |
| Q4 같은 ρ=0.5에서 (c2)의 p95가 (a)의 0.5배 이하 | ✗ | 중앙값 비 11.43(최선 4.82). (c) 5.98, (d) 14.74도 모두 0.5 초과이고 방향이 반대((a)가 가장 짧음). 위반 0, ρ < 1은 충족 |
| Q5 규칙 2 성립 | ✗ 불성립 | Q3, Q4 모두 ✗. ADR-0163 결정 4 유지 |
| Q6 (d) X3 stuck 0 | ✓ 결정(가정) | 교정 환경 누적 6 run 모두 0건, 상한 39.3% |
| Q7 μ 재현성 | (a) 재현, (c2) 32.1% 차이 | 규칙대로 λ는 앞 값 고정, 변동은 비교 결과에 병기 |
| Q8 경계 | 표기만 | 위 S6 절 |

- 규칙 밖 판단: 앞 절 "재실행 결과"의 R7 (나) "(c)가 burst 셀에서 성립해 개정 후보 상향"은 철회. 근거는 (a)의 포화 ρ 2.7과 같은 ρ에서의 역전(위 S1, S2)이며, 앞 판정 규칙 문구 자체는 그 시점에는 충족이었으나 비교가 패턴 차이를 분리하지 못했다는 점이 이번 측정으로 드러남
- 규칙 밖 판단: S6의 합친 변형 (am)은 지시 변경(경계 비교 추가)으로 사전 등록에 후속 추가했고 측정 전 커밋에 포함, 실행은 계획한 16 run 전부
- 규칙 밖 판단: 호스트 load1이 8 이상으로 시작한 run이 61 run 중 29 run(기록만)이라 이 run들을 별도 표기하지 않고 값만 기록. 같은 ρ 비교의 (a) 3 run은 호스트 load1 7.9~9.3으로 (c)의 6.6~7.8과 같은 범위
- X3 지연 해석(추정, 분리 시험 0건): (c2)와 (d)의 X3 `T_conv` p95 11.6~12.5 s는 `SESSION_TIMEOUT_MS` 10 s의 consumer group 재배정 대기와 같은 크기이고 (a)의 4.2 s는 HTTP 재시도와 lease 5 s의 합과 같은 크기

### 결론: 어느 경계를 분리하면 saga 보상이 필요해지는가

| 경계 | 이 실험의 수치 | 필요한 장치 |
|---|---|---|
| location 예약 ↔ payment capture | 보상 호출이 saga의 5% 전후(거절률)에서 발생, `release` 효과 0.035~0.064/saga | 보상(saga), 별도 database일 때만 |
| payment ↔ 외부 provider | X3(capture commit 뒤, 로컬 기록 전 kill)에서 provider 재생 필요, (a) 2 run에서 재시도 559~568건 | 외부 호출 멱등 키(보상이 아니라 재생) |
| payment ↔ ledger | 합치면 transaction 약 15%, statement 약 10% 감소, 복구 시간 차이 0건, 보상 호출 0건 | 보상 불필요, 순방향 재시도와 멱등 키 |
| ledger ↔ notify | 보상 호출 0건, notify는 효과 키가 없으면 중복(1,129~1,141 saga), 키를 두면 0건 | 자연 키 또는 inbox |

- 이 하네스에서 보상(saga)이 필요한 경계는 "앞 단계 효과를 취소해야 하는 실패 경로가 있는 경계" 하나(reserve와 capture)였고, 나머지 경계는 순방향 재시도와 멱등성으로 충분
- ATLAS 운영 코드 대응: 같은 DB의 `applyPaymentResult`는 로컬 ACID transaction이라 saga 보상이 필요한 경계 해당 0건. 필요한 경계는 별도 database의 location 호출(`RemoteLocationClient`, 기본 꺼짐)과 외부 PayPal 호출
- 한계: 합성 서비스, 실패 경로는 capture 거절 5%와 주입 kill뿐, 실제 서비스 시간 분포와 다름

### GUI 증거(#1259 재실행)

Grafana(공식 Image Renderer, 대시보드 `saga-recheck-192`)의 막대 패널 4개이며 입력은 `evidence_result` 표에 적재한 #1259 결과 JSON 61 run(막대 패널이라 시간 축 0개). 증거 전용 잠금 1회(측정 0 run)에서 캡처

![Grafana 포화 처리율](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/exp192-grafana-saturation-mu.png)

패턴별 포화 처리율 μ(sat run 평균): (a) 107, (c) 234, (c2) 187(222.2와 150.9의 평균), (d) 256 saga/s

sha256 `3891268b352d71231a09389a7827c81cfb8efb907cc85f088614cb99f5b2598d`

![Grafana 같은 ρ 지연](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/exp192-grafana-rho-latency-p95.png)

같은 ρ=0.5 Poisson 도착의 지연 p95(run 3개의 최소, 중앙값, 최대): (a) 91.8~96.6 ms, (c) 510~570 ms, (c2) 465 ms~1.30 s, (d) 1.14~2.07 s

sha256 `2f984e4b33df6a2031eadbe957f21c90ffc53a5ee7ec8168fa814b463f2325f8`

![Grafana T_conv 비교](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/exp192-grafana-tconv-p95.png)

주입 시각 이후 `T_conv` p95 최대: X3에서 (a) 4.19 s 대 (d) 12.46 s, (c2) 12.08 s, X4와 X5에서 (a)와 (am) 5.06~5.10 s, X9에서 (a) 10.57 s 대 (c2) 10.39 s

sha256 `bdc4630893d6ae9ac1af4728c32e03c3e13d6521d8c5c3603800a4039e56ee1f`

![Grafana 경계 비교](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/exp192-grafana-boundary-tconv.png)

X4, X5의 `T_conv` p95 최대, (a) 분리 database 5.08 s와 5.07 s 대 (am) 같은 database 5.10 s와 5.06 s

sha256 `1e4ede00725cc9a2f4fd413032cb6431e3e9cb7111885078c8af4e0722efb91a`

- 중복 효과 패널(패널 4)은 캡처했으나 `evidence-check.py`가 플롯 좌우 빈 구간(데이터가 왼쪽 2% 뒤에 시작, 오른쪽 18% 앞에서 끝남, 허용 8%)으로 거부해 게재 0건, 값은 위 S4 표의 (c) 대조 1,129~1,141 saga 대 (c2) 0건. 시나리오 열 9개 중 X6, X7r 두 열만 0이 아니어서 생긴 빈 구간이라 패널 SQL을 X6, X7r과 (c), (c2)로 좁힌 재캡처가 필요하며 실행 0건(증거 잠금 1회 사용)
- Jaeger, Kafka UI, flamegraph 미사용: 질문이 건수와 처리율 비교이고 측정 후 스택 정지 시점의 consumer group 화면은 데이터 0건

## 검증 상태

- 실행 run: #1259는 계획 61 run 중 61 run(전부 CLEAN, 폐기 0건, 측정 0 run인 시도 4회), 이전은 단계 1 유효 20 run(계획 54, 오염 20/20), 증거 창 추가 9 run, 재측정 유효 32 run(계획 51), 교정 환경 재실행 18 run(계획 18)과 판정 제외 증거용 1 run
- 결론 근거: 건수와 불변식(stuck, 중복, 불일치, `comp_bad`, `stock_leak`). 재실행에서 burst stuck은 (c) 3 run, (d) 3 run, (a) 1 run 모두 0건이고 사건률 95% 상한은 (c), (d) 각각 63.2%와 양립, (d0) X7r 중복 3/4 run, (d) 0/4 run(Fisher 양측 p=0.143); #1259: (c2) 16 run 위반 0건((c) 대조 4 run 중복 1,129~1,141 saga), 같은 ρ=0.5 지연 p95 (a) 0.092~0.097 s 대 (c) 0.510~0.570 s로 규칙 2 불성립, 결정 4 유지
- 하네스(`d-choreography-recheck/`): 재실행 중 코드 수정 0건, cpuset 분리와 `svc-client` 분리, 부하 워밍업, 시작 게이트, throttle 기록을 이 창에서 처음 실행해 확인(throttle은 quota 부재라 `nr_periods` 0); #1259: `c2`, `am`, `ARRIVAL=poisson`, `sat`, `rho` 추가(기본값은 EXP-183 동일), 환경 변수 `C_IDEMPOTENT`, `NOTIFY_KEY`, `MERGE_PAYLED`
- 실행 0건: (c)(c0) X7r, (c) X3, X8b, X11, base, X7, (c2) X7, X8b, X11, burst 300/s, (am) X3, 같은 절대 도착률 `abs`, notify 자연 키만 또는 inbox만 넣은 팔. 재검토 조건은 사전 등록 절의 범위 밖 결정과 `범위 밖 결정(재이행 후)` 표
- 한계: 환경 교정 항목을 한 번에 바꿔 항목별 효과 분리 0건, 호스트 load1이 시작 때 8 이상인 run이 #1255 재실행 18 run 중 11 run과 #1259 61 run 중 29 run(기록만), (c2) 포화 처리율 재현성 32.1% 차이, 같은 ρ 비교는 λ가 패턴마다 다름
- C1과 GUI 증거: C1은 `coupling-audit.py` 결과를 앞 절에서 인용하고 `trace`(PayPal Sandbox e2e)는 실행 0건, GUI 증거는 "#1259 재실행 결과" 절의 Grafana 4장(`publish.sh 1260`, `evidence-check.py` 통과 후 직접 열어 확인), 중복 패널 1장은 검사 거부로 게재 0건

## 참고 자료

- 저장소 내부: [EXP-183](EXP-183-saga-pattern-and-service-split-study.md), [EXP-186](EXP-186-saga-crash-point-enumeration.md), `load-tests/saga-patterns/saga.py`, `load-tests/event-platform/compose.kafka.yaml`
- 외부 문서(2026-12-13 열람): Azure Idempotent Consumer 패턴, microservices.io Idempotent Consumer와 Saga, Enterprise Integration Patterns의 Idempotent Receiver와 Process Manager, Schroeder 외 NSDI 2006 논문, Brooker 블로그, Gregg Active Benchmarking, Wikipedia M/D/1과 Kingman 공식, Grafana k6 open과 closed 모델 문서. 문장과 출처 유형은 "#1259 사전 등록" 절의 표
- 열람 0건: Garcia-Molina와 Salem 1987 본문, AWS saga-orchestration 규범 문서의 해당 문장
