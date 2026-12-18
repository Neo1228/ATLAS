# EXP-235: read model 분리와 네트워크 단절

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `S0/P0`

- 상태: 측정 완료, 실제 스택 단일 호스트, read model run 1회(41/41 통과), 단절 run 1회(95/95 통과)
- 날짜: 2026-12-18
- 관련: [#1363](https://github.com/Neo1228/ATLAS/issues/1363), [#1364](https://github.com/Neo1228/ATLAS/issues/1364), [ADR-0216](../02-decisions/adr/ADR-0216-remaining-boundary-classification-and-execution-units.md), [ADR-0220](../02-decisions/adr/ADR-0220-separate-runtime-execution-result.md), [ADR-0221](../02-decisions/adr/ADR-0221-readmodel-separate-runtime-result.md), [ADR-0167](../02-decisions/adr/ADR-0167-settlement-projection-event-driven.md), [ADR-0168](../02-decisions/adr/ADR-0168-catalog-search-read-model-event-sync.md), [EXP-232](EXP-232-separate-runtime-verification.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능 e2e와 정지 시험) |
| rate | 상품 쓰기 약 8건/s(생성 70%, 상태 전환 30%), 합성 분개 20건/s(항목 80건/s), 실제 checkout 구간당 1건 |
| VU/thread | 쓰기 흐름 1개 이벤트 루프(비동기 요청), 실제 checkout 순차 1 |
| duration | 구간당 정지 전 10초, 정지 약 70초(`DOWN_S=60` + DB 시작 + JVM 부팅), 정지 뒤 15초 |
| dataset | 상품 약 1,050개, 원장 항목 8,508개(판매자 24명: 가상 20명, 실제 checkout 4명) |
| 공식 | 공식 미적용 (부하 한계 탐색 0건) |
| 판정 | 유실 0, 초과와 중복 0, 원본 앱의 쓰기와 checkout 계속, 단절 뒤 중복 capture와 환불 0 |
| 한계 | 단일 호스트, run 1회, 단일 broker, 합성 분개는 SQL 픽스처, 시간 값은 host load 오염 구간 포함 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- [ADR-0216](../02-decisions/adr/ADR-0216-remaining-boundary-classification-and-execution-units.md) 실행 단위 조건표의 독립 DB 후보 3건 중 검색 read model과 정산 조회 투영은 실행 증거 0건
- [ADR-0220](../02-decisions/adr/ADR-0220-separate-runtime-execution-result.md) 한계 절: 네트워크 단절(응답 지연) 실행 0건
- 질문 1: 별도 JVM과 별도 PostgreSQL로 뜬 read model 두 종류가 쓰기 흐름 도중 정지와 시작을 거쳐 유실과 중복 없이 수렴하는가
- 질문 2: 그 정지 동안 원본 앱의 쓰기와 checkout이 계속되고 교차 모듈 transaction이 늘지 않는가
- 질문 3: 앱과 location runtime 사이 연결을 거절이 아니라 응답 없음(hang)으로 끊어도 checkout과 환불이 중복 없이 수렴하는가, 거절과 다르게 동작하는가

## 가설

- H1: read model 두 종류 모두 정지 구간 동안 이벤트가 Kafka에 쌓이고 시작 뒤 유실 0, 초과 행 0, 중복 행 0으로 수렴
- H2: 정지 동안 원본 앱의 상품 쓰기 전부와 실제 PayPal checkout이 성공(read model 동기 의존 0건)
- H3: 전용 DB를 비운 뒤 재색인 트리거로 복구되고 재실행은 `applied` 0건
- H4: location B 단절(hang, 거절, 응답 지연) 동안 checkout은 종결을 선언하지 않고 해제 뒤 같은 reservation으로 수렴, PayPal capture와 환불은 정확히 1건
- 반증 조건: 검증 항목 1건 이상 실패 시 해당 가설 기각

## 조건

- 구성(read model): 원본 앱 JVM 1개(변경 이벤트 relay와 정산 항목 relay 켬), 원본 PostgreSQL 18.6, 단일 broker Kafka 3.9.1, 검색 read model JVM과 전용 PostgreSQL, 정산 투영 JVM과 전용 PostgreSQL
  - 두 역할 JVM은 원본 앱과 같은 `Atlas-application` jar에 역할 설정만 다르게 준 호스트 프로세스(`-Xmx512m`, `atlas.scheduling.enabled=false`)
  - DB와 Kafka는 Docker 컨테이너, 호스트 포트로 통신(실제 TCP)
- 역할 설정 근거: `atlas.catalog.search-read-model.enabled`(`ProductSearchReadModelConfiguration`), `atlas.settlement.projection.enabled`(`SettlementProjectionConfiguration`, `SettlementProjectionConsumerConfiguration`), 기본값과 속성은 [operations-guide](../operations-guide.md)의 "정산 조회 투영"과 "상품 검색 read model" 절
- PayPal: 실제 Sandbox, stub와 fake provider 0건, 구매자 승인은 headless Chromium
- FX: `SYNTHETIC_FIXTURE` 1,400 KRW/USD 스냅샷([EXP-232](EXP-232-separate-runtime-verification.md)와 동일)
- 정지 방식: 역할 JVM `kill -9`, 직후 전용 PostgreSQL `docker stop -t 0`, 시작 순서는 DB(`pg_isready` 확인), JVM(`/actuator/health`)
- 정지 구간: `DOWN_S=60`초, 원본 앱과 Kafka와 원본 DB는 정지 0건
- 쓰기 흐름
  - 상품: 판매자 1명이 상품 생성과 `ACTIVE`/`INACTIVE` 전환(version 증가)을 약 8건/s로 호출, 밀린 요청을 한꺼번에 보내지 않는 속도 제어
  - 원장: 가상 판매자 20명 귀속 합성 분개(분개 1건과 항목 4건, 한 SQL)를 20건/s로 `settlement_entry`에 삽입, PayPal 경유 0건
  - 실제 checkout: 정지 구간마다 PayPal Sandbox 승인과 capture까지 1건(원장 항목 실제 생성)
- 트리거: 정산 조회 투영의 `settlement_entry_event_capture`(V41, 기본 `DISABLE`)를 실험 시작 시점에 켬, 투영 JVM은 해당 단계에서 topic 처음부터 소비
- 구성(단절): [EXP-232](EXP-232-separate-runtime-verification.md)와 같은 split-location 스택(location runtime 2개와 전용 PostgreSQL), 앱의 location B 호출만 Toxiproxy proxy `location-b`를 경유, 앱 timeout은 기본값(connect 250 ms, read 2초)
  - hang: `timeout` toxic(`timeout=0`, 요청 방향), 연결은 맺히고 응답 0바이트
  - refuse: proxy `enabled=false`(접속 거절)
  - latency: 응답 방향 지연 5,000 ms(앱 read timeout 초과), slow: 1,000 ms(read timeout 안쪽)
  - 단절 유지 `HANG_S=20`초
- 실행
  - read model: `REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 SKIP_BUILD=1 bash load-tests/readmodel-separation/run.sh`
  - 단절: `REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 SKIP_BUILD=1 PARTITION_FLOW=1 bash load-tests/split-location-e2e/run-local.sh`
- `measure-lock` 단독 보유, 시작 load1 기록: read model run 7.88(실행 중 최대 18.88), 단절 run은 기록 0건
  - host의 다른 프로젝트 부하로 spike가 12를 넘어 시간 값은 맥락용, 건수와 상태 판정은 시간 값과 무관
- 하네스: [`load-tests/readmodel-separation/`](../../load-tests/readmodel-separation/)(신규), [`load-tests/split-location-e2e/flow-location-partition.mjs`](../../load-tests/split-location-e2e/flow-location-partition.mjs)(신규)

## 별도 runtime 결과

### 검색 read model

| 단계 | 관측 |
|---|---|
| 기준선 | 상품 40건 생성, 마지막 쓰기에서 수렴까지 0.16초, 색인 지연 평균 0.16초, 최댓값 0.38초(JVM 지표 `catalog.search.index.lag`) |
| 정지 | read model JVM `kill -9`와 전용 DB 정지, 정지 구간(JVM 준비까지) 70.1초 |
| 정지 중 Kafka | consumer group lag 15에서 472로 증가(59초 시점) |
| 정지 중 원본 앱 쓰기 | 555건 전부 2xx(정지 전 91건, 후 29건도 전부 2xx), p95 41 ms(정지 전 44 ms, 후 15 ms) |
| 대조군(정지 없음) | 같은 쓰기 흐름과 구간 길이, 구간별 562건 전부 2xx, p95 53 ms |
| 정지 중 실제 checkout | PAID, 22.5초(대조군 17.4초), PayPal COMPLETED capture 1건 |
| 정지 중 원본 앱 공개 검색 | `GET /api/products/search` 표본 전부 200, 앱 health 전부 200 |
| 시작 | DB 시작에서 JVM 준비까지 6.1초, JVM 준비 시점 consumer lag 0, lag 30 이하까지 1.0초 |
| 색인 지연(재시작 뒤 JVM) | 평균 32.7초, 최댓값 69.7초(정지 길이와 같은 규모, 쌓인 이벤트의 나이) |
| 재시작 뒤 이벤트 처리 | 수신 584건 중 반영 469건, version 규칙으로 무시 115건, 실패 0건 |
| 수렴 | 원본 `product` 515행과 `product_search` 515행이 `(product_id, version, status, name)`까지 일치 |
| 유실, 낡은 version, 값 불일치, 초과 행 | 0, 0, 0, 0 |
| 중복 행 | 0(행 수 515, 고유 `product_id` 515), 수렴 뒤 consumer group lag 0 |
| DB 유실 시뮬레이션 | `TRUNCATE product_search` 뒤 재색인 `scanned=1051`, `applied=1051`, 재실행 `applied=0` |

### 정산 조회 투영

| 단계 | 관측 |
|---|---|
| 기준선 | 합성 분개 420건과 실제 checkout 1건, 마지막 쓰기에서 수렴까지 1.4초, 실제 capture의 원장 항목이 투영에 같은 수로 도달 |
| 정지 | 투영 JVM `kill -9`와 전용 DB 정지, 정지 구간 67.4초 |
| 정지 중 Kafka | consumer group lag 80에서 4,583으로 증가(56초 시점) |
| 정지 중 원본 쓰기 | 합성 분개 1,705건 전체(발행 구간 포함) SQL 오류 0건, 실제 checkout PAID 14.7초와 capture 1건 |
| 시작 | DB 시작에서 JVM 준비까지 6.2초, JVM 준비 시점 lag 0, lag 30 이하까지 1.1초, 마지막 쓰기에서 수렴까지 0.3초 |
| 투영 지연(재시작 뒤 JVM) | 최댓값 67.2초 |
| 수렴 | 원장 항목 8,508개와 투영 항목 8,508개, 판매자 24명 모두 잔액(지급 예정, 유보, 수수료)과 항목 수 일치 |
| 불일치, 중복, drift | 판매자 불일치 0, 중복 항목 0(고유 `ledger_entry_id` 8,508), `settlement_projection_drift` 0 |
| 이벤트 없는 항목 | 0건(트리거를 실험 시작에 켠 결과) |
| 끄는 순서 첫 단계 | 트리거 `DISABLE` 뒤 합성 분개 70건: 원장 항목 280개 증가, 이벤트 행 8,508 유지, 투영 8,508 유지 |

- 앱 DB transaction 나이 표집: 786회 중 최댓값 24 ms, 1,500 ms 이상 0회(정지 구간 포함)
- 교차 모듈 transaction 정적 건수: 실행 전과 후 `tx-static` 출력이 동일(md5 일치), application 16영역 중 4, order 156영역 중 4, catalog 46영역 중 0
  - 이 PR이 `Atlas-*/src/main` 코드를 바꾸지 않으므로 변화 0건이 기대값, 읽기 모델 클래스가 교차 모듈 영역에 없음을 함께 확인
- 별도 runtime 검증 항목 41건(`C0` 3, `C1` 12, `C1c` 2, `C2` 5, `S0` 4, `S1` 12, `S2` 2, `X1` 1), 통과 41

### 이번 run에서 발견한 하네스 결함 3건

- 정산 투영: 트리거를 켜기 전에 만든 실제 checkout의 원장 항목 4건이 투영에 없어 수렴 판정 실패(서비스 결함 아님, [operations-guide](../operations-guide.md)의 backfill 절차 대상). 트리거를 실험 시작에 켜도록 수정
- 쓰기 흐름: 동기 `docker` 호출이 이벤트 루프를 막은 뒤 밀린 요청이 한꺼번에 나가 앱의 load shedding(503 `LOAD_SHED`)이 600건 중 27건 발생. 호출을 비동기로 바꾸고 밀린 tick을 합치지 않도록 수정, 수정 뒤 실패 0건
  - 이 원인 판단은 실패가 전부 정지 시각 0초에 몰려 있다는 관측과 수정 뒤 재현 0건에 근거하고, 앱 쪽 원인을 배제하는 직접 시험 0건
- 단절 흐름: location 명령 표 조회 SQL의 컬럼명 오류로 첫 단절 run이 중간에 중단(서비스 결함 아님), 수정 뒤 재실행

## 네트워크 단절 결과

시나리오마다 새 seller, SKU, 분할 checkout(A 2, B 2), 단절은 location B 호출만 20초 유지

### 구매자 취소 도중 단절(PayPal 호출 0건이 기대값)

| 항목 | hang | refuse | latency 5,000 ms | slow 1,000 ms |
|---|---|---|---|---|
| 취소 요청 응답 | HTTP 200 `CANCEL_PENDING`, 2,225 ms | HTTP 200 `CANCEL_PENDING`, 134 ms | HTTP 200 `CANCEL_PENDING`, 2,238 ms | HTTP 200 `CANCELLED`, 1,160 ms |
| 단절 구간 checkout | `CANCEL_PENDING` 유지 | 동일 | 동일 | 첫 표본부터 `CANCELLED` |
| 단절 구간 process | `PENDING`, `attempts=0`, `REMOTE_RELEASE_PENDING` | 동일 | 동일 | `DONE` |
| 해제 뒤 수렴까지 | 4.6초 | 15.8초 | 2.7초 | 0.1초 |
| 최종 process | `DONE`, 78/78, `attempts=1` | 동일 | 동일 | 동일 |
| location 명령 상태 | A와 B `RELEASED`, 오류 코드 0건 | 동일 | 동일 | 동일 |
| 재고, reservation | A와 B 재고 원복(reserved와 claimed 0), B reservation `RESERVED`/`CLAIMED` 잔존 0 | 동일 | 동일 | 동일 |
| PayPal, 환불, 분개 | 0건 | 0건 | 0건 | 0건 |
| 같은 취소 key 재호출 | 200 `CANCELLED`, 재고 불변 | 동일 | 동일 | 동일 |

- 읽기 timeout(2초)이 hang과 latency 5,000 ms의 응답 시간을 같은 값(약 2.2초)으로 잘랐고, 거절은 134 ms에 즉시 반환
- 세 단절 방식 모두 process는 종결하지 않고 `REMOTE_RELEASE_PENDING` 대기, 단절 구간 `attempts`는 0으로 유지되어 `FAILED` 전이 0건
- hang과 거절의 차이는 취소 요청 응답 시간뿐, process 상태와 `attempts` 값과 최종 결과가 동일
  - 해제 뒤 수렴 시간(4.6초 대 15.8초)은 각 1회 측정이고 호스트 부하와 복구 worker의 poll 시점에 좌우되므로 방식 차이 해석 제외
- slow(1,000 ms)는 read timeout 안쪽이라 실패 없이 느려지고 취소가 그 자리에서 `CANCELLED`

### 승인 뒤 claim 도중 단절(hang)

| 항목 | 값 |
|---|---|
| 승인 return 응답 | HTTP 200 `PAYMENT_PENDING/AUTHORIZED`, 4,667 ms |
| 단절 구간 | checkout `PAYMENT_PENDING` 유지, PAID 표본 0건, workflow `RESERVED` |
| 해제 뒤 PAID까지 | 3.4초 |
| 최종 | `payment_attempt` `CAPTURED`, PayPal COMPLETED capture 정확히 1건, workflow `CLAIMED`, A와 B claimed=할당과 reserved 0 |
| process | `DONE` 63/63, `attempts=1` |
| ledger | capture 분개 합=결제 금액, 불균형 0 |

### PAID 주문의 B 부분 취소 도중 단절(hang)

| 항목 | 값 |
|---|---|
| 취소 요청 응답 | HTTP 200, 4,530 ms, 환불 결제 `COMPLETED` |
| 단절 구간 | PayPal 환불 `COMPLETED`, B 재입고 `PENDING`(재입고만 대기) |
| 해제 뒤 수렴까지 | 5.0초 |
| 환불 | `order_refund_request` 1건, `payment_refund_operation` 1건 `COMPLETED`, PayPal COMPLETED refund 정확히 1건 |
| 재입고 | restock 키 1건 `COMPLETED`, location B restock ledger 증가 1(취소 수량과 동일), 4초 뒤에도 재고 불변 |
| 같은 key 재호출 | HTTP 200 |
| location A | 재고 불변(B 단절의 영향 0건) |

- 단절 run 검증 항목 95건(취소 4종 각 13건, 승인 뒤 claim `P-hang` 8, 환불 `R-hang` 9, 두 주문 준비 단계 `S0` 4와 `S1` 12와 `S2` 9, 표집 `X1` 1), 통과 95
- 앱 DB transaction 나이 표집: 456회 중 최댓값 7 ms, 1,500 ms 이상 0회(단절 구간 포함)

## 해석

- H1 지지: 검색 read model과 정산 조회 투영 모두 정지 동안 Kafka에 이벤트가 쌓이고 시작 뒤 유실 0, 초과 0, 중복 0으로 수렴
  - 정산은 원장 8,508항목, 판매자 24명 잔액까지 일치하고 `drift` 0
  - 중복 행 0은 `product_search.product_id`와 `settlement_projection_entry.ledger_entry_id`가 고유 키인 구조와 관측이 함께 근거
- H2 지지: 정지 동안 원본 앱의 상품 쓰기 555건과 실제 PayPal checkout이 모두 성공, 대조군과 같은 수준
  - 정지 중 원본 앱 공개 검색(`/api/products/search`)이 read model과 별개 경로라 영향 0건
- H3 지지: 전용 DB 유실은 재색인으로 복구, 재실행 멱등
- H4 지지: 세 단절 방식 모두 결과를 확정하지 않고 대기, 해제 뒤 같은 reservation으로 수렴, PayPal capture와 환불 1건
- 정지(거절)와 hang은 앱 입장에서 같은 "원격 결과 불확실" 분류로 대기하고 재시도 횟수에 계산되지 않음, 차이는 응답 시간(134 ms 대 2.2초)

## GUI

패널 PNG는 같은 스택의 Grafana와 공식 image renderer로 만든 작업 폴더의 파일이며 이 PR에 포함하지 않고 게시 단계에서 올림

- `exp235-catalog-product-rows.png`: 상품 행 수, 원본 DB와 read model DB의 DB 직접 집계. 정지 구간에 read model 선이 평평하게 멈추고(전용 DB 정지 구간은 선이 끊김) 시작 뒤 원본과 같은 값으로 점프
- `exp235-catalog-catalog-jvm-db-up.png`: read model JVM `up`과 전용 DB `pg_up`. 두 선이 0으로 내려갔다 올라오고 원본 앱 JVM은 1 유지
- `exp235-catalog-index-lag.png`: 재시작 뒤 JVM의 색인 지연 최댓값과 평균
- `exp235-catalog-app-writes.png`: 원본 앱 상품 쓰기 요청 속도, 정지 구간에도 이어짐
- `exp235-settlement-ledger-rows.png`: 원장 항목 수, 투영 DB와 원본 DB. 투영 선이 정지 구간에 평평하다가 시작 뒤 합류
- `exp235-settlement-projection-jvm-db-up.png`: 투영 JVM `up`과 전용 DB `pg_up`
- `exp235-partition-location-stock.png`: 단절 run 종료 시점의 location별 재고 표
- `exp235-partition-location-restock.png`: location B에 도착한 restock 표, 취소 수량 1건이 한 행으로만 기록

## 검증

- 1차 smoke: 검색 read model만 25초 정지로 실행해 19/20, 실패 1건은 정지 구간 쓰기 503 2건(원인 기록 필드 추가 전)
- 2차 run: 두 단계 전체 32/38, 실패 6건은 위 하네스 결함(트리거 시점, 이벤트 루프 막힘)
- 3차 시도: 중간에 Colima VM이 호스트 메모리 압박으로 내려가 중단, 결과 폐기, VM 재시작 뒤 재실행
- 최종 run: 41/41, 종료 코드 0
- 단절 run: 첫 시도 SQL 컬럼 오류로 중단, 수정 뒤 95/95, 종료 코드 0
- 같은 스택에서 [EXP-232](EXP-232-separate-runtime-verification.md)의 `flow-location-stop-release.mjs`는 공용 도구(`stack.mjs`)로 옮긴 뒤 재실행해 40/40 통과(EXP-232 최종 run과 같은 건수), 시험 0.5초 간격 transaction 나이 최댓값 36 ms
- 결과 파일과 로그: 저장소 미포함(실험 산출물 커밋 기준), 수치의 정본은 이 문서의 표

## 한계

- 단일 호스트, run 1회, 시작 load1 7.88에 실행 중 최대 18.88, 시간 값은 맥락용
- 단일 broker Kafka라 broker 장애와 3 broker의 ISR 구성은 범위 밖
- 합성 분개는 SQL 픽스처(실제 capture 4건과 섞임), 판매자 편중과 대량 backlog의 수렴 시간 주장 0건
- 정지는 SIGKILL과 즉시 정지, 정상 종료(SIGTERM) 경로와 정지 도중 DB만 정지하는 조합 실행 0건
- 정지 구간 60초 1조건, 이벤트 보관 기간(72시간)을 넘는 정지와 그 경우의 재색인 의존은 실행 0건(전용 DB 유실 시 재색인만 실행)
- rollback 중 relay와 read model flag를 끄고 앱을 재시작하는 단계와 `scripts/db/rollback/V41__undo_settlement_entry_event_outbox.sql` 실행 0건, 정산은 트리거 `DISABLE` 단계까지만 실행
- 단절은 location B 한 곳, app PostgreSQL 단절은 실행 0건(우선순위에 따라 location 경계를 먼저 실행하고 DB 경계는 시간 문제로 제외)
- 단절 run은 시작 load1 기록 0건, 각 방식 1회라 수렴 시간 차이의 방식 귀속 판단 제외
- 앱의 읽기 timeout 2초 기본값에서만 관측, timeout을 늘린 구성과 단절이 20초보다 훨씬 긴 경우는 실행 0건
- 한 구성(수량 4, 단가 1,000원, location 2곳)만 실행

## 결론

- 두 read model은 별도 JVM과 별도 PostgreSQL로 실행되고 쓰기 흐름 도중 정지와 시작에서 유실과 중복 없이 수렴
- 정지 동안 원본 앱의 쓰기, 공개 검색, 실제 checkout은 영향이 없었고 교차 모듈 transaction 정적 건수는 그대로
- location 단절은 hang과 거절과 지연 모두 같은 대기 경로로 수렴하고 PayPal capture와 환불은 1건
- 결정은 [ADR-0221](../02-decisions/adr/ADR-0221-readmodel-separate-runtime-result.md)

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| 검색 read model JVM과 DB 정지 뒤 유실 0과 중복 0 수렴 | 상품 515행 대조(C1 12항목) | 측정 1회 |
| 정지 동안 원본 앱 쓰기 555건 전부 성공, 실제 checkout PAID | C1, 대조군 C1c | 측정 1회 |
| 전용 DB 유실은 재색인으로 복구, 재실행 `applied=0` | C2 5항목 | 측정 1회 |
| 정산 투영 JVM과 DB 정지 뒤 8,508항목과 판매자 24명 잔액 일치, drift 0 | S1 12항목 | 측정 1회 |
| 트리거 `DISABLE` 뒤 이벤트와 투영 불변 | S2 2항목 | 측정 1회 |
| 이 PR의 코드 변경 0건이라 교차 모듈 transaction 건수 불변 | `tx-static` 전후 출력 동일 | 정적 건수 |
| location B hang, 거절, 지연 단절 뒤 취소가 `CANCELLED`로 수렴, PayPal 호출 0건 | 단절 run C 시나리오 | 측정 1회 |
| 승인 뒤 claim hang에서 capture 1건, PAID 수렴 | P 시나리오 | 측정 1회 |
| 환불 도중 B hang에서 PayPal 환불 1건, B 재입고 1회 | R 시나리오 | 측정 1회 |
| hang과 거절은 응답 시간만 다르고 process 상태와 `attempts`가 동일 | C 시나리오 표집 | 측정 1회 |
| app PostgreSQL 단절 | 실행 0건 | 범위 밖 |

## 검증 상태

- 실행: 별도 runtime 41/41과 단절 95/95 통과(최종 run 각 1회), 앞선 시도의 실패는 하네스 결함 수정 뒤 재실행
- 범위: 검색 read model과 정산 투영의 JVM과 전용 DB `kill -9` 정지와 시작, location B의 hang과 거절과 지연 단절
- 실행 0건: app PostgreSQL 단절, flag 끔과 앱 재시작 rollback, 정상 종료 정지, 3 broker 구성
- 시간 값: host load 오염 구간 포함, 맥락용
- 증거: Grafana 패널 PNG 8장은 작업 폴더의 파일, 게시는 PR 단계
