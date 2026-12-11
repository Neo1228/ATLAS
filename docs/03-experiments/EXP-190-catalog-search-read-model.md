# EXP-190: 상품 검색 read model 이벤트 동기화와 저장소 후보 3종 비교

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — 추가할 행은 최종 보고에 기재(부모가 일괄 갱신)

- 상태: 사전 등록 단계(측정 전 커밋), 결과와 판정은 아래 절에 추가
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
- 구현 완료 항목: 상품 변경 outbox(V43), relay, indexer 모듈(`atlas-catalog-search`), 검색 저장소 후보 2종의 Repository 코드와 통합 테스트(version-gated upsert, Kafka 소비 중복·역전 수렴)
- 구현 중 발견한 결함 1건: 신규 `product.version` 열 추가 뒤 `ProductRepository`의 native 쿼리 열 목록 누락으로 `CatalogIntegrationTest` 7건 실패. 열 목록에 `version` 추가로 수정(커밋 `c7d915b4`)
- 호스트: Colima VM 12.6 GiB 메모리, 10 vCPU(다른 에이전트와 공유, 측정 잠금으로 직렬화)

## 트래픽 가정

#1249 공통 가정과 #1251 가정을 그대로 쓴다. 모든 행은 `✓ 결정(가정)`이다.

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
| B | 별도 PostgreSQL 투영 | indexer JVM(`atlas-catalog-search`, 힙 512 MiB)이 Kafka를 읽어 별도 PostgreSQL `product_search`를 갱신·검색. 쿼리는 `searchPublic`을 투영 table에 옮긴 것이고 n-gram 함수는 V14 사본 | 별도 PostgreSQL 18.6 |
| C | OpenSearch 2.19.1 한 노드 | 별도 indexer JVM이 같은 topic을 다른 consumer group으로 읽어 OpenSearch에 색인·검색. 힙 1 GiB, 샤드 1, 복제 0. version-gated upsert는 외부 version(`version_type=external`) | OpenSearch |

- PostgreSQL read replica: 후보에서 제외, 별도 PostgreSQL 투영(B)이 대체
  - 이유: replica는 쓰기 DB의 WAL을 그대로 복제해 `product` 전체와 GIN을 같은 크기로 하나 더 두는 방식. 검색 질의 비용(CPU, GIN 읽기)은 A와 동일하고 읽기가 쓰기 DB 밖으로 나가는 효과만 추가. 이 실험의 질문(이벤트로 동기화하는 read model)에 직접 답하는 후보는 B
  - 재검토 조건: B 판정이 `✗`이고 A의 쓰기 영향 H1이 성립하면 replica를 추가 후보로 측정
- C의 순위: PostgreSQL n-gram 점수와 불일치(한글 형태소 plugin 없이 ngram tokenizer 2~3 글자, `minimum_should_match` 40%). 라벨 질의 64건의 상위 5건 일치율을 별도 측정

## 가설과 판정 규칙

실행 전에 쓴 절. 측정 뒤 지표나 판정 기준 변경 금지. 변경이 필요하면 "사전 등록과 달라진 점"에 이유와 함께 기록한다.

| 가설 | 반증 기준(하나라도 해당하면 기각) |
|---|---|
| H1. 검색 읽기가 쓰기 경로를 압박(쓰기 API 지연 증가) | 쓰기 50건/s 동시 부하에서 A의 상품 변경 API p95가 검색 0건/s일 때의 1.5배 이하(2회 run 모두) |
| H2. 후보의 검색 p95가 100 ms 이하(500건/s) | 2회 run 중 하나라도 p95 > 100 ms 이거나 오류율 > 0.1% 이거나 dropped iterations > 1% |
| H3. 색인 lag p99가 5초 이하(쓰기 50건/s, 검색 500건/s 동시) | B 또는 C가 lag p99 > 5 s. lag은 outbox 행의 `occurred_at`부터 저장소 upsert 반환까지 |
| H4. 중복과 순서 역전 뒤 최종 상태가 원본과 일치 | 주입 후 원본 대비 어긋난 상품 1건 이상(B, C 각각, version·status·onlineAvailable 비교) |
| H5. 장애 뒤 회복 | indexer 60초 중지, broker 1대 60초 중지, burst 3배 60초 각각에서 재개·복구 뒤 consumer group lag 0까지 120초 초과, 또는 어긋난 상품 1건 이상 |
| H6. 이벤트 로그 replay가 원본 전체 스캔보다 빠름 | replay(72시간 안, topic에 30만 건) 소요 ≥ 전체 스캔(`POST /internal/reindex/scan`) 소요(B, C 각각) |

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
- 지표: 앱·indexer Micrometer(`http_server_requests`, `catalog_search_index_lag_seconds`, `atlas_catalog_change_relay_unpublished`), kafka-exporter(consumer group lag), cadvisor(컨테이너 CPU·메모리)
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

## 검증 상태

- 구현·테스트: 통합 테스트 8건(outbox 3, 저장소 version-gated upsert 2, Kafka 소비 1, n-gram 함수 계약 1, 기존 `CatalogIntegrationTest` 10건 회귀)이 로컬 통과
- 사전 등록 이후: 아래 결과 절 추가, H1~H6 판정은 결과 절의 표만 근거
