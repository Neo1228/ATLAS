# EXP-190: 상품 검색 read model 동기화와 저장소 후보 비교

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — 추가할 행은 최종 보고에 기재(부모가 일괄 갱신)

- 상태: ✓ 완료(부분, 2차 측정 창과 #1257 후속 측정, #1259 공정 대안 비교, #1261 검색 전용 JVM 분리와 요인 분리 포함), 사전 등록은 측정 전 커밋(`afaac863`, 원격 브랜치에 먼저 push), 결정은 [ADR-0168](../02-decisions/adr/ADR-0168-catalog-search-read-model-event-sync.md)에 반영, 실행하지 못한 칸은 `범위 밖 결정` 표에 이유와 재검토 조건 기록
- 날짜: 2026-12-11
- 관련:
  - [#1251](https://github.com/Neo1228/ATLAS/issues/1251), 상위 [#1249](https://github.com/Neo1228/ATLAS/issues/1249)
  - [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md), [EXP-123](EXP-123-product-search-candidate-pruning-at-scale.md), [EXP-126](EXP-126-product-search-common-gram-top-tier.md), [EXP-135](EXP-135-product-search-http-mixed-load.md)
  - [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [ADR-0143](../02-decisions/adr/ADR-0143-kafka-ha-and-buffer.md)
  - [#1261](https://github.com/Neo1228/ATLAS/issues/1261)(검색 전용 JVM과 쓰기 p95 요인 분리)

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

- PostgreSQL read replica: 후보에서 제외, 별도 PostgreSQL 투영(B)이 대체(#1259에서 제외를 철회하고 A-R로 측정, 결과는 "공정 대안 재검토 결과(#1259 B)")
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
| 이벤트 로그 replay 소요(H6) | #1257에서 후보 C 1회 실행(replay 103.5초 ≥ 전체 스캔 42.4초, H6 ✗, 아래 "후속 측정 결과(#1257)"), 이전 유효 run 0건: 3회차 창의 참고 run에서 indexer 컨테이너 OOMKilled(상한 640 MiB)로 B 245,500행, C 240,500행에서 정지(아래 보충 창 3회차), 1회차 창은 시작 load1 10.88(VM 13.19)과 OpenSearch OOMKilled로 폐기, 보충 창은 호스트 load1 10.99, 14.90으로 2회 중단(아래 보충 창) | indexer 컨테이너 메모리 상한을 올리고 호스트 단독 창에서 replay 단계만 재실행 |
| 라벨 질의 64건의 C 상위 5건 일치율 | #1255 재측정에서 실행(C 집합 일치 1/64), #1257에서 설정 조정 후 재측정(C1: 집합 47/64, overlap@5 0.8906, 라벨 nDCG@5 0.7776, 주 기준 ✓) | 충족. 재검토 조건: 질의 구조나 분석기 설정 변경 때 |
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

## 외부 근거(#1257)

열람은 `fetch-doc.py`와 `read`로 본문을 직접 연 것에 한정, 아래 표의 "확인한 문장"은 그 본문에서 옮긴 요지다. 출처 유형은 공식(제품 문서, 소스, 학술 논문)과 사설(기업 블로그, 개인 블로그, 벤더 글)로 나누고, 신뢰 판단은 저자와 소속, 재현 가능한 설정 공개 여부로 적는다. 사설 자료는 근거 강도를 "사례"로 한정하고 설정값의 단독 근거로 쓰지 않는다

### 분석기와 질의 설정

| # | 유형 | 출처 | 확인한 문장 요약 | 신뢰 판단 | 설정에 미친 영향 |
|---|---|---|---|---|---|
| E1 | 공식 | [OpenSearch ngram tokenizer](https://docs.opensearch.org/latest/analyzers/tokenizers/ngram/) | `min_gram` 기본 1, `max_gram` 기본 2, 둘의 차이 상한은 `index.max_ngram_diff`(기본 1) | 제품 문서, 예제 요청 공개 | 현행 2~3 혼합은 기본 한도 안임을 확인, C1은 같은 길이로 고정 |
| E2 | 공식 | [Elasticsearch N-gram tokenizer](https://www.elastic.co/docs/reference/text-analysis/analysis-ngram-tokenizer) | "min_gram과 max_gram을 같은 값으로 두는 것이 보통 합리적", 길이가 짧을수록 일치 문서가 늘고 품질이 낮아짐, 길이 3(tri-gram)이 출발점 | 제품 문서 | C1: 한글 2-gram 고정, 영숫자 3-gram 고정(A와 같은 길이) |
| E3 | 공식 | [Elasticsearch Edge n-gram tokenizer](https://www.elastic.co/docs/reference/text-analysis/analysis-edgengram-tokenizer) | 색인과 검색에 같은 분석기를 쓰는 것이 일반 권고지만 edge_ngram은 색인 시점에만 쓰고 검색어는 사용자가 친 그대로 검색 | 제품 문서 | edge n-gram은 접두어 자동완성용이라 어절 중간 일치("잠옷" 대 "강아지잠옷")를 못 잡아 후보에서 제외 |
| E4 | 공식 | [Elasticsearch multi_match](https://www.elastic.co/docs/reference/query-languages/query-dsl/query-dsl-multi-match-query), [OpenSearch multi_match](https://docs.opensearch.org/latest/query-dsl/full-text/multi-match/) | `best_fields`는 가장 좋은 필드 하나의 점수를 쓰고, "`operator`와 `minimum_should_match`가 필드마다 따로 적용되어 의도와 다를 가능성이 큼" | 제품 문서 두 곳이 같은 내용 | 현행 C(`name^2`, `description` 필드별 40%)와 A(이름+설명 합집합 기준)의 후보 조건이 달라지는 원인 1건 확인, C1은 합친 필드(`all`)에 한 번만 적용 |
| E5 | 공식 | [OpenSearch minimum_should_match](https://docs.opensearch.org/latest/query-dsl/minimum-should-match/) | 양의 백분율은 "가장 가까운 정수로 내림", 음의 백분율은 "허용하는 불일치 수를 내림" | 제품 문서 | A의 요구 일치 수 ⌈2n/5⌉와 C의 40% 내림이 n에 따라 다름. C1은 `-60%`(요구 수 = n − ⌊0.6n⌋ = ⌈0.4n⌉) 사용 |
| E6 | 공식 | [Elasticsearch similarity](https://www.elastic.co/docs/reference/elasticsearch/index-settings/similarity), [OpenSearch similarity](https://docs.opensearch.org/latest/field-types/mapping-parameters/similarity/) | BM25가 기본(k1 1.2, b 0.75)이며 짧은 필드(이름)에 유리하다고 문서화, `boolean`은 "상수 점수 1 또는 0, 일치 여부만 볼 때 사용" | 제품 문서 | A의 점수(겹침 수 가중합)는 IDF와 길이 정규화가 없으므로 C1은 `boolean` 유사도로 일치 수를 세어 같은 구조로 맞춤 |
| E7 | 공식 | [Elastic Practical BM25 Part 2](https://www.elastic.co/blog/practical-bm25-part-2-the-bm25-algorithm-and-its-variables) | 필드 길이는 term 수 기준, 평균보다 긴 필드의 점수는 내려가고 짧으면 올라감 | 제품 개발사 블로그 | ngram은 토큰 수가 글자 수에 비례하므로 설명이 긴 상품의 BM25 점수가 눌림, 현행 C 순위가 A의 "이름이 짧은 상품 우선"과 다른 방향일 가설(C0 재현에서 확인) |
| E8 | 공식 | [Elastic Nori 소개](https://www.elastic.co/blog/nori-the-official-elasticsearch-plugin-for-korean-language-analysis), [nori_tokenizer](https://www.elastic.co/docs/reference/elasticsearch/plugins/analysis-nori-tokenizer) | 6.4부터 공식 plugin `analysis-nori`, `decompound_mode`는 `none`, `discard`(기본), `mixed`(원형 유지) | 제품 문서와 제작자 글 | C2의 토크나이저는 `mixed`(복합명사 원형과 분해형 모두 색인) |
| E9 | 공식 | [Lucene `KoreanPartOfSpeechStopFilter` 소스](https://raw.githubusercontent.com/apache/lucene/main/lucene/analysis/nori/src/java/org/apache/lucene/analysis/ko/KoreanPartOfSpeechStopFilter.java), [nori_part_of_speech](https://www.elastic.co/docs/reference/elasticsearch/plugins/analysis-nori-speech) | 기본 제거 품사에 조사(`JKS`~`JX`)와 어미(`EP`, `EF`, `EC`, `ETN`, `ETM`)가 있고, 접두사 `XPN`도 기본 제거되어 "비급여"가 "급여"가 됨 | 소스 직접 확인 | nori는 A의 `catalog_search_terms`(조사 제거)와 같은 효과를 분석기 안에서 제공, 접두사 손실은 한계로 기록(C2 기본 stoptags 유지) |
| E10 | 공식 | [OpenSearch additional plugins](https://docs.opensearch.org/latest/install-and-configure/additional-plugins/index/) | `analysis-nori`: 추가 plugin 목록에 수록. 이 저장소의 `opensearchproject/opensearch:2.19.1` 이미지 `plugins` 디렉터리 목록 직접 확인: 포함 0건 | 문서와 직접 확인 | C2에는 `opensearch-plugin install analysis-nori`를 얹은 파생 이미지가 필요(운영 이미지 변경 비용), 하네스는 `opensearch-nori.Dockerfile` |
| E11 | 공식 | [PostgreSQL pg_trgm](https://www.postgresql.org/docs/current/pgtrgm.html) | 비단어 문자를 무시하고 단어 앞에 공백 2개, 뒤에 1개를 붙여 trigram 추출, `similarity`는 0~1 | 제품 문서 | 현행 A는 pg_trgm이 아니라 V14 함수(한글 2-gram, 영숫자 3-gram, 앞뒤 공백 1개). V14 주석이 C ctype에서 pg_trgm이 한글을 버린다고 기록. "trigram similarity와 BM25의 차이"가 아니라 "겹침 수 가중합과 BM25의 차이"가 실제 대조 |

### 한국어 검색 사례(사설)

| # | 유형 | 출처 | 확인한 문장 요약 | 신뢰 판단 | 설정에 미친 영향 |
|---|---|---|---|---|---|
| K1 | 사설(기업) | [스포카 기술 블로그, 2025-03](https://spoqa.github.io/2025/03/04/es-dev.html) | 품목명 검색에서 Nori 필드와 Nori+N-gram 필드를 가중치 10 대 5로 두고, 유통사마다 품목명이 달라 전체 데이터 기준 IDF가 오히려 역효과라 IDF 제외 점수를 검토. 2025-01 검색 결과 성공률 98.6%, 검색 목적 달성률 73.6% | 실서비스 설정과 수치 공개, 단일 사례 | C2의 필드 가중치를 10 대 5 비율(nori 대 ngram)로 고정. IDF 역효과 보고는 C1(`boolean`)의 설계 이유 보강 |
| K2 | 사설(개인) | [lamttic, 2020-03](https://lamttic.github.io/2020/03/10/01.html) | nori가 인식하지 못하는 형태소나 일부 포함 키워드는 검색 결과에 안 나오는 문제가 있어 nori와 ngram을 함께 사용 | 개인 글, 설정 공개 | C2가 nori 단독이 아닌 nori+ngram 구성인 이유 |
| K3 | 사설(개인) | [programming-tree, 2025-03](https://programming-tree.tistory.com/146) | 일반 n-gram은 인덱스가 크고 "지잠" 같은 의미 없는 일치가 생겨 edge n-gram 채택 | 개인 학습 글, 측정 수치 0건 | **K1, K2와 결론이 엇갈림**: K1, K2는 일반 ngram을 보조 필드로 유지, K3는 일반 ngram을 배제. 이 실험은 둘 다 측정하지 않고 E3(공식)에 따라 edge는 제외, 일반 ngram의 잡음은 C2에서 가중치로 낮춰 다룸 |
| K4 | 사설(기업) | [당근 검색팀 텀분절, 2022-01](https://medium.com/daangn/%EC%A0%9C%EA%B0%80-%EB%93%B1%EB%A1%9D%ED%95%9C-%EB%AC%BC%EA%B1%B4%EC%9D%B4-%EB%B3%B4%EC%9D%B4%EC%A7%80-%EC%95%8A%EC%95%84%EC%9A%94-%ED%85%80%EB%B6%84%EC%A0%88-30117c95c5fc) | 삼성노트북 검색 중 26%가 띄어쓰기를 포함, 형태소 분석이 "테니스라켓"을 "테, 니스, 라켓"으로 쪼개는 오분석이 있어 사전 보강 필요 | 대규모 실서비스 운영팀 | nori 단독의 재현율 한계 근거, 라벨 질의의 띄어쓰기 변형("보조 배터리", "선 크림", "기계식키보드")을 C2 판정 때 별도 확인 |
| K5 | 사설(개인) | [김종민(Elastic 한국), 2019-08](http://kimjmin.net/2019/08/2019-08-how-to-analyze-korean/) | `decompound_mode` 기본값은 `discard`이고 `mixed`로 바꾸면 "홍대입구" 원형 term 저장 | Elastic 소속 엔지니어의 개인 글 | E8과 같은 결론, C2 `mixed` 선택 보강 |
| K6 | 사설(기업) | [우아한형제들, 2024-11](https://techblog.woowahan.com/20161) | 검색 API 개선에서 "운영 버전과 변경 버전의 API 응답값 차이"를 비교하는 스크립트로 성능 개선이 응답을 바꾸지 않았음을 검증 | 대규모 서비스 운영팀 | 응답 동치 검증은 의미를 바꾸지 않는 변경(성능, 리팩터링)에서 쓰인 사례, 분석기 교체는 의미가 바뀌므로 동치 목표의 적용 범위를 P1(같은 의미를 다른 저장소에 옮긴 경우)로 한정 |

### 일치율 지표와 판정 기준

| # | 유형 | 출처 | 확인한 문장 요약 | 신뢰 판단 | 설정에 미친 영향 |
|---|---|---|---|---|---|
| M1 | 사설(벤더) | [exuverse, Solr→ES 마이그레이션](https://www.exuverse.com/solr-to-elasticsearch-migration) | "같은 결과가 목표가 아니다, 목표는 사용자에게 보이는 퇴행 0건이며 판정 목록(graded 0~3)으로 측정", "top-10 겹침이 낮아도 자동으로 나쁜 것이 아니고 겹침이 낮고 nDCG도 낮을 때가 문제" | 저자 불명 벤더 블로그, 수치 근거 0건, 같은 주장을 M2가 부분 지지 | 판정 기준의 주(主)를 사용자 품질(라벨 nDCG, recall)로 정하는 근거 1 |
| M2 | 사설(벤더) | [mironsoft, Solr→ES](https://www.mironsoft.de/en/blog/elasticsearch-magento-search-migration-from-solr) | 완전한 동일성은 현실적 목표가 아니고(TF-IDF 대 BM25), 순서와 관련도의 "큰 편차"는 스키마 매핑 오류나 boost 누락 신호 | 벤더 블로그, 저자 불명 | M1과 같은 방향이되 "큰 편차는 설정 오류 신호"라는 점에서 보조 기준(일치율)을 버리지 않고 기록하는 근거 |
| M3 | 공식 | [Elastic Test-Driven Relevance Tuning](https://elastic.co/blog/test-driven-relevance-tuning-of-elasticsearch-using-the-ranking-evaluation-api), [Ranking Evaluation API](https://www.elastic.co/docs/api/doc/elasticsearch/operation/operation-rank-eval) | "사용자가 만족할지는 결국 유일하게 의미 있는 지표이지만 예측하기 어렵고", 어떤 설정이 맞는지 정확한 선택 기준 제시 불가. `rank_eval`이 DCG(`normalize`로 nDCG)를 지원 | 제품 개발사 | 라벨(등급 2, 1)에 기반한 nDCG@5, recall@5를 주 기준으로 사용(정의는 기존 `ProductSearchRelevanceIntegrationTest`와 동일) |
| M4 | 공식 | [Webber, Moffat, Zobel, "A similarity measure for indefinite rankings"(RBO), ACM TOIS 2010](https://dl.acm.org/doi/10.1145/1852102.1852106), 본문 PDF는 저자 공개본 | 서로 다른 검색 엔진의 같은 질의 결과처럼 불완전한 순위 비교에서 필요한 성질: 겹치지 않는 항목 처리, 상위 순위에 가중, 평가 깊이에 단조 | 동료 심사 학술지 | overlap@5는 순위 가중 0, 5개 안의 위치 차이 미반영. 그래서 순서 일치와 공통 항목 Kendall tau-b를 함께 기록하고 RBO는 구현 0건(k=5의 잘린 prefix에서 RBO의 추가 정보량이 작다는 가설, 검증 0건) |
| M5 | 공식(초록만) | [Fagin, Kumar, Sivakumar, "Comparing Top k Lists", SIAM J. Discrete Math 2003](https://epubs.siam.org/doi/10.1137/S0895480102412856) | 초록: "top k 목록 사이의 여러 거리 척도를 제안, 일부는 metric이고 일부는 아님" | 검색 결과의 초록 문장만 확인, 본문 열람 0건(PDF 404와 403) | 거리 척도 선택의 정당화에만 사용, 설정과 기준값에는 영향 0건 |
| M6 | 공개 백과 | [Kendall rank correlation](https://en.wikipedia.org/wiki/Kendall_rank_correlation_coefficient) | 동점이 있으면 tau-a는 ±1에 못 닿고, tau-b가 동점을 보정 | 편집 위키, 정의 확인용 | A의 top-5가 점수 동점으로 정해지는 질의가 있으므로 tau-b 사용 |

### 열람하지 못한 자료

| 출처 | 시도 | 결과 |
|---|---|---|
| 요기요 "형태소 분석기의 한계와 극복" | `fetch-doc.py`, 직접 | HTTP 403, 프록시는 Cloudflare 확인 화면("Just a moment...")이라 본문 0건, 열람 0건 |
| Lee 1997(SIGIR) 결과 집합 겹침과 관련도, Spoerri 2005 | 직접, 프록시 | CAPTCHA와 403, 열람 0건 |
| Fagin 본문 PDF(저자 공개본 두 곳) | 직접, 프록시 | HTTP 404 두 건, 열람 0건 |
| Manning IR 교재 Evaluation 장 | `fetch-doc.py` | 본문 파일 생성 0건, 열람 0건 |

### 사설 자료 사이의 엇갈림과 외부 근거의 한계

- 일반 ngram의 채택 여부: K1, K2는 nori 보조 필드로 유지, K3는 배제(공식 E3는 edge n-gram을 접두어용으로 규정). 세 글 모두 한국어 검색 품질의 수치 비교를 싣지 않아(K1만 성공률 수치) 어느 쪽이 맞는지 이 자료만으로 판정 불가, 그래서 C2에서 가중치(10 대 5)로 낮추고 이 실험의 라벨로 직접 측정
- 일치율 대 품질: M1은 "일치가 목표가 아님", M2는 "큰 편차는 오류 신호". 서로 모순되지 않지만 강조점이 다르므로 주 기준을 품질, 보조 기준을 일치율로 이중 등록
- **외부에서 일치율 수치 기준(overlap@5 0.8, 집합 일치 0.9)을 직접 제시한 자료 열람 0건**: 아래 사전 등록의 보조 기준값은 이슈가 예시한 값이며 외부 근거가 없는 관례 값(규칙 밖 판단)으로 표기
- 사설 자료는 모두 사례이고 재현 실험 공개 0건, 설정 변경의 직접 이유는 공식 자료(E1~E11)에 두고 사설은 후보 구성과 한계 서술에만 사용

## 현행 검색 질의의 의미(코드로 확정, #1257)

### A와 C 대조

| 항목 | A: `ProductRepository.searchPublic`와 V14 함수 | C: `OpenSearchProductSearchRepository` 현행 |
|---|---|---|
| 질의 정규화 | `catalog_search_terms`: 3음절 이상 한글 어절 끝 조사 하나 제거(`으로·에서·에게·하고·을·를·이·가·은·는·로·에·도·와·과·랑`), 요청 동사 16개 제거 | 없음, 원문 그대로 분석 |
| 토큰 | `catalog_search_grams`: 한글은 음절 2-gram, 영숫자는 3-gram, 어절마다 앞뒤 공백 1개 패딩, 중복 제거. pg_trgm 아님 | `ngram` tokenizer 2~3 혼합, 패딩 0, 중복 유지, 글자·숫자만 |
| 후보 조건 | 질의 n-gram n개 중 ⌈2n/5⌉개 이상이 이름+설명 합집합에 존재(이름이 모두 포함하면 통과) | `multi_match` `best_fields`에 `minimum_should_match` 40%, 필드별(이름 따로, 설명 따로) 적용에 내림(E4, E5) |
| 점수 | 2×(이름에 있는 질의 n-gram 수) + (이름+설명에 있는 질의 n-gram 수), 이름이 질의 n-gram을 모두 가지면 3n | BM25(IDF, 필드 길이 정규화)의 필드별 최댓값(E6, E7) |
| 동점 | 이름 n-gram 수 적은 순, `product_id` 순(결정적) | 정의 0건(Lucene 문서 순서) |
| 필터 | `ACTIVE`, `ONLINE_STORE` 노출 | 동일(`status`, `online_available` term 필터) |
| 가격 조건 | `minPriceWon`·`maxPriceWon` 지원 | 이 시나리오에서 0건(둘 다 미사용) |

- A 점수 정리: 질의 n-gram마다 이름에 있으면 3점, 설명에만 있으면 1점의 합이고, 이름이 모두 포함하는 경우의 3n과 일치
- 원인 후보와 사전 분류(측정 전 코드 대조): 필터는 같아 원인 아님, 정규화 부재(조사가 붙은 질의 16건 후보), 토큰 체계 차이(패딩, 2~3 혼합), 후보 조건의 필드별 적용과 내림, 점수 체계 차이(BM25 대 겹침 수), 동점 규칙 차이. "분석기 차이"와 "점수·필터 의미 차이" 중 어느 쪽인지는 아래 후보 사다리(C0, C1, P1)에서 한 요소씩 바꿔 분리

## 후속 측정 사전 등록(#1257, 측정 전 커밋)

[#1257](https://github.com/Neo1228/ATLAS/issues/1257)의 B 범위. 측정 전 커밋하는 절이며 측정 뒤 지표와 판정 기준 변경 금지, 규칙에 없는 분기는 `규칙 밖 판단`으로 기록

### 기지 사항(사전 등록 시점)

- 이전 측정(#1255): C의 상위 5건 집합 일치 1/64, overlap@5 평균 0.275(`relevance.py`, 300,120건 카탈로그), 원인 분리 실행 0건
- 현행 A의 라벨 지표는 `ProductSearchRelevanceIntegrationTest`가 recall@5 0.956, nDCG@5 0.771로 고정 단언(상품 120개, 라벨 질의 64건, 라벨은 검색 방식을 돌리기 전에 작성)
- replay(H6) 유효 run 0건, 마지막 시도는 indexer 컨테이너 OOMKilled(상한 640 MiB)였고 교정 뒤 한도는 960m, OpenSearch 3 GiB
- 후보 설계 단계의 실행: 코드 대조 외에 이 문서의 후보 실행 0건
- 하네스 동작 확인(스모크): 후보 구성 확정 뒤 별도 단기 잠금 안에서 라벨 120개 상품으로만 수행, 결과는 판정에 쓰지 않고 하네스 결함 수정에만 사용

### 기준 선택: 동치 목표 대 사용자 품질 목표

| 기준 | 정의 | 선택 여부와 근거 |
|---|---|---|
| 동치 목표 | 상위 5건이 A와 동일(집합, 순서) | **보조 기준으로 기록**. 외부 자료(M1, M2)가 서로 다른 분석기의 완전한 동일성을 비현실적 목표로 보고, A의 상위 5건 자체가 점수 동점으로 정해지는 질의가 있어(아래 동점 검사) 질의에 따라 집합 일치의 정의가 불안정. 단 큰 편차는 설정 오류 신호(M2)라 버리지 않고 기록 |
| 사용자 품질 목표 | 라벨(등급 2, 1) 대비 recall@5, nDCG@5의 A 대비 비열세 | **주 기준**. M1, M3: 목표는 사용자에게 보이는 퇴행 0건이고 판정 목록으로 측정. 라벨은 검색 방식 전에 작성된 고정 입력이고 A의 값이 CI 시험에 고정되어 있어 같은 정의로 후보 측정 가능 |

- 선택 이유: A의 라벨 nDCG@5 0.771, recall@5 0.956은 정답이 아니므로 "A와 같음"보다 "라벨 대비 A보다 나쁘지 않음"이 사용자 관점에 가까운 기준
- 단 동치 목표를 달성한 후보가 있으면 그 사실(A의 의미를 다른 저장소로 이전 가능)을 ADR에 따로 기록

### 후속 측정 후보

모든 후보는 같은 OpenSearch 노드에 별도 인덱스로 만든다(`opensearch` 컨테이너 힙 1 GiB, 한도 3 GiB, 샤드 1, 복제 0, 하네스 파생 이미지로 nori plugin 포함). 인덱스는 후보마다 재생성한다. 색인 소스는 쓰기 DB `product`와 판매 채널 노출 열

| 후보 | 구성 | 목적 |
|---|---|---|
| C0 | 현행: `ngram` 2~3, `multi_match` `best_fields`(`name^2`, `description`), `minimum_should_match` 40% | 이전 값(집합 1/64, overlap@5 0.275) 재현. 재현이 안 되면 이전 값을 신뢰하지 않고 이번 값으로 대체 |
| C1 | 동치 근사(플러그인 없는 네이티브 설정): 한글 전용·영숫자 전용 분석기 각 1개가 `pattern_replace`로 다른 문자를 공백으로 바꾸고 어절을 `_어절_`로 패딩, `ngram` 한글 2-2와 영숫자 3-3(`token_chars`에 `custom`과 `_` 포함), 모든 필드 `similarity: boolean`. 질의 쪽 `search_analyzer`에 `pattern_replace` 2개를 더해 V14 `catalog_search_terms`를 옮김(요청 동사 16개 어절 제거, 3글자 이상 어절 끝 조사 하나 제거). `all`(이름+설명 `copy_to`)에 `-60%`를 한 번 적용해 후보를 만들고, 점수는 이름 필드 `should`(boost 2)와 `all` 일치 수의 합, 정렬은 점수, 이름 토큰 수(`token_count`), `_id` 순 | 설정만으로 A의 후보 조건, 점수, 동점 규칙을 어디까지 맞추는지(동치 목표 후보) |
| C2 | 사용자 품질: `nori_tokenizer`(`decompound_mode: mixed`), `nori_part_of_speech` 기본 stoptags, `lowercase`를 쓰는 `name`·`description` 필드와 현행 ngram 보조 필드(`.gram`)의 하이브리드. `multi_match` 두 개를 `should`로 묶음: nori 필드 `name^10`, `description^5`, ngram 필드 `name.gram^5`, `description.gram^2.5`(`minimum_should_match` 40%) | 한국어 형태소 분석의 조사 제거와 부분 일치를 함께 쓰는 사례(K1, K2) 구성의 품질 |
| P1 | 대조군(제품 후보 아님): 파이썬에서 V14 함수와 같은 규칙으로 질의 정규화와 n-gram을 만들어 키워드 배열로 색인, 점수는 상수 점수 합(A 식), 정렬은 점수, 이름 n-gram 수, `product_id` | 하네스 검증(P1이 A와 64/64 같아야 함)과 동점 검사 도구. 제품에 넣으려면 SQL 함수 규칙을 자바에 중복 구현해야 해(SSOT 위반, 계약 시험 필요) 선택 대상에서 제외 |

- C1과 C2의 값(가중치 10 대 5, 2 대 1 비율)은 사전 등록 값 그대로 쓰고 측정 뒤 튜닝 0회
- 가중치 `description^5`, `.gram^2.5`는 현행 이름 대 설명 비율(2 대 1)을 유지한 값이며 외부 근거 0건(규칙 밖 판단)
- 후보 수를 3개(C0 제외)로 한정: C1은 동치 목표, C2는 사용자 품질 목표, P1은 대조군. 후보를 더 늘려 튜닝하면 라벨 120개에 과적합 위험이라 0회로 고정

### 사전 등록과 달라진 점(스모크 뒤 수정)

| 항목 | 최초 사전 등록 | 최종 | 이유 |
|---|---|---|---|
| C1 `token_chars` | `letter`, `digit` | `letter`, `digit`, `custom` | 스모크에서 `_` 패딩 토큰(`_운`, `화_`)이 생기지 않았음(`_analyze`로 확인): `custom_token_chars`는 `token_chars`에 `custom`이 있어야 적용 |
| C1 질의 정규화 | 0건 | `search_analyzer`의 `pattern_replace` 2개 | 스모크의 C1 대 P1 비교에서 조사와 요청 동사가 붙은 질의(`가방이`, `등산화로`, `패딩을 사고 싶어`)의 후보 수가 어긋났고 정규화 부재가 원인, 설정으로 옮길 수 있는 규칙이라 동치 목표 후보에 포함 |

- 스모크: 단기 잠금 안에서 라벨 코퍼스 120개로만 2회 실행, 하네스 결함 2건 수정 외에 후보 설정과 판정 규칙, 기준값 변경 0건
- 라벨 코퍼스의 지표는 입력이 고정된 결정적 값이므로 본 측정 창에서 같은 값이 나와야 하고, 다르면 하네스 결함으로 기록

### 지표

| 기호 | 정의 | 코퍼스 |
|---|---|---|
| M-set | 상위 5건 집합이 A와 같은 질의 수(64건 중) | 300,120건 |
| M-order | 순서까지 같은 질의 수 | 300,120건 |
| M-ov5 | overlap@5 평균(`relevance.py` 정의: 공통 건수 / min(5, \|A\|), 양쪽 빈 결과는 1) | 300,120건 |
| M-tau | 공통 항목이 2개 이상인 질의의 Kendall tau-b 평균 | 300,120건 |
| M-free | 위 M-set, M-ov5를 "5위와 6위의 A 점수가 다른 질의"(동점 없음)만으로 계산. 점수는 P1 인덱스의 점수(A 식)로 구하고, P1이 A와 64/64 같을 때만 유효 | 300,120건 |
| M-rec, M-ndcg | 라벨 recall@5, nDCG@5(이득 2^등급 − 1, 정의는 `ProductSearchRelevanceIntegrationTest`와 같음), 그룹: 전체, 한국어 4종(`ko`, `ko-particle`, `ko-attr`, `ko-typo`), `ko-particle` | 라벨 상품 120개만 색인한 별도 인덱스(A의 고정 단언과 같은 코퍼스) |

- 기준 A: 앱 `GET /api/products/search?limit=5`(300,120건 코퍼스), 라벨 코퍼스의 A는 CI 시험이 고정한 값 0.956, 0.771과 P1의 라벨 코퍼스 값이 같을 때만 질의별 비교에 P1을 A 대용으로 사용
- 라벨 코퍼스 분리 이유: 300,120건의 합성 상품이 이름에 같은 명사를 넣어 라벨 상품을 밀어내므로 라벨 recall이 0에 가까워 의미 소실
- 300,120건의 라벨 지표: 참고 기록, 판정 입력 제외

### 후속 측정 판정 규칙

| 항목 | 규칙 |
|---|---|
| 주 기준(사용자 품질) 충족 | 후보가 라벨 코퍼스에서 (a) 전체 nDCG@5 ≥ 0.721(A 0.771 − 0.05), (b) 한국어 recall@5 ≥ 0.85, (c) `ko-particle` recall@5 ≥ 0.85. (b), (c)는 기존 CI 시험 임계값, (a)의 여유 0.05는 외부 근거 없는 관례 값(규칙 밖 판단), 질의별 부트스트랩 95% 구간은 참고 기록 |
| 보조 기준(동치) 충족 | M-free의 집합 일치율 ≥ 0.9 **그리고** M-ov5 ≥ 0.8. 이슈가 예시한 값이며 외부 근거 없는 관례 값(규칙 밖 판단). 64건 전체 값도 함께 기록 |
| 전환 재검토 조건 2 충족 | C1, C2 중 하나라도 주 기준 충족 |
| 선택 | 주 기준을 충족한 후보가 둘이면 (1) 보조 기준도 충족한 후보, (2) 플러그인이 필요 없는 후보(C1), (3) nDCG@5가 높은 후보 순 |
| 충족 후보 0개 | "분석기 비동치 한계"를 ADR-0168에 확정하고 조건 2는 미충족으로 둠 |
| P1 검증 | P1이 A와 64건 중 1건이라도 순서까지 다르면 하네스 결함으로 보고 M-free와 질의별 비교를 실행 0건으로 처리(P1 값은 결함 원인 기록으로만) |
| 문서 연동 | 조건 2 충족이면 ADR-0168 결정 5와 D-222를 수정. 충족 없음이면 ADR-0168 결정 5만 한계 확정으로 갱신하고 D-222 판정 변경 0건(이미 "나머지 조건 유지") |

### replay(H6) 사전 등록

| 항목 | 규칙 |
|---|---|
| 구성 | 후보 C 한 개, OpenSearch 3 GiB, indexer 960m. 설정은 창 전에 제품 코드에 반영한 C1(커밋 `a149adf9`, 이미지 `ev-a149adf9eed0`)이라 전체 스캔과 replay 소요 모두 C1 색인 설정의 값. B의 replay는 범위 밖(이 이슈의 C 후보 전환 근거와 무관) |
| 절차 | `rerun-lib.sh`의 `replay`의 채움 단계(outbox 전 행 → relay → topic)와 `replay_one c`. 같은 창에서 `scan_fill os`로 전체 스캔 소요도 잼 |
| 시작 게이트 | `run-gate.sh pre/warmup/start`, DIRTY/DISCARD는 폐기 후 재시도 최대 3회, 재시도 소진 시 실행 0건 |
| 판정 | replay 소요(JVM 기동 포함) < 전체 스캔 소요이면 H6 성립, 아니면 반증. OOMKilled 발생 시 run 폐기와 원인 기록 |
| 해석 | run 1회라 존재 확인이고 통계 주장 0건 |

### 창 계획

| 항목 | 값 |
|---|---|
| 잠금 | 순번 B → C, tag `evb`, `acquire evb 40`, 25분 전에 `heartbeat` 수동 1회, 끝나면 스택 down과 `release` |
| 순서와 우선순위 | 1) `stack_up`, 시드 300,120건, 2) 관련도 전체(C0, C1, C2, P1 색인과 질의, 라벨 코퍼스), 3) `scan_fill os`와 replay, 4) GUI 캡처(Grafana consumer group lag, replay 구간), 예산이 부족하면 뒤 칸부터 실행 0건 |
| 소요 예상(분) | 기동과 시드 15(가정, 이전 창 기록 없음), 후보 색인 4개 × 2분, 관련도 질의 3, replay 8, 캡처 3, 정리 3 합계 약 40 |
| 하네스 변경 | `relevance_variants.py`와 `relevance_lib.py`(후보 인덱스 생성, 질의, 지표), `opensearch-nori.Dockerfile`, `compose.b.yaml`의 OpenSearch 이미지를 환경 변수로 교체 가능하게 변경, `relevance.py` 변경 0건 |
| 제품 코드 | `OpenSearchProductSearchRepository`의 분석기와 질의를 C1 설정으로 변경(`a149adf9`, 창 전). 창에서 `relevance.py --cand C`(제품 경로)와 `relevance_variants.py`의 C1(하네스 경로)이 같은 상위 5건을 내는지 대조. C1이 주 기준을 충족하지 못하면 이 변경을 되돌리고 창의 replay 값은 C1 설정의 값으로만 기록 |

## 후속 측정 결과(#1257)

### 후속 측정의 환경과 폐기 run

- 창: 잠금 tag `evb`, `acquire evb 45`(12:11 취득, 12:34 release, 소요 약 23분), 25분 안이라 `heartbeat` 수동 2회, 스택은 측정 뒤 `down -v`
- 게이트: `run-gate.sh pre` 호스트 load1 5.83에서 통과, run 시작마다 `wait_clean` CLEAN, `DIRTY`와 `DISCARD` 0건, 폐기 run 0건
- 이미지: 커밋 `a149adf9`(C1 설정을 제품 코드에 반영한 첫 커밋), OpenSearch는 `atlas-opensearch-nori:2.19.1`(공식 2.19.1에 `analysis-nori`만 추가), 힙 1 GiB, 한도 3 GiB, indexer 960m
- 호스트 load1: replay 채움 시작 15.80(다른 프로젝트 Testcontainers 동시 기동, 게이트의 `guard`는 17초 뒤 CLEAN), replay 시작 9.63, 이 값은 기록만이고 이슈의 8 미만 기준과 달라 해당 run을 별도 표기(규칙 밖 판단)
- 스모크(별도 단기 잠금, 라벨 코퍼스 120개만): 하네스 결함 2건 수정(C1의 `_` 패딩 토큰 미생성, 질의 정규화 누락), 이 run의 값은 판정에 미사용

### 라벨 코퍼스 지표(주 기준, 상품 120개와 질의 64건)

| 후보 | recall@5 | nDCG@5 | 한국어 recall@5 | `ko-particle` recall@5 | nDCG 차이(A 대비 평균, 부트스트랩 95%) | 주 기준 |
|---|---:|---:|---:|---:|---|---|
| A(P1 재현, CI 고정값 0.956, 0.771) | 0.9557 | 0.7705 | 0.9254 | 0.9083 | 기준 | 해당 0건 |
| C0 현행 | 0.9432 | 0.7424 | 0.9044 | 0.7833 | −0.0281 [−0.0635, 0.0015] | ✗(`ko-particle` 0.85 미달) |
| C1 동치 근사 | 0.9505 | 0.7776 | 0.9254 | 0.9083 | +0.0070 [−0.0031, 0.0205] | ✓ |
| C2 nori+ngram | 0.9745 | 0.7730 | 0.9570 | 0.9333 | +0.0025 [−0.0199, 0.0257] | ✓ |
| D1(진단, C0+질의 정규화) | 0.9557 | 0.7520 | 0.9254 | 0.8833 | −0.0185 [−0.0451, 0.0071] | 판정 대상 아님 |
| D2(진단, C1에서 동점 규칙 제거) | 0.9536 | 0.8057 | 0.9307 | 0.9083 | +0.0352 [0.0153, 0.0561] | 판정 대상 아님 |

- 하네스 검증: P1이 A의 CI 고정값(recall@5 0.956, nDCG@5 0.771)과 일치하고 300,120건 코퍼스에서 A와 64/64 순서까지 같음 → 질의별 비교에 P1을 쓸 수 있는 조건 충족
- 해석 한계: 질의 64건의 nDCG 차이 95% 구간은 C1, C2, D1에서 0을 포함하고 C0에서 0 근처의 음수 구간, C1과 C2의 순위는 구간이 겹쳐 판별 불가
- D2의 nDCG가 가장 높은 것은 라벨 코퍼스에서 동점이 색인 순서로 갈리는 부수 효과로 추정하며(원인 분리 run 0건), 동점 규칙을 뺀 설정을 선택한다는 뜻이 아님

### 300,120건 코퍼스의 일치율(보조 기준, A는 앱 API)

| 후보 | 집합 일치 | 순서 일치 | overlap@5 | Kendall tau-b(공통 2건 이상 질의) | 후보 총 일치 수가 P1과 같은 질의 |
|---|---:|---:|---:|---:|---:|
| C0 현행(#1255 측정: 1/64, 0.275) | 10/64 | 10/64 | 0.4531 | 0.7143(35건) | 18/64 |
| D1(진단) | 10/64 | 10/64 | 0.4594 | 0.6667(36건) | 22/64 |
| C1 | 47/64 | 43/64 | 0.8906 | 0.9869(61건) | 61/64 |
| D2(진단) | 1/64 | 1/64 | 0.2063 | 0.5111(15건) | 61/64 |
| C2 | 7/64 | 7/64 | 0.4125 | 0.7843(34건) | 15/64 |
| P1(대조군) | 64/64 | 64/64 | 1.0000 | 1.0000(63건) | 64/64 |

- A의 빈 결과 질의 1건(양쪽 모두 빈 결과면 일치로 계산)
- C0 재현: #1255의 값(집합 1/64, overlap@5 0.275)은 재현 0건, 같은 설정의 이번 값이 집합 10/64, overlap@5 0.4531. 사전 등록 규칙대로 이번 값을 사용하고 이전 값은 폐기하며 차이 원인은 확정 불가(이전 코퍼스는 핫셋 1,000건을 포함한 301,120건이었다는 차이만 확인)
- 제품 경로와 하네스의 대조: `relevance.py --cand C`(실제 indexer 경로)가 집합 47/64, 순서 43/64, overlap@5 0.8906이고 질의별 상위 5건이 하네스 C1과 64/64 일치
- M-free 규칙의 결함: 300,120건 코퍼스는 합성 상품이 같은 점수에 몰려 64개 질의 중 63개에서 5위와 6위의 A 점수가 동점(동점 없는 질의 1건). 사전 등록한 M-free(집합 ≥ 0.9)는 표본 1건이라 판정 불가
  - 규칙 밖 판단: 동점은 A가 이름 n-gram 수와 `product_id`로 결정적으로 가르므로 동점 자체는 모호성이 아니었음, 보조 기준은 64건 전체 값으로 평가(집합 일치 ≥ 0.9와 overlap@5 ≥ 0.8)

### 원인 분류

| 요인 | 측정 | 해석 |
|---|---|---|
| 질의 정규화(조사, 요청 동사 제거) | C0→D1: 집합 10→10/64, overlap@5 0.4531→0.4594, 라벨 `ko-particle` recall 0.7833→0.8833 | 300,120건 상위 5건에는 거의 영향이 없고 라벨 코퍼스의 조사 질의에서만 효과 |
| 동점 규칙(이름 n-gram 수, `product_id`) | C1→D2: 집합 47→1/64 | 가장 큰 단일 요인. 합성 코퍼스의 동점이 많은 구조에서 5위 안 구성이 이 규칙으로 결정 |
| 후보 조건(필드별 `minimum_should_match` 40% 대 이름+설명 합집합 ⌈2n/5⌉) | 후보 총 일치 수가 P1과 같은 질의 C0 18/64, C1 61/64 | C0는 후보 집합 자체가 A와 다른 질의가 46건. 외부 근거 E4, E5의 필드별 적용과 내림이 원인 후보와 일치 |
| 토큰 체계와 점수(BM25 대 겹침 수) | C0(BM25) 10/64, C2(BM25, nori) 7/64, 겹침 수를 쓴 C1 47/64 | 두 요인(BM25, 토큰 체계)을 따로 뗀 run 0건이라 분리 불가. BM25 후보 둘 모두 낮은 값 |
| 분석기(nori) | C2 7/64, 단 라벨 코퍼스 한국어 recall 0.9570(최고) | nori는 일치율을 낮추지만 라벨 품질은 유지하거나 높임: 분석기 차이가 사용자 품질과 일치율을 다르게 움직임 |

- 샘플 질의로 본 분류(300,120건, A 상위 5건 중 C0에 없는 상품 수): `텀블러` 4건, `패딩` 3건, `선 크림`(띄어쓰기 변형) 5건 전부가 상이하고 `백팩`과 `운동화`는 A와 동일. 다른 질의의 원인 후보는 동점 규칙 대 BM25의 순위 차이이며 질의별 점수 분해는 0건
- 결론 분류: 원인은 "분석기 차이" 단독이 아니라 점수, 동점, 후보 조건의 의미 차이가 주(主)이고 플러그인 없는 분석기 설정만으로 이 의미를 옮기면(C1) 일치율이 크게 오르므로 분석기 구성 자체는 일치의 한계가 아님
- C1의 남은 17/64 불일치: 후보 총 일치 수는 61/64에서 P1과 같으므로 후보 집합 문제가 아니라 5위 경계 동점 처리의 차이. 추정 원인은 이름 크기 정의(SQL은 중복 제거한 n-gram 수, `token_count`는 중복 포함, 한글과 영숫자 필드가 따로 있음)이며 검증 0건(스택 제거로 원인 분리 run 불가)

### 판정(사전 등록 규칙)

| 항목 | 결과 |
|---|---|
| 주 기준(라벨 nDCG@5 ≥ 0.721, 한국어 recall@5 ≥ 0.85, `ko-particle` recall@5 ≥ 0.85) | C0 ✗, C1 ✓, C2 ✓ |
| 보조 기준(집합 일치 ≥ 0.9, overlap@5 ≥ 0.8, 64건 전체 값) | C1 ✗(집합 0.734, overlap@5 0.8906), C2 ✗(0.109, 0.4125), M-free는 표본 1건이라 평가 0건 |
| 선택 | 주 기준 충족 후보 C1과 C2, 보조 기준 충족 후보 0개 → 플러그인이 필요 없는 C1 |
| 전환 재검토 조건 2 | ✓ 충족(C1). 제품 코드의 C1 설정을 유지 |
| 동치 목표 | ✗ 미달성(집합 일치 47/64). 사용자 품질 목표는 달성 |
| 한계 확정 | 분석기와 점수 의미는 17/64 질의에서 5건 집합이 SQL과 다름. 의미 동치를 보장하는 설정은 확인 0건 |

- C1의 비용: 색인 크기 99.2 MB(이 문서 앞 절의 C0 현행 설정 56.5 MB의 1.75배, 같은 300,120건이나 측정 환경이 달라 직접 비교는 참고용), 질의에 painless `_script` 정렬이 들어가고 `copy_to` `all` 필드, 영숫자 하위 필드, `token_count` 하위 필드가 추가
- 규칙에 없는 분기(규칙 밖 판단) 3건: M-free 표본 1건 대체, C1 지연 확인 run 추가, 호스트 load1 기록만으로 진행한 replay

### C1 검색 지연 확인(규칙 밖 판단, 판정 입력 아님)

C1이 질의 구조를 키워(4개 match, 정렬 스크립트) 지연이 달라졌을 가능성을 확인하려 검색만 100건/s 35초를 3회 실행. 쓰기 50건/s 동시 부하 없음이라 #1255의 C100(쓰기 동시)과 직접 비교 불가

| run | p50 / p95 / p99 ms | 오류율 | dropped | THROTTLED 비율 |
|---|---|---:|---:|---:|
| c1s-1 | 6.9 / 18.9 / 28.8 | 0 | 0 | 0.002 |
| c1s-2 | 6.7 / 19.7 / 33.0 | 0 | 0 | 0.001 |
| c1s-3 | 6.9 / 21.0 / 45.6 | 0 | 0 | 0.008 |

- 첫 채움 직후 워밍업은 8 윈도에서 `UNSTABLE`(범위 1.699, p95 3,120 ms에서 31 ms로 하강 중), 다음 20 윈도 상한 워밍업은 11 윈도에서 `STABLE`(범위 0.065)
- 해석 한계: 3회 모두 p95 100 ms 이하라는 관측은 초과 확률 95% 상한 63.2%와 양립, 쓰기 동시 부하와 burst에서 C1의 지연은 측정 0건

![exp190-r1257-c1-search-p95](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1258/exp190-r1257-c1-search-p95.png)

- Grafana 검색 p95 패널(`indexer-os`, 후보 C1), 범위 epoch ms 1797132640000~1797132800000, 서버 측 p95 17.6~33 ms(첫 봉우리는 c1s-3 시작 직후), 선이 끊긴 곳은 run 사이 유휴
- sha256 d79950d82e0d1bc239b0f63003f2f68e131e67cb46331ce36b9f4254c395dabe

### replay(H6): 후보 C, C1 설정

| 방식 | 소요 | 조건 |
|---|---|---|
| 원본 전체 스캔(`reindex`, indexer 기동 상태) | 42,403 ms(scanned 300,120, applied 300,120, 7,078건/s) | 시작 호스트 load1 7.03, `CLEAN` |
| replay(새 consumer group, JVM 기동 포함) | 103,548 ms | 시작 호스트 load1 9.63, `CLEAN`, topic 메시지 300,120건(relay 채움 47.0초) |
| replay에서 JVM 기동 38.187초(로그 `Started AtlasApplication`)를 뺀 값 | 약 65.4초(계산) | 기동 시간 측정 방식이 달라 근사 |

- 판정: H6 ✗(replay 103.5초 ≥ 전체 스캔 42.4초, 기동을 빼도 65.4초 > 42.4초). 사전 등록 규칙의 "replay < 전체 스캔"에 미해당이며 실행 1회라 존재 확인
- 정합: 원본 300,120행, OpenSearch 300,120행, 어긋남 0, 누락 0
- 메모리: `OOMKilled=false`(indexer-os, opensearch), 종료 직후 indexer-os 648.5 MiB/960 MiB(67.6%), opensearch 1.448 GiB/3 GiB(48.3%). #1255의 OOMKilled(indexer 640 MiB 한도, OpenSearch 2 GiB 한도)가 교정된 한도(960m, 3 GiB)에서 재현 0건
- 전체 스캔 직후 즉시 센 문서 수는 291,410건(refresh 지연으로 추정), 이후 확인 시 300,120건

![exp190-r1257-replay-applied-rate](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1258/exp190-r1257-replay-applied-rate.png)

- Grafana indexer 반영 건수 패널(`indexer-os`), 범위 epoch ms 1797132309590~1797132433392, 반영률이 1.3K/s에서 5.3K/s까지 오른 뒤 감소, 무시 건수 0
- sha256 e71ab7218f5a0e817d47725b0710ba8cfadacdceca59756b7554b049beda1fff
- consumer group lag 패널 캡처는 증거 검사가 거절(플롯 왼쪽 49% 빈 구간)해 폐기, 스택을 이미 내려 Prometheus 데이터가 없어 재캡처 0건. lag 샘플은 `replay.tsv`(기동 64초 99,396건 반영, 97초 272,080건 반영)

### 실행 0건

- 후보 B의 replay, 가용성 구성(노드 3, 복제 1), burst와 쓰기 동시 부하에서의 C1 지연
- pev2와 flamegraph: 병목이 SQL이 아니라 일치율 측정이라 대상 0건

## 공정 대안 재검토 사전 등록(#1259 B)

이 절은 측정 전에 커밋한다. 측정 뒤 지표나 판정 기준은 바꾸지 않고, 바꿔야 하면 "사전 등록과 달라진 점"에 이유와 함께 적는다

### 감사 지적과 범위

- 지적: 현행 검색 경로(A)의 기각(ADR-0168 결정 4)이 connection pool 분리, 검색 SQL 단계 축소, 읽기 전용 replica를 시험하지 않은 채 내려졌다는 외부 자료 대조 감사의 결과([#1259](https://github.com/Neo1228/ATLAS/issues/1259))
- 기존 근거의 빈칸: A와 B의 병목은 같은 SQL의 CPU(pev2 `Bitmap Heap Scan` 318.5 ms/390 ms)라고만 기록했고, 대안 비교 실행 0건(ADR-0168 결정 6, 대안 비교표의 PostgreSQL read replica 행 "측정 0건")
- 범위: A의 변형 5종과 후보 C(C1 설정)를 같은 데이터, 같은 이미지, 같은 open model 부하(검색 100건/s와 쓰기 100건/s 동시)에서 비교하고 저장소·서버 토폴로지(단일 DB, 별도 풀, replica, 별도 검색 엔진)별로 어느 것이 충분한지 판정
- 범위 밖: 가용성 구성(OpenSearch 3 노드), replay(H6), 관련도 재측정(#1257 완료), 1,000만 건 규모

### 외부 근거 조사

열람해 확인한 문장만 적는다(열람은 `fetch-doc.py`와 `web_search`, 2026-12-13). 출처 유형 열의 "공식"은 제품 프로젝트의 문서, "사설"은 개인·기업 블로그와 위키

| 주제 | 확인한 내용 | 출처 | 유형, 신뢰 근거 |
|---|---|---|---|
| 한글 n-gram과 GIN | `pg_trgm`은 GiST와 GIN 연산자 클래스를 제공하고 `%`와 `<->`를 지원, `<->` 순서 질의(KNN)는 "can be implemented quite efficiently by GiST indexes, but not by GIN indexes", 유사도 문턱은 `pg_trgm.similarity_threshold`(기본 0.3) | [pg_trgm](https://www.postgresql.org/docs/current/pgtrgm.html) | 공식, 프로젝트 본 문서 |
| 한글 2-gram | pg_bigm은 pg_trgm을 바탕으로 2-gram(bigram) 색인을 제공하고(pg_trgm은 3-gram), AWS 블로그는 "full-text search optimized for Asian languages (such as Japanese, Chinese, and Korean)"로 소개 | [pg_bigm 문서](https://github.com/pgbigm/pg_bigm/blob/master/docs/pg_bigm_en.md), [AWS 블로그](https://aws.amazon.com/blogs/database/index-types-supported-in-amazon-aurora-postgresql-and-amazon-rds-for-postgresql-using-extensions-bloom-pg_trgm-and-pg_bigm) | 공식(확장 저장소), 클라우드 사업자 기술 블로그(사설) |
| 후보 전부 점수 계산 | "Ranking can be expensive since it requires consulting the tsvector of each matching document, which can be I/O bound and therefore slow" | [PostgreSQL 전문 검색 순위](https://www.postgresql.org/docs/current/textsearch-controls.html) | 공식 |
| 후보 전부 점수 계산 | "Postgres must score every matching document—there's no efficient way to retrieve just the top-N most relevant results"(GIN은 순위 계산에 최적화되지 않음) | [Neon 블로그](https://neon.com/blog/postgres-full-text-search-vs-elasticsearch) | 사설, 관리형 PostgreSQL 사업자의 비교 글 |
| 후보 전부 점수 계산 | "we have fetch all those rows from heap, calculate relevance for each of them and sort them", 색인이 순위 순서로 돌려주는 RUM 확장으로 TOP-N을 힙 전체 읽기 없이 처리 | [Korotkov 블로그](https://akorotkov.github.io/blog/2018/02/17/fulltext-search-made-almost-right/) | 사설, RUM 확장 저자의 개인 블로그 |
| pool 크기 | `connections = ((core_count * 2) + effective_spindle_count)`, "Once the number of threads exceeds the number of CPU cores, you're going slower by adding more threads", Oracle 시연에서 연결 2048개를 96개로 줄임 | [HikariCP About Pool Sizing](https://github.com/brettwooldridge/HikariCP/wiki/About-Pool-Sizing) | 사설(라이브러리 저자 위키), PostgreSQL 프로젝트 산식을 인용 |
| pool 분리 | consumer가 서비스마다 connection pool을 두면 "If a service begins to fail, it only affects the connection pool assigned for that service", 분리 수단으로 "processes, thread pools, and semaphores", 컨테이너는 격리와 비용의 "good balance" | [Azure Bulkhead 패턴](https://learn.microsoft.com/en-us/azure/architecture/patterns/bulkhead) | 공식(클라우드 사업자 아키텍처 센터) |
| pool 라우팅 | `LazyConnectionDataSourceProxy`의 읽기 전용 transaction용 DataSource 별도 지정 기능("special support for a read-only DataSource to use during a read-only transaction") | [Spring Framework API](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/jdbc/datasource/LazyConnectionDataSourceProxy.html) | 공식 |
| replica 질의 취소 | WAL 재생과 standby 질의가 충돌하면 `max_standby_streaming_delay` 뒤 질의를 취소, `hot_standby_feedback`은 "prevents VACUUM from removing recently-dead rows and so cleanup conflicts do not occur"이나 primary에 "undesirable table bloat" 가능, 긴 질의는 "other sessions on the standby server to not see recent changes" | [Hot Standby](https://www.postgresql.org/docs/current/hot-standby.html), [복제 설정](https://www.postgresql.org/docs/current/runtime-config-replication.html) | 공식 |
| replica 질의 취소 | "It moves one, from the standby to the primary"(`hot_standby_feedback`은 문제를 standby에서 primary로 옮김, 비용은 primary의 bloat) | [The Build 블로그](https://thebuild.com/blog/all-your-gucs-in-a-row-hot_standby_feedback) | 사설, PostgreSQL 설정 항목별 해설 시리즈의 개인 블로그 |
| 복제 지연 | `replay_lag`는 "approximates the delay before recent transactions became visible to queries" | [모니터링 통계](https://www.postgresql.org/docs/current/monitoring-stats.html) | 공식 |
| replica 크기와 지연 | 읽기 replica가 primary보다 작으면 복제 지연 발생, "at least as large as the primary instance" 권장, replica CPU 90% 초과도 지연 원인 | [Cloud SQL 복제 지연](https://docs.cloud.google.com/sql/docs/postgres/replication/replication-lag) | 공식(클라우드 사업자), PostgreSQL 관리형 서비스 문서 |
| replica의 읽기 용량 | "Replicas might help with throughput, but not always", 노드 3개와 샤드 1개면 복제본 2개로 "all nodes handle requests" | [Elastic 검색 속도 가이드](https://www.elastic.co/docs/deploy-manage/production-guidance/optimize-performance/search-speed) | 공식(검색 엔진), 검색 엔진 쪽 같은 질문 |
| 읽기 모델 정합 | 읽기 저장소는 쓰기 저장소의 읽기 전용 replica 형태 가능, "The read model is eventually consistent with the write model" | [Azure CQRS 패턴](https://learn.microsoft.com/en-us/azure/architecture/patterns/cqrs) | 공식 |
| 부하 모델 | 같은 부하에서 open 모델의 평균 응답이 closed 모델보다 "an order of magnitude or more" 큰 경우 존재 | [Schroeder 외, NSDI 2006](https://www.usenix.org/legacy/event/nsdi06/tech/full_papers/schroeder/schroeder.pdf) | 학회 논문(동료 심사) |
| 병목 식별 | 벤치마크가 도는 동안 "identify the true limiter of the benchmark", 결과에 한계 요인 병기 | [Brendan Gregg Active Benchmarking](https://www.brendangregg.com/activebenchmarking.html) | 사설, 성능 분석 전문가의 개인 사이트(인용 빈도 확인 0건) |

- 열람 0건: EDB의 `hot_standby_feedback` 글(페이지 틀만 추출되어 본문 문장 확인 0건)
- 외부 자료가 시험 설계에 준 것 3가지: 후보 전부 점수 계산은 PostgreSQL 일반 한계이고(Neon, Korotkov) GiST KNN이 아니면 순서 질의의 조기 종료가 없다(pg_trgm), pool 크기는 코어의 2배 근처가 상한(Hikari), replica 이득은 복제 지연과 질의 취소 설정에 달림(PostgreSQL 공식, The Build)
- 해석(공식 문서의 직접 문장 아님): `pg_trgm` `<->`와 GiST의 상위 5건 조기 종료는 상품명 trigram 거리라는 다른 점수 규칙이라 ADR-0109의 점수(이름 2배 가중 겹침, 40% 문턱)와 상위 결과가 달라 이번 비교에서 제외하고 "관련도 규칙 변경" 안건으로 분리

### 후보와 저장소·서버 토폴로지

같은 `atlas-application` 이미지(이 PR의 커밋)에서 application 컨테이너를 환경 변수만 바꿔 다시 만든다. 후보마다 같은 300,120건 데이터, 같은 쓰기 경로(outbox와 relay 켜짐)를 쓴다

| 후보 | 저장소·서버 토폴로지 | 구성 | 제품 코드 |
|---|---|---|---|
| A | 단일 DB, 단일 풀 | 현행. 검색과 쓰기가 PostgreSQL 한 서버(2 vCPU)와 Hikari pool 10을 공유 | 변경 0건 |
| A-S | 단일 DB, 단일 풀 | 검색 SQL의 단계 1 겹침 수 재계산 생략(결과 동일 변형) | `searchPublicKnownStageOneHits`, `atlas.catalog.search.stage-one-hits-known`(기본 꺼짐) |
| A-P | 단일 DB, 별도 풀 | 검색 transaction만 크기 5, 연결 대기 500 ms의 별도 풀로 보냄. 서버 동일 | `ProductSearchReadPoolConfiguration`, `atlas.catalog.search-read-pool.*`(기본 꺼짐) |
| A-PS | 단일 DB, 별도 풀 | A-P와 A-S 합침 | 위 둘 |
| A-R | replica | 검색 transaction을 streaming replica(별도 PostgreSQL 컨테이너 2 vCPU, `pg_basebackup -R`, 복제 슬롯)로 보냄. pool 크기 5 | A-P와 같은 설정, url만 replica |
| A-RS | replica | A-R과 A-S 합침 | 위 둘 |
| C | 별도 검색 엔진 | OpenSearch 2.19.1 한 노드, C1 분석기 설정(`grams-v2`), indexer JVM이 Kafka로 색인 | 변경 0건 |
| (조건부) A-R2 | replica 2대 | `loadBalanceHosts=true`로 두 replica에 분산 | 같은 설정, url만 다중 호스트 |

- 서버 크기 통일: PostgreSQL primary, replica, OpenSearch 모두 2 vCPU(cpuset 0-7, CFS quota `cpus 2`), PostgreSQL은 메모리 2 GiB, `shared_buffers=512MB`, `work_mem=16MB`, OpenSearch는 힙 1 GiB와 3 GiB 한도
- 자원 예산: A 기본 6,304 MiB, `cpus` 5.0에 replica 2,048 MiB, `cpus` 2.0을 더해 8,352 MiB(예산 10,547 MiB의 79.2%), `cpus` 7.0(예산 8.0 이하). A-R2는 `cpus` 9.0으로 예산 8.0 초과라 조건부 칸으로만 두고 실행하면 규칙 밖 판단으로 표기
- 후보 순차 기동: replica와 OpenSearch는 해당 후보 run에서만 기동(profile `cand-r`, `cand-c`), 후보를 바꿀 때 application을 다시 만들고 부하 워밍업을 새로 실행
- A-P의 pool 크기 5: HikariCP 산식 `core_count * 2 + effective_spindle_count`에서 코어 2, 캐시된 데이터셋이라 spindle 0을 넣은 값 5(PostgreSQL 서버 2 vCPU 기준)
- 구현에 숨기는 두 설정의 기본값은 꺼짐이고 기본 상태의 코드 경로는 이전과 동일(`ProductSearchSqlVariantTest`, `ProductSearchReadPoolConfigurationTest`, `ProductSearchRelevanceIntegrationTest`의 원래 식 대조)

### DB 단 비교(사전 등록 SQL 변형)

- 방법: 300,120건 DB에서 라벨 질의 64건 × limit 5를 변형별로 번갈아 5바퀴(표본 320), `EXPLAIN (ANALYZE, BUFFERS)` 실행 시간(앱과 네트워크 제외), `load-tests/catalog-search/variants/bench.sql`의 측정 함수 재사용
- S1: 단계 1의 겹침 수 `hits`를 상품마다 `search_grams` 배열을 열어 세지 않고 검색어 n-gram 수 n으로 대체, 단계 1의 후보가 `search_grams @> 검색어 n-gram 전부`이므로 `hits = n`이 항상 성립한다는 논증이며 결과 동일 요구
- K1000, K3000: GIN 후보 행을 1,000행, 3,000행에서 자르는 근사(EXP-123 B1000의 후속). 후보 수를 줄이면 얼마나 빠르고 결과가 얼마나 달라지는지 보는 대조군이며 채택 후보 아님
- 일치율: 질의별 상위 5건의 순서까지 같은 수(exact)와 집합이 같은 수(set)의 S 대비 집계

### 공정 대안 판정 규칙

| 항목 | 규칙 | 근거 |
|---|---|---|
| 통과(후보별) | 같은 후보의 연속 3 run 모두 ① 검색 p95 ≤ 100 ms ② 검색 오류율 0과 쓰기 오류 0 ③ 검색 dropped ≤ 1%(3,500건 중 35건) ④ 쓰기 p95 ≤ 쓰기 기준 | 이슈 #1259 판정 기준, EXP-190 H2의 p95와 dropped 기준, 오류 0은 이슈 기준 |
| 쓰기 기준 | W0(검색 0건/s, 쓰기 100건/s 40초 3 run)의 p95 중앙값 × 1.10과 W0 p95 최댓값 중 큰 값 | ADR-0103 H4(쓰기 지연 증가 10% 이하)를 p95로 적용, W0 3 run의 범위가 10% 보다 크면 그 범위가 노이즈 하한 |
| 시도 한도 | 후보당 최대 6번 시도, 게이트 DIRTY와 DISCARD는 폐기 후 같은 번호 재시도, 연속 3회를 못 채우면 그 후보는 `SERIES_INCOMPLETE`로 기록하고 판정 대신 상한 표기 | README 공통 절차 |
| 표본 해석 | 3회 연속 통과와 연속 3회 중 1회 미달 모두 표본 3의 관측이고, 통과의 p95 초과 확률 95% 상한은 63.2%와 양립 | rule of three(1 − 0.05^(1/3)) |
| A-S 결과 동일성 | S1 대 S의 상위 5건 순서 일치 64/64이고 `ProductSearchRelevanceIntegrationTest`의 원래 식 대조 통과이면 "결과 동일", 하나라도 다르면 A-S, A-PS, A-RS를 부하 run에서 제외하고 DB 단 값만 기록 | 결과를 바꾸는 축소는 관련도 규칙 변경이라 이 비교의 대상 아님(EXP-126 H2와 같은 기준) |
| K 변형 | 상위 5건 순서 일치가 64/64가 아니면 "결과가 바뀜"으로 기각, 일치율과 속도비를 기록 | EXP-123 B1000 기각 기준 |
| A-R 신선도 | `pg_stat_replication`의 `replay_lag` p99 ≤ 5 s(2초 간격 표본), 넘으면 A-R 통과 불가 | ADR-0168 H3 색인 lag p99 5초 이하와 같은 기준 |
| A-R 질의 취소 | 검색 오류에 `conflict with recovery`가 한 건이라도 있으면 오류 0 규칙 위반, `pg_stat_database_conflicts` 증가량을 기록 | PostgreSQL Hot Standby 문서 |
| 한계 요인 기록 | run마다 컨테이너 CPU throttle(`run-gate.sh end`), 연결 수의 `application_name` 분포(검색 풀이 따로 서는지), 검색 오류 원인 분류를 기록 | Active Benchmarking |
| 규칙 밖 분기 | 위에 없는 분기는 `규칙 밖 판단` 표기와 이유 기재 | 저장소 규약 |

- 검색만 통과하거나 쓰기만 통과하는 후보는 통과 아님, 항목별 결과의 표 분리 기재
- 측정 전에 기록하는 예측(맞았는지는 결과에서 확인)
  - A: 3회 모두 ✗(이전 재이행 p95 4,759.8~4,800.8 ms)
  - A-P: 쓰기 p95는 쓰기 기준 안으로 복귀, 검색은 서버 CPU 포화로 ✗(막히는 위치만 이동)
  - A-R: 쓰기는 기준 안, 검색은 replica 2 vCPU의 처리 한계로 ✗ 우세(B와 같은 SQL, B의 이전 p95 3,259.0~3,656.6 ms)
  - A-S: 결과 동일이면 DB 단 평균 실행 시간 감소, 100건/s 통과 조건은 서버 용량이 부하의 약 2배 이상
  - C: 통과(이전 쓰기 50건/s 조건에서 p95 14.8~18.8 ms)
- 용량 산식(결과에서 계산): 서버 CPU 2개에서 검색 100건/s를 감당하려면 질의 평균 CPU 시간 ≤ 20 ms(이용률 100%), 이용률 0.7 목표면 14 ms 이하. DB 단 평균 실행 시간으로 이용률 ρ = 100/s × 평균 / 2 CPU를 변형별로 계산해 표에 기재
- 토폴로지 결론 규칙: 통과한 A 변형이 하나라도 있으면 "내부 개선(해당 토폴로지)으로 충분", 없고 C만 통과하면 "별도 검색 엔진 근거 유지", 통과 후보가 없으면 C의 재검토 조건 재설정

### ADR과 결정 로그 연결 규칙

| 결과 | ADR-0168 | D-222 |
|---|---|---|
| A 변형 중 통과 1건 이상 | 결정 4(현행 기각)를 그 변형의 조건부 채택으로 개정하고 결정 5(C 후속)의 "인프라 도입 근거" 문구를 "내부 개선 우선, C는 재검토 조건 충족 때"로 개정, 결정 6(병행 대안)을 결과로 대체 | 판정 문구와 근거 수정, 상태는 `✓ 결정(가정)`과 재검토 조건 |
| A 변형 모두 ✗, C ✓ | 결정 4 유지, 공정 대안 시험 결과를 근거로 보강, 결정 5(C 후속) 유지, 결정 6을 "실행 완료, 대안 ✗"로 개정, 대안 비교표의 replica 행을 측정값으로 대체 | 근거 열에 공정 대안 결과 추가, 상태 `✗` 유지 |
| A 변형 모두 ✗, C ✗ | 결정 5의 재검토 조건을 새 값으로 갱신 | 근거 수정 |
| 일부 칸만 실행 | 실행한 칸만 판정, 나머지는 실행 0건과 이유 | 판정이 바뀐 칸에 한해 수정 |

### 창 계획과 run 수

| 창 | 잠금 tag | 순서 | 소요(분) |
|---|---|---|---:|
| B-3a | `evb` | 기동, 시드 300,120건, 핫셋, replica 초기화, DB 단 비교, 후보 C 적재(전체 스캔), W0 3, A 3, A-S 3, A-P 3, A-PS 3 | 75 |
| B-3b | `evb` | 재개, A-R 3, A-RS 3, C 3, (조건부) A-R2 3와 질의 취소 설정 변경 1 run | 65 |

- run마다 검색 100건/s 35초와 쓰기 100건/s 40초 동시(k6 `constant-arrival-rate`, open model), 쓰기 대상은 핫셋 1,000건
- 판정 run 앞에 부하 워밍업(`warmup`)과 게이트(`run-gate.sh pre`, `warmup`, `start`, `end`)를 거치고 폐기 규칙은 README 공통 절차
- 두 창은 호스트 잠금 순번(D, B, C, A) 중 B의 순번에 맞춰 `acquire evb <분>`으로 창 전체를 한 번에 잡고 25분마다 `heartbeat`
- 조건부 칸: A-R에서 `conflict with recovery` 오류가 나오면 `hot_standby_feedback=on` 1 run을 추가, A-S가 결과 동일이면서 A-P나 A-R이 부분 개선이면 합친 칸(A-PS, A-RS)을 실행, 아니면 실행 0건으로 기록
- 산출물 캡처(`b3-*`, uid `atlas-b-catalog-read-model`): 검색 p95와 쓰기 p95 Grafana 패널, 컨테이너 CPU(있으면), 후보별 판정 요약 표는 문서 본문이 정본

### 잠금 밖 실행 기록(사전 등록 시점까지)

- `./gradlew :atlas-catalog:test`(Docker 없는 단위 시험 49건, `nice -n 15`, 워커 2), `:atlas-application:test --tests ModuleBoundaryTest|PackageLayoutRulesTest|ConfigEnvVarReachabilityTest`(정적 시험 31건, 같은 조건): 15:10~15:20 KST, 호스트 측정 잠금 없이 실행, Testcontainers 0건
- `stack.sh image <commit>`(임시 worktree의 `bootJar`와 `docker build`, `nice -n 19`): 15:25 KST 1회 성공과 직전 시도 1회 실패, 컨테이너 기동 0건이고 호스트 CPU를 잠시 사용. 다른 창(C)의 load1 상승과 겹쳤는지는 확인 0건
- 이후 Docker 시험(`ProductSearchRelevanceIntegrationTest`)은 창 B-3a의 잠금 안에서만 실행

### 공정 대안 비교의 한계(사전 등록 시점)

- 한 호스트의 컨테이너 2개는 별도 물리 서버가 아니다: replica와 primary가 같은 디스크, 같은 코어(cpuset 0-7)를 쓰므로 별도 서버의 CPU 추가 효과는 CFS quota 2 vCPU로 근사하고 디스크 분리 효과는 반영 0건
- 축소 규모(1/33.3)와 합성 카탈로그, 후보당 3 run이라 작은 차이는 해석 0건
- A-R의 복제 지연은 쓰기 100건/s 40초 구간의 값이고 vacuum 충돌의 이 구간 발생 0건 가능성(질의 취소 0건과 재발 0건은 별개)
- 쓰기 100건/s는 핫셋 1,000건만 바꾸는 부하라 `product`의 dead tuple 발생 패턴의 운영 대비 차이 가능성

## 공정 대안 재검토 결과(#1259 B)

사전 등록(위 "공정 대안 재검토 사전 등록(#1259 B)")의 후보, 부하, 판정 규칙 그대로 실행한 결과. 이전 표와 합산하지 않고 새 표로 기록하고 앞 절의 값과 판정은 지우지 않음. 이미지 `atlas-application:ev-2f92f2f8d0d7`(커밋 `2f92f2f8`), 스택 라벨과 잠금 tag `evb`, 원자료는 저장소 밖(`~/atlas-evb-out/b13`)

### 공정 대안 비교의 환경과 폐기 run

- 데이터: 300,120건 시드와 핫셋 1,000건(창 B-3a 2차 시도 17:29~17:33, 시드 3분 49초, 그 스택의 볼륨을 창 `c`가 이어받음), replica는 `pg_basebackup -R -C -S evb_replica`(복제 슬롯 `evb_replica`)로 초기화, 후보 C는 전체 스캔 40.9초(scanned 301,120, applied 300,120, 정합 어긋남 0)
- 판정 창: 호스트 잠금 보유 1시간 10분(18:25~19:36 KST), 후보 C 보충 창(20:10~20:18)은 같은 데이터 볼륨의 스택을 다시 올려 실행(보충 사유는 아래 "규칙 밖 판단")
- 게이트: `run-gate.sh`의 pre, warmup, start, end. run 시작 호스트 load1은 5.09~11.24(기록만, 8 이상 run 10개는 표의 시작 load1 열에 표기), 모든 run `guard` 종료코드 0, 스택 유휴 CPU 합은 시작 판정 기준(25% 미만) 안
- THROTTLED: 후보 A, A-S, A-P, A-R 계열 전 run에서 비율 0.317~0.599(최상위 컨테이너는 쓰기 DB `postgres` 또는 `postgres-replica`, 2 vCPU 한도), W0와 후보 C의 4, 5회차는 0.021 이하
- 폐기 시도: 창의 1차 시도 2회(15:28 시작분과 16:48 시작분)는 유효 run 0건, 원자료는 `b13/attempt1` 보존, 판정 입력 제외
  - ① 호스트 load1 기준선 실패(22.12)
  - ② 다른 에이전트의 Testcontainers 컨테이너로 `guard` 6
  - ③ 25분 간격 heartbeat가 세션 무활동 15분 규칙에 걸려 잠금 회수(`guard` 7)
  - ④ 이전 셸의 `ATLAS_APP_IMAGE`로 변형 기동 실패
  - ⑤ 검색 포화 중 쓰기 k6의 setup 로그인 실패로 쓰기 0건
- 하네스 수정 5건(위 원인 대응): 창 스크립트가 환경 변수를 직접 지정, 쓰기 토큰을 run 직전에 선취득(`write.js` `MODE=token`과 `PREAUTH_TOKEN`), heartbeat 4분 간격, 단계 실패 시 중단과 잠금 반납, 변형 전환 직후 판정 제외 워밍 pair

### DB 단 비교(질의 64건, limit 5, 5바퀴, 표본 320)

| 변형 | p50 ms | p95 ms | 평균 ms | 후보 행 평균 | 상위 5건 순서 일치 | 집합 일치 | 100건/s 이용률 ρ(2 vCPU) |
|---|---:|---:|---:|---:|---:|---:|---:|
| S(현행) | 33.7 | 261.1 | 71.4 | 5,722 | 기준 | 기준 | 3.57 |
| S1(단계 1 겹침 수 생략) | 32.4 | 260.4 | 68.9 | 5,722 | 64/64 | 64/64 | 3.45 |
| K1000(후보 1,000행 절단) | 25.6 | 66.7 | 29.8 | 877 | 38/64 | 38/64 | 1.49 |
| K3000(후보 3,000행 절단) | 32.2 | 105.2 | 41.8 | 1,844 | 50/64 | 50/64 | 2.09 |

- 측정 조건: 창 B-3a 2차 시도의 같은 스택, 시작 호스트 load1 8.97, 끝 5.86, 값은 `EXPLAIN (ANALYZE, BUFFERS)` 실행 시간이라 앱과 네트워크 시간 제외, 계측 비용 포함
- ρ = 100건/s × 평균 실행 시간 ÷ 2 CPU(계산): 모든 변형이 1 이상이라 서버 2 vCPU 한 대는 100건/s를 이론상 감당 못 함. 질의 p95만으로도 S 261.1 ms, S1 260.4 ms로 100 ms 초과
- A-S 결과 동일성: S1은 순서까지 64/64 일치(사전 등록 "결과 동일" 충족), 속도비 S/S1 1.04배로 이득 4%, 원인 분리 run 0건. 근사 변형 K1000, K3000은 속도비 2.39배, 1.71배이나 일치 38/64, 50/64라 결과가 바뀜(사전 등록 기각 기준)
- 관련도 통합 시험(`ProductSearchRelevanceIntegrationTest`, 원래 식 대조): 실행 결과는 아래 "검증 상태"

### 부하 비교(검색 100건/s, 쓰기 100건/s 동시)

기준선 W0(검색 0건/s, 쓰기 100건/s 40초 3 run, 앞에 판정 제외 워밍 2회): 쓰기 p95 6.1, 5.8, 6.5 ms(중앙값 6.1, 최대 6.5, 범위/평균 0.114), 오류 0, p50 3.0, 2.9, 2.9 ms. 쓰기 기준(사전 등록 식) = max(6.1 × 1.10, 6.5) = 6.7 ms

| 토폴로지 | 후보 | run | 시작 load1 | 검색 p50 / p95 ms | 검색 오류율 | dropped | 검색 성공 rps(계산) | 쓰기 p95 ms | 쓰기 오류 | 최상위 throttle 비율, 컨테이너 |
|---|---|---:|---:|---|---:|---:|---:|---:|---:|---|
| 단일 DB, 단일 풀 | A | 1 | 6.32 | 3,393.5 / 3,978.4 | 0.285 | 1,461 | 39.9 | 4,063.6 | 545 | 0.494 postgres |
| 단일 DB, 단일 풀 | A | 2 | 5.09 | 3,574.4 / 4,169.1 | 0.3012 | 1,534 | 37.3 | 4,276.8 | 529 | 0.468 postgres |
| 단일 DB, 단일 풀 | A | 3 | 8.37 | 3,765.8 / 4,406.3 | 0.3466 | 1,633 | 33.3 | 4,383.9 | 555 | 0.464 postgres |
| 단일 DB, SQL 축소 | A-S | 1 | 10.28 | 3,752.7 / 4,551.0 | 0.3561 | 1,632 | 32.6 | 4,524.6 | 590 | 0.503 postgres |
| 단일 DB, SQL 축소 | A-S | 2 | 8.65 | 3,758.5 / 4,388.1 | 0.3649 | 1,632 | 32.4 | 4,421.8 | 536 | 0.476 postgres |
| 단일 DB, SQL 축소 | A-S | 3 | 5.44 | 3,793.7 / 4,407.3 | 0.3842 | 1,652 | 31.0 | 4,482.3 | 589 | 0.478 postgres |
| 단일 DB, 별도 풀 | A-P | 1 | 7.17 | 2,463.9 / 2,700.9 | 0.5834 | 711 | 32.7 | 2,090.4 | 0 | 0.578 postgres |
| 단일 DB, 별도 풀 | A-P | 2 | 7.43 | 2,576.2 / 2,851.6 | 0.7207 | 818 | 21.1 | 2,176.9 | 0 | 0.492 postgres |
| 단일 DB, 별도 풀 | A-P | 3 | 6.50 | 2,606.7 / 2,927.1 | 0.7926 | 864 | 15.3 | 2,204.5 | 0 | 0.486 postgres |
| 단일 DB, 별도 풀(합침) | A-PS | 1 | 6.38 | 2,611.7 / 2,921.7 | 0.7987 | 906 | 14.7 | 2,259.2 | 0 | 0.599 postgres |
| 단일 DB, 별도 풀(합침) | A-PS | 2 | 9.83 | 2,463.4 / 2,741.9 | 0.5488 | 727 | 35.2 | 2,105.2 | 0 | 0.479 postgres |
| 단일 DB, 별도 풀(합침) | A-PS | 3 | 9.42 | 2,528.7 / 2,814.4 | 0.6654 | 786 | 25.5 | 2,175.4 | 0 | 0.487 postgres |
| replica | A-R | 1 | 11.24 | 2,282.6 / 2,608.6 | 0.5697 | 594 | 35.3 | 2,009.6 | 0 | 0.472 postgres-replica |
| replica | A-R | 2 | 10.74 | 2,509.2 / 2,765.7 | 0.6532 | 766 | 26.7 | 2,103.2 | 0 | 0.339 postgres-replica |
| replica | A-R | 3 | 9.43 | 2,554.7 / 2,845.1 | 0.7475 | 804 | 19.1 | 2,153.2 | 0 | 0.317 postgres-replica |
| replica(합침) | A-RS | 1 | 6.56 | 2,561.5 / 2,856.6 | 0.7647 | 862 | 17.4 | 2,162.5 | 0 | 0.433 postgres-replica |
| replica(합침) | A-RS | 2 | 8.18 | 2,552.3 / 2,863.0 | 0.7917 | 814 | 15.7 | 2,152.0 | 0 | 0.340 postgres-replica |
| replica(합침) | A-RS | 3 | 7.61 | 2,460.0 / 2,732.0 | 0.5878 | 708 | 32.3 | 2,093.1 | 0 | 0.329 postgres-replica |
| 별도 검색 엔진 | C | 1 | 5.26 | 11.2 / 853.7 | 0 | 47 | 98.7 | 510.1 | 6 | 0.235 application |
| 별도 검색 엔진 | C | 2 | 8.35 | 8.1 / 60.5 | 0 | 0 | 100.0 | 25.2 | 0 | 0.086 opensearch |
| 별도 검색 엔진 | C | 3 | 5.75 | 6.9 / 21.8 | 0 | 0 | 100.0 | 34.3 | 0 | 0.064 application |
| 별도 검색 엔진 | C | 4 | 6.24 | 6.8 / 22.3 | 0 | 0 | 100.0 | 11.5 | 0 | 0.021 application |
| 별도 검색 엔진 | C | 5 | 6.18 | 6.7 / 19.5 | 0 | 0 | 100.0 | 8.6 | 0 | 0.015 application |

- 열 설명: 오류율은 k6 요청 실패 비율(응답 503과 시간 초과), 성공 rps = 요청 수 × (1 − 오류율) ÷ 35초. C의 1, 2회차는 보충 창 이전(판정 창, 후보 C 부하 워밍업이 UNSTABLE 5회로 시도 한도를 소진), 3~5회차는 보충 창
- 응답 상태(Prometheus `http_server_requests_seconds_count`, run 구간)
  - A: 검색 503 668~778건, 쓰기 503 281~299건, `HikariPool-1` 연결 대기 최대 35~38, 시간 초과 1,399~1,537건
  - A-P, A-R 계열: 쓰기 503 0건, `HikariPool-1` 대기와 시간 초과 0건, 검색 503 1,769~2,487건
  - 해석: 쓰기 풀이 검색과 분리됐다는 직접 증거
- 연결 수(`pg_stat_activity`의 `application_name`, run 20초 지점): A는 `PostgreSQL JDBC Driver` active 8~10이 한 풀을 공유, A-P는 `PostgreSQL JDBC Driver` idle 10과 `search-read` active 5(검색 풀이 따로 서고 포화), A-R은 primary에 `search-read` 0건이고 replica에 `search-read` active 4~5
- 검색 pool(크기 5)의 메트릭: 검색 풀은 `DataSourceBuilder`로 직접 만든 풀이라 Micrometer 풀 지표 0건. 풀 시간 초과 건수는 응답 503으로만 확인

### 복제 지연과 질의 취소(후보 A-R, A-RS)

| run | `replay_lag` p99 s(2초 간격 표본 19~20개) | 최대 s | 미반영 WAL 최대 바이트 |
|---|---:|---:|---:|
| A-R 1 | 14.538 | 14.538 | 1,981,344 |
| A-R 2 | 25.941 | 25.941 | 3,269,008 |
| A-R 3 | 28.257 | 28.257 | 5,102,472 |
| A-RS 1 | 17.486 | 17.486 | 2,416,544 |
| A-RS 2 | 32.062 | 32.062 | 7,937,968 |
| A-RS 3 | 24.717 | 24.717 | 3,395,520 |

- 신선도 기준(사전 등록: `replay_lag` p99 ≤ 5 s): 6 run 모두 14.5~32.1 s라 미충족(검색 지연과 별개로 A-R 통과 불가)
- 표본 해석: 2초 간격 표본이 run당 19~20개라 p99가 최대와 같고 지연은 run 안에서 단조 증가
  - replica 컨테이너 throttle 비율 0.317~0.472
  - 질의가 replica CPU를 소진해 WAL 재생이 늦어졌다는 해석은 원인 분리 run 0건
- 질의 취소: `pg_stat_database_conflicts`의 `confl_snapshot` 누계가 A-R 3 run 뒤 391건(0,0,391,0,0 = tablespace, lock, snapshot, bufferpin, deadlock), 이 값은 replica 기동 뒤 워밍 윈도와 워밍 pair를 포함한 누계라 run별 분리 불가. run 구간 검색 응답 상태는 200과 503뿐이고 취소 오류의 응답 코드 분류 0건
- `hot_standby_feedback=on` run과 A-R2(replica 2대) 실행 0건: 사전 등록 조건(`conflict with recovery` 오류 확인)을 응답 상태로 확인하지 못했고, replica 1대가 이미 처리율 상한이라(아래 해석) 두 칸의 판정 영향이 없다고 판단. A-R2는 자원 예산(`cpus` 9.0 > 8.0)도 초과

### 사전 등록 판정 규칙 적용

| 후보 | 토폴로지 | ① 검색 p95 ≤ 100 ms | ② 검색 오류 0, 쓰기 오류 0 | ③ dropped ≤ 35 | ④ 쓰기 p95 ≤ 6.7 ms | 판정 |
|---|---|---|---|---|---|---|
| A | 단일 DB, 단일 풀 | ✗ 3/3(3,978.4~4,406.3 ms) | ✗ | ✗ 1,461~1,633 | ✗(4,063.6~4,383.9 ms) | ✗ |
| A-S | 단일 DB, SQL 축소 | ✗ 3/3(4,388.1~4,551.0 ms) | ✗ | ✗ | ✗(4,421.8~4,524.6 ms) | ✗ |
| A-P | 단일 DB, 별도 풀 | ✗ 3/3(2,700.9~2,927.1 ms) | ✗(검색 오류만, 쓰기 오류 0) | ✗ 711~864 | ✗(2,090.4~2,204.5 ms) | ✗ |
| A-PS | 단일 DB, 별도 풀 | ✗ 3/3(2,741.9~2,921.7 ms) | ✗ | ✗ | ✗(2,105.2~2,259.2 ms) | ✗ |
| A-R | replica | ✗ 3/3(2,608.6~2,845.1 ms) | ✗ | ✗ 594~804 | ✗(2,009.6~2,153.2 ms), 신선도 ✗ | ✗ |
| A-RS | replica | ✗ 3/3(2,732.0~2,863.0 ms) | ✗ | ✗ | ✗(2,093.1~2,162.5 ms), 신선도 ✗ | ✗ |
| C | 별도 검색 엔진 | 1회차 ✗(853.7 ms), 2~5회차 ✓(60.5, 21.8, 22.3, 19.5 ms) | 1회차 ✗(쓰기 오류 6건), 2~5회차 ✓ | 1회차 ✗(47건), 2~5회차 ✓(0건) | ✗ 5/5(8.6~510.1 ms, 가장 낮은 8.6 ms) | ✗ |

- C의 연속 3회(검색 ①~③)
  - 사전 등록 문구 그대로: 첫 3 run(853.7, 60.5, 21.8 ms) 중 1회차 초과로 ✗
  - 규칙 밖 판단(병기): 2~5회차 4 run 연속 통과(2~4회차와 3~5회차가 각각 3연속)
  - 1회차 초과 원인: 후보 C 전환 직후의 JIT와 OpenSearch cache로 추정(직전 워밍업이 UNSTABLE 5회 뒤 STABLE range 0.086, `application` throttle 255/435), 확정 run 0건
- C의 쓰기 기준(④) ✗: 쓰기 p95 8.6~34.3 ms(2~5회차)가 기준 6.7 ms 초과
  - W0 대비 배수: 1.4배(8.6 ms), 1.9배(11.5 ms), 4.1배(25.2 ms), 5.6배(34.3 ms)
  - 절대값은 모두 두 자릿수 ms 이하이나 사전 등록의 10% 규칙(A/A 하한 보정 후 6.7 ms) 미충족
  - 해상도: W0 범위(5.8~6.5 ms)와 기준 6.7 ms의 차이 0.2 ms, 5회차(8.6 ms)와 W0 최대(6.5 ms)의 차이 2.1 ms
- 통과 후보 0개. 사전 등록 연결 규칙의 "A 변형 모두 ✗, C ✗" 행 적용(아래 결론)

### 한계 요인(Active Benchmarking)

- A와 A-S: 쓰기 DB `postgres`(2 vCPU)의 CPU throttle 0.46~0.50과 Hikari 풀 10개 모두 점유(`pg_stat_activity` active 8~10, 대기 최대 38). 검색과 쓰기가 같은 연결을 기다려 쓰기 503이 261~314건
- A-P, A-PS, A-R, A-RS: 검색 쪽 한계는 검색 서버의 CPU
  - A-P는 `postgres` throttle 0.48~0.60, A-R은 `postgres-replica` throttle 0.32~0.47(이 컨테이너가 최상위)
  - 검색 성공 rps 14.7~35.3(계산), 서버 한 대당 약 15~35건/s 수준
  - 처리율이 도착률 100건/s에 못 미쳐(ρ ≥ 1) dropped 594~906건, p95 2.6~2.9 s(검색 풀 대기 500 ms 상한과 질의 실행의 합)
- A-P, A-R의 쓰기 p95 2.0~2.2 s: DB 연결 대기 아님
  - `HikariPool-1` 대기와 시간 초과 0건, 쓰기 503 0건
  - `application` 컨테이너(JVM, `cpus 0.75`)의 throttle 비율이 A-R 1회차 225/430, A-P 1회차 120/430로 높은 값
  - 검색 요청이 같은 Tomcat 스레드와 CPU를 쓰는 것과 일치하나 검색 전용 JVM 대조 run 0건이라 원인 확정 0건
- C: 검색은 `indexer-os` JVM과 OpenSearch가 맡아 쓰기 DB와 `application` JVM에서 검색 부하 0건. 쓰기 p95는 W0의 1.4~5.6배(8.6~34.3 ms)로 늘어나 `application`(throttle 0.015~0.235)과 같은 cpuset 0-7을 쓰는 OpenSearch, `indexer-os`, Kafka broker 3대의 CPU 경쟁과 일치하나 요인 분리 run 0건

### 해석(결과에서 계산한 값과 규칙 밖 판단 구분)

- 계산: 서버(replica) 증설의 효과는 처리율 증가에 한정, 질의 한 건의 지연 감소 0건
  - 2 vCPU 서버 한 대의 검색 처리율 약 15~35건/s(성공 rps), 질의 p95는 DB 단 261 ms
  - p95 100 ms는 replica 대수와 무관하게 불가, 100건/s 처리에는 최소 약 4대(100 ÷ 약 30)
- 계산: 결과를 바꾸지 않는 SQL 축소는 이 질의 구조에서 효과 4%, 효과가 큰 축소는 결과를 바꿈
  - K1000은 질의 p95를 66.7 ms로 줄이나 상위 5건이 38/64만 일치
  - S1(결과 동일)의 이득은 4%
- 풀 분리(A-P)는 쓰기 오류를 545~555건에서 0건으로 줄이고 쓰기 p95를 4.1~4.4 s에서 2.1~2.2 s로 낮췄으나 쓰기 기준(6.7 ms)의 300배 이상. 검색 지연은 4.0~4.4 s에서 2.7~2.9 s로만 줄어 검색 서버 CPU 포화는 그대로
- replica(A-R)는 쓰기 DB를 검색에서 완전히 분리해도 검색 p95 2.6~2.8 s, 신선도 14.5~28.3 s로 두 기준 모두 불통과. replica 크기를 primary와 같게 둔 조건(Cloud SQL 문서 권고)에서의 결과
- 규칙 밖 판단: 검색 전용 JVM을 둔 구성(검색 JVM, 별도 풀, 같은 DB)은 시험 0건
  - 쓰기 p95 2.0~2.2 s가 JVM 공유 때문이면 그 구성이 쓰기 쪽을 개선할 가능성
  - 검색 쪽 한계(서버 CPU 포화, 처리율 15~35건/s)는 JVM 분리로 불변, 검색 판정 ①에 영향 0건
  - 쓰기 판정 ④ 영향은 실행 0건

### 규칙 밖 판단과 사전 등록과 달라진 점

| 항목 | 사전 등록 | 실제 | 이유 |
|---|---|---|---|
| 창 구성 | 창 2개(B-3a, B-3b) | 창 1개(`window-b3.sh c`)와 후보 C 보충 창 1개 | 1차 시도 2회 실패(위 "폐기 시도")와 잠금 대기 시간 |
| 후보 C 연속 3회 | 첫 3 run | C 5 run(판정 창 2 + 보충 창 3), 판정은 사전 등록 문구와 2~5회차 읽기를 병기 | 후보 C 전환 직후 워밍업 UNSTABLE 5회(8 윈도 안 range 0.222~0.402)가 `variant_series`의 시도 6회를 소진 |
| 판정 제외 워밍 | 부하 워밍업(`warmup`) | W0 앞 쓰기 40초 워밍 2회, 변형 전환 직후 검색+쓰기 20초 워밍 pair 추가 | 폐기 창의 첫 W0 run p95 1,049.5 ms로 쓰기 경로 JIT 영향 관측 |
| 합친 칸 A-PS, A-RS | 조건부(S1 결과 동일 64/64이고 A-S가 A보다 0.8배 미만이거나 A-P의 쓰기가 기준 안) | 조건 불충족인데 실행 | 조건 판정 함수의 종료코드가 `tee` 파이프에 가려 항상 참. 실행 결과(전부 ✗)는 참고 표기이며 판정 규칙의 후보 목록에 포함 |
| A-R2, `hot_standby_feedback` run | 조건부 | 실행 0건 | 위 복제 지연 절 |
| 검색 풀 지표 | 미규정 | `search-read` 풀 Micrometer 지표 0건 | 풀을 `DataSourceBuilder`로 직접 생성 |
| 쓰기 k6 로그인 | run 안 setup 로그인 | run 직전 토큰 선취득 | 1차 시도에서 검색 포화로 setup 로그인이 실패해 쓰기 0건 |

### GUI 증거

증거 전용 창(판정 입력 아님, 라벨 `v-<후보>-9`): 판정 창의 Grafana 캡처는 대시보드 미적재(`Dashboard not found`)로 실패했고 `stack_down`이 Prometheus 볼륨을 지워 재캡처가 불가능해 새 스택에서 다시 실행(시작 전 대시보드 적재 200 확인, renderer 응답 확인). 호스트 잠금 보유 중 실행, 검색 100건/s 60초 + 쓰기 100건/s 65초

| 증거 run | 검색 p95 ms(k6) | 검색 오류율 | 쓰기 p95 ms | 쓰기 오류 |
|---|---:|---:|---:|---:|
| A(`v-A-9`) | 5,098.7 | 0.51 | 4,773.3 | 1,000 |
| A-P(`v-AP-9`) | 3,216.2 | 0.7655 | 2,365.0 | 10 |

![exp190-r1259-search-p95-a](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/b3-search-p95-a.png)

- Grafana 검색 p95 패널(후보 A `atlas-application`), 범위 데이터 구간 22:29:00~22:30:30 KST(run 시작 15초 전부터 종료 10초 뒤), 서버 측 p95 1.2~1.5 s는 처리를 끝낸 요청만 집계해 k6 p95(5,098.7 ms)와 다름
- sha256 e1368eac3baad549022824be4db846e3c1b0d42e85c7f79f383cda166a3ed3e2

![exp190-r1259-search-p95-ap](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/b3-search-p95-ap.png)

- Grafana 검색 p95 패널(후보 A-P, 별도 검색 풀), 같은 방식의 데이터 구간
- sha256 5bb303efeda4517b58c7bc5ff19d58f02a4c491f6b1da7c92fc8aad6a3487b77

![exp190-r1259-pev2-plan-a](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1260/b3-pev2-plan-a.png)

- pev2 실행 계획(후보 A `searchPublic`, 질의 "운동화", 300,120건, 유휴 상태 1회): Execution time 110 ms, `product`의 `Bitmap Heap Scan`과 그 위 `Nested Loop`가 시간 대부분, 단계 1의 점수 계산 지점
- sha256 2b73973036d9f06ed8769acecee8ad7e6648a2bccbe2f0b68376d8e6c67d0146

- 게시 0건: 쓰기 p95 패널 2장(A, A-P)은 `evidence-check.py`가 플롯 좌우 빈 구간(11%, 10%)으로 거절했고 스택이 내려가 재캡처 0건, 후보 C 증거 run과 consumer lag 패널은 후보 C 전환 워밍업이 20 윈도에서도 UNSTABLE(range 0.373)이라 run 0건. 쓰기 p95와 C의 값은 위 표의 k6 `RESULT` 줄과 `status-breakdown.tsv`가 근거
- 증거 창 실행 이력: 1차(21:42) 다른 스택의 컨테이너로 `guard` 6, 2차 `render-panel.sh` 인자 순서 오류로 캡처 0장, 3차(22:14) 위 결과. 같은 하네스 수정: `window-b3-evidence.sh`의 `rend` 인자 순서

### 결론(사전 등록 연결 규칙: A 변형 모두 ✗, C ✗)

- 내부 개선(connection pool 분리, 결과 동일 SQL 축소, 읽기 replica)만으로는 100건/s 검색 + 100건/s 쓰기를 못 감당: 3 토폴로지(별도 풀, replica, SQL 축소) 모두 검색 p95 2.6 s 이상, 신선도(A-R) 14.5 s 이상. 사전 등록 규칙의 "통과한 A 변형" 0개
- 인프라(OpenSearch) 도입 근거: 유지, 근거의 형태가 바뀜
  - 이전 근거: 현행 SQL의 CPU 병목에 따른 저장소 분리 요구
  - 이번 근거: 풀 분리, replica, 결과 동일 SQL 축소를 시험한 결과 검색 p95가 100 ms의 26배 이상(2,608.6 ms 이상), 별도 검색 엔진(C)만 100건/s에서 p95 19.5~60.5 ms(2~5회차)
- 그러나 C도 사전 등록 규칙을 통과하지 못함: 쓰기 p95 W0 대비 +10% 규칙 ✗(1.4~5.6배), 1회차 p95 ✗. 그래서 ADR-0168 결정 5(후속 후보 C `✓ 결정(가정)`)의 재검토 조건에 쓰기 영향 조건을 추가하고 전환은 계속 `✗`
- 남은 쟁점(실행 0건): 검색 전용 JVM 구성, replica 3대 이상(처리율은 늘지만 p95는 질의 p95에 묶임), 쓰기 p95 8.6~34.3 ms의 요인 분리

## 검색 전용 JVM 사전 등록(#1261 B)

이 절은 측정 전에 커밋하고 원격 브랜치에 먼저 push한다. 측정 뒤 지표나 판정 기준은 바꾸지 않고, 바꿔야 하면 "검색 전용 JVM 사전 등록과 달라진 점"에 이유와 함께 적는다

### 배경과 질문

- 이전 결과(#1259): 후보 C의 검색 p95는 2~5회차 19.5~60.5 ms로 100 ms 이하이나 쓰기 p95가 8.6~34.3 ms로 W0(5.8~6.5 ms)의 1.4~5.6배라 `+10%` 규칙 ✗, 1회차 검색 p95 853.7 ms ✗(후보 C 전환 직후), 요인 분리 run 0건, 검색 전용 JVM 구성 실행 0건
- 질문 1: 쓰기 API를 연 앱 JVM(`application`)과 다른 프로세스의 검색 전용 JVM(같은 `atlas-application` 이미지, 검색 엔드포인트만 노출)에서 검색 100건/s와 쓰기 100건/s를 동시에 보낼 때 쓰기 p95가 W0 기준 안(+10% 규칙)인가
- 질문 2: 기준 밖이면 원인은 refresh interval, translog 설정, 워밍업 시간(JIT) 중 무엇인가. 한 칸에서 한 요인만 바꿔 분리
- 해석 주의: 쓰기 부하의 대상 API(`PUT` 상품 변경)는 PostgreSQL과 outbox에만 쓰고 OpenSearch 접근 0건(`application` 환경에 `ATLAS_CATALOG_SEARCH_READ_MODEL_*` 설정 0건, `compose.b.yaml`)
  - 그래서 OpenSearch 설정이 쓰기 p95에 주는 영향은 같은 호스트의 CPU와 디스크 fsync 경합을 거치는 간접 경로에 한정
  - 검색 전용 JVM 분리는 앱 계층의 프로세스 분리이고 OpenSearch 노드(한 노드, 복제 0)는 색인과 검색을 함께 맡는 그대로

### 외부 근거 조사(#1261)

열람해 확인한 문장만 적는다(열람은 `fetch-doc.py`, 2026-12-14). "공식"은 제품 프로젝트의 문서, "사설"은 개인·기업 블로그와 벤더 글

| 주제 | 확인한 내용 | 출처 | 유형, 신뢰 근거 |
|---|---|---|---|
| refresh 비용 | "The operation that consists of making changes visible to search - called a refresh - is costly, and calling it often while there is ongoing indexing activity can hurt indexing speed." | [Elastic 색인 속도 가이드](https://www.elastic.co/docs/deploy-manage/production-guidance/optimize-performance/indexing-speed) | 공식(Elasticsearch 프로젝트), OpenSearch의 상위 코드 계열 |
| refresh 기본 동작 | "By default, OpenSearch refreshes indexes every second. OpenSearch only refreshes indexes that have received at least one search request in the last 30 seconds."(OpenSearch), Elastic은 검색 대기 최적화를 끄려면 "set the refresh interval explicitly"라고 설명 | [OpenSearch 색인 속도 튜닝](https://docs.opensearch.org/latest/tuning-your-cluster/performance-tuning/indexing-speed/), 위 Elastic 문서 | 공식 |
| refresh 값 | "If your application can tolerate increasing the amount of time between when a document is indexed and when it becomes visible, you can increase the `index.refresh_interval` to a larger value, for example, `30s`" | OpenSearch 색인 속도 튜닝(위) | 공식 |
| refresh의 자원 | "Refresh operations are resource intensive."와 "fewer refresh operations can conserve these resources for other tasks", 이어 "less frequent refreshes also imply a longer wait for newly indexed documents to become searchable" | [OpenSearch 블로그 Optimize Refresh Interval](https://opensearch.org/blog/optimize-refresh-interval) | 프로젝트 블로그, 저자는 AWS 솔루션 아키텍트(벤더 소속, 일반 설명) |
| translog 내구성 | `index.translog.durability`가 `request`면 "OpenSearch fsyncs and commits the translog on the primary and every allocated replica before it acknowledges an index, delete, update, or bulk request"(요청마다 fsync), `async`는 백그라운드, `sync_interval` 기본 5s | [OpenSearch 인덱스 설정](https://docs.opensearch.org/latest/install-and-configure/configuring-opensearch/index-settings/) | 공식 |
| translog flush 크기 | `flush_threshold_size` 기본 512 MB, "Because flushes are resource-intensive operations, reducing the frequency of translogs improves indexing performance", 순수 색인 부하에서는 힙의 25% 예시 | OpenSearch 색인 속도 튜닝(위) | 공식 |
| 색인 버퍼와 힙 | "In most cases, the default value of 10% of JVM memory is sufficient. You can try increasing it to up to 25%", "Setting the Java min and max heap sizes to 50% of the RAM size shows better indexing performance on EC2 instances" | OpenSearch 색인 속도 튜닝(위) | 공식, 힙 값은 EC2 벤치마크 환경 한정 |
| 색인과 검색 분리 | 검색 노드 역할과 search replica로 "segregate indexing and search workloads across different hardware", 이점은 "Process indexing and search workloads in parallel and isolate them from each other to improve overall system throughput and ensure predictable performance", 전제는 remote store와 segment replication | [OpenSearch 색인·검색 부하 분리](https://docs.opensearch.org/latest/tuning-your-cluster/performance-tuning/separate-index-and-search-workloads/), [OpenSearch 블로그](https://opensearch.org/blog/improve-opensearch-cluster-performance-by-separating-search-and-indexing-workloads) | 공식, 블로그는 프로젝트 블로그. 전통 구성에서는 "The primary shard handles both indexing and search operations"라 한 노드, 복제 0 구성(이 실험)에는 해당 기능 적용 불가 |
| JIT 워밍업과 CPU 경합 | "If those threads can't get CPU time, the application stays on slower code longer."(C2 컴파일러 스레드), Spring 앱은 워밍업 구간에서 C2 스레드의 대기가 합 140-180%, 30초 쉰 뒤 처리량이 약 3,300에서 약 7,800 req/s로 상승, 진단은 JFR의 `jdk.Compilation`, `jdk.CompilerQueueUtilization` | [Quarkus 블로그 When the JIT can't keep up](https://quarkus.io/blog/when-the-jit-cant-keep-up/) | 사설(Quarkus 프로젝트 블로그, 프레임워크 경쟁 비교 글이라 이해관계 있음), RHEL 성능 랩 4 core 고정 조건 |
| JIT 워밍업 | "your machines are running at their slowest and are splitting their available CPU power between handling requests and performing expensive JIT optimizations" | [Azul 블로그](https://www.azul.com/blog/make-java-fleets-warm-up-faster-on-aws) | 사설(JVM 벤더 Azul, 자사 제품 홍보 글) |
| 벤치마크 워밍업 | 벤치마크에 "Define an explicit warm-up phase"를 두라는 권고 | [Elastic 블로그 Seven tips](https://www.elastic.co/blog/seven-tips-for-better-elasticsearch-benchmarks) | 공식(Elastic 블로그), 앞 절 README에서도 인용 |

- 열람 0건: 검색과 색인을 다른 프로세스로 나누는 앱 계층 권고를 직접 서술한 공식 문서, OpenSearch 단일 노드에서 refresh 5초와 쓰기 API 지연의 관계를 직접 측정한 자료. 위 근거는 설정 값과 해석 가능한 기제의 출처이고 이 실험 결과의 출처가 아님
- 설계에 준 것 3가지
  - refresh는 색인 중 호출 빈도에 비례해 비용이 들고 기본 1초이며 명시 설정이 검색 대기 최적화를 끈다: 인덱스 생성 설정에 `refresh_interval 1s`가 명시되어 있어 검색 0건/s에서도 1초마다 refresh(`OpenSearchProductSearchRepository`의 `SETTINGS`), 그래서 W1(검색 0건/s)에서 refresh 효과를 검색 부하와 분리 불가
  - translog `request`는 색인 요청마다 fsync: 쓰기 API의 PostgreSQL WAL fsync와 같은 VM 디스크를 쓰는 경합의 후보, `async`는 내구성을 `sync_interval`(5초) 단위로 완화하는 비교용 설정(운영 권장 아님)
  - `flush_threshold_size`는 바꾸지 않음: 색인량이 100건/s 안팎이라 40초 run의 translog 증가는 수 MB 규모로 추정(문서 크기 측정 0건, 계산)이고 기본 512 MB에 못 닿아 flush 설정을 바꿔도 일의 양 변화 0건. 이 추정은 `os-stats.tsv`의 flush 횟수와 translog 크기 차이로 같은 창에서 확인
- 힙(`-Xmx`)과 색인 버퍼 크기는 바꾸지 않음: 이슈의 "힙" 요인은 이 창의 범위 밖(실행 0건), 이유는 한 창 35분에 칸을 더 넣을 수 없고 OpenSearch 힙 1 GiB와 한도 3 GiB는 #1255 교정 값(OOMKilled 반증 후 확정)이기 때문

### 구성

같은 `atlas-application` 이미지(이 브랜치의 HEAD)에서 컨테이너와 환경 변수만 달리한다. 데이터는 300,120건과 핫셋 1,000건, 쓰기 경로는 outbox와 relay 켜짐, OpenSearch는 2.19.1 한 노드(힙 1 GiB, 한도 3 GiB, `cpus 2`, 복제 0), 분석기는 C1(`grams-v2`)

| 구성 | 프로세스 | 검색 요청 대상 |
|---|---|---|
| SPLIT | 쓰기 API `application`, 색인 `indexer-os`(Kafka consumer), 검색 `search-os`(검색 전용)가 모두 다른 프로세스, 같은 OpenSearch | `search-os` |
| UNSPLIT | 컨테이너는 SPLIT과 같고 검색을 `indexer-os`(색인과 검색 겸용, #1259의 후보 C)로 보냄 | `indexer-os` |

- 제품 코드(기본 꺼짐): `atlas.catalog.search-read-model.search-only`(환경 변수 `ATLAS_CATALOG_SEARCH_READ_MODEL_SEARCH_ONLY`, 기본 `false`)
  - `true`면 `ProductChangeEventConsumer`(Kafka consumer, 색인)와 재색인 트리거 토큰 검사기를 만들지 않고 검색 API(`GET /api/read-model/products/search`)만 받음, 재색인 경로는 토큰 검사기가 없어 닫힘(`ApiSecurityConfiguration`의 기존 규칙)
  - Docker 없는 시험 3건(`ProductSearchReadModelRoleTest`): 꺼짐, 색인과 검색 겸용, 검색 전용. 변경 전에는 검색 전용 시험이 실패(consumer bean이 남음), 변경 후 3건 통과
- compose: `search-os`(profile `cand-c`, 힙 384 MiB, 한도 768m, `cpus 0.75`, cpuset 0-7, 포트 28103), Prometheus job `search-os`, 대시보드 패널 8, 9의 컨테이너 이름 정규식에 `search-os` 추가
- 자원 예산 규칙 밖 판단: 후보 C의 한도 합 10,336 MiB(예산 10,547 MiB의 98.0%)에 `search-os` 768 MiB를 더해 11,104 MiB(105.3%, VM 13,312 MiB의 83.4%)
  - 이유: 검색 전용 JVM이 색인 JVM과 별개 프로세스여야 한다는 이 실험의 구성 요건
  - 완화: 한도는 상한이고 관측 사용량은 한도보다 낮음(OpenSearch 1.46~1.59 GiB 대 한도 3 GiB, indexer 약 330 MiB 대 960 MiB), 창 끝과 시작에 `docker inspect`의 `OOMKilled`와 재시작 수를 기록, 하나라도 나오면 그 시각 이후 run 무효
  - CFS quota 합은 `application` 0.75 + `indexer-os` 0.75 + `search-os` 0.75 + `postgres` 2 + `opensearch` 2 = 6.25(Kafka는 quota 없음), 예산 8.0 이하

### 칸, run 수, 시간 예산

| 칸 | 바꾼 것(한 번에 하나) | run | 목적 |
|---|---|---:|---|
| W0 | 검색 0건/s, 쓰기 100건/s, 후보 저장소 0개 | 3(앞에 판정 제외 워밍 2) | 쓰기 기준선. #1259와 같은 정의 |
| SPLIT | 기본 설정(refresh 1s, translog `request`), 검색 `search-os` | 3 | **판정 칸**. 첫 회차 포함 연속 3회 |
| W1 | SPLIT 상태에서 검색 0건/s | 2 | 검색 부하 없이도 쓰기 p95가 W0 위인가(같은 호스트의 상주 프로세스 효과) |
| REFRESH | `refresh_interval` 1s → 5s | 2(앞에 판정 제외 워밍 1쌍) | refresh 요인 |
| TRANSLOG | `translog.durability` `request` → `async` | 2(앞에 판정 제외 워밍 1쌍) | fsync 요인 |
| LATER | 설정을 기본으로 되돌리고 판정 제외 워밍 3쌍 더(검색 100건/s + 쓰기 100건/s 20초) | 2 | 워밍업 시간 요인과 순서 효과의 대조(REFRESH, TRANSLOG가 SPLIT보다 뒤라서 더 데워져 있음) |
| UNSPLIT | 검색을 `indexer-os`로 | 2(앞에 부하 워밍업) | JVM 분리 효과의 직접 대조 |

- 설정 변경은 열려 있는 인덱스의 동적 설정 API(`PUT product_search/_settings`)로 컨테이너를 다시 만들지 않고 바꾸며, 바꾼 값은 `GET _settings`로 같은 창에서 기록
- 순서와 시간: 한 번에 `acquire evb 35`, 이미지 빌드 포함, 칸은 위 표 순서이고 남은 시간(창 길이에서 캡처 예비 150초를 뺀 값)이 칸의 필요 시간보다 짧으면 그 칸부터 실행 0건으로 기록(필요 시간: SPLIT 200초, W1 130초, REFRESH 170초, TRANSLOG 170초, LATER 230초, UNSPLIT 240초)
- 소요 예산(과거 창 측정값으로 계산): 이미지 빌드 약 2분, 기동 2~3분, 시드 약 4분(3분 49초), 핫셋 약 0.5분, W0 약 4분, 후보 C 기동과 적재 약 2분, 검색 전용 JVM 기동과 워밍업 약 2분, 캡처와 정리 약 2.5분. run 한 번 약 52초
- 부하: 검색 `catalog-search/mix.js` 100건/s 35초(64 라벨 질의, limit 5, `constant-arrival-rate`), 쓰기 `write.js` 100건/s 40초(핫셋 1,000건), 부하 생성기 cpuset 8-9, 쓰기 토큰은 run 직전에 선취득
- 게이트와 폐기: `run-gate.sh`의 `pre`, `warmup`, `start`, `end`
  - 시작 DIRTY와 DISCARD는 폐기 후 같은 번호로 최대 3회 재시도, 계속 실패하면 실행 0건
  - 검색 전용 JVM의 부하 워밍업이 UNSTABLE이면 상한 14 윈도로 한 번 더 시도, 그래도 불안정하면 그 사실을 기록하고 SPLIT는 계속 진행하되 판정 제외 참고 run으로 표기

### 판정 규칙(#1261)

| 항목 | 규칙 | 근거 |
|---|---|---|
| SPLIT 통과 | 첫 회차를 포함한 연속 3 run 모두 ① 검색 p95 ≤ 100 ms ② 검색 오류율 0과 쓰기 오류 0 ③ 검색 dropped ≤ 35(3,500건의 1%) ④ 쓰기 p95 ≤ 쓰기 기준 | 이슈 #1261 판정 기준, #1259 규칙과 동일 |
| 쓰기 기준 | 같은 창 W0 3 run의 p95 중앙값 × 1.10과 W0 p95 최댓값 중 큰 값 | #1259 쓰기 기준(ADR-0103 H4 10%를 p95로 적용, W0 범위가 10%보다 크면 그 범위가 노이즈 하한) |
| 요인 분리 | E = SPLIT 쓰기 p95 중앙값 − W0 중앙값. 칸 X가 "원인 후보"이려면 E > 0, SPLIT 중앙값 − X 중앙값 ≥ 0.5 E, X의 모든 run ≤ SPLIT의 최솟값. 그렇지 않으면 "분리 안 됨" | 규칙 밖 판단(외부 자료에 임계 제시 0건, n=2로 확정이 아닌 후보 판정) |
| 시간 효과 | REFRESH 또는 TRANSLOG가 원인 후보여도 LATER도 같은 기준을 만족하면 "시간 효과와 분리 안 됨"으로 표기 | 순서 교란 대조 |
| W1 해석 | W1 중앙값 − W0 중앙값이 E의 50% 이상이면 쓰기 p95 상승은 검색 요청과 무관한 상주 프로세스(OpenSearch, indexer, Kafka 소비)가 만든 것으로 표기 | 규칙 밖 판단 |
| UNSPLIT 해석 | UNSPLIT과 SPLIT의 쓰기 p95 중앙값 차이가 W0의 A/A 하한(W0 범위/평균) 이내이면 "JVM 분리의 효과 0건"으로 표기 | #1259 A/A 하한 규칙 |
| 표본 해석 | n=3 통과는 기준 초과 확률의 95% 상한 63.2%와 양립, n=2 칸은 방향만 제시. 한 창 한 호스트라 일반화 0건 | rule of three |
| 규칙 밖 분기 | 위에 없는 분기는 `규칙 밖 판단` 표기와 이유 기재 | 저장소 규약 |

- 측정 전에 기록하는 예측(맞았는지는 결과에서 확인)
  - SPLIT: 검색 ①~③은 통과(#1259 C 2~5회차 19.5~60.5 ms, 3~5회차는 20 ms 안팎), 쓰기 ④는 미통과 예상(쓰기 API가 OpenSearch에 접근하지 않고 같은 cpuset과 디스크를 공유, #1259 C 4~5회차 8.6~11.5 ms)
  - W1: W0보다 높은 값 예상(상주 프로세스와 색인 consumer가 같은 호스트 자원 사용)
  - TRANSLOG: 효과 작음 예상(쓰기 API의 fsync는 PostgreSQL 쪽, OpenSearch 색인 fsync는 consumer 배치 단위)
  - REFRESH: 효과 작음 예상(색인량이 적어 refresh 한 번의 일이 작은 규모)
  - LATER: SPLIT 첫 회차보다 낮고 2~3회차와 비슷
  - UNSPLIT: SPLIT과 차이 0건(OpenSearch 엔진이 같고 앱 JVM 3개 중 검색 JVM만 바뀜)
- 측정 전 알려진 교란: W0는 시드 직후(재시작 없이)에 재서 #1259의 W0(재개 뒤)와 시점이 다름, 칸 순서가 시간 순서(REFRESH, TRANSLOG가 뒤)라 LATER로 대조, 설정 변경 직후 판정 제외 워밍 1쌍은 JIT 영향이 설정 영향과 섞이는 정도의 완화에 그치고 제거 0건

### ADR과 결정 로그 연결 규칙(#1261)

| 결과 | ADR-0168 결정 5 | D-222 |
|---|---|---|
| SPLIT 3 run 통과(④ 포함) | 쓰기 영향 조건을 "검색 전용 JVM 구성에서 충족(1개 창)"으로 갱신하고 `search-only` 역할을 후속 구성으로 기록. 전환 판정은 replay H6 ✗와 가용성 구성 실행 0건 때문에 계속 `✗` | 근거 열에 추가, 상태 `✗` 유지 |
| SPLIT 3 run 미통과와 원인 후보 존재 | 재검토 조건의 쓰기 영향 항목에 원인 후보와 설정 값, 다음 시험(그 설정으로 SPLIT 재측정)을 추가 | 근거 수정, 상태 `✗` 유지 |
| SPLIT 3 run 미통과와 원인 후보 0건 | 쓰기 영향 조건 유지, 요인 분리 결과(분리 안 됨)를 근거로 기록, 후보 C 후속 지정 유지 | 근거 수정, 상태 `✗` 유지 |
| SPLIT 3 run 미충족(실행 0건) | 변경 0건 | 변경 0건 |

- 결정 5의 전환 판정("전부 충족 시")은 쓰기 영향 조건 하나가 충족돼도 발동하지 않음: replay H6 ✗(103.5초 대 42.4초)와 가용성 구성(노드 3, 복제 1) 실행 0건이 남아 있기 때문

### 증거 계획

- Grafana(`atlas-b-catalog-read-model`): 검색 p95(패널 1, `search-os` job), 색인 lag p99(패널 3), 쓰기 API p95(패널 7, 칸 전체 구간)
  - 대시보드 적재와 렌더러 응답을 부하 시작 전에 확인하고, 절대 epoch ms 범위를 `marks.tsv`의 run 경계에 맞춤
  - 스택을 내리기 전(Prometheus 볼륨 삭제 전)에 캡처
  - OpenSearch 기동 중 렌더는 OOMKilled 이력(#1255)이 있어 OpenSearch 계열을 멈춘 뒤 캡처
- flamegraph: LATER 1회차에 `application`(쓰기 API JVM) PID 1에 async-profiler(cpu, 스레드별) 36초 부착
  - 질문: 쓰기 p95의 CPU 시간이 요청 경로인가 컴파일러 스레드와 GC인가
  - 판정 칸이 아니라서 판정 입력 아님
- pev2: 대상 0건(쓰기 API와 검색 전용 JVM의 검색이 PostgreSQL 실행 계획 문제가 아님)

### 한계(사전 등록 시점)

- 한 호스트 한 창이고 한 노드 OpenSearch라 처리 격리는 앱 계층에 한정, 가용성 구성은 범위 밖
- n=2 칸은 방향만 제시, 원인 확정 아님
- 쓰기 p95는 한 자릿수 ms 대라 W0 범위(0.7 ms)와 기준 폭(0.2 ms)이 해상도 한계

## 검색 전용 JVM 결과(#1261 B)

사전 등록(위 "검색 전용 JVM 사전 등록(#1261 B)")의 구성, 부하, 판정 규칙 그대로 실행한 결과. 이전 표와 합산하지 않고 새 표로 기록하고 앞 절의 값과 판정은 지우지 않음. 이미지 `atlas-application:ev-d7aa60a8cd7a`(커밋 `d7aa60a8`, 사전 등록 커밋), 스택 라벨과 잠금 tag `evb`, 원자료는 저장소 밖(`~/atlas-evb-out/b4`)

### 검색 전용 JVM 창의 환경과 게이트

- 창: 호스트 잠금 보유 29분 19초(00:12:35~00:41:54 KST, 요청 35분), 스택 기동 56초, 시드 3분 31초(300,120건), 핫셋 20초, W0 4분 25초, 후보 C 기동 49초, 전체 스캔 40.2초(scanned 301,120, applied 300,120), 검색 전용 JVM 기동과 부하 워밍업 2분 3초, 칸 7종 전부 실행(`SKIP` 0건)
- 게이트: 모든 run `guard` 종료코드 0, 시작 호스트 load1 5.19~7.79(8 미만), 스택 유휴 CPU 합 8.0~22.3%(25% 미만), DIRTY와 DISCARD 0건
  - `w0-3`(30초 대기)과 `w1-1`(18초 대기)은 게이트 안에서 유휴 CPU 40.6%와 35.6%를 보고 기다린 뒤 CLEAN(재시도 소진 0건)
- 부하 워밍업
  - 검색 전용 JVM(`search-os`): 6 윈도에 STABLE(range 0.068, slope 0.034), 윈도별 p95 2,883.1, 171.4, 53.0, 26.0, 24.4, 24.3 ms
  - UNSPLIT 전환의 `indexer-os`: 6 윈도에 STABLE(range 0.034), 윈도별 p95 1,844.0, 23.7, 18.1, 20.9, 20.2, 20.4 ms
  - 14 윈도 재시도 0건
- THROTTLED: 칸 run 11개 모두 비율 0.003~0.046(0.05 이하), 값의 위치는 `clean.tsv`
- OOMKilled와 재시작: 검색 전용 JVM 기동 직후와 칸 종료 뒤 두 시점에서 전 컨테이너 `oom=false`, `restarts=0`(자원 예산 105.3% 초과 구성의 완화 조건 충족)
- 호스트 전체 부하: 모든 run `guard` 종료코드 0이라 남의 실험 컨테이너 0건, 창 시작 전 `docker ps`의 다른 컨테이너는 `buildx_buildkit_pax-deploy0` 1개

### W0, W1과 칸별 run

W0(검색 0건/s, 쓰기 100건/s 40초 3 run, 앞에 판정 제외 워밍 2회): 쓰기 p95 7.6, 8.2, 6.6 ms(중앙값 7.6, 최대 8.2, 범위/평균 0.214), p50 4.0, 4.1, 3.1 ms, 오류 0. 쓰기 기준(사전 등록 식) = max(7.6 × 1.10, 8.2) = 8.4 ms. W0는 시드 직후(후보 C 기동 전)에 잼

W1(검색 0건/s, 쓰기 100건/s, OpenSearch와 두 JVM 가동 후 2 run): 쓰기 p95 6.3, 5.5 ms(중앙값 5.9), p50 2.9, 2.8 ms, 오류 0

| 칸 | run | 시작 load1 | 검색 p50 / p95 ms | 검색 오류율 | dropped | 쓰기 p50 / p95 ms | 쓰기 오류 | ① 검색 | ② 오류 | ③ dropped | ④ 쓰기 | throttle 비율 |
|---|---:|---:|---|---:|---:|---|---:|---|---|---|---|---:|
| SPLIT | 1 | 6.14 | 8.4 / 292.5 | 0 | 7 | 3.6 / 10.7 | 0 | ✗ | ✓ | ✓ | ✗ | 0.046 |
| SPLIT | 2 | 6.71 | 7.6 / 24.1 | 0 | 0 | 3.8 / 8.8 | 0 | ✓ | ✓ | ✓ | ✗ | 0.018 |
| SPLIT | 3 | 5.71 | 7.6 / 55.1 | 0 | 0 | 3.8 / 11.2 | 0 | ✓ | ✓ | ✓ | ✗ | 0.032 |
| REFRESH(5s) | 1 | 5.94 | 6.2 / 19.5 | 0 | 0 | 3.1 / 7.0 | 0 | ✓ | ✓ | ✓ | ✓ | 0.004 |
| REFRESH(5s) | 2 | 7.36 | 6.5 / 19.5 | 0 | 0 | 3.3 / 7.4 | 0 | ✓ | ✓ | ✓ | ✓ | 0.003 |
| TRANSLOG(`async`) | 1 | 5.48 | 6.6 / 22.2 | 0 | 0 | 3.3 / 7.8 | 0 | ✓ | ✓ | ✓ | ✓ | 0.010 |
| TRANSLOG(`async`) | 2 | 5.98 | 6.4 / 19.8 | 0 | 0 | 3.4 / 7.1 | 0 | ✓ | ✓ | ✓ | ✓ | 0.005 |
| LATER(워밍 3쌍 뒤) | 1 | 6.28 | 6.7 / 24.6 | 0 | 0 | 3.3 / 8.6 | 0 | ✓ | ✓ | ✓ | ✗ | 0.014 |
| LATER(워밍 3쌍 뒤) | 2 | 5.19 | 6.8 / 25.8 | 0 | 0 | 3.4 / 7.9 | 0 | ✓ | ✓ | ✓ | ✓ | 0.010 |
| UNSPLIT | 1 | 5.76 | 6.8 / 22.2 | 0 | 0 | 3.4 / 7.8 | 0 | ✓ | ✓ | ✓ | ✓ | 0.012 |
| UNSPLIT | 2 | 7.79 | 7.1 / 24.6 | 0 | 0 | 3.4 / 8.9 | 0 | ✓ | ✓ | ✓ | ✗ | 0.008 |

- 열 설명: 검색 오류율은 k6 요청 실패 비율, ③은 dropped ≤ 35, ④는 쓰기 p95 ≤ 8.4 ms. SPLIT, LATER는 검색 요청 대상이 `search-os`, UNSPLIT는 `indexer-os`
- 앞뒤 OpenSearch 통계(`_stats`): 모든 run에서 flush 0회, 색인 문서 약 4,000건과 translog 연산 약 4,000건, merge 4~5회(REFRESH만 1회), refresh 횟수와 시간은 아래 표

| 칸 | refresh 횟수 | refresh 시간 합 ms | merge |
|---|---:|---:|---:|
| W1(검색 0건/s) | 40, 40 | 570, 531 | 4, 5 |
| SPLIT | 40, 40, 40 | 1,042, 868, 853 | 5, 4, 5 |
| REFRESH(5s) | 9, 8 | 242, 207 | 1, 1 |
| TRANSLOG(`async`) | 41, 41 | 639, 676 | 4, 5 |
| LATER | 40, 40 | 797, 772 | 4, 4 |
| UNSPLIT | 40, 40 | 637, 642 | 5, 4 |

### SPLIT 판정 규칙 적용

| 항목 | 결과 | 판정 |
|---|---|---|
| ① 검색 p95 ≤ 100 ms, 3연속(첫 회차 포함) | 292.5, 24.1, 55.1 ms: 1회차 초과 | ✗ |
| ② 검색 오류 0, 쓰기 오류 0 | 3 run 모두 0 | ✓ |
| ③ dropped ≤ 35 | 7, 0, 0 | ✓ |
| ④ 쓰기 p95 ≤ 8.4 ms | 10.7, 8.8, 11.2 ms: 3 run 모두 초과 | ✗ |
| SPLIT 통과 | ①과 ④ 미충족 | **✗** |

- 사전 등록 예측 대조: SPLIT 검색 ①~③ 통과 예측 중 ①이 1회차에서 어긋남(3회 중 1회 초과), 쓰기 ④ 미통과 예측은 일치, W1이 W0보다 높다는 예측은 반대(W1 5.9 ms < W0 7.6 ms), TRANSLOG와 REFRESH 효과 작음 예측은 칸 값과 일치하나 아래 시간 교란 때문에 확정 0건, LATER 예측(SPLIT 1회차보다 낮고 2~3회차와 비슷)은 쓰기에서 불일치(8.6, 7.9 ms로 SPLIT 2회차 8.8 ms와 비슷하나 3회차 11.2 ms보다 낮음), UNSPLIT와 SPLIT 차이 0건 예측은 중앙값 기준 2.3 ms 차이로 어긋남
- 규칙 밖 병기(검색): SPLIT 2~3회차와 이후 모든 run(10 run)이 검색 p95 ≤ 55.1 ms, 첫 회차 292.5 ms 한 번만 초과. 사전 등록 문구는 첫 회차 포함이라 SPLIT는 ✗
- 표본 해석: 검색 p95 > 100 ms 사건 1건/11 run(1회차). 검색 ① 통과 10건/10건의 초과 확률 95% 상한은 약 26%(1 − 0.05^(1/10) = 25.9%)와 양립

### 요인 분리(사전 등록 규칙)

E = SPLIT 쓰기 p95 중앙값 10.7 − W0 중앙값 7.6 = 3.1 ms(W0 대비 1.41배)

| 칸 | 쓰기 p95 ms | 중앙값 | SPLIT 대비 낮음, E 대비 | 원인 후보 규칙 | 결과 |
|---|---|---:|---|---|---|
| REFRESH(5s) | 7.0, 7.4 | 7.2 | 3.5 ms, 113% | ≥ 50% E, 모든 run ≤ SPLIT 최솟값 8.8 | 원인 후보 |
| TRANSLOG(`async`) | 7.8, 7.1 | 7.45 | 3.2 ms, 105% | 같은 규칙 | 원인 후보 |
| LATER(워밍 3쌍) | 8.6, 7.9 | 8.25 | 2.4 ms, 79% | 같은 규칙 | 원인 후보 = **시간 효과와 분리 안 됨** |
| UNSPLIT | 7.8, 8.9 | 8.35 | 2.3 ms, 76% | 8.9 > SPLIT 최솟값 8.8 | 분리 안 됨 |

- 계산 출처: `summarize-split.py`의 출력(`$EVB_OUT/summary.txt`)이고 표의 "SPLIT 대비 낮음"은 SPLIT 중앙값 10.7 ms에서 칸 중앙값을 뺀 값
- 시간 효과 규칙 적용: LATER(설정을 기본으로 되돌리고 워밍 3쌍 더)도 원인 후보 기준을 만족하므로, REFRESH와 TRANSLOG의 낮은 값을 설정 변경 효과로 단독 확정 불가. 세 칸 모두 SPLIT보다 뒤에 실행된 시간 순서 칸
- W1 해석 규칙: W1 중앙값 − W0 중앙값 = −1.7 ms, E의 50% 이상 아님이므로 "상주 프로세스가 만든 상승" 근거 0건. 오히려 W0가 W1보다 높아 W0는 시드 직후라 기준선이 높게 잡혔을 가능성(후보 C 기동 전, 시드 뒤 PostgreSQL 후처리 잔여가 원인인지 확인하는 run 0건)
- UNSPLIT 해석 규칙: UNSPLIT와 SPLIT 중앙값 차이 2.3 ms가 W0 A/A 하한(범위/평균 0.214)보다 커서 "JVM 분리의 효과 0건" 조건 불충족. 그러나 같은 시간 위치의 대조(규칙 밖 판단 아래)는 다른 결론

### 규칙 밖 판단(측정 뒤 계산)

사전 등록 밖의 비교이고 판정 입력이 아님. 같은 데이터에서 계산한 값이며 n=2~3이라 방향 제시에 한정

| 비교 | 값 | 해석 |
|---|---|---|
| 검색이 있는 칸 대 W1(검색 0건/s) | 쓰기 p95 중앙값 W1 5.9 대 REFRESH 7.2, TRANSLOG 7.45, LATER 8.25, UNSPLIT 8.35(W1의 1.22~1.42배), SPLIT 10.7(1.81배) | 검색 100건/s가 쓰기 p95를 W1보다 1.3~2.5 ms(SPLIT은 4.8 ms) 올린 것과 일치, 같은 호스트의 CPU 경합(OpenSearch 2 CPU quota 안의 검색 처리와 cpuset 0-7 공유)과 일치하나 요인 분리 run 0건 |
| JVM 분리 효과: LATER(`search-os`) 대 UNSPLIT(`indexer-os`) | 쓰기 p95 중앙값 8.25 대 8.35 ms, 차이 0.1 ms | 같은 시간 위치의 두 칸에서 검색 JVM을 바꿔도 쓰기 p95 차이 0.1 ms. W0 범위(1.6 ms) 안이라 JVM 분리 효과 0건. 두 칸 모두 n=2이고 UNSPLIT 앞에 부하 워밍업 1회 추가 |
| W1 기준 쓰기 기준 | max(5.9 × 1.10, 6.3) = 6.5 ms | 이 기준을 적용하면 검색이 있는 11 run 전부 초과(최솟값 REFRESH 7.0 ms). W1이 사전 등록 기준(W0)보다 낮아 W0 기준(8.4 ms)이 W1 기준(6.5 ms)보다 느슨한 값 |
| 검색 p95의 1회차와 이후 | SPLIT 1회차 292.5 ms(서버 측 Grafana 패널 p95 최대 약 640 ms), 이후 10 run 19.5~55.1 ms | 부하 워밍업은 검색 요청만 보내므로 색인 경로(Kafka consumer, bulk 요청, refresh로 만든 새 segment)는 SPLIT 1회차에 처음 쓰기 부하와 겹침. 일치하나 확정 run 0건(검색만의 워밍업 윈도 5, 6은 24.4, 24.3 ms로 안정) |

### 워밍업과 JIT 관찰

- 새로 뜬 JVM의 첫 부하 윈도 p95: `search-os` 2,883.1 ms, `indexer-os`(UNSPLIT 전환 시점, 이전에 스캔 중 색인만 사용) 1,844.0 ms. 둘째 윈도는 171.4 ms와 23.7 ms로 내려옴
  - 외부 근거(Quarkus, Azul 블로그): 새 JVM은 인터프리터와 C1, C2 컴파일 단계를 거치고 CPU가 모자라면 컴파일 스레드가 밀림. 이 관찰과 일치하나 `jdk.CompilerQueueUtilization` 같은 컴파일러 큐 기록 0건이라 JIT가 원인이라는 확정 0건
- 다음 시험에 쓸 점: 검색 전용 JVM의 부하 워밍업을 "검색 + 색인(쓰기 부하)" 쌍으로 확장해야 첫 회차의 판정 일치성이 올라감. 이번 창은 사전 등록(`README`의 검색만 윈도) 그대로라 변경 0건

### flamegraph 해석(LATER 1회차)

![exp190-r1261-application-cpu](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1262/b4-flamegraph-application-cpu.png)

- async-profiler CPU(스레드별), 쓰기 API JVM(`application`) PID 1에 36초 부착, 같은 구간 `v-LATER-1`(검색 `search-os` 100건/s + 쓰기 100건/s). 총 804 샘플(HTML의 level 0 폭), 샘플 22개/s(기본 간격 10 ms 가정 시 약 0.22 core, `cpus 0.75` 한도의 약 3분의 1)
- 스레드별 합(HTML의 frame 폭을 파싱한 값, 스크립트는 로컬 임시)
  - `http-nio-8080-exec-*` 10개 스레드 715 샘플(88.9%): 쓰기 요청 경로(스택 맨 아래 `org/apache/tomcat`, `org/springframework`, `com/atlas`)
  - `http-nio-8080-Poller` 27(3.4%), `atlas-catalog-change-relay-1` 14(1.7%), Kafka producer network thread 12(1.5%)
  - HotSpot `VM Thread` 11(1.4%), C1과 C2 컴파일러 스레드 합 4(0.5%)
- 자기 시간 상위 프레임: `libc.so.6` 17.3%, `itable stub` 2.9%, `ConcurrentHashMap.get` 1.7%. 단일 hot spot 0건
- 해석: 이 run(워밍 3쌍 뒤)에서 쓰기 API JVM의 CPU 시간 대부분은 요청 경로이고 컴파일러와 GC 스레드는 합 약 2%. 쓰기 p95의 시간 중 CPU 경로가 JIT 컴파일 경합이라는 근거 0건이며, 쓰기 p95에 남은 요인(1.3~2.5 ms)은 이 프로파일의 CPU 시간 밖(락 대기, fsync, 호스트 CPU 경합 중 `application`이 받은 시간 지연)일 가능성과 일치하나 확인 run 0건
- 한계: 한 run, 한 프로파일, `application` JVM만 대상(OpenSearch와 `search-os` JVM, PostgreSQL 프로파일 0건)
  - 36초 샘플링이 토큰 취득 구간(부하 시작 전 수 초)부터 시작해 쓰기 40초의 마지막 몇 초가 구간 밖일 가능성

### GUI 증거(#1261)

라벨 `v-SPLIT-*`와 칸 전체 구간의 실제 Grafana 렌더(`grafana-image-renderer`, 대시보드 uid `atlas-b-catalog-read-model`). 대시보드 적재(`/api/dashboards/uid` 200)와 렌더러 응답을 시드 전에 확인했고, 범위는 `marks.tsv`의 절대 epoch ms에서 run 시작 15초 전부터 종료 10초 뒤이며 스택을 내리기 전에 캡처

![exp190-r1261-search-p95-split](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1262/b4-search-p95-split.png)

- Grafana 검색 p95 패널(`search-os`, SPLIT 3 run), 범위 00:25:54~00:28:44 KST, 1회차 구간(00:26:10~00:26:50)에 서버 측 p95가 약 640 ms까지 올랐다가 내려오고 3회차 시작(00:28:00)에 약 130 ms 상승, 서버 측 지표는 30초 `rate` 창의 분위수라 k6 p95(292.5, 55.1 ms)와 값이 다름
- sha256 58fe57009dbf467f2ce29b4bfe2dd08178ac2dda35feb87af47421e5fd47d9c3

![exp190-r1261-write-p95-cells](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1262/b4-write-p95-cells.png)

- Grafana 상품 변경 API p95 패널(`application`, 상태 변경과 채널 변경 PUT 두 경로), 범위 00:26:00~00:41:20 KST(SPLIT 시작부터 UNSPLIT 끝까지), 값은 대부분 3~13 ms 사이에서 움직이고 00:28:00 근처에 일시 상승(상태 변경 약 19 ms, 채널 변경 약 52 ms)이 SPLIT 3회차 구간에 위치. 선 사이 끊김은 요청이 없는 run 사이 구간
- sha256 d37d12d8ff6b4e117c05a4ca6d5febb55adcb7d3654ab981cbc3bd33795e08db

- flamegraph(위 절): sha256 eca757cb9f6b748a8f4286f7af8953067fba439a11c9dbbced94b867c5774c3c, 1600x3420
- 게시 0건: 색인 lag p99 패널(패널 3)은 `evidence-check.py`가 플롯 왼쪽 24% 빈 구간으로 거절했고 스택이 내려가 재캡처 0건. pev2는 질문에 맞지 않아 대상 0건(사전 등록)

### 검색 전용 JVM 사전 등록과 달라진 점

| 항목 | 사전 등록 | 실제 | 이유 |
|---|---|---|---|
| 이미지 빌드 시점 | 잠금 안에서 빌드 | 이미지 캐시 적중으로 빌드 0초 | 같은 커밋 이전 빌드가 로컬 이미지로 존재 |
| 창 시간 | 35분 | 29분 19초 | 칸을 전부 실행하고 남은 예비 시간 5분 41초 |
| W0 위치 | 시드 직후 | 시드 직후 | 변경 0건(사전 등록의 알려진 교란, 결과 W1 < W0로 영향 확인) |
| 요인 분리 판정 | 규칙대로 | 규칙대로 + 규칙 밖 비교 3건 | 위 "규칙 밖 판단" 표, 판정 입력 아님 |
| 색인 lag 패널 | 증거 계획에 포함 | 게시 0건 | 위 GUI 증거 |

### 결론(#1261, 연결 규칙: SPLIT 미통과)

- SPLIT 판정 ✗: 검색 1회차 p95 292.5 ms(① 초과)와 쓰기 p95 10.7, 8.8, 11.2 ms(④ 기준 8.4 ms 초과). 오류 0, dropped 7, 0, 0
- JVM 분리 자체의 쓰기 효과: 같은 시간 위치의 LATER(`search-os`) 8.2 ms 대 UNSPLIT(`indexer-os`) 8.3 ms로 0.1 ms(규칙 밖 비교), 사전 등록 규칙은 "조건 불충족"(2.3 ms 차이, 시간 순서 교란)
- 1회차 쓰기 p95 초과의 원인: refresh 5s, translog `async`, 워밍업 시간 세 칸이 모두 SPLIT보다 낮고 서로 분리 안 됨(세 칸 모두 SPLIT 뒤에 실행). 설정 변경 단독 효과 확정 0건
  - 운영 설정 권고 0건: translog `async`는 내구성 완화, refresh 5초는 검색 반영 지연 증가라 근거 없이 채택 불가
- 이번 측정이 남긴 가장 큰 쟁점은 기준선: W0(시드 직후 7.6 ms)가 W1(후보 C 가동 뒤 검색 0건/s, 5.9 ms)보다 높아 W0 기준 10%(8.4 ms)가 느슨. W1 기준(6.5 ms)이면 검색이 있는 전 run(7.0~11.2 ms)이 초과해 "검색 100건/s가 쓰기 p95를 1.3~2.5 ms 올림"과 일치
- ADR-0168 결정 5의 후속 후보 C 재검토 조건 중 쓰기 영향 조건: 충족 0건 유지, 판정 변경 0건(전환 `✗`와 D-222 `✗` 유지). 조건 문구에 기준선(W1)과 시험 설계를 갱신

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| version-gated upsert가 중복·역전 뒤에도 원본과 같은 상태로 수렴 | 주입 12,980건과 중복 500건, 두 저장소 어긋남 0, 통합 테스트 | 상 |
| 이 호스트에서 세 후보 모두 검색 p95 100 ms 초과 | 2차 matrix 7개 run, 오염 run | 하(호스트 포화 변수와 분리 불가) |
| indexer 80초 중지 뒤 B 32초, C 62초 안에 lag 0 | 샘플 4개(간격 30초 이상) | 중 |
| B의 오류는 Hikari pool(20) 포화 | indexer 로그 `HikariPool-1` timeout | 중 |
| C의 관련도는 설정 조정(C1)으로 사용자 품질 기준을 충족하나 SQL과 의미 동치는 아님 | 라벨 코퍼스 nDCG@5 0.7776(A 0.7705), 300,120건 집합 일치 47/64, 같은 질의 64건과 같은 코퍼스에서 C0 10/64 | 중(질의 64건, nDCG 차이의 95% 구간이 0을 포함) |
| 이벤트 로그 replay가 전체 스캔보다 느림(C, C1 설정) | replay 103.5초, 전체 스캔 42.4초, 1회 | 하(실행 1회) |
| 내부 개선 3종(풀 분리, 결과 동일 SQL 축소, streaming replica)은 검색 100건/s에서 p95 2.6 s 이상 | A-P, A-S, A-R 각 3 run 모두 ✗(2,608.6~4,551.0 ms), DB 단 질의 p95 261 ms | 중(합성 카탈로그 300,120건, 후보당 3 run, 한 호스트) |
| replica 증설은 처리율을 늘리나 질의 p95는 못 줄임 | DB 단 p95 261 ms, 서버 한 대당 성공 rps 약 15~35건/s | 하(계산, replica 2대 이상 실행 0건) |
| 후보 C는 검색 p95 100 ms 안이나 쓰기 10% 규칙은 미충족 | C 2~5회차 검색 p95 19.5~60.5 ms, 쓰기 p95 8.6~34.3 ms 대 W0 5.8~6.5 ms | 중(5 run, 요인 분리 0건) |
| 검색 전용 JVM 분리(SPLIT)는 쓰기 p95 기준과 검색 1회차 p95 모두 미통과 | SPLIT 쓰기 p95 10.7, 8.8, 11.2 ms 대 기준 8.4 ms, 검색 1회차 292.5 ms(이후 10 run 19.5~55.1 ms) | 중(한 창, 3 run) |
| JVM 분리 자체의 쓰기 p95 효과는 관측 0.1 ms | LATER(`search-os`) 8.25 대 UNSPLIT(`indexer-os`) 8.35 ms(규칙 밖 비교, 각 n=2) | 하(n=2, 시간 위치 교란) |
| refresh 5초, translog `async`, 워밍업 시간은 서로 분리 안 됨 | REFRESH 7.2, TRANSLOG 7.45, LATER 8.25 ms 모두 SPLIT 10.7 ms보다 낮고 SPLIT보다 뒤에 실행 | 하(n=2, 순서 교란) |
| 검색 100건/s는 쓰기 p95를 검색 0건/s(W1)보다 1.3~2.5 ms 올림 | W1 5.9 ms 대 검색 있는 칸 7.2~8.35 ms(SPLIT 10.7 ms) | 하(규칙 밖 비교, n=2, 호스트 CPU 경합과 일치하나 분리 run 0건) |

## 재현

1. 환경: `source load-tests/event-platform/b-catalog-read-model/env.sh <tag>`(체크아웃은 `$HOME` 아래), `S up <tag> <commit>`
2. 데이터: `product-search-relevance.sql`과 `product-search-scale.sql`을 한 psql 세션(`-v n=300000`)으로 실행, `VACUUM ANALYZE`
3. 색인: `POST indexer-pg:8080/api/internal/read-model/products/reindex`(B, C는 `indexer-os`, 헤더 `X-Atlas-Service-Token`)
   - 측정 당시 경로는 `POST indexer:8100/internal/reindex/scan`
4. hot set: `k6/write.js`(`MODE=seed`), 검색: `catalog-search/mix.js`, 쓰기: `k6/write.js`(`MODE=run`)
5. 장애·정합: `inject.py`(역전, 중복), `consistency.py`, 서비스 중지는 `docker compose stop`
6. 삭제 파일은 없고 원자료는 저장소 밖 임시 디렉터리에 보관
7. 검색 전용 JVM 창(#1261): `EVB_COMMIT=<sha> bash load-tests/event-platform/b-catalog-read-model/window-b4.sh`(35분 창, 안에서 `acquire evb`, 기동, 시드, W0, 후보 C 적재, `search-os`, 칸 7종, 캡처, `stack_down`), 요약은 `summarize-split.py <variants.tsv> <os-stats.tsv>`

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
- 후속 측정(#1257): 관련도 후보 3종과 대조군의 일치율, 라벨 품질, replay 1회 실행(C1 설정 주 기준 ✓, 보조 기준 ✗, H6 ✗), C1 검색 지연 3회 18.9~21.0 ms는 판정 입력 아님
- 공정 대안 비교(#1259): A, A-S, A-P, A-PS, A-R, A-RS 각 3 run, C 5 run, W0 3 run, 통과 후보 0개(내부 개선 3종 ✗, C는 검색 ✓와 쓰기 10% 규칙 ✗)
- 공정 대안의 시험: `:atlas-catalog:test` 49건(Docker 없는 단위 시험), `ModuleBoundaryTest` 11건, `PackageLayoutRulesTest` 17건, `ConfigEnvVarReachabilityTest` 3건 통과. `ProductSearchRelevanceIntegrationTest`(원래 식 대조)는 3회 실행에서 모두 skipped 1(Docker 미감지, 원인 확인 0건)이라 실행 0건이고 S1 결과 동일성은 DB 단 64/64 일치로만 확인
- 공정 대안의 GUI 증거: 게시 3장(검색 p95 A와 A-P, pev2), 쓰기 p95와 후보 C 패널은 게시 0건(위 "GUI 증거"). 실행하지 못한 칸: A-R2, `hot_standby_feedback` run, 검색 전용 JVM 구성
- 측정 한계: 합성 데이터 300,120건(1/33.3), 단일 호스트, 후보별 `cpus: 4`, 2차 창 run은 후보당 2회
- 검색 전용 JVM(#1261): `search-only` 역할 설정(기본 꺼짐)과 시험 3건(`ProductSearchReadModelRoleTest`, 변경 전 실패와 변경 후 통과), 창 1개 실행(칸 7종, 유효 run 11개와 W0 3, W1 2), SPLIT 판정 ✗(검색 1회차 292.5 ms, 쓰기 p95 10.7, 8.8, 11.2 ms 대 기준 8.4 ms), 요인 분리는 시간 효과와 분리 안 됨, JVM 분리 효과 관측 0.1 ms, 판정 변경 0건(ADR-0168 결정 5 조건 문구 갱신, D-222 `✗` 유지)
- 검색 전용 JVM의 시험: `:atlas-application:test`의 `ProductSearchReadModelRoleTest` 3건, `ModuleBoundaryTest` 11건, `PackageLayoutRulesTest` 17건, `ConfigEnvVarReachabilityTest` 3건 통과(Docker 없음), `checkstyleMain`과 `checkstyleTest` 통과
- 검색 전용 JVM의 GUI 증거: 게시 3장(검색 p95 SPLIT, 쓰기 API p95 전 칸, `application` CPU flamegraph), 색인 lag p99 패널은 게시 0건
