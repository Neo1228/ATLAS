# ADR-0168: 상품 검색 read model 동기화와 저장소 판정

- 상태: 채택(구현은 옵트인 코드로 유지, 운영 전환 `✗`, 현행 PostgreSQL 검색 유지 `✗`, 후속 후보 C `✓ 결정(가정)`, #1257 관련도 조건 충족과 replay H6 ✗ 반영, #1259 공정 대안 비교 반영: 판정 변경 0건, 재검토 조건 추가)
- 날짜: 2026-12-11
- 관련: [#1251](https://github.com/Neo1228/ATLAS/issues/1251), 상위 [#1249](https://github.com/Neo1228/ATLAS/issues/1249)
- 관련 결정: [ADR-0109](ADR-0109-shopping-assistant-and-ctype-independent-search.md), [ADR-0067](ADR-0067-event-log-kafka-relay.md), [ADR-0143](ADR-0143-kafka-ha-and-buffer.md), [ADR-0163](ADR-0163-service-split-scoring-and-saga-pattern.md)
- 관련 실험: [EXP-190](../../03-experiments/EXP-190-catalog-search-read-model.md)(#1259 공정 대안 비교 포함)

## 문제

- 상품 검색은 쓰기 DB의 `product` 테이블 조회(ADR-0109, EXP-126). 읽기와 쓰기가 같은 PostgreSQL, 같은 Hikari pool, 같은 JVM을 사용
- 검색 전용 저장소로 분리하면 쓰기 경로 지연이 줄고 색인 lag(결과적 일관성)가 허용 범위 안인지 측정 이력 0건
- ADR-0163은 catalog search를 점수 1(C1 데이터 소유권 분리 불성립, cross FK 12)로 채점해 서비스 분리를 기각. 이 ADR의 후보 B는 서비스 분리가 아니라 이벤트로 채우는 읽기 전용 투영

## 결정

1. **상품 변경 이벤트 구현을 옵트인 코드로 유지**
   - `product.version`(V43, JPA `@Version`)과 outbox `product_change_event`(V43)를 상품 생성, 상태 변경, 채널 변경 트랜잭션에서 기록
   - relay(`ProductChangeEventScheduler`)는 `atlas.catalog.change-event-relay.enabled=true`일 때만 동작(기본 꺼짐, ADR-0067과 같은 방식). key는 productId, acks=all, idempotence=true
   - 같은 상품의 밀린 outbox 행은 한 이벤트(최신 상태, 최신 version)로 합쳐 전송. 전송이 실패하면 표시를 롤백해 다시 전송(at-least-once)
   - 이유: EXP-190에서 중복 500건과 순서 역전 12,980건 주입 뒤 B와 C 모두 원본과 어긋남 0. 이벤트 계약과 version-gated upsert는 저장소 결정과 별개로 재사용
2. **별도 Gradle 모듈 없이 `atlas-catalog` 안에 두고, 별도 JVM·DB는 역할 설정으로 유지**
   - 이유: 결정 3이 운영 전환 기각이라 별도 모듈로 둘 소유권 근거 약화. 별도 JVM과 별도 PostgreSQL(read model)은 같은 `atlas-application` 이미지를 역할 설정으로 띄워 유지
   - 역할 설정: `atlas.catalog.search-read-model.enabled=true`(검색 API `/api/read-model/products/search`, 재색인 트리거, Kafka consumer만 켬, 기본 `false`), `atlas.scheduling.enabled=false`, 저장소 후보는 `store`(`postgres` | `opensearch`)
   - 검색 전용 역할(#1261): `atlas.catalog.search-read-model.search-only=true`(기본 `false`)이면 Kafka consumer와 재색인 트리거의 토큰 검사기를 만들지 않고 검색 API만 수신. 색인은 `search-only=false`인 다른 JVM이 맡고 둘이 같은 저장소를 가리킴, 결정 5의 쓰기 영향 시험용이며 운영 구성 결정 아님
   - 저장소 후보 두 가지는 `ProductSearchRepository` 인터페이스 아래 `PostgresProductSearchRepository`, `OpenSearchProductSearchRepository`. 별도 PostgreSQL은 `ProductSearchReadModelConfiguration`이 DataSource를 bean으로 만들지 않고 직접 들고 있어 앱 DB 자동구성을 유지하고, 별도 Flyway 이력 위치 `db/catalog-search`(V1)
   - 재색인 전체 스캔은 앱 DB의 `product`를 `ProductChangeEventRepository.scanProducts`로 읽는 방식(별도 원본 접속 설정 없음)
   - 계층 배치: 서비스는 `ProductSearchService`(검색, 반영, 재색인), HTTP는 `ProductSearchReadModelController`, Kafka consumer는 `ProductChangeEventConsumer`(application)
   - table `product_search`는 `atlas-catalog`의 `db/catalog-search/V1`, `product_change_event`는 application `V43`, 두 table 모두 manifest에 반영(`search` scope의 소유 모듈은 `catalog`)
3. **검색 저장소 운영 전환 `✗`**: B(별도 PostgreSQL 투영), C(OpenSearch 단일 노드) 모두 현 시점 기각
   - 근거: 사전 등록 H2(검색 p95 100 ms 이하, 2회 모두)를 충족한 후보 0개, 외부 부하 없는 2차 창에서 최선은 C 100건/s 2회차 149.3 ms(1회차 873.3 ms)
   - B는 A와 같은 SQL이라 같은 CPU 병목(pev2: `Bitmap Heap Scan` 318.5 ms/390 ms), 검색 p95 3,320.6~4,719.0 ms
4. **현행 PostgreSQL 검색(A) 유지 `✗`**(2026-12-11 1차 창의 `✓ 결정(가정)` 철회): 2차 창에서 50건/s 검색 p95 4,718.5~4,944.3 ms, 쓰기 API p95 4,520.3~4,649.9 ms(검색 0건/s일 때 25.5 ms). 재검토 조건 ①(A의 50건/s p95 100 ms 초과)이 충족되어 발동
   - #1259 공정 대안 비교로 유지 확인: 같은 데이터, 검색 100건/s와 쓰기 100건/s 동시에서 connection pool 분리(A-P) p95 2,700.9~2,927.1 ms, 결과 동일 SQL 축소(A-S) 4,388.1~4,551.0 ms, streaming replica(A-R) 2,608.6~2,845.1 ms, 3종 모두 기준 100 ms의 26배 이상
5. **후속 후보 C `✓ 결정(가정)`**: 오류율 0, 2회차 p50 18 ms, 쓰기 p95 39.5~56.9 ms(검색 동시), consumer group lag 약 100건(2초분). 운영 전환까지의 재검토 조건(전부 충족 시 전환 판정):
   - 외부 부하 없는 창에서 C의 검색 p95가 100건/s로 연속 3회 100 ms 이하(2차 창 최선 149.3 ms, #1255 재측정 3회 2,835.0, 359.7, 199.8 ms로 미충족이었으나, 교정 환경 재실행 B-1에서 18.8, 15.9, 14.8 ms, 오류 0, dropped 0으로 **충족**. 3회 통과는 초과 확률 95% 상한 63.2%와 양립)
   - 라벨 질의 64건의 상위 5건이 A와 일치하는 비율을 측정하고 차이를 기록: **충족**(#1257). #1255에서 B 64/64, C 집합 일치 1/64, overlap@5 0.275였고(재현 시 같은 설정에서 10/64, 0.4531), 원인은 분석기 단독이 아니라 점수와 동점 규칙, 후보 조건(필드별 `minimum_should_match`)의 의미 차이가 주(主) 원인
     - 기준은 동치가 아니라 사용자 품질을 주(主)로 결정(외부 근거 EXP-190 M1~M3: 서로 다른 엔진의 동일 순위는 비현실적 목표이며 기준은 판정 목록 대비 품질); 후보 C1(플러그인 없는 분석기 설정: 한글 2-gram, 영숫자 3-gram, 어절 패딩, `boolean` 유사도, 합친 필드에 `-60%`, 동점은 이름 토큰 수와 `_id`, 질의 쪽 조사·요청 동사 제거)이 라벨 코퍼스 nDCG@5 0.7776(A 0.7705), 한국어 recall@5 0.9254, `ko-particle` recall@5 0.9083으로 주 기준을 충족하고 `OpenSearchProductSearchRepository`가 이 설정을 사용(인덱스 `_meta.analysis_profile` `grams-v2`가 다르면 기동 거절, 옛 인덱스는 삭제 후 재색인)
     - **분석기·점수 비동치 한계(확정)**: 300,120건에서 상위 5건 집합 일치 47/64, overlap@5 0.8906으로 보조 기준(집합 ≥ 0.9)은 미충족. 남은 17개 질의의 원인은 5위 경계 동점 처리의 근사 오차로 추정(검증 0건); nori+ngram 후보(C2)는 라벨 품질 기준을 충족하나 일치율이 7/64라 선택하지 않았고, nori plugin이 공식 이미지에 없어 파생 이미지를 빌드해야 하는 운영 비용
     - 갱신 규칙: 검색 SQL(A)의 점수 규칙이 바뀌면 V14 함수, 이 분석기 설정, `ProductSearchGramContractTest`, EXP-190의 관련도 측정을 동시에 갱신(규칙이 SQL과 분석기 설정 두 곳에 존재하는 중복 SSOT의 알려진 비용)
   - 색인 lag p99 5초 이하를 히스토그램으로 확인(2차 창은 consumer group lag로 환산)
   - 쓰기 영향(#1259 추가, #1261 갱신): 검색 100건/s와 쓰기 100건/s 동시에서 쓰기 p95가 검색 0건/s 기준선 대비 +10% 이내
     - 현재 **미충족**: #1259 C 쓰기 p95 8.6~34.3 ms(2~5회차) 대 W0 5.8~6.5 ms(기준 6.7 ms). #1261 검색 전용 JVM 구성(SPLIT 3 run)도 쓰기 p95 10.7, 8.8, 11.2 ms 대 기준 8.4 ms(W0 7.6 ms)와 검색 1회차 p95 292.5 ms로 미통과
     - 요인 분리(#1261, 칸당 n=2): refresh 5초 7.2 ms, translog `async` 7.45 ms, 워밍업 3쌍 뒤 기본 설정 8.25 ms가 모두 SPLIT 10.7 ms보다 낮아 서로 분리 안 됨(세 칸 모두 SPLIT 뒤에 실행한 시간 순서 교란), JVM 분리 자체의 효과는 같은 시간 위치 대조에서 0.1 ms(8.25 대 8.35 ms)
     - 기준선 결함(#1261): W0(시드 직후 7.6 ms)가 후보 C 가동 뒤 검색 0건/s(W1) 5.9 ms보다 높아 기준이 느슨, W1 기준(6.5 ms)이면 검색 있는 11 run(7.0~11.2 ms) 전부 초과, 검색 100건/s가 쓰기 p95를 1.3~2.5 ms 올림(규칙 밖 비교, 호스트 CPU 경합과 일치하나 분리 run 0건)
     - 갱신한 조건: 기준선을 후보 C 가동 상태의 검색 0건/s run(W1 정의)으로 재고, 검색 전용 JVM의 부하 워밍업에 쓰기 부하를 포함해 SPLIT 연속 3 run이 쓰기 p95 기준 안이고 검색 p95 100 ms 이하(첫 회차 포함)일 때 충족. 설정 변경(refresh, translog)은 운영 권고 아님
   - 이벤트 로그 replay(72시간 안) 소요를 전체 스캔과 비교: **H6 ✗**(#1257, C1 설정, 1회): replay 103.5초(JVM 기동 38.2초 포함, 뺀 값 약 65.4초)가 전체 스캔 42.4초보다 느림, OOMKilled 0건(indexer 960m, OpenSearch 3 GiB), 정합 어긋남 0. 이전 시도는 유효 run 0건(#1255 replay run은 load1 기준 미달과 OpenSearch OOMKilled로 폐기, 보충 창도 호스트 load1 10.99, 14.90으로 중단, 3회차 참고 run은 indexer 컨테이너 OOMKilled로 B 245,500행, C 240,500행에서 정지)
   - 가용성 구성(노드 3, 복제 1)의 메모리·디스크 배수 측정
6. **병행 대안 비교 완료(#1259, ✗)**: 단계 1(n-gram을 모두 가진 14,246행의 점수 계산) 축소, connection pool 분리, streaming replica를 C와 같은 부하(검색 100건/s, 쓰기 100건/s 동시)에서 비교
   - SQL 축소: 결과 동일 변형(A-S) DB 단 속도비 1.04배, 검색 p95 4,388.1~4,551.0 ms. 후보 행 1,000행 절단 근사는 속도비 2.39배이나 상위 5건 일치 38/64라 기각
   - connection pool 분리(A-P): 쓰기 오류 545~555건에서 0건, 쓰기 p95 4.1~4.4 s에서 2.1~2.2 s, 검색 p95 2,700.9~2,927.1 ms, 검색 서버(2 vCPU) CPU 포화(throttle 0.48~0.60)
   - streaming replica(A-R): 검색 p95 2,608.6~2,845.1 ms, `replay_lag` p99 14.5~28.3 s(기준 5 s 초과), 검색 성공 처리율 19.1~35.3건/s
   - 결론: 내부 개선 3종으로는 검색 100건/s 불가, 서버 증설은 처리율만 늘리고 질의 p95(DB 단 261 ms)는 불변

## 대안 비교

| 대안 | 메모리·디스크(300,120건, 측정) | 운영 구성 요소 | 판정 |
|---|---|---|---|
| A 현행 PostgreSQL | `product` 530 MB, postgres 609~664 MiB | 추가 0 | ✗(검색 p95 4.4~5.0 s, 쓰기 p95 4.3~4.7 s) |
| B 별도 PostgreSQL 투영 | 349 MB(GIN 54 MB), PostgreSQL 479~586 MiB + JVM 329~431 MiB | PostgreSQL 1, JVM 1 | ✗ |
| C OpenSearch 단일 노드 | 인덱스 56.5 MB, OpenSearch 1.46~1.59 GiB + JVM 330~411 MiB | OpenSearch 1, JVM 1 | 운영 전환 ✗, 후속 후보 ✓ 결정(가정) |
| PostgreSQL read replica(A-R, #1259 측정) | replica 컨테이너 2 vCPU, 2 GiB, `shared_buffers=512MB`, WAL 복제로 `product`와 GIN 전체 복제 | replica 1 | ✗(검색 p95 2,608.6~2,845.1 ms, `replay_lag` p99 14.5~28.3 s) |
| A + connection pool 분리(A-P, #1259 측정) | 추가 메모리 0, 풀 5개 | 설정 1 | ✗(검색 p95 2,700.9~2,927.1 ms, 쓰기 p95 2,090.4~2,204.5 ms) |
| A + SQL 단계 1 축소(A-S, #1259 측정) | 추가 0 | 설정 1 | ✗(검색 p95 4,388.1~4,551.0 ms, 결과 동일) |

- 가용성 구성(OpenSearch 3 노드, 복제 1)의 자원은 단일 노드 값의 3배 이상 예상(계산, 실행 0건)

## 근거 수치

| 항목 | 값 | 출처 |
|---|---|---|
| 중복 500건 | B, C 반영 0, 무시 +500, 어긋남 0 | EXP-190 정합 표 |
| 순서 역전 + 중복 12,980건 | 303,120행 어긋남 0, lag 0까지 B 3.2초, C 9.8초 | 같은 문서 |
| indexer 80.4초 중지 | lag 0까지 B 약 32초, C 약 62초, 어긋남 0 | 같은 문서 |
| 원본 전체 스캔 재색인 | B 459.7초(653건/s), C 218.6초 이내(300,120건) | 같은 문서 |
| 검색 p95(2차 창) | A 4,437.3~5,001.2 ms, B 3,320.6~4,719.0 ms, C 149.3~873.3 ms(100건/s), 500건/s는 1차 창에서 세 후보 모두 포화 | 같은 문서 |
| 쓰기 API p95 | 검색 0건/s 25.5 ms, 검색 50~100건/s 동시 A 4,323.9~4,712.1 ms, B 2회차 89.0~152.0 ms, C 2회차 39.5~56.9 ms | 같은 문서 |
| 공정 대안(#1259, 검색 100건/s와 쓰기 100건/s 동시) | A 3,978.4~4,406.3 ms, A-S 4,388.1~4,551.0 ms, A-P 2,700.9~2,927.1 ms, A-R 2,608.6~2,845.1 ms, C 19.5~60.5 ms(2~5회차, 1회차 853.7 ms). 쓰기 p95 W0 5.8~6.5 ms 대 A 4,063.6~4,383.9 ms, A-P 2,090.4~2,204.5 ms, C 8.6~34.3 ms | EXP-190 "공정 대안 재검토 결과(#1259 B)" |
| 검색 전용 JVM(#1261, 검색 100건/s와 쓰기 100건/s 동시) | SPLIT 쓰기 p95 10.7, 8.8, 11.2 ms(W0 7.6 ms, W1 5.9 ms), 검색 p95 292.5, 24.1, 55.1 ms, 이후 칸 쓰기 7.0~8.9 ms, 검색 19.5~25.8 ms | EXP-190 "검색 전용 JVM 결과(#1261 B)" |
| broker 1대 55.6초 중지 | 쓰기 오류 0/5,000, lag 0까지 B 1.8초, C 1.6초, 어긋남 0 | 같은 문서 |

## 결과와 충돌하는 결정

- ADR-0163 K3(catalog search 점수 1, 분리 기각): 유지. 이 ADR은 서비스 분리가 아닌 읽기 투영이며 운영 전환은 `✗`, C 전환 판정 때 K3 재채점 필요(`m1.1` cross FK 12는 이벤트 투영이라 불변)
- ADR-0143(Kafka HA, 72시간 버퍼): 이 변경 이벤트 topic도 같은 구성(partition 12, RF 3, `min.insync.replicas` 2) 사용. replay(72시간 안)와 전체 스캔 소요 비교는 범위 밖 결정(EXP-190 `범위 밖 결정` 표)
- ADR-0109: 검색 SQL과 관련도 규칙 변경 0건

## 범위 밖 결정

- burst 3배의 A, 이벤트 로그 replay: 실행 0건(B와 C의 burst 3배는 #1255에서 H2 ✗, H5 ✓, 어긋남 0). 이유와 재검토 조건은 EXP-190 `범위 밖 결정` 표
- 운영 SLO 주장: 0건(이슈 #1251 범위 밖)

## 검증 상태

- ✓ 구현과 통합 테스트: outbox 3건, version-gated upsert 2건, Kafka 소비 1건, n-gram 함수 계약 1건, `CatalogIntegrationTest` 회귀 통과
- ✓ 정합: 중복·역전 주입과 broker 1대 중지 뒤 두 저장소 어긋남 0
- ✓ H1: 검색 동시 부하에서 A의 쓰기 p95 4.3~4.7 s(검색 0건/s 25.5 ms)
- ✗ 검색 p95: 세 후보 모두 100 ms 초과(최선 C 149.3 ms), 2차 창 run 시작 load1 12.30~26.60(자체 스택 부하, 외부 간섭 없음)
- 재실행(#1255, 교정 환경): C 100건/s p95 연속 3회 충족(18.8, 15.9, 14.8 ms), 결정 5의 첫 재검토 조건 충족, 나머지 조건 유지; burst 3배 C, B, A 각 1회 모두 H2 ✗(p95 5,623.4, 13,732.0, 14,282.9 ms), B와 C의 H5 ✓(lag 0까지 2.9초, 3.2초, 어긋남 0). 운영 전환 `✗`와 결정 4(A 유지 `✗`)는 유지
- 재실행 2차(#1255, Kafka broker CFS quota 제거): C 100건/s p95 연속 3회 재충족(18.3, 25.0, 15.2 ms, 오류 0), burst 3배 C는 p95 3,872.1 ms로 H2 ✗ 유지(1차 5,623.4 ms), lag 0까지 1.2초, 어긋남 0; 색인 lag p99의 30초는 히스토그램 최상위 버킷 한계였고, 2차 C는 p99 0.44 s(30초 초과 0건); B, A는 재실행 0건; 판정 변경 0건
- 이전 재측정(#1255): C 100건/s p95 연속 3회 미충족, burst 3배 B와 C 검색 p95 11,088.4 ms와 55,658.9 ms(처리율 110.9건/s, 14.7건/s), 회복과 정합 통과
- replay 재측정 조건에 indexer 컨테이너 메모리 상한 상향 추가(상한 640 MiB에서 OOMKilled 재현)
- 후속(#1257): 관련도 조건 충족(C1 설정, 라벨 nDCG@5 0.7776, 한국어 recall@5 0.9254, 집합 일치 47/64는 보조 기준 미충족으로 비동치 한계 확정), replay H6 ✗(103.5초 대 전체 스캔 42.4초, 1회), C1 검색 100건/s p95 18.9~21.0 ms(쓰기 동시 부하 없음, 판정 입력 아님), 운영 전환 `✗` 유지
- 재실행(#1259): 공정 대안 비교(A-S, A-P, A-PS, A-R, A-RS, C) 통과 후보 0개, 내부 개선 3종 ✗(검색 p95 2.6 s 이상), C는 검색 ✓(2~5회차)이나 쓰기 10% 규칙 ✗(1.4~5.6배)라 결정 5에 쓰기 영향 조건 추가, 판정 변경 0건
- 재실행(#1261): 검색 전용 JVM(`search-only` 역할, 기본 꺼짐) 창 1개, SPLIT 3 run ✗(검색 1회차 292.5 ms, 쓰기 p95 10.7, 8.8, 11.2 ms 대 기준 8.4 ms, 오류 0), 요인 분리 refresh, translog, 워밍업 시간은 서로 분리 안 됨, JVM 분리 효과 관측 0.1 ms, 판정 변경 0건(전환 `✗` 유지)
- 범위 밖 결정: burst 3배의 A, replay(재검토 조건은 결정 5)
