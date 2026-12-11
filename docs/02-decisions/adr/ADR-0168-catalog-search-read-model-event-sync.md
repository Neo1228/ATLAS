# ADR-0168: 상품 검색 read model의 이벤트 동기화 구현과 저장소 후보 판정

- 상태: 채택(구현은 옵트인 코드로 유지, 검색 저장소 도입은 `✗`, 현행 PostgreSQL 검색 유지는 `✓ 결정(가정)`)
- 날짜: 2026-12-11
- 관련: [#1251](https://github.com/Neo1228/ATLAS/issues/1251), 상위 [#1249](https://github.com/Neo1228/ATLAS/issues/1249)
- 관련 결정: [ADR-0109](ADR-0109-shopping-assistant-and-ctype-independent-search.md), [ADR-0067](ADR-0067-event-log-kafka-relay.md), [ADR-0143](ADR-0143-kafka-ha-and-buffer.md), [ADR-0163](ADR-0163-service-split-scoring-and-saga-pattern.md)
- 관련 실험: [EXP-190](../../03-experiments/EXP-190-catalog-search-read-model.md)

## 문제

- 상품 검색은 쓰기 DB의 `product` 테이블 조회(ADR-0109, EXP-126). 읽기와 쓰기가 같은 PostgreSQL, 같은 Hikari pool, 같은 JVM을 사용
- 검색 전용 저장소로 분리하면 쓰기 경로 지연이 줄고 색인 lag(결과적 일관성)가 허용 범위 안인지 측정 이력 0건
- ADR-0163은 catalog search를 점수 1(C1 데이터 소유권 분리 불성립, cross FK 12)로 채점해 서비스 분리를 기각. 이 ADR의 후보 B는 서비스 분리가 아니라 이벤트로 채우는 읽기 전용 투영

## 결정

1. **상품 변경 이벤트 구현을 옵트인 코드로 유지**
   - `product.version`(V43, JPA `@Version`)과 outbox `product_change_event`(V43)를 상품 생성·상태·채널 변경 트랜잭션에서 기록
   - relay(`ProductChangeEventWorker`)는 `atlas.catalog.change-event-relay.enabled=true`일 때만 동작(기본 꺼짐, ADR-0067과 같은 방식). key는 productId, acks=all, idempotence=true
   - 같은 상품의 밀린 outbox 행은 한 이벤트(최신 상태, 최신 version)로 합쳐 전송. 전송이 실패하면 표시를 롤백해 다시 전송(at-least-once)
   - 이유: EXP-190에서 중복 500건과 순서 역전 12,980건 주입 뒤 B와 C 모두 원본과 어긋남 0. 이벤트 계약과 version-gated upsert는 저장소 결정과 무관하게 재사용 가능
2. **별도 모듈 `atlas-catalog-search`(indexer + 후보 B, C 구현) 유지**
   - 이유: 별도 JVM과 별도 PostgreSQL(read model)이라 atlas-inventory-location 선례처럼 모듈과 `config/module-table-ownership.txt`의 `search` scope를 분리. catalog 모듈에 코드 의존 0건, Kafka 이벤트와 HTTP로만 연결
   - 새 table `product_search`는 이 모듈 migration `V1`, `product_change_event`는 application `V43`, 두 table 모두 manifest에 반영
3. **검색 저장소 도입 `✗`**: B(별도 PostgreSQL 투영), C(OpenSearch 단일 노드) 모두 기각
   - 근거: 사전 등록 H2(검색 p95 100 ms 이하)를 충족한 후보 0개(가장 좋은 값 C 50건/s p95 1,763.6 ms, 모든 run 호스트 load1 12.78~44.51의 오염 run)
   - 비용: B는 PostgreSQL 1 + indexer JVM 1 추가, 인덱스 포함 349 MB 이중 저장, 같은 n-gram SQL이라 A와 같은 질의 비용. C는 OpenSearch 1(메모리 1.5 GiB, 힙 1 GiB) + indexer JVM 1 추가, 관련도 규칙이 PostgreSQL 함수와 따로 존재
4. **현행 PostgreSQL 검색 유지 `✓ 결정(가정)`**: A가 우월하다는 근거가 아니라 대안이 H2를 충족하지 못한 결과. 가정: 현재 검색 peak 500건/s 미만
   - 재검토 조건(하나라도 해당): ① 부하가 없는 창(load1 8 이하)에서 같은 300,120건에 A의 검색 p95가 50건/s에서 100 ms 초과 ② 운영 검색 peak가 100건/s 초과 ③ 검색 동시 부하 중 쓰기 API p95가 검색 0건/s 대비 1.5배 초과하며 B 또는 C가 같은 조건에서 쓰기 p95 악화 없이 검색 p95 100 ms 이하 ④ 상품 수가 300만 건 초과
   - 재검토 시 1순위는 C(오류율 0, 50건/s p50 106.9 ms). 이 때 라벨 질의 64건의 상위 5건 일치율을 먼저 측정

## 대안 비교

| 대안 | 메모리·디스크(300,120건, 측정) | 운영 구성 요소 | 판정 |
|---|---|---|---|
| A 현행 PostgreSQL | `product` 530 MB, postgres 609 MiB | 추가 0 | ✓ 유지(가정) |
| B 별도 PostgreSQL 투영 | 349 MB(GIN 54 MB), PostgreSQL 479 MiB + JVM 329 MiB | PostgreSQL 1, JVM 1 | ✗ |
| C OpenSearch 단일 노드 | 인덱스 56.5 MB, OpenSearch 1.46~1.52 GiB + JVM 330 MiB | OpenSearch 1, JVM 1 | ✗ |
| PostgreSQL read replica | 측정 0건. WAL 복제로 `product` 전체와 GIN을 같은 크기로 복제 | replica 1 | 제외(검색 질의 비용이 A와 같음, 재검토: B가 `✓`로 바뀔 때) |

- 가용성 구성(OpenSearch 3 노드, 복제 1)의 자원은 단일 노드 값의 3배 이상 예상(계산, 실행 0건)

## 근거 수치

| 항목 | 값 | 출처 |
|---|---|---|
| 중복 500건 | B, C 반영 0, 무시 +500, 어긋남 0 | EXP-190 정합 표 |
| 순서 역전 + 중복 12,980건 | 303,120행 어긋남 0, lag 0까지 B 3.2초, C 9.8초 | 같은 문서 |
| indexer 80.4초 중지 | lag 0까지 B 약 32초, C 약 62초, 어긋남 0 | 같은 문서 |
| 원본 전체 스캔 재색인 | B 459.7초(653건/s), C 218.6초 이내(300,120건) | 같은 문서 |
| 검색 p95 | 최소 1,763.6 ms(C, 50건/s), 500건/s는 세 후보 모두 포화 | 같은 문서 |

## 결과와 충돌하는 결정

- ADR-0163 K3(catalog search 점수 1, 분리 기각): 유지. 이 ADR은 서비스 분리가 아닌 읽기 투영이며 도입도 `✗`
- ADR-0143(Kafka HA, 72시간 버퍼): 이 변경 이벤트 topic도 같은 구성(partition 12, RF 3, `min.insync.replicas` 2) 사용. replay(72시간 안)와 전체 스캔 소요 비교는 범위 밖 결정(EXP-190 `범위 밖 결정` 표)
- ADR-0109: 검색 SQL과 관련도 규칙 변경 0건

## 범위 밖 결정

- broker 1대 중지, burst 3배, 이벤트 로그 replay, C의 관련도 일치율: 실행 0건 또는 폐기. 이유와 재검토 조건은 EXP-190 `범위 밖 결정` 표
- 운영 SLO 주장: 0건(이슈 #1251 범위 밖)

## 검증 상태

- ✓ 구현과 통합 테스트: outbox 3건, version-gated upsert 2건, Kafka 소비 1건, n-gram 함수 계약 1건, `CatalogIntegrationTest` 회귀 통과
- ✓ 정합: 중복·역전 주입 뒤 두 저장소 어긋남 0
- ✗ 검색 p95: 세 후보 모두 100 ms 초과, 호스트 포화(load1 12.78~44.51) 하의 오염 run이라 상대 경향과 건수만 근거
- 범위 밖 결정: broker 중지, burst, replay, 관련도 일치율
