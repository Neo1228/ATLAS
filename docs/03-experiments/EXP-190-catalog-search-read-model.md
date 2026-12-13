# EXP-190: 상품 검색 read model 동기화와 저장소 후보 비교

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — 추가할 행은 최종 보고에 기재(부모가 일괄 갱신)

- 상태: ✓ 완료(부분, 2차 측정 창 포함), 사전 등록은 측정 전 커밋(`afaac863`, 원격 브랜치에 먼저 push), 결정은 [ADR-0168](../02-decisions/adr/ADR-0168-catalog-search-read-model-event-sync.md)에 반영, 실행하지 못한 칸은 `범위 밖 결정` 표에 이유와 재검토 조건 기록
- 날짜: 2026-12-11
- 관련:
  - [#1251](https://github.com/Neo1228/ATLAS/issues/1251), 상위 [#1249](https://github.com/Neo1228/ATLAS/issues/1249)
  - [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md), [EXP-123](EXP-123-product-search-candidate-pruning-at-scale.md), [EXP-126](EXP-126-product-search-common-gram-top-tier.md), [EXP-135](EXP-135-product-search-http-mixed-load.md)
  - [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [ADR-0143](../02-decisions/adr/ADR-0143-kafka-ha-and-buffer.md)

## 문제

- 현행 상품 검색: 쓰기 DB(PostgreSQL)의 `product` 테이블 조회, `ProductRepository.searchPublic`(n-gram GIN, EXP-126의 단계 탐색)
  - 읽기 부하와 쓰기 부하의 공유 자원: 같은 PostgreSQL 인스턴스, 같은 Hikari pool, 같은 JVM
- 기존 근거는 단일 DB 쿼리 지연(EXP-123/126, 30만 건 S p95 139.6 ms)과 혼합 부하 HTTP 한 경로(EXP-135)이고, 검색 부하가 상품 변경 쓰기 API 지연에 주는 영향, 검색 전용 저장소의 색인 lag, 순서 역전 후 정합, 재색인 소요는 측정 이력 0건
- 한 문장 문제: 상품 변경 이벤트(outbox → Kafka 3 broker)로 검색 전용 저장소를 갱신하면 검색 p95, 쓰기 경로 영향, 색인 lag, 정합이 현행보다 나아지고 그 이득이 추가 구성요소 비용을 넘는가

### 사전 등록 시점에 알고 있던 것

- 위 기존 EXP 3건의 SQL 단위 지연과 `searchPublic`의 구조. 이 실험의 어떤 후보도 실행 0건
- 구현 완료 항목: 상품 변경 outbox(V43), relay, indexer(측정 당시 별도 Boot 모듈 `atlas-catalog-search`, 이후 `atlas-catalog` 안으로 합침), 검색 저장소 후보 2종의 Repository 코드와 통합 테스트(version-gated upsert, Kafka 소비 중복·역전 수렴)
- 구현 중 발견한 결함 1건: 신규 `product.version` 열 추가 뒤 `ProductRepository`의 native 쿼리 열 목록 누락으로 `CatalogIntegrationTest` 7건 실패. 열 목록에 `version` 추가로 수정(커밋 `c7d915b4`)
- 호스트: Colima VM 12.6 GiB 메모리, 10 vCPU(다른 에이전트와 공유, 측정 잠금으로 직렬화)

## 트래픽 가정

상위 이슈 공통 가정(#1249)과 #1251 가정을 동일 적용, 모든 행은 `✓ 결정(가정)`

| 항목 | 값 | 산식·근거 | 재검토 조건 |
|---|---|---|---|
| 상품 수(가정) | 1,000만 건 | #1251 | 실제 카탈로그 규모 확인 시 |
| 상품 수(측정) | 300,120건(축소 비율 1/33.3) | EXP-123/126 생성기(`product-search-scale.sql`, n = 300000 + 고정 입력 120)와 같은 카탈로그라 현행 SQL 기준선 존재. 1,000만 건은 `product` 약 9.3 GiB, GIN 약 1.4 GiB(EXP-123 크기 표 × 33.3)로 컨테이너 2 GiB 초과, 이 호스트의 Colima VM(12.6 GiB, 다른 작업과 공유)에 후보 3개와 Kafka 3 broker 동시 기동 불가 | 판정이 후보 간 순위 차이 20% 이내로 갈리면 300만 건(1/3.3)으로 재측정 |
| 상품 변경 | 평균 5건/s, peak 50건/s | #1251 | 실제 변경량 측정 시 |
| 검색 peak | 500건/s | #1251: 상품 조회 peak 5,000건/s × 10% | 실제 검색 비율 측정 시 |
| burst | peak의 3배 60초(쓰기 150건/s, 검색 1,500건/s) | #1249 | 실제 burst 관측 |
| partition | 12, replication factor 3, `min.insync.replicas` 2, 보관 72시간 | #1249, ADR-0143 | 실측 consumer 처리량 100건/s 미만 |
| 저장소 서버 크기 | 후보마다 4 vCPU, 컨테이너 메모리 2 GiB, JVM 후보는 힙 상한을 명시(OpenSearch 1 GiB) | 후보 간 자원 조건 통일 | 후보별 메모리 사용량이 상한의 90%를 넘으면 상한을 올려 재측정 |

## 후보

| 기호 | 후보 | 구성 | 같은 데이터를 두는 곳 |
|---|---|---|---|
| A | 현행 PostgreSQL 검색 | 앱 JVM이 쓰기 DB `product`를 `searchPublic`으로 검색 | 쓰기 DB |
| B | 별도 PostgreSQL 투영 | indexer JVM(측정 당시 별도 Boot 모듈 `atlas-catalog-search`, 힙 512 MiB)이 Kafka를 읽어 별도 PostgreSQL `product_search`를 갱신·검색. 쿼리는 `searchPublic`을 투영 table에 옮긴 것이고 n-gram 함수는 V14 사본 | 별도 PostgreSQL 18.6 |
| C | OpenSearch 2.19.1 한 노드 | 별도 indexer JVM이 같은 topic을 다른 consumer group으로 읽어 OpenSearch에 색인·검색. 힙 1 GiB, 샤드 1, 복제 0. version-gated upsert는 외부 version(`version_type=external`) | OpenSearch |

- PostgreSQL read replica: 후보에서 제외, 별도 PostgreSQL 투영(B)이 대체
  - 이유: replica는 쓰기 DB의 WAL을 그대로 복제해 `product` 전체와 GIN을 같은 크기로 하나 더 두는 방식, 검색 질의 비용(CPU, GIN 읽기)은 A와 동일하고 읽기가 쓰기 DB 밖으로 나가는 효과만 추가, 이 실험의 질문(이벤트로 동기화하는 read model)에 직접 답하는 후보는 B
  - 재검토 조건: B 판정이 `✗`이고 A의 쓰기 영향 H1이 성립하면 replica를 추가 후보로 측정
- C의 순위: PostgreSQL n-gram 점수와 불일치(한글 형태소 plugin 없이 ngram tokenizer 2~3 글자, `minimum_should_match` 40%). 라벨 질의 64건의 상위 5건 일치율을 별도 측정

## 가설과 판정 규칙

실행 전에 쓴 절, 측정 뒤 지표나 판정 기준 변경 금지, 변경이 필요하면 "사전 등록과 달라진 점"에 이유와 함께 기록

| 가설 | 반증 기준(하나라도 해당하면 기각) |
|---|---|
| H1. 검색 읽기가 쓰기 경로를 압박(쓰기 API 지연 증가) | 쓰기 50건/s 동시 부하에서 A의 상품 변경 API p95가 검색 0건/s일 때의 1.5배 이하(2회 run 모두) |
| H2. 후보의 검색 p95가 100 ms 이하(500건/s) | 2회 run 중 하나라도 p95 > 100 ms 이거나 오류율 > 0.1% 이거나 dropped iterations > 1% |
| H3. 색인 lag p99가 5초 이하(쓰기 50건/s, 검색 500건/s 동시) | B 또는 C가 lag p99 > 5 s. lag은 outbox 행의 `occurred_at`부터 저장소 upsert 반환까지 |
| H4. 중복과 순서 역전 뒤 최종 상태가 원본과 일치 | 주입 후 원본 대비 어긋난 상품 1건 이상(B, C 각각, version/status/onlineAvailable 비교) |
| H5. 장애 뒤 회복 | indexer 60초 중지, broker 1대 60초 중지, burst 3배 60초 각각에서 재개·복구 뒤 consumer group lag 0까지 120초 초과, 또는 어긋난 상품 1건 이상 |
| H6. 이벤트 로그 replay가 원본 전체 스캔보다 빠름 | replay(72시간 안, topic에 30만 건) 소요 ≥ 전체 스캔(재색인 트리거, 측정 당시 `POST /internal/reindex/scan`) 소요(B, C 각각) |

### 판정 규칙

- 도입 후보 `✓`: B 또는 C 중 H2, H3, H4, H5가 모두 성립하고, A가 H2에서 반증되었거나 H1이 성립한 경우. 둘 다 성립하면 메모리·운영 구성요소가 적은 쪽(B)을 우선하고, B의 p95만 100 ms를 넘고 C가 넘지 않을 때 C
- 현행 유지 `✓ 결정(가정)`: A가 H2에서 반증되지 않고 H1이 기각된 경우. 재검토 조건의 수치는 ADR-0168에 기재
- 관련도 일치율: B는 라벨 질의 64건의 상위 5건이 A와 64/64 일치 필요(같은 SQL). C는 일치율 기록, 채택 시 관련도 규칙 차이를 ADR에 기재
- 시간 값은 맥락용, 결론은 건수와 불변식. 호스트 load average(1분)를 run마다 기록하고, 시작 시 load1 12 초과 run은 `오염`으로 표시해 재실행

### run 수

| 측정 | run | 구성 |
|---|---|---|
| 기준 쓰기 | 2 | 쓰기 50건/s 60초, 검색 0건/s |
| 검색 p95 (A, B, C) | 후보마다 2 | 검색 500건/s 60초 + 쓰기 50건/s 동시. 순서 A,B,C,A,B,C(교대) |
| 중복 주입, 순서 역전 주입 | 각 1 | 아래 장애 절차. 건수 검증이라 반복 1 |
| indexer 중지 | 1 | 쓰기 50건/s 중 60초 |
| broker 1대 중지 | 1 | 쓰기 50건/s 중 60초 |
| burst 3배 | 후보마다 1 | 쓰기 150건/s + 검색 1,500건/s 60초 |
| 재색인 | B, C 각 1 | 전체 스캔 대 replay |

## 데이터와 방법

- 원본: 쓰기 DB에 EXP-123 생성기로 300,120건, `ONLINE_STORE` 노출·`ACTIVE` 비율은 생성기 분포(INACTIVE 4%, 미노출 5%). `product.version`은 시드 전에 기본값 1로 설정(외부 version 0 회피)
- hot set: API로 만든 상품 1,000건(쓰기 부하 대상, 변경 4단계 순환 INACTIVE, ACTIVE, 채널 false, 채널 true)
- 검색 부하: `load-tests/catalog-search/mix.js`(64 라벨 질의, limit 5, constant-arrival-rate) 재사용
- 쓰기 부하: `load-tests/event-platform/b-catalog-read-model/k6/write.js`
- 환경: `load-tests/event-platform/compose.kafka.yaml`(Kafka 3 broker) + `b-catalog-read-model/compose.b.yaml`. 쓰기 DB와 B 저장소는 PostgreSQL 18.6(`shared_buffers=512MB`, `work_mem=16MB`, 4 vCPU, 2 GiB), C는 OpenSearch(4 vCPU, 2 GiB, 힙 1 GiB)
- 지표: 앱, indexer Micrometer(`http_server_requests`, `catalog_search_index_lag_seconds`, `atlas_catalog_change_relay_unpublished`), kafka-exporter(consumer group lag), cadvisor(컨테이너 CPU, 메모리)
- 정합 검사: 원본, B, C에서 `(product_id, version, status, online_available)`를 같은 정렬로 덤프해 줄 단위 diff. 어긋난 줄 수가 결과

### 장애 절차

| 장애 | 절차 | 지표 |
|---|---|---|
| 중복 | outbox 최근 행 N건의 `published_at`을 NULL로 되돌려 relay의 동일 이벤트 재전송 유도 | `catalog_search_index_ignored` 증가량, 정합 |
| 순서 역전 | 합성 상품 2,000건에 version 1~5 이벤트를 무작위 순열과 중복으로 topic에 직접 생산, 실제 hot set 상품 1,000건에는 낮은 version의 낡은 상태 이벤트를 현재 이벤트 뒤에 생산 | 정합, 최종 version |
| indexer 중지 | 쓰기 50건/s 중 두 indexer 컨테이너 60초 중지 후 재개 | consumer lag 최댓값, lag 0까지 시간, 정합 |
| broker 1대 중지 | 쓰기 50건/s 중 `kafka-2` 60초 중지 후 재개 | 중지 구간 relay 실패 수, outbox 미발행 최댓값, lag 0까지 시간, 정합 |
| burst | 쓰기 150건/s + 검색 1,500건/s 60초 | 검색 p95, dropped iterations, lag p99, 회복 시간 |
| 재색인 | 전체 스캔: 저장소 비우고 `POST /internal/reindex/scan` 소요. replay: 저장소를 비우고 indexer를 새 consumer group으로 기동해 count가 원본과 같아질 때까지 소요(outbox 30만 행 → topic은 기동 전에 채워 둔다) | 소요 시간, 정합 |

## 알려진 한계(사전 등록 시점)

- 축소 규모(1/33.3): 상품·GIN이 컨테이너 메모리와 `shared_buffers` 안에 수용되어 디스크 읽기 압박 약화. A와 B의 지연에 유리한 방향, 원본 규모에서 후보 간 차이 확대 가능성
- 한 호스트: 컨테이너 사이 CPU·디스크 경쟁 존재, 네트워크 지연 0에 가까움. 후보별 `cpus: 4` 상한은 동일하나 호스트 전체 부하는 공유
- 검색 엔진: 한 노드·복제 0이라 가용성 비용(노드 3, 복제 1)이 표에 미반영. 자원 표는 한 노드 값이고 운영 구성의 배수는 ADR에 별도 기재
- 상품 변경 이벤트의 가격: 이 시나리오 범위 밖이라 미포함(검색 SQL의 가격 필터 제외)
- outbox 추가가 쓰기 경로에 주는 비용(outbox 없는 빌드와의 비교): 이 실험의 run에 미포함

## 사전 등록과 달라진 점

| 항목 | 사전 등록 | 실제 | 이유 |
|---|---|---|---|
| 후보 A 측정 설정 | 현행 앱 설정 | 1차 matrix(R1, R2)는 load shedding 켠 상태, 2차 matrix(S)는 `ATLAS_LOAD_SHEDDING_ENABLED=false` | R1-A 응답의 98.8%가 오류(load shedding 429로 추정, 상태 코드 분포는 기록 0건)라 A의 지연 값이 무효. 1차 A 값은 판정에서 제외, 2차를 사용 |
| 검색 부하 | 500건/s 60초 2회 교대 | 1차 500건/s 60초 2회(A, B, C 교대), 2차 A 500, 100, 50건/s와 B, C 100, 50건/s 45초 1회 | 500건/s에서 세 후보 모두 포화(아래 결과)라 지속 가능한 rate를 찾으려고 내려서 재측정 |
| 판정 규칙의 공백 | 후보가 H2를 충족하거나 A가 H2를 충족하는 경우만 규정 | 세 후보 모두 H2 미충족 | 이 경우의 판정을 측정 뒤에 정함: 도입 후보는 H2 충족 후보가 있을 때만 `✓`, 그 외 현행 유지를 `✓ 결정(가정)`으로 기록하고 재검토 조건을 수치로 기재(사전 등록 문구 변경 아님, 공백 보충) |
| 시드 규모 | 300,120건 | 300,120건 | 변경 0건. 첫 시도(300,120건 생성 중 PostgreSQL crash recovery 1회, 원인은 docker inspect `OOMKilled=false`로 확인되지 않아 확정 불가)는 폐기하고 다시 생성 |

## 결과

### 환경과 오염

- 측정 잠금(`measure-lock.sh`) 보유 상태에서 실행. 단, 다른 프로젝트 컨테이너(nrv-scalelogs-pg CPU 약 515%, aiops-*)가 호스트에서 계속 동작
- 1분 load average: 1차 matrix 시작 시 12.78~44.51, 2차 matrix 시작 시 21.00~42.12. 규칙(시작 load1 12 초과는 `오염`)에 따라 **이 문서의 모든 지연, 처리량 값은 오염 run**이며, 값 자체가 아니라 후보 간 상대 경향과 건수, 불변식만 근거로 사용
- 값의 위치: 원자료는 저장소 밖(저장소 밖 임시 디렉터리)에 두고 이 문서의 표만 정본

### 상품 규모와 저장소 크기(300,120건, 측정)

| 후보 | 데이터 크기 | 인덱스 | 메모리(docker stats, 부하 중) | 서버 상한 |
|---|---|---|---|---|
| A 현행(쓰기 DB) | `product` total 530 MB(인덱스 포함) | `product_search_grams_idx` GIN은 위 합계에 포함 | postgres 609 MiB | 4 vCPU, 2 GiB, `shared_buffers=512MB` |
| B 별도 PostgreSQL | `product_search` total 349 MB | GIN 54 MB | search-postgres 479 MiB, indexer JVM 329 MiB(상한 640 MiB) | 4 vCPU, 2 GiB, indexer 힙 상한 384 MiB |
| C OpenSearch 단일 노드 | 인덱스 56.5 MB(300,120 docs) | 위 값에 포함 | opensearch 1.46~1.52 GiB(상한 2 GiB, 힙 1 GiB), indexer JVM 330 MiB | 4 vCPU, 2 GiB, 힙 1 GiB, 샤드 1, 복제 0 |

- 운영 구성 요소 수(센 값): A는 추가 0, B는 PostgreSQL 1 + indexer JVM 1 추가, C는 OpenSearch 1 + indexer JVM 1 추가(검색 엔진 분석기 설정이 PostgreSQL n-gram 함수와 따로 존재하므로 관련도 규칙이 두 곳에 존재)
- 가용성 구성(노드 3, 복제 1)의 배수는 이 호스트에서 실행 0건. 한 노드 값만 표에 기재

### 검색 지연과 쓰기 경로 영향

쓰기 부하는 모든 run에서 50건/s(hot set 1,000건, 상태와 채널 변경), 쓰기만 60초(R0)일 때 쓰기 API p95 76.5 ms, 오류 4/3,000

1차 matrix(검색 500건/s 60초, 쓰기 50건/s 동시, A는 load shedding 켠 상태):

| run | 후보 | 검색 p50 / p95 ms | 검색 오류율 | dropped | 쓰기 p95 ms |
|---|---|---:|---:|---:|---:|
| R1 | A(무효, 429 추정) | 13.8 / 177.0 | 0.9877 | 1,262 | 262.6 |
| R1 | B | 2,755.2 / 6,830.4 | 0.835 | 26,476 | 525.4 |
| R1 | C | 2,370.4 / 6,643.7 | 0.0059 | 26,112 | 396.2 |
| R2 | A(무효, 429 추정) | 209.3 / 1,927.5 | 0.9948 | 17,834 | 5,263.6 |
| R2 | B | 8,951.9 / 19,602.6 | 0.9277 | 28,905 | 5,566.8 |
| R2 | C | 10,813.7 / 15,002.9 | 0.972 | 28,917 | 1,590.6 |

2차 matrix(검색 rate 별 45초, 쓰기 50건/s 50초 동시, A는 load shedding 끈 상태, 오염 run):

| 후보 | 검색 rate | 검색 p50 / p95 ms | 검색 오류율 | dropped | 쓰기 p95 ms | 쓰기 오류 |
|---|---:|---:|---:|---:|---:|---:|
| A | 500 | 6,492.7 / 8,092.8 | 0.7007 | 20,975 | 7,603.4 | 607 |
| A | 100 | 5,346.1 / 7,654.1 | 0.6825 | 2,867 | 7,193.6 | 671 |
| A | 50 | 4,508.6 / 5,812.8 | 0.6984 | 469 | 5,484.8 | 858 |
| B | 100 | 2,934.8 / 5,530.9 | 0.9385 | 2,036 | 3,571.3 | 677 |
| B | 50 | 2,194.4 / 4,693.1 | 0.885 | 138 | 665.4 | 13 |
| C | 100 | 2,342.3 / 5,785.2 | 0 | 1,788 | 1,100.0 | 76 |
| C | 50 | 106.9 / 1,763.6 | 0 | 69 | 425.5 | 19 |

- 단건 요청(부하 없음, 같은 스택)은 세 후보 모두 200 응답과 상위 결과 정상 반환: 운동화 질의 B와 C의 첫 결과가 모두 `00000000-0000-0000-0000-000000000103`(상품 설명 포함)
- 후보 B 오류의 원인: indexer 로그에 `HikariPool-1 - Connection is not available, request timed out after 2147ms (total=20, active=20, idle=0)` 확인. 후보 A와 C의 오류 원인은 응답 상태 코드를 기록하지 않아 확정 불가
- 쓰기 p95는 R0 76.5 ms 대비 R1에서 A 3.4배, B 6.9배, C 5.2배. 쓰기 DB로 검색 질의가 가지 않는 B와 C에서도 같은 크기로 악화하므로, 쓰기 지연의 원인을 후보의 검색 질의와 호스트 포화(load1 20~44)와 분리 불가
- EXP-126(DB 실행 시간만, 30만 건, S p50 9.3 ms, p95 139.6 ms, load1 약 3)과 이 문서의 HTTP 지연이 두 자릿수 이상 차이: HTTP 경로, 단일 앱 Hikari pool(20), 호스트 포화의 합. 원인별 분리 run 실행 0건

![exp190-search-p95-by-candidate](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp190-search-p95-by-candidate.png)

![exp190-write-api-p95](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp190-write-api-p95.png)

![exp190-consumer-group-lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp190-consumer-group-lag.png)

- 위 세 패널은 Grafana(공식 Image Renderer) 캡처, 범위 epoch ms 1796985474340~1796987100000(1차·2차 matrix 전체). 빈 구간은 구간 사이 유휴 시간과 포화 중 scrape 실패
- 색인 lag 패널: `catalog-search-pg` 그룹 lag 최대 약 1,800건(2차 matrix 구간), `catalog-search-os` 최대 약 410건. 쓰기 50건/s 기준 약 36초분과 8초분(계산)

### 정합: 중복, 순서 역전(H4)

방법: 원본, B, C에서 `(product_id, version, status, online_available)`를 덤프해 집합 비교(`consistency.py`)

| 주입 | 건수 | 결과 |
|---|---|---|
| 중복 | outbox 최근 500행의 `published_at`을 NULL로 되돌려 같은 이벤트 500건 재전송 | B와 C 모두 반영 0건, 무시 +500건(`catalog_search_index_ignored`). 정합 어긋남 0 |
| 순서 역전 + 중복 | 합성 상품 2,000건(상품당 version 1~3, 4, 5 중 하나까지의 모든 version과 중복 2건, 무작위 순서)과 실제 hot set 상품 1,000건에 현재보다 낮은 version의 반대 상태 이벤트(낡은 이벤트) | topic에 이벤트 12,980건 추가(받은 건수 delta). B 반영 +3,460건, 무시 +9,520건, C 반영 +3,355건, 무시 +9,625건. 두 저장소 모두 303,120행에서 어긋남 0, 누락 0, 잘못된 값 0. lag 0까지 B 3.2초, C 9.8초 |
| 실트래픽 | matrix 전체(쓰기 약 60,000건) 후 정합 | B와 C 모두 301,120행 어긋남 0 |

- B의 반영 건수가 C와 다른 이유: 한 묶음(poll) 안에서 같은 상품의 가장 높은 version만 남기는 병합이 poll 경계에 따라 달라지기 때문(두 indexer의 poll 묶음이 다름). 최종 상태는 동일
- 오류 유형 1건: 2차 matrix 중 후보 B indexer의 `catalog.search.index.failed` 27건(Hikari timeout으로 묶음 실패). 그 묶음은 offset을 commit하지 않고 `seek`로 되감아 다시 받았으며 최종 어긋남 0

### 장애 주입(H5)

| 장애 | 절차 | 결과 |
|---|---|---|
| indexer 중지 | 쓰기 50건/s 100초 중 두 indexer 80.4초 중지 후 재개 | 중지 직전 lag B 692건, C 1,260건, 재개 직전 샘플 B 3,736건, C 3,746건. 재개 후 B는 약 32초, C는 약 62초 안에 lag 0(샘플 간격 30초 이상). 정합 어긋남 0(303,120행) |
| broker 1대 중지 | 쓰기 50건/s 100초 중 `kafka-2`를 약 76초 중지(F4 구간) | 폐기. 이 구간 중 부모 에이전트가 호스트 잠금 순번 조정으로 스택을 내려(`down -v`) 원본 DB가 사라졌고 스크립트가 `service "postgres" is not running` 오류를 반복. 중지, 재개 시각만 남고 lag, 오류, 정합 값은 모두 무효 |

- Kafka UI 캡처 0건: `capture-url.sh`가 두 URL(consumer-groups, topic partitions)에서 headless Chrome 실패(원인 확정 불가), 이후 스택이 내려가 재시도 0건. consumer group lag는 위 Grafana 패널로 대체

### 재색인(H6)

| 방식 | 대상 | 소요 | 조건 |
|---|---|---|---|
| 원본 전체 스캔 | B | 459.7초(`indexed_at` 최솟값과 최댓값 차, 300,120건, 653건/s) | load1 31~36, 원본 읽기 전용 스캔, 2,000건 묶음 |
| 원본 전체 스캔 | C | 218.6초 이내(5초 간격 polling으로 문서 수 300,120 도달) | load1 29~32 |
| 이벤트 로그 replay | B, C | 실행 0건 | 범위 밖 결정 참조 |

## 보강 측정(2차 창, 외부 부하 없는 호스트)

- 조건: 다른 에이전트와 프로젝트 컨테이너 없음(aiops 일부 상주), 스택 기동 전 load1 5.2~9.1, 자체 스택(Kafka 3 broker, OpenSearch, PostgreSQL 2개, JVM 3개)과 k6가 만든 부하로 run 시작 load1 12.30~26.60, 사전 등록의 시작 load1 8 미만 기준은 미충족, 외부 간섭 없는 같은 구성의 값으로 앞 절의 오염 run을 대체
- 데이터: 새 스택에 300,120건 재생성(`VACUUM ANALYZE`), 원본 전체 스캔으로 B와 C를 동시에 채움(두 저장소 모두 300,120건 도달까지 252초, 5초 간격 polling), 힙 설정은 앞 절과 동일
- 순서: 검색 50건/s, 100건/s 각각 A,B,C,A,B,C 교대 2회, 35초 검색 + 쓰기 50건/s 40초 동시, load shedding 끔

| 후보 | 검색 rate | run | 검색 p50 / p95 ms | 검색 오류율 | dropped | 쓰기 p95 ms | 쓰기 오류 | 시작 load1 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| A | 50 | 1 | 3,689.9 / 4,718.5 | 0.4537 | 193 | 4,520.3 | 606 | 12.30 |
| B | 50 | 1 | 2,172.0 / 4,719.0 | 0.6952 | 118 | 884.1 | 26 | 20.30 |
| C | 50 | 1 | 158.5 / 2,479.7 | 0 | 76 | 304.6 | 0 | 21.90 |
| A | 50 | 2 | 4,006.8 / 4,944.3 | 0.6676 | 229 | 4,649.9 | 720 | 21.35 |
| B | 50 | 2 | 2,033.3 / 4,569.3 | 0.7495 | 68 | 152.0 | 0 | 22.87 |
| C | 50 | 2 | 18.0 / 248.9 | 0 | 0 | 56.9 | 0 | 24.79 |
| A | 100 | 1 | 3,976.5 / 5,001.2 | 0.535 | 1,751 | 4,712.1 | 588 | 23.00 |
| B | 100 | 1 | 2,035.3 / 3,320.6 | 0.7888 | 659 | 107.7 | 0 | 22.26 |
| C | 100 | 1 | 61.2 / 873.3 | 0 | 80 | 148.5 | 0 | 22.97 |
| A | 100 | 2 | 3,614.5 / 4,437.3 | 0.3854 | 1,530 | 4,323.9 | 552 | 23.54 |
| B | 100 | 2 | 2,019.3 / 3,396.2 | 0.8147 | 656 | 89.0 | 0 | 24.24 |
| C | 100 | 2 | 18.3 / 149.3 | 0 | 0 | 39.5 | 0 | 26.60 |

- 쓰기만 50건/s 100초(F4 구간, 검색 0건/s): 쓰기 API p50 7.2 ms, p95 25.5 ms, 오류 0/5,000
- H1: 검색 50~100건/s 동시에 A의 쓰기 p95는 4,323.9~4,712.1 ms(쓰기만 25.5 ms 대비 약 170~185배), 검색이 쓰기 DB로 가지 않는 B와 C의 2회차는 39.5~152.0 ms. 1회차 B 50건/s 884.1 ms와 C 304.6 ms는 첫 run(캐시 예열 전)
- A의 오류 원인: 응답 503 3,420건과 200 3,380건(`http_server_requests`, 앞 절 matrix 누적), 앱 로그 `HikariPool-1 - Connection is not available, request timed out after 500ms (total=10, active=10, idle=0, waiting=32)`. B의 indexer 로그도 같은 Hikari timeout(`total=20`)
- 병목 위치(pev2): B 저장소에서 "운동화"(한 단어, 흔한 질의)의 실행 계획 390 ms 중 `Bitmap Heap Scan on product_search` 318.5 ms(단계 1이 n-gram을 모두 가진 14,246행을 읽고 행마다 겹침 점수를 계산하는 노드), 같은 SQL의 단독 실행(유휴 호스트) 3회 162.7, 165.1, 307.7 ms, 4 vCPU 기준 처리 한계 약 24건/s(계산: 4 / 0.165), 관측 처리량(오류 응답 포함)은 B 46~81건/s로 같은 자릿수. A와 B는 같은 SQL이라 같은 병목, 저장소 분리(B)로는 이 병목 불변
- EXP-126의 30만 건 S p50 9.3 ms와의 차이: EXP-126은 64개 질의 평균, 이 계획은 단계 1이 큰 한 단어 질의(EXP-126이 "남는 느린 질의"로 기록한 유형). 이 문서에서 64개 질의 각각의 DB 실행 시간 분포는 측정 0건

![pev2 plan](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp190-pev2-plan-b-search.png)

![clean 검색 p95](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp190-clean-search-p95-by-candidate.png)

![clean consumer group lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp190-clean-consumer-group-lag.png)

- Grafana 범위: epoch ms 1796998367040~1796998994110(검색 run 구간 전체). 후보 간 구간은 유휴라 선이 끊김
- consumer group lag 패널: 검색 부하 중 B 최대 약 1,750건(쓰기 50건/s 기준 35초분, 계산), C 최대 약 100건(2초분)

### broker 1대 중지(F4) 재실행

- 절차: 쓰기 50건/s 100초(검색 0건/s) 중 20초 지점에 `kafka-2`를 55.6초 중지(`min.insync.replicas` 2, 2 broker 생존), 이후 재개
- 쓰기 API: 5,000건 오류 0, p95 25.5 ms, outbox 미발행 행 최대 11건(3초 간격 샘플)
- consumer group lag 샘플 최대: B 1건, C 27건
- 재개 후 lag 0까지: B 1.8초, C 1.6초(`wait_lag0`, 샘플 간격 2초)
- 정합: 원본 301,120행, B와 C 모두 어긋남 0, 누락 0

![Kafka UI topic](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp190-kafka-ui-topic-partitions.png)

![Kafka UI consumer groups](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1254/exp190-kafka-ui-consumer-groups.png)

- Kafka UI 캡처: topic 개요(partition 12, replication factor 3, In Sync Replicas 36/36, 메시지 23,457건, partition별 replica 분포)와 consumer group 2개(lag 0, 상태 STABLE). 이전 실패 원인: 스크립트가 Chrome 오류 출력을 버려 확인 불가였고 이번에는 같은 명령이 성공, 처음 이미지는 존재하지 않는 `/partitions` 경로라 빈 화면이어서 개요 경로로 교체
- 중지 중 캡처(`kui-partitions-down`)는 빈 SPA 화면이라 폐기

## 판정

| 가설 | 판정 | 근거 |
|---|---|---|
| H1 검색이 쓰기 경로를 압박 | ✓ | 2차 창에서 A의 쓰기 p95 4,323.9~4,712.1 ms(쓰기만 25.5 ms), B와 C 2회차 39.5~152.0 ms. 반증 기준(1.5배 이하) 초과. 앞 절 오염 run의 B와 C 악화는 호스트 포화와 일치(2차 창에서 재현 0건) |
| H2 p95 100 ms 이하 | ✗ 세 후보 모두 | 최선은 C 100건/s 2회차 149.3 ms(1회차 873.3 ms), 50건/s 2회차 248.9 ms. A는 4,437.3~5,001.2 ms, B는 3,320.6~4,719.0 ms. 사전 등록은 2회 모두 100 ms 이하 요구 |
| H3 색인 lag p99 5초 이하 | C ✓, B ✗ | lag p99 히스토그램 질의 0건, consumer group lag로 환산: C 최대 약 100건(2초분), B 검색 부하 중 최대 약 1,750건(35초분, 앞 절 최대 약 1,800건과 일치) |
| H4 정합 | ✓ B, C | 중복 500건, 순서 역전 + 중복 12,980건, 실트래픽과 broker 중지 후 어긋남 0 |
| H5 장애 후 회복 | ✓ B, C(#1255 재측정에서 burst 3배 회복 확인, 판정 갱신) | indexer 중지(B 약 32초, C 약 62초, 어긋남 0)와 broker 중지(B 1.8초, C 1.6초, 어긋남 0)는 성립. burst 3배(#1255, clean 시작 load1 7.51과 7.75)도 lag 0까지 B 4.0초, C 3.2초(최대 7.8초), 어긋남 0 |
| H6 replay가 전체 스캔보다 빠름 | 범위 밖 결정 | 전체 스캔 소요만 기록: B 459.7초와 C 218.6초 이내(1차 창, 외부 부하), 동시 스캔 252초(2차 창) |

### 결론

- 운영 전환(도입) `✗`: 사전 등록 규칙의 H2를 충족한 후보 0개. 구현 코드는 기본 꺼짐으로 유지
- 현행 A 유지 `✗`(이전 판정 `✓ 결정(가정)` 철회): 근거였던 가정(A는 H2에서 반증되지 않거나 H1 기각)이 H2 반증(p95 4.4~5.0 s)과 H1 성립으로 깨짐. 1차 창 시점 ADR-0168의 재검토 조건 ①(A의 50건/s p95 100 ms 초과)이 충족되어 발동
- 후속 후보 C `✓ 결정(가정)`: 운영 전환 전 단계의 우선 후보, 근거는 오류 0, 2회차 p50 18 ms, lag 2초분, 쓰기 p95 악화 0건, 도입 판정까지의 재검토 조건은 ADR-0168에 수치로 기재
- 병목은 검색 SQL의 CPU(pev2 `Bitmap Heap Scan` 318.5 ms/390 ms)이고 B는 같은 SQL이라 개선 0건, 저장소 분리 이전에 단계 1 후보 14,246행 점수 계산 축소(EXP-126 후속)가 대안이며 대안 비교 실행 0건

## 범위 밖 결정

| 칸 | 이유 | 재검토 조건 |
|---|---|---|
| burst 3배 60초(쓰기 150건/s, 검색 1,500건/s) | A는 보충 창에서도 시작 load1 16.34로 폐기(실행 0건), B와 C는 #1255 재측정에서 실행(아래 재측정 결과), 교정 환경 재이행(B-2)에서 A, B, C 각 1회 실행(H2 ✗) | A는 C와 B의 H2가 충족되는 rate가 확인된 뒤 그 rate의 3배로 측정 |
| 이벤트 로그 replay 소요(H6) | 유효 run 0건: 3회차 창의 참고 run에서 indexer 컨테이너 OOMKilled(상한 640 MiB)로 B 245,500행, C 240,500행에서 정지(아래 보충 창 3회차), 1회차 창은 시작 load1 10.88(VM 13.19)과 OpenSearch OOMKilled로 폐기, 보충 창은 호스트 load1 10.99, 14.90으로 2회 중단(아래 보충 창) | indexer 컨테이너 메모리 상한을 올리고 호스트 단독 창에서 replay 단계만 재실행 |
| 라벨 질의 64건의 C 상위 5건 일치율 | #1255 재측정에서 실행(아래 재측정 결과), C 집합 일치 1/64 | C 도입 판정 때 관련도 규칙 차이(분석기 설정) 조정 후 재측정 |
| PostgreSQL read replica 후보 | 사전 등록의 제외 이유(검색 질의 비용이 A와 같음) 유지 | B 판정이 `✓`로 바뀌거나 A의 쓰기 영향이 H1 기준으로 분리 입증될 때 |
| 1,000만 건 원본 규모 | 이 호스트 메모리 한계(12.6 GiB, 후보 3개와 Kafka 3 broker 동시 기동) | 호스트 24 GiB 이상 또는 300만 건 재측정에서 후보 순위 차이가 20% 이내 |
| 가용성 구성(OpenSearch 3 노드) | 단일 호스트 | C 운영 전환 판정 때 |

## 측정 환경 교정(규칙 밖 판단)

[#1255](https://github.com/Neo1228/ATLAS/issues/1255) 후속 교정. 사용자 지시("잘못된 가상환경이나 리소스 설정으로 진행됐거나 오염된 측정을 전부 교정하고 재이행")에 따라 이 절과 아래 "재측정 계획"을 재측정 run 전에 고정한다. 앞 절의 값과 판정은 변경하지 않고, 새 환경의 재측정이 끝난 뒤에만 갱신한다

- 교정 근거와 컨테이너별 전수 표, 산식, 외부 출처: [load-tests/event-platform/README.md](../../load-tests/event-platform/README.md)
- 교정 대상: 후보 3개 동시 기동(한도 합 메모리 13,344 MiB는 예산 10,547 MiB의 126.5%이고 VM 13 GiB 초과, cpus 합 10.5는 VM 10 CPU 초과), 후보별 cpus 4(3개 합 12), Kafka와 앱 JVM 한도 0건, OpenSearch 힙 1 GiB에 한도 2 GiB(1회차 창 `OOMKilled=true`), indexer 힙 384 MiB에 한도 640m(기동 직후 523 MiB), 검색 JVM Tomcat 스레드 40, 시작 게이트가 호스트 load1에 의존
- 관측된 영향: 재측정의 burst 처리율이 C 110.9건/s, B 14.7건/s로 목표 1,500건/s의 7.4%, 1.0%였고 dropped 82,757건과 88,242건, C 100건/s 1회차 p95는 2,835.0 ms(적재 직후 cold)
- 이 스택 한도 합(후보 한 개 기동 기준): 후보 A 6,304 MiB(59.8%), 후보 B 9,312 MiB(88.3%), 후보 C 10,336 MiB(98.0%), cpus 5.0, 7.75, 7.75

### 자원 한도 교정(이전 → 이후)

| 컨테이너 | 이전 | 이후 | 이유 |
|---|---|---|---|
| postgres(후보 A 저장소) | 2g, cpus 4 | 2g, cpus 2 | 세 서버 cpus 합 12가 VM 10 CPU 초과, 서버 크기 통일 조건(2 vCPU, 2 GiB) 유지 |
| search-postgres(후보 B) | 2g, cpus 4 | 2g, cpus 2, profile `cand-b` | 위와 동일, 후보 순차 기동 |
| opensearch(후보 C) | 힙 1 GiB, 2g(2차 창은 환경 변수로 3g), cpus 4 | 힙 1 GiB, 3g, cpus 2, profile `cand-c` | 1회차 `OOMKilled=true` 반영, 적재 중 사용량 1.59 GiB |
| indexer-pg, indexer-os | 힙 384 MiB, 640m, cpus 0건, Tomcat 40 | 힙 512 MiB, 960m, cpus 0.75, Tomcat 150 | 기동 직후 523 MiB가 한도의 82%, Little의 법칙으로 steady 500건/s × 0.1 s = 50, burst 1,500건/s × 0.1 s = 150 |
| application(후보 A) | 힙 768 MiB(`env.sh`), 한도 0건 | 힙 768 MiB(compose로 이동), 1376m, cpus 0.75 | 출하 기본값(Tomcat 40, DB 풀 10)이 측정 대상이라 변경 0건 |
| Kafka broker 3대 | 힙 512 MiB(오버레이), 한도 0건 | 힙 512 MiB, 960m, cpus 0.75(공통 파일로 이동) | 정본 1곳 |
| 후보 기동 방식 | 3개 동시 | 후보별 순차(`cand_up`, `cand_down`) | 위 합계 |
| 전체 스캔(H6)과 replay | B와 C 동시 실행 | 후보별 개별 실행 | 동시 실행은 두 후보가 한 VM의 CPU를 나눠 썼고 후보 순차 기동과 양립 불가 |

### 시작 게이트 교정(사전 등록 규칙 변경)

| 항목 | 이전 | 이후 | 바꾼 이유 |
|---|---|---|---|
| 폐기 기준 | 호스트와 Colima VM의 load1이 모두 8 미만(최대 180~200초 대기) | (가) 스택 기동 전 호스트 load1 기준선 8 미만(`stack_up`), (나) 후보 기동과 전환마다 부하 워밍업(`cand_up`: 검색 100건/s 15초 윈도 반복, 첫 윈도 폐기, 3 윈도 안정), (다) run 시작 시 `guard` 종료코드 0과 스택 유휴 CPU 합이 VM CPU의 25% 미만(`wait_clean`) | 호스트 load1에는 호스트 쪽 java 프로세스(다른 에이전트의 빌드, Testcontainers)와 자기 스택의 시드와 적재 부하가 합산 |
| 호스트와 VM load1 | 폐기 기준 | 기록만(`clean.tsv`, `marks.tsv`) | 위와 동일 |
| 워밍업 | 후보 전환 뒤 부하 없는 대기 | 부하 하에서 15초 윈도 반복, 첫 윈도 폐기, 3 윈도 p95 안정(범위 0.15 이하, 기울기 0.05/윈도 이하), 안정 판정의 범위값이 그 창의 A/A 노이즈 하한 | 고정 시간 대기는 부하가 없어 JIT, cache, connection pool 미가열 |
| CPU throttle | 기록 0건 | run마다 컨테이너 `cpu.stat`의 `nr_throttled` 증가량 기록(`run-gate.sh end`), 비율 0.05 초과 시 THROTTLED 표기 | `--cpus`는 CFS quota라 throttle이 꼬리 지연을 만듦 |
| CPU 분리 | SUT와 부하 생성기가 같은 CPU | SUT cpuset 0-7, 부하 생성기 cpuset 8-9 | 부하 생성기와 SUT의 CPU 경쟁 제거 |
| `DIRTY` 뒤 진행 | 1회차 창 replay가 `DIRTY` 뒤에도 진행(하네스 결함) | 모든 단계가 `wait_clean` 실패 시 `DISCARD`로 중단 | 보충 창에서 수정된 동작을 유지 |
| 구현 | 앞 절 하네스 | `run-gate.sh`(정본), `rerun-lib.sh`의 `wait_clean`, `stack_up`, `cand_up` | |

- 한계: guard는 컨테이너만 보므로 호스트 쪽 프로세스의 부하는 관측 밖, 보충 창의 VM load1 4.9~6.6 대 호스트 load1 10.99~16.34 구간은 새 규칙의 통과 후보, 해당 run은 `host_load1`을 결과 표의 별도 열에 기록

### 이전 결과에 주는 영향

| run 집합 | 이전 환경 | 분류 | 조치 |
|---|---|---|---|
| 1차 결과(상품 규모, 검색 지연, 쓰기 경로 영향, 장애 주입, 재색인) | 후보 3개 동시 기동, 후보별 cpus 4(합 12), indexer 한도 640m, 시작 load1 1차 matrix 12.78~44.51, 2차 matrix 21.00~42.12 | 오염 + 자원 설정 어긋남(문서가 "모든 지연, 처리량 값은 오염 run"으로 표기). 시간 값은 맥락용 | 시간 값은 B-1과 B-2로 대체, 건수와 불변식(정합 어긋남 0, 중복과 역전)은 유지 |
| 2차 창(보강 측정) A, B, C 교대 2회(시작 load1 12.30~26.60) | 자체 스택(Kafka, OpenSearch, PostgreSQL 2개, JVM 3개)과 k6가 만든 부하, 같은 자원 설정 | 오염. C 100건/s 873.3 ms, 149.3 ms(시작 load1 22.97, 26.60) 포함 | B-1과 B-2로 대체 |
| 재측정 W. 쓰기 경로 점검(outbox 6,989행 발행 6,989) | 건수 불변식, 합친 구조 | 유지 | B-1의 C100 run에서 같은 점검을 수행 |
| 재측정 C100(c100-1~3, 시작 호스트 7.52~7.99 / VM 4.70~5.84) | 후보 3개 동시 기동(한도 합 126.5%), indexer Tomcat 40, 유휴 CPU 기록 0건 | 재실행 대상(자원 설정 어긋남). p95 2,835.0, 359.7, 199.8 ms | B-1(후보 C)과 B-2(후보 B, A) |
| 재측정 BURST C·B(시작 호스트 7.51~7.75 / VM 4.75~4.79) | 같음, 처리율 목표의 7.4%, 1.0%(원인 후보: indexer Tomcat 40, 한 VM에서 후보 3개 동시 기동, 원인 분리 run 0건) | 재실행 대상. H2 ✗ 값은 환경 교정 뒤 재판정 | B-2 |
| 재측정 BURST A | 실행 0건 | 실행 | B-2 |
| 1회차 replay(시작 load1 10.88) | 폐기, OpenSearch `OOMKilled=true` | 폐기 유지 | 생략(범위 밖 결정): REPLAY(H6) |
| 3회차 창 replay 참고 run(호스트 load1 9.96, `EVB_ALLOW_DIRTY=1`) | indexer 한도 640m, 힙 384 MiB, 두 indexer `OOMKilled=true`(B 245,500행, C 240,500행에서 정지) | 판정 제외 참고 run 유지, 해당 우회 변수는 새 게이트에서 제거 | 생략(범위 밖 결정): REPLAY(H6), 한도 960m 스모크 조건은 README "생략" 표 |
| 보충 창 폐기 run(replay 2건, burst A 1건) | 호스트 load1 10.99, 14.90, 16.34, VM 4.90~6.04 | 폐기 유지, 새 규칙에서는 통과 가능 | burst A는 B-2, replay는 생략(범위 밖 결정) |
| 재측정 REL(관련도 일치율: B 64/64, C 1/64) | 저장소 내용 비교(같은 SQL, 분석기 설정), 자원 비의존 | 유지(재측정 0건) | 생략(범위 밖 결정): 재실행 0건, 후보별 `relevance_run`은 REL 재현이 필요해질 때 사용 |
| 보충 창 GUI 증거 3장 | 오염 run의 화면 | 유지(판정 외) | 유지, B-2에서 새로 찍으면 대체 |

## 재측정 계획

앞 절 "재측정 사전 등록"의 항목, run 수, 판정 규칙을 그대로 쓰고 환경만 위 교정으로 바꾼다. 후보를 한 번에 하나만 올리므로 후보 전환(`cand_up`: 기동, lag 0 대기, 부하 워밍업)이 들어간다. 값은 새 표로 따로 적고 이전 표와 합산하지 않는다. 정확한 명령, 잠금 tag, 25분마다 `measure-lock.sh heartbeat`, 캡처 목록은 [load-tests/event-platform/README.md](../../load-tests/event-platform/README.md)의 "재이행 창 순서" 절이 정본. 비판 검토 결과 약 10개 창, 402분으로 축소(이전 14개 창, 725분)

| 창 | 항목 | run 수 | 예상 소요(분) | 우선순위 | 근거 |
|---|---|---:|---:|---|---|
| B-1 | 기동 3, 시드 10(가정), 스캔 B 후 C 18, 핫셋 1, C100 후보 C 연속 3회 6, 부하 워밍업과 A/A 6, 여유 | 3 | 52 | P0 | 스캔은 B 254.4초와 C 89.9초(보충 창 값) + 후보 전환, C100은 run당 2분 |
| B-2 | 스택 재개(재적재 생략) 6, C100 후보 B 3과 A 3 각 6, 후보 전환 9, BURST C, B, A 각 1 15 + 전환 6, 캡처 3 | 9 | 51 | P0 | burst run당 5분(부하 60초 + 표본 80초 + 회복 최대 300초 + 정합) |

- 필요한 창: 2개, 합계 103분(영역 기본 92 + 신규 11). B-1과 B-2는 데이터 볼륨을 공유(`stack_stop`, `stack_resume`)해 기동, 시드, 스캔 약 31분을 1회로 한정
- 판정 연결: C100은 후보별 연속 3회(p95 100 ms 이하, 오류율 0.1% 이하, dropped 1% 이하), burst는 H2와 H5. 종단 지표(색인 lag p99, `lag0_since`)를 offset lag 표본(3초 간격)보다 우선
- 해석 한계: C100 3회 통과는 p95 초과 사건률의 95% 상한 63.2%와 양립, burst는 후보당 1회라 존재 확인, ✗는 임계값 초과 1회로 성립하고 ✓는 표본 한계 안의 관측
- 부하 모델: k6 `constant-arrival-rate`(open model)의 `dropped_iterations`를 판정에 포함
- 판정 변화 가능성: 환경 교정만으로 C100 p95와 burst 처리율이 크게 바뀌면 ADR-0168과 D-222의 `재검토 조건` 행을 재측정 결과로 갱신
- 생략(범위 밖 결정): REPLAY(H6, 예상 45분)와 REL(관련도). 재검토 조건: REPLAY는 indexer 한도 960m에서 상품 수를 줄인 스모크로 OOMKilled 0건을 확인한 뒤 또는 운영 reindex 절차 결정 때, REL은 C 도입 판정 때 분석기 설정 조정 후
- 검증: `docker compose config -q`로 B 스택 구문 통과(후보 profile 조합 4가지 포함, 실행 0건), `rerun-lib.sh` 함수는 docker, curl, guard 스텁으로 `cand_up`, `wait_clean` 동작 확인, 스택 기동과 측정 run 0건, 위 소요 시간은 이전 창 기록에서 환산한 예상값(시드 10분과 기동 3분은 가정)

## 재측정 사전 등록(#1255, 측정 전 커밋)

위 `범위 밖 결정` 표의 실행 0건 칸을 clean 창에서 재측정, 이 절은 측정 전에 커밋하고 측정 뒤 지표나 판정 기준 변경 금지

### 재측정 사전 등록 시점의 기지 사항

- 실행 0건 칸: burst 3배 60초, 이벤트 로그 replay 소요(H6), 후보 C 100건/s p95 연속 3회, 라벨 질의 64건 관련도 일치율
- 2차 창의 C 100건/s p95는 873.3 ms(1회차), 149.3 ms(2회차), 두 run의 시작 load1은 22.97과 26.60이라 8 미만 기준 미충족
- 합친 구조(별도 모듈 없이 `atlas-application` 이미지의 role 설정)에서 쓰기 경로(상품 변경 outbox, relay)를 부하 run으로 돈 기록 0건, 스모크는 합성 이벤트 주입 경로만 확인
- 이미지: 커밋 `f755af03`의 `atlas-application` 한 개로 앱, indexer-pg(후보 B), indexer-os(후보 C)를 role 설정만 달리해 기동, 저장소 서버 크기와 JVM 힙은 위 사전 등록과 동일

### clean 규칙

- run 시작 직전 호스트 load1과 Colima VM load1을 모두 기록하고, 둘 중 하나라도 8 이상이면 그 run 폐기 후 재실행(5초 간격 최대 180~200초 대기, 계속 8 이상이면 폐기)
- 스택 기동 직후 JVM warmup 구간(데이터 적재, 핫셋 생성)은 판정 run이 아니고 별도 표기
- 시간 값은 이 규칙의 clean run에서만 판정에 사용, 건수와 불변식 우선, 규칙에 없는 분기는 `규칙 밖 판단`으로 기록

### 항목, run 수, 판정

| 항목 | run 수 | 구성 | 판정 |
|---|---|---|---|
| W. 쓰기 경로 점검 | 위 C 100건/s run 3개의 쓰기(50건/s 40초) 겸용 | 핫셋 1,000건 생성 포함, run 뒤 outbox 행 수, 미발행 수, relay 발행 수, topic 메시지 수, indexer 반영 수 | 통과: 미발행 0, relay 발행 수가 outbox 행 수 이하이고 0 초과, indexer 반영 수 0 초과, 정합 어긋남 0. 불통과 시 하네스 결함으로 기록하고 수정 |
| C100. 후보 C 100건/s p95 연속 3회 | 3(폐기 run은 다시 돌려 연속 3개를 채움) | 검색 100건/s 35초 + 쓰기 50건/s 40초 동시, 2차 창과 같은 구성, 워밍 run 없이 첫 run부터 계수 | 3회 모두 p95 ≤ 100 ms, 오류율 ≤ 0.1%, dropped ≤ 1%이면 ADR-0168 결정 5의 첫 재검토 조건 충족(전환 재검토), 하나라도 넘으면 미충족 |
| REL. 관련도 일치율 | 1 | 라벨 질의 64건, limit 5, A(현행 SQL) 대비 B와 C, 저장소 정합 어긋남 0과 lag 0 확인 뒤 실행 | B: 집합 64/64와 순서 64/64가 H4의 같은 SQL 기준, 미달 시 기록. C: 집합 일치, 순서 일치, 공통 건수 평균(overlap@5)을 기록만 하고 임계값 0건 |
| BURST. burst 3배 60초 | A, B, C 각 1 | 쓰기 150건/s + 검색 1,500건/s 60초 동시(검색 VU 300 사전 할당), 순서 C, B, (replay 뒤) A | H2 기준(p95 ≤ 100 ms, 오류율 ≤ 0.1%, dropped ≤ 1%)과 H5 기준(burst 종료 뒤 lag 0까지 120초 이내, 정합 어긋남 0) 둘 다 후보별로 판정 |
| REPLAY. replay 대 전체 스캔(H6) | B, C 각 1 | 전체 스캔: 빈 저장소를 `reindex`로 채운 소요(B와 C 동시 실행, 초기 적재와 같은 run). replay: outbox에 원본 전 행을 넣어 relay로 topic을 채운 뒤 두 저장소를 비우고 indexer를 새 consumer group으로 기동(JVM 기동 포함)해 행 수가 원본과 같아질 때까지, B와 C 동시 | 후보별로 replay 소요 < 전체 스캔 소요이면 H6 성립. JVM 기동 시간을 뺀 값도 함께 기록 |

- 우선순위와 순서(창 25~35분 예산): 적재와 전체 스캔, 핫셋, C100(W 겸용), REL, BURST C, BURST B, REPLAY, BURST A. 예산이 부족하면 뒤 칸부터 실행 0건으로 기록
- 판정 연결: C100 3회 충족이면 ADR-0168과 D-222의 재검토 조건 충족을 기록(전환 판정 자체는 같은 결정 5의 나머지 조건 전부 충족 시)
- 측정 도구 변경 3건: 대시보드 `dashboard.json`의 검색 패널이 `uri="/api/products/search"`만 보아 읽기 모델 경로(`/api/read-model/products/search`)가 빠져 정규식으로 수정, `run-lib.sh`에 검색 VU 수 환경 변수(`SEARCH_VUS`) 추가, `relevance.py`와 `rerun-lib.sh` 신규(관련도 일치율, 재측정 단계 함수)

## 재측정 결과(#1255)

### 환경과 폐기 run

- 이미지: 커밋 `f755af03`, 후보 서버 크기와 JVM 힙은 사전 등록과 동일, 시작 load1은 호스트와 Colima VM 값(표의 `호스트/VM`)
- 적재와 핫셋 생성(판정 run 아님): 시드 300,120건 후 B와 C를 `reindex`로 동시 적재, 시작 load1 11.26이라 기준 미달, 핫셋 1,000건 생성이 같은 시각에 겹침, 참고 값: B 178.3초, C 63.9초(각 300,120건 scanned, applied)
- 폐기 run 1건: replay(시작 load1 10.88, VM 13.19), 사유와 규칙 밖 판단은 아래 replay 절
- 호스트 오염: 이 창은 락 만료 시각(11:08) 뒤에도 약 2시간 스택이 남아 다른 에이전트의 측정을 막았고 호스트 load1이 35까지 오름, 이 문서의 clean run은 모두 만료 전에 실행된 run
- Grafana 캡처 0건(1회차 창): 렌더 실패(HTTP 500)와 `No data`, 원인은 대시보드 정규식 미적용으로 보충 창에서 확정. 값은 k6 `RESULT` 출력과 Prometheus 질의 출력만 근거(원자료는 저장소 밖)

### W. 쓰기 경로 점검(합친 구조)

- 핫셋 1,000건 생성과 쓰기 50건/s run 3개 뒤: outbox 6,989행(발행 6,989, 미발행 0), relay 발행 수 6,989, topic 메시지 6,989건
- indexer 반영: B와 C 각 6,975건, 무시 각 14건, 정합 어긋남 0(원본 301,120행, B와 C 모두 301,120행)
- 판정: 통과. 상품 생성, 상태 변경, 채널 변경 → outbox → relay → Kafka → indexer 경로가 role 설정으로 기동한 JVM에서 동작

### C100. 후보 C 100건/s p95 연속 3회

| run | 시작 load1 호스트/VM | 검색 p50 / p95 ms | 오류율 | dropped | 쓰기 p95 ms |
|---|---|---:|---:|---:|---:|
| c100-1 | 7.89 / 4.70 | 1,309.1 / 2,835.0 | 0 | 403 | 242.8 |
| c100-2 | 7.52 / 5.54 | 36.0 / 359.7 | 0 | 2 | 61.0 |
| c100-3 | 7.99 / 5.84 | 17.2 / 199.8 | 0 | 0 | 50.8 |

- 판정: ✗. 3회 모두 p95 100 ms 초과(워밍 run 없이 첫 run부터 계수, 1회차는 적재 직후의 cold 상태); ADR-0168 결정 5의 첫 재검토 조건 미충족
- 추세: 2, 3회차 p50은 36.0, 17.2 ms로 낮아졌으나 p95 꼬리는 100 ms 초과. 2차 창 최선(149.3 ms)보다 나쁜 값(199.8 ms)이 재현, 원인 분리 run 0건

### REL. 관련도 일치율(라벨 질의 64건, limit 5, A 대비)

| 대상 | 집합 일치 | 순서 일치 | overlap@5 평균 |
|---|---:|---:|---:|
| B | 64/64 | 64/64 | 1.0 |
| C | 1/64 | 1/64 | 0.275 |

- A의 빈 결과 질의 1건; B는 같은 SQL이라 사전 등록 기준(64/64) 충족; C는 임계값 0건으로 기록만, 일치율이 낮아 C 채택 시 분석기 설정과 점수 규칙 조정이 선행 조건

### BURST. burst 3배 60초

| 후보 | 시작 load1 호스트/VM | 검색 p50 / p95 ms | 오류율 | dropped | 쓰기 p95 ms | 쓰기 오류 | lag 0까지(B, C) | lag p99(150초 창) | 정합 어긋남 |
|---|---|---:|---:|---:|---:|---:|---|---|---:|
| C | 7.51 / 4.79 | 7,947.4 / 11,088.4 | 0 | 82,757 | 820.9 | 142 | 1.9초, 3.2초 | C 2.35초, B 2.10초 | 0 |
| B | 7.75 / 4.75 | 28,449.1 / 55,658.9 | 0.1565 | 88,242 | 1,290.1 | 399 | 4.0초, 7.8초 | B 28.5초, C 2.13초 | 0 |
| A | 실행 0건 | | | | | | | | |

- 판정: H2 ✗(B, C 모두 p95 100 ms 초과, 처리율 C 110.9건/s, B 14.7건/s로 목표 1,500건/s의 7.4%, 1.0%); H5 ✓(B, C: burst 종료 뒤 lag 0까지 120초 이내, 정합 어긋남 0); H3의 burst 중 B lag p99는 28.5초로 5초 초과
- 쓰기 경로: burst 중에도 outbox 미발행 최대 102행(샘플 3초 간격), 종료 뒤 0으로 회복
- A는 창 시간이 부족해 실행 0건

### REPLAY. 이벤트 로그 replay 대 전체 스캔(H6)

- 유효 run 0건. 채움 단계: outbox 301,120행을 relay가 47.2초에 발행해 topic 메시지 323,098건(이전 쓰기 이벤트 포함)
- 폐기 사유: 시작 load1 10.88(VM 13.19)로 기준 미달이었고 스크립트가 `DIRTY` 뒤에도 진행(규칙 밖 판단: 하네스 결함, 이후 `DIRTY`면 중단하도록 수정 필요), 진행 중 OpenSearch 컨테이너가 `OOMKilled=true`로 종료(같은 시각 Grafana 렌더 시도 2건과 겹침, 원인 확정 불가), B는 245,022행까지 적재 뒤 시간 초과
- H6 판정: 근거 부족으로 `범위 밖 결정` 유지

## 보충 창(#1255, 2회차)

- 목적: replay clean run 1회, burst A 1회, GUI 증거(Grafana 검색 p95와 consumer group lag, Kafka UI), 같은 이미지 `f755af03`, 락 태그와 스택 라벨 동일(`b-1255s`)
- 적재 후(시드 300,120건, 전체 스캔 B 254.4초, C 89.9초, 핫셋 1,000건) 모든 판정 run이 시작 load1 기준 미달로 폐기: burst A는 호스트 16.34(VM 6.04), replay는 두 번 호스트 10.99(VM 5.36)와 14.90(VM 4.90), 대기 한도 205~242초 안에 8 미만 도달 0회
- 원인: Colima VM load는 4.9~6.6으로 기준 안이었고 호스트 쪽 java 프로세스(다른 에이전트의 빌드와 Testcontainers)가 load를 올림, 규칙(호스트와 VM 모두 8 미만)에 따라 폐기, 규칙 밖 판단 없이 실행 0건으로 기록
- 하네스 수정 2건: `replay` 단계가 `DIRTY`면 중단(수정 후 동작을 위 폐기 2건에서 확인), OpenSearch 메모리 상한을 `EV_OPENSEARCH_MEM`으로 조정 가능(이번 창은 3 GiB, 힙 1 GiB 유지, 적재 중 사용량 1.59 GiB)
- OpenSearch 종료 원인: 1회차 창 컨테이너는 `docker inspect`에서 `OOMKilled=true`, 한도 2 GiB(힙 1 GiB), 직전 사용량 기록 0건이라 힙 외 사용량이 원인이라는 가설은 미검증, 3 GiB에서 replay 재실행 0건이라 해소 여부 미확인
- 대시보드 `No data` 원인 확정: 1회차 창의 정규식 수정은 JSON 이스케이프(`\"`) 때문에 적용되지 않았고, 패널이 `uri="/api/products/search"`만 보아 읽기 모델 경로 후보 B와 C가 빠져 있었음, 이번에 `uri=~"/api/(read-model/)?products/search"`로 고쳐 데이터 표시 확인(아래 패널), 위 사전 등록의 "대시보드 수정" 항목은 이번 커밋에서 실제 적용
- 값 한 건(판정 아님, 대시보드 검증용): 후보 C 100건/s 35초, 시작 load1 15.77(VM 5.20), 검색 p95 11,628.5 ms, 쓰기 p95 1,828.1 ms. 오염 run이라 판정 제외

![exp190-r1255-search-p95-c](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/exp190-r1255-search-p95-c.png)

- Grafana 검색 p95 패널(후보 C, `indexer-os`), 범위 epoch ms 1797097413721~1797097456629, 판정 외 오염 run이고 p95는 9.4 s에서 1.3 s로 내려가는 cold 구간
- sha256 70a0352e1feb553e440e9a53e5f9fc817184989f5c3667c01264895552233ac4

![exp190-r1255-consumer-group-lag](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/exp190-r1255-consumer-group-lag.png)

- Grafana consumer group lag 패널: 같은 run의 쓰기 50건/s 중 `catalog-search-os` 최대 약 64건, `catalog-search-pg` 최대 약 17건, 부하 종료 뒤 0으로 회복
- sha256 d1bcace40429074ed1a97c86fa6436148f2c90d3cbdd94174435f5ab9aece766

![exp190-r1255-kafka-ui-consumer-groups](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/exp190-r1255-kafka-ui-consumer-groups.png)

- Kafka UI Consumers 화면: 그룹 `catalog-search-os`와 `catalog-search-pg` 각각 멤버 1, lag 0, 상태 STABLE
- sha256 68327e529916656d911304c6d00f3f72803be08949fe2ff9815f7c70df090608

- 실행 0건: replay 유효 run, burst A, flamegraph, pev2(시간 예산과 clean 미달)
- 판정 변경 0건: C 100건/s p95 연속 3회 미충족, H6 근거 부족, burst A 실행 0건이므로 ADR-0168과 D-222의 판정 유지

## 보충 창(#1255, 3회차)

- 구성: 같은 이미지 `f755af03`, OpenSearch 메모리 상한 3 GiB(`EV_OPENSEARCH_MEM`), 락 태그와 스택 라벨 `b-1255t`, 적재(전체 스캔 B 275.9초, C 80.8초, 핫셋 1,000건) 뒤 판정 run 시도
- 시작 load1 기준 미달로 replay 3회 중단: 호스트 26.68, 13.35, 12.56(VM 4.25, 2.28, 1.88); VM과 스택은 유휴였고 호스트 쪽 java 프로세스(gradle, kotlin daemon)와 Testcontainers가 load를 올림. burst A는 시도 0건(replay 재시도로 창 소진)
- 참고 run 1회(판정 제외, 규칙 밖 판단): 호스트 load1 9.96(VM 2.32)에서 `EVB_ALLOW_DIRTY=1`로 진행. 채움 단계는 outbox 301,120행을 relay가 87.7초에 발행해 topic 메시지 302,120건
- 참고 run 결과: 새 consumer group의 두 indexer 컨테이너가 모두 `OOMKilled=true`(종료 코드 137, 메모리 상한 640 MiB, JVM 힙 상한 384 MiB)로 종료, B는 245,500행(기동 후 182.2초), C는 240,500행(63.4초)에서 멈춰 목표 301,120건 도달 0회
- 1회차 창의 B 245,022행 정지와 같은 위치대라 재현으로 판단. 원인은 replay 중 indexer JVM의 힙 외 메모리 또는 consumer 버퍼로 추정(`docker inspect`의 OOMKilled만 확인, 메모리 사용량 시계열 0건)
- H6 판정: replay 소요 측정 불가, 전체 스캔 대비 우열 판정 0건. 도달 구간의 처리율은 B 약 1,347건/s(245,500행/182.2초), C 약 3,792건/s(240,500행/63.4초)로 전체 스캔(B 약 1,088건/s, C 약 3,713건/s)과 같은 자릿수
- 재검토 조건: indexer 컨테이너 메모리 상한을 올려(예: 1 GiB, 힙 상한 동반 조정) 시작 load1 8 미만 창에서 replay 재실행, burst A와 pev2도 같은 창
- 실행 0건: replay 유효 run, burst A, flamegraph, pev2. GUI 증거는 앞 보충 창의 3장이 전부이고 이번 창 추가 0장
- 판정 변경 0건: ADR-0168과 D-222는 유지

## 재이행 결과(#1255, 교정 환경)

[측정 환경 교정](#측정-환경-교정규칙-밖-판단)과 재측정 계획 그대로 B-1(적재, 후보 C 100건/s), B-2(후보 B와 A 100건/s, burst 3배)를 실행. 이전 표와 합산하지 않고 새 표로 기록, 앞 절의 값과 판정은 지우지 않음. 이미지 `atlas-application:ev-b8e6fcf9245a`, 스택 라벨과 잠금 tag `evb`, 원자료는 저장소 밖

### 환경, 게이트, 폐기 run

- 게이트: `run-gate.sh`의 pre, warmup, gate, end; 스택 기동 전 호스트 load1 4.65, `guard` 종료코드 0, 스택 유휴 CPU 합 3.8~21.8%(기준 25% 미만); 호스트와 VM load1은 기록만이고 run 표의 `호스트/VM` 열에 표기
- THROTTLED: 거의 모든 run에서 비율 0.05 초과; C100 후보 C run은 Kafka broker(cpus 0.75) 비율 0.15~0.17, 후보 B, A와 burst는 PostgreSQL 또는 OpenSearch 컨테이너가 최상위(비율 0.29~0.44); 값은 CPU 한도 안에서 잰 결과이고 throttle 없는 값과 비교 불가
- 규칙 밖 판단(이슈 성공 기준과의 차이): 이슈는 시작 load1 8 미만을 요구하지만 교정된 게이트는 호스트 load1을 기록만 함. b100-2(호스트 10.13), a100-1(8.33)은 8 이상이었고 결과가 모두 p95 수 초로 H2 ✗ 방향과 같아 판정 영향 작음으로 추정
- 폐기 run 1세트: 첫 C100 3회(p95 7.0, 6.4, 5.2 ms)는 후보 C 색인이 핫셋 1,000건뿐인 상태에서 돈 run이라 폐기. 원인은 하네스 결함(아래 "하네스 수정")
- 폐기 run 1건: 첫 C100 1회차(p95 7.7 ms)는 내 셸 스크립트의 `wait`가 하트비트 하위 프로세스를 기다려 `run-gate.sh end`가 16분 늦게 실행돼 폐기
- 하네스 수정: `rerun-lib.sh`의 `scan_fill`이 빈 저장소에 후보를 올릴 때 워밍업을 건너뛰고(`EVB_SKIP_WARMUP`) 스캔 뒤 채워진 저장소로 워밍업; 이전에는 빈 OpenSearch 워밍업이 `UNSTABLE`(range 0.350)로 실패해 `scan_fill`의 C 스캔 0건 종료; 수정 뒤 C 스캔과 워밍업 `STABLE`(range 0.068)
- burst C 첫 시도는 워밍업 `UNSTABLE`(range 0.328, 8 윈도, p95 19.4 → 13.7 ms 하강 중)로 중단돼 실행 0건; `EVB_WARMUP_MAX_WINDOWS=20`로 B, A 뒤에 재실행(규칙 밖 판단: 사전 등록 순서 C, B, A가 B, A, C로 바뀜); 재실행의 워밍업 `STABLE`(range 0.012)
- 실행 0건: REPLAY(H6)와 REL(관련도)은 재이행 계획의 범위 밖 결정 유지, 후보 C 100건/s 외 flamegraph와 pev2 0건

### 적재와 W. 쓰기 경로

| 항목 | 값 |
|---|---|
| 시드 | 300,120건 |
| 전체 스캔 후보 B | 123,137 ms(scanned 300,120, applied 300,120, 저장소 300,120행) |
| 전체 스캔 후보 C | 22,700 ms(scanned 301,120, applied 300,120, 핫셋 1,000건 포함, 최종 301,120행) |
| W(C100 3회 뒤, 후보 C) | outbox 14,925행(미발행 0), relay 발행 14,925, topic 14,925, indexer 반영 14,841, 무시 84, 정합 어긋남 0(원본 301,120 대 301,120) |

- 전체 스캔 값은 후보를 따로 올린 값이라 이전 값(B 254.4~459.7초, C 80.8~218.6초, 동시 실행 포함)과 직접 비교 불가. 이전 대비 B 123 s, C 22.7 s가 짧은 방향은 한도 교정과 순차 실행의 합이고 요인 분리 run 0건
- W 판정: 통과(미발행 0, relay 발행 수가 outbox 행 수 이하이고 0 초과, 반영 0 초과, 어긋남 0)

### C100. 후보 C 100건/s p95 연속 3회(B-1)

| run | 시작 load1 호스트/VM | 검색 p50 / p95 ms | 오류율 | dropped | 쓰기 p95 ms | THROTTLED 비율 |
|---|---|---:|---:|---:|---:|---:|
| c100-1 | 5.02 / 2.50 | 5.0 / 18.8 | 0 | 0 | 9.0 | 0.164 |
| c100-2 | 4.92 / 2.13 | 4.9 / 15.9 | 0 | 0 | 7.8 | 0.155 |
| c100-3 | 4.42 / 1.72 | 5.0 / 14.8 | 0 | 0 | 7.4 | 0.152 |

- 판정: 사전 등록 규칙 충족; 3회 모두 p95 100 ms 이하, 오류율 0, dropped 0. ADR-0168 결정 5의 첫 재검토 조건(후보 C 100건/s p95 연속 3회 100 ms 이하) 충족(전환 재검토 시작, 전환 판정 자체는 결정 5의 나머지 조건 전부 충족 시)
- 통계 해석: 3회 통과는 p95 100 ms 초과 확률의 95% 상한 63.2%와 양립, 연속 3회는 표본 한계 안의 관측
- 이전 값(2,835.0, 359.7, 199.8 ms)과 달라진 점: p95 수 초~수백 ms에서 수십 ms로 하락. 이전 run은 후보 3개 동시 기동(한도 합 126.5%), indexer Tomcat 40, 적재 직후 cold 구간이 겹쳤고 이번은 후보 순차 기동, 스캔 뒤 워밍업, Tomcat 150이라 방향은 일치하지만 요인별 분리 run 0건이라 환경 교정 효과로 단정 0건
- 후보 B와 A는 같은 조건(100건/s 35초 + 쓰기 50건/s 40초)으로 아래 표

| run | 시작 load1 호스트/VM | 검색 p50 / p95 ms | 오류율 | dropped | 쓰기 p95 ms | 쓰기 오류 | THROTTLED 비율 |
|---|---|---:|---:|---:|---:|---:|---:|
| b100-1 | 7.67 / 16.44 | 2,429.2 / 3,259.0 | 0.5025 | 614 | 409.6 | 20 | 0.353 |
| b100-2 | 10.13 / 13.72 | 2,506.0 / 3,375.1 | 0.6583 | 786 | 19.4 | 0 | 0.327 |
| b100-3 | 6.24 / 8.01 | 2,557.0 / 3,656.6 | 0.737 | 921 | 12.0 | 0 | 0.290 |
| a100-1 | 8.33 / 5.27 | 3,888.9 / 4,759.8 | 0.5204 | 1,683 | 4,494.9 | 618 | 0.415 |
| a100-2 | 7.13 / 2.99 | 4,010.3 / 4,776.2 | 0.5304 | 1,709 | 4,612.6 | 619 | 0.425 |
| a100-3 | 5.26 / 1.50 | 4,001.7 / 4,800.8 | 0.5555 | 1,703 | 4,587.9 | 594 | 0.436 |

- B와 A는 3회 모두 p95 3.3~4.8 s, 오류율 0.50~0.74(k6 요청 실패 비율, 원인 분리 0건), 최상위 throttle 컨테이너는 `search-postgres`(0.29~0.35)와 `postgres`(0.42~0.44, cpus 2). B는 A와 같은 SQL이라 이전 결론(같은 CPU 병목)과 일치
- H1: A의 쓰기 p95 4,494.9~4,612.6 ms(검색 0건/s일 때 25.5 ms)로 반증 기준(1.5배 이하) 초과, 성립 유지. B 1회차 쓰기 p95 409.6 ms, 2, 3회차 19.4, 12.0 ms, C 7.4~9.0 ms

![exp190-r1255-b1-search-p95](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/b1-search-p95.png)

- Grafana 검색 p95 패널(후보 C `indexer-os`), 범위 epoch ms 1797106493966~1797106711857(c100-1 시작 30초 전부터 c100-3 종료 30초 뒤), 값은 서버 측 히스토그램이라 k6 p95와 다르며 12~20 ms
- sha256 77fed32ea6c692607312d02b0e38a49901716b70a0436131930629e37670ee7d

![exp190-r1255-b1-write-p95](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/b1-write-p95.png)

- Grafana 쓰기 API p95 패널(후보 C 부하 중), 범위 epoch ms 1797106538966~1797106703857, `status` 6.3~8.3 ms, `channel-availability` 2.7~6.8 ms, 선이 끊긴 구간은 run 사이 쓰기 부하가 없는 시각
- sha256 e09f330d56e61045dcb22795cfbfe6f6938fe53ca7bb4caa5d65dd82de43999a

- 캡처 0건: 컨테이너 CPU와 메모리 패널(`b1-container-cpu`, `b1-container-mem`)은 `No data`(cAdvisor가 Docker 29 containerd 스토어에서 컨테이너 레이어를 못 찾는 기존 한계), 값은 컨테이너 `cpu.stat` throttle 기록(`run-gate.sh end`)으로 대체

### BURST. burst 3배 60초(B-2)

| 후보 | 시작 load1 호스트/VM | 처리율 rps | 검색 p50 / p95 ms | 오류율 | dropped | 쓰기 p95 ms | 쓰기 오류 | lag 0까지 | lag 최대 | 정합 어긋남 | THROTTLED 비율 |
|---|---|---:|---:|---:|---:|---:|---:|---|---|---:|---:|
| C | 7.08 / 3.18 | 207.7 | 4,274.2 / 5,623.4 | 0 | 77,130 | 34.0 | 0 | 3.2초 | 101건 | 0 | 0.390 |
| B | 6.88 / 14.53 | 76.2 | 11,655.1 / 13,732.0 | 0.677 | 84,689 | 46.5 | 0 | 2.9초 | 6,469건 | 0 | 0.373 |
| A | 6.01 / 4.32 | 67.0 | 13,702.3 / 14,282.9 | 0.5554 | 85,199 | 14,301.0 | 358 | 해당 0건 | 해당 0건 | 해당 0건 | 0.415 |

- 판정 H2: 세 후보 모두 ✗(p95 100 ms 초과, 처리율 목표 1,500건/s의 4.5%~13.8%, dropped 1% 초과). 이전 재측정(C 11,088.4 ms와 110.9건/s, B 55,658.9 ms와 14.7건/s)과 비교해 C와 B는 p95 하락, 처리율 상승이지만 ✗ 유지
- 판정 H5: B, C ✓(burst 종료 뒤 lag 0까지 120초 이내, 정합 어긋남 0). A는 read model이 없어 판정 대상 아님, 쓰기 API가 burst 중 358건 실패(426건 중)
- 색인 lag p99(150초 창): B, C 모두 30초(히스토그램 질의값, 종단 회복 3초와 어긋나 최상위 버킷 한계로 추정, 원인 확인 0건), 종단 지표(`RECOVERY` 2.9, 3.2초)를 우선
- 해석: 후보 C는 오류 0이지만 처리율 207.7건/s이고 OpenSearch 컨테이너 throttle 비율 0.39(`cpus 2`), 후보 B와 A는 PostgreSQL이 병목. 후보당 1회라 존재 확인이고 ✗는 임계값 초과 1회로 성립

![exp190-r1255-b2-burst-c-search-p95](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/b2-burst-C-search-p95.png)

- Grafana 검색 p95 패널(후보 C burst), 범위 epoch ms 1797108116762~1797108212413, 서버 측 p95는 부하 시작 뒤 약 1.4 s까지 상승해 0.9 s로 내려옴(k6 p95 5,623.4 ms와 계측 위치가 달라 값 다름)
- sha256 b1b67106d784c63174cc9ecb91362aef00b6aa73417a50733cd68b2b5e298da8

![exp190-r1255-b2-burst-b-search-p95](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/b2-burst-B-search-p95.png)

- Grafana 검색 p95 패널(후보 B burst), 범위 epoch ms 1797107699313~1797107809058, 서버 측 p95 2.8~4.0 s 사이에서 부하 내내 유지
- sha256 bea32e3fe8367832364c7be5cade7d3060b0156b129957ece2ac4ab65fdc5ea0

![exp190-r1255-b2-burst-a-search-p95](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/b2-burst-A-search-p95.png)

- Grafana 검색 p95 패널(후보 A burst), 범위 epoch ms 1797107868899~1797107980262, 서버 측 p95 1.1~1.25 s(처리된 요청만 집계, 완료하지 못한 요청과 dropped는 k6 값으로만 확인)
- sha256 799c07b64f314f79761c18b9f7017ce51ead3b142244d91a2649348cd01fa0f9

![exp190-r1255-b2-burst-b-lag-p99](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/b2-burst-B-lag-p99.png)

- Grafana 색인 lag p99 패널(후보 B burst), 범위 epoch ms 1797107699313~1797107809058, 30 s에 평평한 선은 히스토그램 최상위 버킷 한계 추정(위 해석)
- sha256 cbfb7d5deb65718fcd15c46ee84dcdb7d605bea190d8fba9974cfc5032bf3f8a

![exp190-r1255-b2-kafkaui-groups](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/b2-kafkaui-groups.png)

- Kafka UI Consumers 화면(burst C 종료 뒤): `catalog-search-os` 멤버 1, lag 0, STABLE. `catalog-search-pg`는 후보 B를 내려 멤버 0, lag 9,067, EMPTY(후보 B 정지 중 쌓인 backlog)
- sha256 05cac99f338896b97c344592d71f43d40e7357ca59beef8656bf74606fe2caa8

### 재이행 판정 요약

| 가설 | 재이행 판정 | 비고 |
|---|---|---|
| H1 | ✓ 유지 | A 쓰기 p95 4,494.9~4,612.6 ms(쓰기만 25.5 ms) |
| H2 | ✗ 세 후보 | 100건/s는 C만 통과(14.8~18.8 ms), B 3.3~3.7 s, A 4.8 s, burst 3배는 세 후보 모두 초과 |
| H5 burst | ✓ B, C | lag 0까지 2.9초, 3.2초, 어긋남 0 |
| C100 연속 3회 | 충족 | ADR-0168 결정 5의 첫 재검토 조건 충족, 나머지 조건은 유지 |
| H6, REL | 실행 0건 | 범위 밖 결정 유지 |

## 재이행 2차(broker quota 제거, #1255)

1차 재이행의 모든 run이 THROTTLED였고 최상위는 Kafka broker(CFS quota `cpus 0.75`, 비율 0.15~0.17)였다. 통합 브랜치에서 broker quota를 빼고 cpuset 0-7만 남겨(`compose.kafka.yaml`) 판정 셀만 다시 실행. 1차 값은 지우지 않고 아래 표에서 비교

### 범위와 근거

- 재실행: C100 후보 C 연속 3회, burst C 1회(한 창에서 스택 기동, 시드 300,120건, 후보 C 스캔, 핫셋, C100, burst 순서)
- 재실행 0건: 후보 B, A의 C100과 burst. 1차 값이 오류율 0.50~0.74(burst B 0.677, burst A 0.5554)이고 최상위 throttle 컨테이너가 broker 아닌 `search-postgres`(비율 0.29~0.35)와 `postgres`(0.42~0.44)로 SQL 병목이 지배하는 구성이라 broker quota 제거의 영향이 작다는 추정(검증 run 0건)
- 오버레이(`compose.b.yaml`)의 다른 quota는 유지: `postgres`, `search-postgres`, `opensearch` cpus 2는 세 저장소 서버 크기 통일 조건(2 vCPU), `application`, indexer cpus 0.75는 출하 설정이라 변경 0건; 이번 run에서 THROTTLED 상위는 C100 1회차 `application`(비율 0.062)과 burst C `opensearch`(비율 0.257, 623/794 기간)로 모두 후보 서버 크기 한도 자체의 포화; 이를 풀면 후보 서버 크기가 통일 조건에서 벗어나므로 풀지 않고 해석 한계로 기록
- 이미지 `atlas-application:ev-b8e6fcf9245a`(1차와 동일, 이후 커밋의 변경은 load-tests와 docs뿐), 잠금 tag와 스택 라벨 `evb`, 호스트 load1은 기록만, 스택 기동 전 기준선 4.01, `guard` 0, 유휴 CPU 합 7.6~18.1%, 폐기 run 0건
- 시작 load1: c100-1 호스트 11.65(VM 2.51)로 이슈의 8 미만 기준 초과, 교정 게이트는 기록만이라 폐기 0건. c100-1은 쓰기 오류 23건, 쓰기 p99 1,394.3 ms(호스트 쪽 부하가 SUT 쪽 쓰기 경로에도 영향을 준 것으로 추정, 검증 0건)

### 2차 C100. 후보 C 100건/s p95 연속 3회

| run | 시작 load1 호스트/VM | 검색 p50 / p95 ms | 오류율 | dropped | 쓰기 p95 ms | THROTTLED 비율(상위) |
|---|---|---:|---:|---:|---:|---|
| c100-1 | 11.65 / 2.51 | 5.4 / 18.3 | 0 | 0 | 52.9 | 0.062(`application`) |
| c100-2 | 7.68 / 3.17 | 5.3 / 25.0 | 0 | 0 | 10.8 | 0.028(`opensearch`) |
| c100-3 | 7.76 / 2.39 | 4.9 / 15.2 | 0 | 0 | 14.2 | 0.027(`application`) |

- 판정: 사전 등록 규칙 충족 유지(3회 모두 p95 100 ms 이하, 오류율 0, dropped 0). 통계 해석은 1차와 같이 p95 초과 확률의 95% 상한 63.2%와 양립
- 1차(18.8, 15.9, 14.8 ms)와 비교: p95는 18.3, 25.0, 15.2 ms로 같은 자릿수, 범위 안 차이이고 THROTTLED 비율은 0.152~0.164에서 0.027~0.062로 하락(c100-2, c100-3은 사전 등록 임계 0.05 미만 `THROTTLE_OK`); p95가 broker quota 제거 뒤에도 줄지 않은 점은 C100 부하(100건/s)의 병목이 broker가 아니었다는 추정과 일치하고, 이 구간에서는 quota가 지연의 요인이 아니었음을 시사; 쓰기 p95는 7.4~9.0 ms에서 10.8~52.9 ms로 올랐고 이 차이는 c100-1의 시작 시점 호스트 load1 11.65와 겹치며 원인 분리 run 0건
- W: outbox 6,947행(미발행 0), relay 발행 6,947, topic 6,947, indexer 반영 6,895, 무시 52, 정합 어긋남 0

![exp190-r1255-b3-c100-search-p95](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/b3-c100-search-p95.png)

- Grafana 검색 p95 패널(후보 C `indexer-os`, 2차 창), 범위 epoch ms 1797121133472~1797121303383, 두 번의 봉우리(39 ms, 38 ms)는 run 시작 직후이고 서버 측 p95는 12~39 ms
- sha256 1b477fc148b7220e521846c98fe368ca3e564eaaea5641c3bece10e8acccb174

### 2차 BURST C 1회

| 비교 | 시작 load1 호스트/VM | 처리율 rps | 검색 p50 / p95 ms | 오류율 | dropped | 쓰기 p95 ms | lag 0까지 | lag 최대 | 정합 어긋남 | THROTTLED 비율(상위) |
|---|---|---:|---:|---:|---:|---:|---|---|---:|---|
| 1차 | 7.08 / 3.18 | 207.7 | 4,274.2 / 5,623.4 | 0 | 77,130 | 34.0 | 3.2초 | 101건 | 0 | 0.390(`opensearch`) |
| 2차 | 6.85 / 2.00 | 278.7 | 3,261.3 / 3,872.1 | 0 | 72,965 | 28.4 | 1.2초 | 32건 | 0 | 0.257(`opensearch`) |

- 판정: H2 ✗ 유지(p95 3,872.1 ms, 처리율 목표 1,500건/s의 18.6%, dropped 1% 초과); H5 ✓ 유지(lag 0까지 1.2초, 어긋남 0); 후보당 1회라 존재 확인
- 1차 대비: p95는 5,623.4에서 3,872.1 ms로 31% 하락, 처리율은 207.7에서 278.7건/s로 34% 상승; 방향은 broker quota 제거와 일치하지만 1회씩이고 1차는 이 창과 다른 스택 상태(후보 B 사용 뒤)에서 돌아 효과 크기는 확정 불가; ✗ 판정은 불변이고 남은 병목은 `opensearch` cpus 2의 throttle(비율 0.257)

### 색인 lag p99의 30초 상한

- 원인 확인: `ProductChangeEventConsumer`의 `catalog.search.index.lag` 타이머는 `publishPercentileHistogram()`만 설정한 Micrometer 기본 버킷이고, 실행 중인 Prometheus의 `catalog_search_index_lag_seconds_bucket`은 `le` 0.001에서 30.0까지 유한 버킷 68개와 `+Inf`. `histogram_quantile`은 분위수가 `+Inf` 버킷에 들어가면 가장 높은 유한 경계인 30을 돌려주므로 1차의 "p99 = 30초"는 lag이 30초 초과인 이벤트가 전체의 1% 이상이라는 뜻이고 실제 p99 값이 아님
- 1차 30초의 가능한 원인(추정, 검증 0건): 1차 burst C 직전 `cand_up c`가 후보 C를 막 올린 직후라 멈춰 있던 동안 쌓인 backlog 이벤트(변경 시각이 오래됨)를 150초 질의 창 안에서 소화
- 2차 보완: (a) 후보 C가 막 올라온 상태가 아니라 스캔과 C100 3회 뒤의 연속 가동 구간에서 돌려 backlog 영향을 제거, (b) 150초 창의 누적 버킷에서 분위수가 속한 버킷 경계를 확인; burst C 창의 이벤트 12,290건 중 0.447 s 이하 99.29%, 0.536 s 이하 99.94%, 0.716 s 이하 100%(30초 초과 0건); `histogram_quantile` p99 0.44 s, 종단 시각 지표 `RECOVERY`(burst 종료부터 lag 0까지) 1.2초, `LAGMAX` 32건과 일치
- 판정 연결: H3(색인 lag p99 5초 이하)는 후보 C에서 이 run 기준 성립(p99 0.44 s), 후보 B는 이 2차에서 재실행 0건이라 1차 값(burst 중 B 30초 상한) 유지. 하네스에는 `increase(..._bucket[150s])`의 `le`별 값을 출력하는 질의가 없어 이번엔 Prometheus 질의를 직접 사용(재현: `sum by (le) (increase(catalog_search_index_lag_seconds_bucket{job="indexer-os"}[200s]))`)

![exp190-r1255-b3-burst-c-search-p95](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/b3-burst-C-search-p95.png)

- Grafana 검색 p95 패널(후보 C burst, 2차 창), 범위 epoch ms 1797121308439~1797121400237, 서버 측 p95가 부하 시작 뒤 약 1.07 s로 오른 뒤 0.67 s까지 내려옴(k6 p95 3,872.1 ms와 계측 위치가 달라 값이 다름)
- sha256 99df179ed6f59db23bb99f9435289feb14ea996d5bfd92474586c5d4d17b254a

![exp190-r1255-b3-burst-c-lag-p99](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1256/b3-burst-C-lag-p99.png)

- Grafana 색인 lag p99 패널(후보 C burst, 2차 창), 범위 epoch ms 1797121308439~1797121400237, p99 0.34~0.57 s로 30초 상한 미도달
- sha256 bec1bf97426685f6d24a07658410c4b1d870e720e98f414c097deed959f90962

### 재이행 2차 판정 요약

| 가설 | 2차 판정 | 비고 |
|---|---|---|
| C100 연속 3회 | 충족 유지 | p95 18.3, 25.0, 15.2 ms, 오류 0, dropped 0 |
| H2 burst C | ✗ 유지 | p95 3,872.1 ms |
| H5 burst C | ✓ 유지 | lag 0까지 1.2초, 어긋남 0 |
| H3 lag p99 | C 성립(0.44 s) | 1차 30초는 히스토그램 최상위 버킷 한계, 후보 B 재측정 0건 |
| 후보 B, A | 1차 유지 | 2차 재실행 0건(위 근거) |

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| version-gated upsert가 중복·역전 뒤에도 원본과 같은 상태로 수렴 | 주입 12,980건과 중복 500건, 두 저장소 어긋남 0, 통합 테스트 | 상 |
| 이 호스트에서 세 후보 모두 검색 p95 100 ms 초과 | 2차 matrix 7개 run, 오염 run | 하(호스트 포화 변수와 분리 불가) |
| indexer 80초 중지 뒤 B 32초, C 62초 안에 lag 0 | 샘플 4개(간격 30초 이상) | 중 |
| B의 오류는 Hikari pool(20) 포화 | indexer 로그 `HikariPool-1` timeout | 중 |

## 재현

1. 환경: `source load-tests/event-platform/b-catalog-read-model/env.sh <tag>`(체크아웃은 `$HOME` 아래), `S up <tag> <commit>`
2. 데이터: `product-search-relevance.sql`과 `product-search-scale.sql`을 한 psql 세션(`-v n=300000`)으로 실행, `VACUUM ANALYZE`
3. 색인: `POST indexer-pg:8080/api/internal/read-model/products/reindex`(B, C는 `indexer-os`, 헤더 `X-Atlas-Service-Token`)
   - 측정 당시 경로는 `POST indexer:8100/internal/reindex/scan`
4. hot set: `k6/write.js`(`MODE=seed`), 검색: `catalog-search/mix.js`, 쓰기: `k6/write.js`(`MODE=run`)
5. 장애·정합: `inject.py`(역전, 중복), `consistency.py`, 서비스 중지는 `docker compose stop`
6. 삭제 파일은 없고 원자료는 저장소 밖 임시 디렉터리에 보관

## 검증 상태

- 구조 변경: 측정은 별도 Boot 모듈로 했고 이후 `atlas-catalog` 안으로 합침. 합친 구성의 시간 값은 이 문서에 없고, 정합성 시험은 같은 불변식으로 이동
- 합친 뒤 스모크(2026-12-12): `source env.sh evb; S up evb HEAD`, 합성 상품 4개 주입(`inject.py`의 synth 모드, 기대값 파일 출력, 상품 수 4) 통과, indexer-pg와 indexer-os가 같은 `atlas-application` 이미지 role 설정으로 기동, 주입한 ACTIVE 상품이 두 `GET /api/read-model/products/search` 에서 검색 가능, 첫 기동은 `JavaMailSender` bean 부재로 indexer 기동 실패(`SPRING_MAIL_HOST` 추가로 해소), 대시보드 쿼리 10개 중 8개는 series 반환, 부하 전 지표 2개(원본 검색, 쓰기 PUT)는 요청이 없어 0개, cAdvisor 컨테이너별 CPU·메모리 2개 쿼리는 실패(Docker 29 containerd 스토어에서 cAdvisor가 컨테이너 레이어를 못 찾음, 합치기와 무관, `docker stats` 로 대체), relay(상품 변경 → outbox → relay) 경로는 이 스모크의 범위 밖

- ✓ 구현: outbox(V43), relay, indexer, 후보 B와 C의 저장소 구현, 통합 테스트 8건 통과
- ✓ 정합(H4)과 broker 중지 회복: 중복 500건, 역전 12,980건, broker 55.6초 중지 뒤 두 저장소 어긋남 0
- ✓ H1: 검색 동시 부하에서 A의 쓰기 p95 4.3~4.7 s(쓰기만 25.5 ms)
- ✗ H2: 세 후보 모두 p95 100 ms 초과(최선 C 149.3 ms), 2차 창 run 시작 load1은 12.30~26.60으로 8 미만 기준 미충족(외부 간섭은 없고 자체 스택 부하)
- 재측정(#1255): 쓰기 경로 점검 통과, C 100건/s p95 3회 모두 100 ms 초과(2,835.0, 359.7, 199.8 ms)로 전환 재검토 조건 미충족, burst 3배 B와 C는 H2 ✗, H5 ✓, 관련도 B 64/64, C 1/64
- 보충 창 3회차: replay 3회 중단과 참고 run 1회(indexer OOMKilled로 미완), burst A 시도 0건
- 보충 창: replay와 burst A는 호스트 load1 기준 미달로 3회 폐기(유효 run 0건), GUI 증거 3장(Grafana 2, Kafka UI 1) 게시, 판정 변경 0건
- 범위 밖 결정: burst 3배의 A, replay(유효 run 0건), flamegraph와 pev2 0건
- 측정 한계: 합성 데이터 300,120건(1/33.3), 단일 호스트, 후보별 `cpus: 4`, 2차 창 run은 후보당 2회
