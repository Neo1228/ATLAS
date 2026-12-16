# #1335 할인 시작·종료 시 검색 가격과 가격대 결과의 오차 제한

- 상태: ✓ B 후보 구현, 기본값 변경 0건
- 추적: [이슈 #1335](https://github.com/Neo1228/ATLAS/issues/1335) · Refs #1335
- 기준: `main@5d9d63ac27686c341274003c651ff2b2214ff9a0`
- 경계 재현: `Atlas-catalog/src/test/java/com/atlas/catalog/service/impl/ProductSearchCacheTest.java`의 할인 전 빈 결과와 시작 시점의 SKU 진입

사실 표의 행 번호는 기준 SHA를 가리킨다. 구현 범위는 §7.1, 검증 결과는 §7.2에 기록했다. 고정 설정, 과거 실측, 산식 외의 입력, 자원, 반복, 임계값은 **추정**이다.

## 1. 해결할 문제와 성공 기준

**할인 시각이 지나도 구매자가 예산에 맞는 상품을 못 찾거나, 검색에서 본 가격과 장바구니의 가격이 다를 수 있다.**

정가 12,000원, 할인가 9,000원, 상한 10,000원일 때 결과는 시작 직전 `[]`, 시작 정각 `[P]`, 종료 정각 `[]`다. 이미 검색 결과에 있는 상품의 가격만 바꾸면 첫 진입을 놓친다.

- 정답: 같은 가격 판정 시각 `t`의 무캐시 검색
- 정확성 기준: 원본의 만료 결과 재사용 0건, 앞단 포함 경계 1초 뒤부터 잘못된 포함, 누락, 단가, 순서 0건, 이전 주문 단가 변경 0건
- 부하 기준(추정): p95 < 300ms, drop < 1%; 응답 속도와 정확성 분리 판정
- 범위 제외: 주문, 쿠폰, 환불 재계산, 목록, 상세, read model 변경, 관련도 재설계, 복제 지연 교정, 외부 CDN, 실거래, 운영 실험

실제 매출 손실이나 결제 금액 오류를 관측한 것은 아니다.

## 2. 사실·가정·미결과 추적

### Fact: 기준 브랜치에서 확인한 것

| 근거 | 동작과 이번 검증의 의미 |
|---|---|
| [FR-014, BR-014, INV-011, FR-020](../01-requirements/requirements-index.md), [ADR-0023](../02-decisions/adr/ADR-0023-seller-sku-time-bounded-sale-price.md) | SKU별 `[startsAt, endsAt)`, 장바구니 현재가, 주문 `pricingAt` 기준 단가 보존, 별도 검색 상위 K |
| [ProductServiceImpl](../../Atlas-catalog/src/main/java/com/atlas/catalog/service/impl/ProductServiceImpl.java) 217–246, 347–412, 503–506 | `setSkuSalePrice`, `clearSkuSalePrice` 커밋 후 무효화, `searchProducts` v1 키에 판정 시각 미포함, 마이크로초 절삭 시각 기준 `searchInTransaction`, `toListings`, 시간 경과만으로는 쓰기 0건 |
| [ProductRepository](../../Atlas-catalog/src/main/java/com/atlas/catalog/repository/ProductRepository.java) 220–242, 300–321, [SellerSku](../../Atlas-catalog/src/main/java/com/atlas/catalog/persistence/entity/SellerSku.java) 77–80 | `searchPublic`, `searchPublicKnownStageOneHits` 모두 범위 내 SKU 하나면 후보, 시작 포함, 종료 제외, 가격 미지정 시 관련도 순위 불변, 상품별 변형 전체 반환 |
| [CatalogReadCache](../../Atlas-catalog/src/main/java/com/atlas/catalog/service/CatalogReadCache.java), [RedisCatalogReadCache](../../Atlas-application/src/main/java/com/atlas/application/provider/catalog/RedisCatalogReadCache.java) 126–196, 217–235 | 기본 no-op, 2초 lease(일정 시간 점유권), 20ms × 6회 대기 후 직접 조회, 로더 완료 후 30초 + 0~20% jitter, 저장·잠금 해제 분리, Redis 오류 뒤 1초 우회 중 무효화 누락 가능 |
| [CatalogCacheConfiguration](../../Atlas-application/src/main/java/com/atlas/application/config/CatalogCacheConfiguration.java), [운영 가이드](../operations-guide.md) 공개 상품 검색 | 기본 비활성, Redis 연결·명령 제한 각 0.2초, 응답 TTL과 별도 |
| [PublicReadCacheHeaderWriter](../../Atlas-application/src/main/java/com/atlas/application/security/PublicReadCacheHeaderWriter.java), [앞단 설정](../../config/nginx/catalog-cache.conf.template), [ADR-0125](../02-decisions/adr/ADR-0125-public-search-shared-cache.md) | 허용 파라미터의 익명 GET 200 `s-maxage=1`, 응답 자체의 잔여 유효성 미보장, 인증, 쿠키, 오류 공유 제외 |
| [EXP-165](../03-experiments/EXP-165-catalog-cache-singleflight.md), [용량 프로필 P2/P3](../01-requirements/capacity-profiles.md) | 단일 호스트 30초 창, 2초/30초 TTL에서 p95 7,384.2/16.4ms, drop 158/1건; 할인 경계·장시간 미측정, P2 사용자 도착률과 다른 검색 단일 요청률 |

### Assumption: 반증 가능한 가정

| 가정 | 근거 → 검증 → 기각 조건 |
|---|---|
| H1. 시간 경과만으로 누락·오포함 | 시작 전 빈 결과와 종료 전 양성 결과로 버전 고정, 동일 키 hit에서 정답과 일치하면 기각, miss만 있으면 무효 |
| H2. 무필터 검색의 순위 재사용과 SKU 일괄 조회 | 상품 1, 5, 최대 허용 개수별 SQL 수, p99, 누락, 순위 비교, SKU별 반복 SQL, 순위 변화, 마감 오차 시 기각 |
| H3. 가격 필터만 우회해도 부하 목표 충족 | 고비용 광범위 검색과 필터 비중 0/30/100% 교차, 완료와 DB 대기 확인, 대표 30% 반복 실패 시 다음 대안 검토 |
| H4. 앞단 1초 상한의 한계 | 경계를 걸친 느린 응답을 경계 뒤 저장, 원본 정답과 앞단 오차 구간 분리, 실제 HIT 근거 없으면 무효 |

### Open question: 착수 시 고정할 기본값

- 시간 기준: 원본 `asOf`, 앞단 요청 시작 시각
- 동시 비공개 변경: 별도 쓰기 무효화 문제, 변경 이벤트 유실에 민감한 상품은 무캐시 유지
- 실제 사용자별 쿼리·필터 비중: 미확인, 대표 30%는 P2의 가격 필터 행동에서 가져온 **추정**

경계를 걸친 요청은 시작, 판정, 종료 시각을 따로 기록한다. 응답 직전의 최신성이 필요하면 한 번만 다시 읽고, 그사이 경계를 또 넘으면 기존 오류 계약을 검토한다. 이번 판정 범위는 시간 경과와 정해 둔 할인 변경뿐이다.

## 3. 제안과 대안

| 군 | 전략 | 트레이드오프와 채택 규칙 |
|---|---|---|
| A | 기준 SHA의 결과 전체 캐시와 공유 1초 | 무캐시 O의 정답·비용 대조, A의 실제 hit와 정확성이 확인되면 기본값 유지 |
| B, 우선 | 가격 조건 우회, 무필터 순위·상품 메타데이터 재사용과 SKU 일괄 조회, 검색 GET `no-store` | 스키마 추가 없이 누락과 재저장 방지, hit마다 SKU 조회 1회와 앞단 요청 흡수율 손실, 대표 부하 통과 시 C 미도입 |
| C, 조건부 | 모든 SKU 중 이른 시작, 종료를 만료 상한으로 사용 | 빈 결과도 저장 가능, 무관한 할인에도 키 동시 만료 가능, B의 성능 단독 실패와 전환 빈도, 쿼리 비용 확인 뒤 후보 비교 |
| 기각 | 전체 TTL 1초 또는 상위 K의 표시가만 교체 | 느린 로더 뒤 유효 기간 1초 추가와 중복 조회, 결과에 없는 상품 복원 불가 |

```mermaid
flowchart TD
    R["검색어, 가격 범위, 개수 검증"] --> F{"가격 조건이 있는가?"}
    F -->|예| D["B: 같은 asOf로 전체 후보 가격 판정 후 상위 K 조회"]
    F -->|아니오| K["순위 키 조회: v2, 버전, 질의, 개수"]
    K -->|hit| S["현재 SKU 일괄 조회 후 같은 시각으로 모든 단가 계산"]
    K -->|miss 또는 연결 장애| L["기존 읽기 트랜잭션에서 순위와 SKU 조립"]
    L -->|저장 가능| M["순위만 재사용 가능, 늦은 세대 쓰기 차단"]
    L -->|우회| N["검색 응답 공유 금지"]
    M --> N
    S -->|상품 식별 불일치| D
    S -->|일치| N
    D --> N
    N --> O["무캐시 결과와 ID, 순위, 변형별 단가 대조"]
```

## 4. 구현 순서와 수정 위치

아래 경로는 저장소 루트 기준이며, `C`는 `Atlas-catalog/src/main/java/com/atlas/catalog`, `A`는 `Atlas-application/src/main/java/com/atlas/application`이다. B의 구현 순서와 조건부 C의 진입 기준을 구분했다.

### 1단계: 시간 경과 재현

`ProductSearchCacheTest`의 `FakeCache.version`을 1부터 시작하고 0은 no-op·단절 대조에 쓴다. 가변 `Clock`으로 같은 키의 시간만 전진시킨다. `Atlas-application/src/test/java/com/atlas/catalog/ProductSearchFreshnessIntegrationTest.java`는 `CatalogIntegrationTest`를 따라 PostgreSQL, Redis 7.4, 테스트 전용 시계와 장벽을 사용한다. 실행기에서 무캐시 O와 A/B 프로세스를 분리한다.

### 2단계: 가격 조건 우회

`C/service/impl/ProductServiceImpl.java`는 기존 검증 뒤 `minPriceWon != null || maxPriceWon != null`이면 버전 조회 전에 `searchInTransaction`으로 간다. 0도 조건으로 보며 가시성, 점수와 정렬, `limit`, 원본 SQL 2종은 그대로 둔다. 할인 변경이나 취소를 rollback하면 `invalidateAfterCommit`은 실행하지 않는다.

### 3단계: 무필터 순위 재사용

`C/service/CatalogReadCache.java`의 `getOrLoad` 계약을 바탕으로 v2를 추가한다. 로더는 `ProductListingPage`에 상품 메타데이터와 빈 `variants`만 저장한다. `toListings`의 상품 메타데이터와 SKU 조립을 나눠, `searchTransactions.execute`에서 `asOf`를 한 번 정하고 [SellerSkuRepository.findAllByProductIdIn](../../Atlas-catalog/src/main/java/com/atlas/catalog/repository/SellerSkuRepository.java)을 한 번 호출한다. `effectivePriceAt(asOf)`로 `CatalogResponse.SellerSku`를 계산하고 원래 상품 순위와 SKU ID 순서를 유지한다. 빈 결과는 즉시 반환한다. 누락, 불일치 ID에는 원본으로 한 번만 돌아가며, no-op, 버전 0이면 바로 원본을 읽는다.

### 4단계: 만료된 점유자의 쓰기 차단

`A/provider/catalog/RedisCatalogReadCache.java`는 세대와 `GET lock == token`을 저장과 함께 확인한다. 단일 Redis에서만 원자적이며, 유효 가격은 캐시에 남기지 않는다. Redis 호출은 DB 트랜잭션 밖에 둔다. 2초를 넘겨 점유권을 잃는 조회가 반복되면 같은 세대에 값이 없는 경우에 한해 가격 없는 순위 저장과 원본 우회 비용을 비교한다.

### 5단계: 앞단 공유 범위

`A/security/PublicReadCacheHeaderWriter.java`는 정확한 검색 경로에서 먼저 공유를 금지한다. 다른 공개 API는 기존 헤더를 유지한다. `Atlas-application/src/test/java/com/atlas/application/security/PublicReadCacheHeaderWriterTest.java`로 검색 헤더, `provider/catalog/RedisCatalogReadCacheTest.java`로 선점권, 재접속을 확인한다. HTTP 경로, 필드, 오류, 상태 코드와 DB 스키마, 마이그레이션은 그대로다.

### 조건부 C: 전역 만료 상한

B가 정확성을 지켰으나 성능만 반복 실패한 경우에 한한다. `C/repository/ProductRepository.java`의 `nextSaleBoundary(asOf)`는 활성 결과 집합 바깥까지 포함해 `seller_sku`의 미래 시작, 종료 각각 `MIN`을 구하고 더 이른 값을 쓴다. 순위, 변형, 경계를 같은 읽기 스냅샷으로 조회한다. 내부 캐시 값은 `asOf, validUntil, page, generation`이다. `validUntil=min(asOf+jitteredTTL, nextBoundary)`에서 잔여 ms를 내림하고 1ms 미만 또는 시각 미정이면 저장하지 않는다. 모든 hit와 follower에서 `now < validUntil`을 검사한다. 세대, 점유, 만료를 함께 검증하며, 무효화 유실이나 복제 지연을 배제하지 못하면 B로 돌아간다. 실행 계획과 쓰기 비용 계측 전에는 인덱스나 테이블을 추가하지 않는다.

### 경계 하네스

[run-catalog-cache.sh](../../load-tests/run-catalog-cache.sh)에서 경계 전용 모드를 선택한다. [기존 mix.js](../../load-tests/catalog-search/mix.js)의 상태·배열 길이 비교에 `load-tests/catalog-search/sale-boundary.js`, `sale-boundary.sql`과 `compare-boundary.py`의 요청별 비교를 추가한다. `load-tests/compose-sale-boundary.yaml`은 [2대 구성](../../load-tests/compose-global-load-shedding.yaml)의 [기존 nginx](../../load-tests/evidence/exp159/nginx.conf)를 원본 경로로 사용하고, `config/nginx/catalog-cache.conf.template`를 붙인 별도 공유 경로를 올린다. `ATLAS_CACHE_UPSTREAM=nginx:8080`으로 붙이고 A의 `X-Cache-Status: HIT`부터 확인한다.

## 5. 구체적 시나리오와 판정표

입력은 UTC 합성 데이터다. P의 SKU a는 12,000→9,000원, b는 15,000원 고정, Q는 9,500원이다. 같은 검색어에서 P가 Q보다 먼저 오도록 점수 차이를 만들고 O에서 확인한다. S=2026-12-17T01:00:00Z, E=S+60초, ε=1µs. 한 셀에서는 같은 데이터·같은 판정 시각을 쓴다.

| 종류 | 입력, 순서 | 기대 결과, 불변식 | 관찰 |
|---|---|---|---|
| 정상, 무필터 | S−ε에 K=5 예열 → S → E−ε → E → E+ε | 순서 고정, a는 12,000→9,000→9,000→12,000→12,000, b는 항상 15,000 | ID, 변형별 가격, 일괄 SQL 수 |
| 빈 결과 진입 | Q 없는 셀에서 상한 10,000, S−ε 두 번 → S, S+ε → E | `[] → [P] → []`; a만 일치해도 b까지 표시 | 누락·초과 포함 건수, 버전 |
| 상위 K 교체 | Q 포함, K=1, 상한 10,000, S/E 전후; K=5, 20, 최소·최대 모두 9,000 및 하한만 10,000 | Q→P→Q, 범위 내 SKU 하나면 포함 | 첫 순위 차이, SQL 변형별 집합 |
| 범위 오류, 공유 금지 | min > max, 미지원 매개변수, 인증, 쿠키, 오류 응답 | 기존 검증, 오류와 목록, 상세 계약 유지, 공유 HIT 0건 | 응답 상태, Cache-Control, Vary |
| 부분 실패·순서 역전 | 앱 A가 S−ε에 로드 후 중지 → 2초 초과 → 앱 B 재조회 → A 복귀 | 이전 쓰기 덮어쓰기와 새 잠금 해제 0건, 다음 요청은 정답 | 잠금 토큰, 저장 거절, 후속 hit |
| 경합·재시도 | 두 앱 합산 32개 동시 miss, 같은 GET 반복, 120ms 대기 초과 | 대기 실패 후 원본 수렴, 검색 쓰기 효과 0건, 리더 1건 보장 제외 | leader/wait/fallback, DB 횟수, p99 |
| 할인 취소, rollback | S 뒤 할인 취소, 커밋과 강제 rollback을 분리 | 커밋 후 12,000, rollback 후 9,000, 기존 `OrderItem.unitPriceWon()` 고정 | 버전 증분, Cart 가격, 주문 전후 행 |
| 단절, 복귀 | Redis 연결 0.2초 초과 → 할인 변경 → 1초 뒤 복구 → 키 유실, 재기동 | 예전 가격 재사용 0건, 새 세대 전 우회, 원본 실패 시 기존 오류 | 오류, fallback, 재연결, 오표시 |
| 재배포, 앞단 | v1 예열 → v2 투입 → 구 버전 응답 지연 → 새 인스턴스로만 전환 | v2의 v1 조회 0건, 전환 중 구 버전 별도 집계, 마지막 구 응답과 앞단 만료 뒤 재검증 | 응답 세대, HIT, 마지막 오차 시각 |
| 대량, 장애 | 광범위 질의와 동시 할인, 원본 지연, 장애로 15초 읽기 한도 접근 | 오류를 빈 결과로 둔갑시키거나 stale 재사용 0건 | 완료, drop, 5xx, DB CPU, pool 대기 |

## 6. 측정 조건과 명령

### 실험 설계

- 환경: 독립 로컬, JDK 25, 동일 PostgreSQL, Redis, nginx, 앱 2개 각 connection pool 20
- 테스트 데이터: `load-tests/seed-catalog-read.sql`로 200 seller × 500 product × 2 SKU = 100,000상품, 200,000 SKU, 고정 ID 가격, 기간만 갱신
- 추정 입력: seed 1335, 검색어 8개 순환, `i % 8` 검색어, `floor(i/8) % 10 < 3` 필터 배정, 실사용 분포 가정 0건
- 추정 예열: 키별 4회 제외, 실제 시작 +45초/105초에 할인 시작/종료
- 추정 표본: 원본·앞단 독립 실행, 30건/s × 180초 = 5,400회, 24 VU 고정, A/B 순서 AB, BA, AB 최소 3쌍
- 공통 조건: 고정 데이터 복원, 캐시 격리, 이미지 자원, GC, pool 통일, search read pool 비활성, 다른 실험 동시 실행 0건
- 무효 조건: 대상 전환, 실제 HIT 미관측, 데이터 해시, 도착률 불일치, 관측 유실, 경합 또는 경계 시각 판정 불가

이 데이터에는 재고가 없으므로 주문 불변식은 통합 테스트에서 다룬다. O는 질의, 필터, 시간 구간별로 별도 재생해 K와 대상 SKU를 먼저 확인한다. C가 필요하면 BC, CB, BC를 추가한다. 이 모드는 `mix.js`의 최대 VU 3배 동작을 사용하지 않는다. 준수하지 못한 실행은 삭제하지 않고 무효 사유와 재실행 번호를 남긴다. 정상 조건에서 목표에 못 미친 것은 무효가 아니라 실패다. 100% 필터 결과를 30% 결과와 합치지 않는다.

부하 창 바깥에서 생성한 O 정답을 실제 요청의 `run, arm, route, seq, queryIndex, min, max, start, asOf, end, status, layer, orderedIDs, SKU prices`와 대조한다. ±1초 경계는 100ms 간격의 저부하 탐침으로 따로 보고 마지막 오차 시각과 다음 정상 응답까지의 상한을 남긴다.

[RequestCorrelationFilter](../../Atlas-application/src/main/java/com/atlas/application/filter/RequestCorrelationFilter.java)는 `X-Request-ID`를 발급하고 `requestId`를 MDC에 둔다. `load-tests/catalog-search/trace-fixture.py`는 격리한 A/O/B 소스에서만 `find`와 `getOrLoad` 경로(첫 hit, 대기 hit, leader, fallback), `searchInTransaction`의 `asOf`와 B의 가격 조립 시각을 기록한다. 요청 ID와 키, 값의 실행별 해시와 Redis 읽기, 쓰기 구간으로 A hit의 producer를 찾는다. A의 정답은 저장 시각이 아니라 조회 시각, B는 가격 조립 시각, 앞단 HIT는 해당 요청의 `seq/start`를 기준으로 삼는다. 공개 필드 추가나 집계값으로 요청별 지연 역산은 하지 않는다. 같은 값의 producer가 여럿이거나 시계 오차가 경계에 닿으면 미분류로 남겨 다시 잰다.

| 지표 | 산식·집계 |
|---|---|
| 불일치율 | 불일치 응답 / 비교 가능한 200 응답 |
| 완료율 | 정답인 200 / offered |
| drop | 미시작 / offered |
| 그 외 분모 | 미완료, 오류, 시계 미확정 별도 |
| p50/p95/p99 | 조건, hit/miss, 필터별 요청 단위, 짝별 차이와 최솟값, 중앙값, 최댓값, 오차 0건 주장도 표본 한정 |

### 현재 실행 가능한 회귀 명령

워크트리 루트에서 JDK 25와 Docker를 확인한다. 이미 실행한 명령의 원문·종료 코드와 차단된 항목은 §7.2에 구분했다.

```sh
git rev-parse HEAD
java -version
docker version
./gradlew :Atlas-application:bootJar
./gradlew :Atlas-catalog:test --tests '*ProductSearchCacheTest*' --tests '*ProductServiceImplTest'
./gradlew :Atlas-application:test --tests '*RedisCatalogReadCacheTest' --tests '*PublicReadCacheHeaderWriterTest'
./gradlew :Atlas-application:test --tests '*CatalogIntegrationTest' --tests '*ProductSearchRelevanceIntegrationTest'
./gradlew :Atlas-order:test --tests '*CartServiceImplTest' --tests '*OrderItemTest'
./gradlew :Atlas-application:test --tests '*BuyerFlowIntegrationTest.salePriceSnapshotFlowsThroughCheckoutCaptureAndRefundAfterWindowCloses'
```

### 신규 시험과 하네스 후속 검증

아래 환경변수는 경계 모드 전용 신규 인터페이스다. 기존 `run-catalog-cache.sh`만으로는 경계 검증이 되지 않는다. 먼저 기준 코드와 같은 빌드와 후보를 별도 태그로 고정한다. `SALE_BASE_REF`는 하네스가 `git archive`로 격리 빌드하고 작업 중인 브랜치를 전환하지 않는다. 기준·후보 모두 같은 외부 관측기를 쓴다. 로컬 전용 측정 잠금 경로는 메인에서 읽기 전용으로 찾아 호출하며 없으면 측정을 중단한다.

```bash
./gradlew :Atlas-application:test --tests '*ProductSearchFreshnessIntegrationTest' --rerun-tasks
./gradlew clean check
export ATLAS_MEASURE_LOCK="$(git rev-parse --path-format=absolute --git-common-dir)/../.omp/scripts/measure-lock.sh"
test -x "$ATLAS_MEASURE_LOCK" || exit 1
export SALE_BASE_REF=5d9d63ac27686c341274003c651ff2b2214ff9a0
source load-tests/lib/atlas-local.sh
export LOAD_OUT="$ATLAS_LOCAL/out/issue-1335/$(date -u +%Y%m%dT%H%M%SZ)"
SALE_MODE=boundary SALE_ARMS=O,A,B SALE_SEED=1335 SALE_PAIRS=3 SALE_FILTER_PCT=30 LOAD_RATE=30 LOAD_DURATION=180s SEARCH_VUS=24 bash load-tests/run-catalog-cache.sh
python3 load-tests/catalog-search/compare-boundary.py --input "$LOAD_OUT" --edge-grace-ms 1000
```

`SALE_MODE=boundary` 진입점은 기존 `trap`과 스택 기동 **전**에 분기한다. `ATLAS_MEASURE_LOCK`의 acquire, guard, heartbeat, release를 적용하고 run별 독립 compose 프로젝트, 포트, 이미지명을 사용한다. 실패 시 해당 run 소유 자원만 종료한다. 측정 잠금은 acquire, heartbeat, release 호출에 `ATLAS_MEASURE_NO_DOCKER=1`을 붙여 호스트 전체 볼륨 정리를 막는다. `docker ps` 성공과 동일한 Docker 컨텍스트를 먼저 확인하고 `env -u ATLAS_MEASURE_NO_DOCKER "$ATLAS_MEASURE_LOCK" guard "$TAG"`로 실제 소유 라벨을 검사한다. 타 작업, 소유권 불명, 잠금 부재 시 중단한다. 주기적 heartbeat와 종료 시 소유 태그 확인을 유지하며 전역 prune은 금지한다. `SALE_FILTER_PCT=0` 및 `100`으로 별도 출력 경로에서 민감도를 측정한다.

## 7. 실패 시 조치·관측·완료 조건

- 원본 신호: `atlas.catalog.read_cache.{hit,miss,error,invalidate}`, `singleflight.{leader,wait,fallback}`, `pg_stat_statements`의 검색·SKU SQL 실행 수
- 자원과 앞단 신호: 앱 CPU, GC, 풀 획득 대기, `X-Cache-Status`, `pg_stat_statements` 부재 시 시험 전용 카운터
- 대시보드: `grafana/dashboards/atlas-catalog-cache.json`의 우회·저장 거절, `reason=filter|expired|generation|lock_lost|unavailable`
- 로그: 원문 검색어, 인증 헤더, 캐시 키 대신 시나리오 번호와 임의 trace ID
- 의존성: 선행 코드 0건, 기준 SHA에 `f0b2da1e` 미포함, 합류 시 `ProductServiceImpl` 시각·캐시 계약과 비교군 SHA 재확인
- 충돌 관리: #1336의 `ProductSearchReadPoolConfiguration`, DB, 측정 자원 공유, 전용 풀, 복제본 비활성; #1337 교체 부하 동시 실행 0건
- 별도 범위: #1170 쓰기 무효화, #1176 동시 miss, #1326 키 재생성, #1327 통신 정책

기준 위반 1건이면 해당 셀의 판정을 멈춘다. 먼저 앞단에서 검색 응답 조회·저장만 우회한다. `ATLAS_CATALOG_CACHE_ENABLED=false`로 순차 재기동한 뒤 readiness와 O를 확인하고, 이전 공유 응답이 만료되기 전에는 공유를 재개하지 않는다. DB 과부하 때는 유입을 줄이고 기존 오류를 반환한다. 전체 Redis 삭제, stale 강제 제공, 주문 재가격 산정은 복구 절차가 아니다. C 문제는 B로 돌아가고, B 문제는 공유 우회를 유지한 뒤 이전 빌드로 돌아간다.

- [ ] A, O 차이 또는 반증, 앞단과 원본의 분리 근거, 변경한 테스트와 이유 및 실제 명령, JUnit XML 보관
- [ ] 정답 비교 실패 행, 주문 단가 대조, 시간축과 무효 실행, p95·p99 및 완료 분모를 `ATLAS_LOCAL`의 `out/issue-1335/`에 보관
- [ ] [증거 기준](../00-governance/change-evidence-standard.md)에 맞춘 변경 전후, 한계와 기각 근거 기록: 새 EXP, 결정 시 후속 ADR과 `docs/operations-guide.md`
- [ ] 통합 직전 번호 중복 확인
- [ ] 새 EXP의 `docs/03-experiments/traffic-audit-2026-12.jsonl` 행과 `python3 load-tests/generate-traffic-inventory.py` 결과 동기화
- [ ] [PR 양식](../../.github/PULL_REQUEST_TEMPLATE.md)에 실제 확인한 항목과 미측정을 구분. 정상 전환, 캐시 단절, 롤백 및 성능 판정이 모두 남기 전 완료 처리 금지

### 7.1 구현 인계와 편차

- 후보 B: `application-sale-freshness.yml`의 `sale-freshness` 프로필만 활성화, 공개 검색 `no-store`, [ADR-0125](../02-decisions/adr/ADR-0125-public-search-shared-cache.md)의 기본 v1·1초 정책 유지
- 변경 제외: API 경로, 필드, 오류, 상태 코드, 스키마, Flyway, 주문 단가 계약
- 무필터 한계: SKU가 없는 정상 상품은 빈 변형 보존과 원본 재조회 비용, 상품 비공개·이름 변경의 즉시성 보장 제외
- 경합 통제: `CatalogReadCache.getOrLoadRank`에 세대 명시, 단일 Redis의 MGET과 원자적 조건부 저장, 다중 슬롯·영속 복구 검증 제외
- 회귀 범위: `ProductSearchCacheTest`의 A/O 양성 대조, 빈 결과, 0원 필터, 일괄 횟수, 판매자 불일치 복구
- 추가 통합 코드: `ProductSearchFreshnessIntegrationTest`의 SQL 2종, K=1/5/20, 장바구니, 1µs 경계, rollback, 미커밋 결과, 세대 유실, 2초 lease(일정 시간 점유권), 동시 요청 32개

가격 조건 검색은 `ProductServiceImpl.searchInTransaction`의 읽기 전용 `REPEATABLE_READ`로 후보와 SKU 사이의 할인 취소를 같은 스냅샷에서 판정한다. 호출이 기존 트랜잭션에 참여하면 바깥 격리를 따르되, 결과를 서로 공유하지 않는다. HTTP 검색은 자체 트랜잭션을 연다.

무필터 검색은 순위 miss와 SKU 일괄 읽기를 분리한다. Redis를 기다릴 때 DB 연결을 잡아 두지 않는다. B의 세대 키 유실은 임의 양수로 재초기화해 1이 되살아나는 경로를 피한다. 이 값은 엄밀한 단조 ID가 아니다. NX 경합 뒤 값이 사라지면 A/B 모두 DB로 돌아간다.

[실행기](../../load-tests/catalog-search/run-boundary.py)는 기준·후보를 격리하고 [요청별 관측기](../../load-tests/catalog-search/trace-fixture.py)를 사본에만 넣는다. `X-Atlas-Probe` 지연 코드는 실제 앱에 포함되지 않는다. O의 48개 정답과 ID 교체를 먼저 확인한다. 실제 할인 창은 예열 전 한 번만 설치한다. `SALE_WARM_SECONDS`(기본 120초, 추정)에 4회 예열과 사전 수집을 끝내지 못하면 모든 비교 조건에 같은 추가 시간을 배정한다. 100ms 탐침은 25ms 이동(추정)하고 정각은 고정 시계에서 별도로 확인한다.

- 원자료: `design.json`, `oracle.json`, 셀별 `meta.json`, `requests.jsonl`, `trace.jsonl`
- 부하 신호: `k6.json`, `*.prom`, `statements-*.txt`, `cpu-*.txt`; CPU 전후값은 관측 창 합계와 별도
- [판정기](../../load-tests/catalog-search/compare-boundary.py) 산출물: `joined.jsonl`, `exceptions.jsonl`, `comparison.json`
- 판정: `INVALID` 재측정, `FAIL` 오차·부하 한계 조사, `KEEP_BASELINE` A 반증 근거 부족, `CANDIDATE_ONLY` B 채택 검토
- 부하 비교 제외: 0/100%와 30% 합산, 경계 걸친 요청, 확인하지 못한 producer, 공유 오류, 미완료의 정상 집계

B가 정확성을 충족하고 대표 부하 성능만 반복 실패할 때 C를 검토한다. 이를 확인하기 전에는 전역 경계 SQL, 인덱스, C 저장 형식과 운영 정책을 추가하지 않는다. EXP, traffic inventory 및 새 ADR도 실측 이후에 작성한다.

### 7.2 실행 결과와 외부 차단

- 검증 환경: 2026-12-16 로컬 Mac, Homebrew JDK 25.0.5.1, Gradle 9.8.2
- 검증한 구현: `78c43ae3c6858d2d7fd464d71c0a9847dae802a7`
- 원자료: `ATLAS_LOCAL`의 `out/issue-1335/verification/`, 항목별 실행 명령과 종료 코드 및 로그

| 검증 | 종료 코드 | 결과 |
|---|---|---|
| 검색, Redis, 헤더 단위 테스트 | 0 | 5 suites, 46 tests, failures/errors/skips 0; 같은 버전 A/O 양성 대조 포함 |
| 모듈 경계와 테이블 소유권 | 0 | 2 suites, 15 tests, failures/errors/skips 0 |
| 장바구니, 주문 단가 관련 단위 테스트 | 0 | 2 suites, 10 tests, failures/errors/skips 0; 실제 승인, 환불 통합과 별도 |
| bootJar, Checkstyle | 0 | 애플리케이션 jar 생성, catalog/application main, test 4개 Checkstyle 통과 |
| Compose config | 0 | B 프로필 overlay 렌더링, 컨테이너 기동 0건 |
| Docker 호스트 가드 | 6 | 11:03Z·11:04Z 미소유 Testcontainers PostgreSQL 관측, 비실험 BuildKit도 실행 중 |

빌드·단위 테스트는 아래 명령으로 실행했다.

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home
export PATH="$JAVA_HOME/bin:$PATH"
./gradlew --offline --no-daemon --no-parallel --console=plain :Atlas-catalog:test --tests '*ProductSearchCacheTest*' --tests '*ProductServiceImplTest' :Atlas-application:test --tests '*RedisCatalogReadCacheTest' --tests '*PublicReadCacheHeaderWriterTest'
./gradlew --offline --no-daemon --no-parallel --console=plain :Atlas-application:bootJar :Atlas-catalog:checkstyleMain :Atlas-catalog:checkstyleTest :Atlas-application:checkstyleMain :Atlas-application:checkstyleTest
./gradlew --offline --no-daemon --no-parallel --console=plain :Atlas-application:test --tests '*ModuleBoundaryTest' --tests '*ModularDataOwnershipTest'
./gradlew --offline --no-daemon --no-parallel --console=plain :Atlas-order:test --tests '*CartServiceImplTest' --tests '*OrderItemTest'
export DOCKER_HOST="unix://$HOME/.colima/default/docker.sock"
env SALE_TAG=sale1335-render-only SALE_IMAGE=atlas-sale-local:render-only SALE_TRACE_SALT=render-only SALE_PROFILES=observability,sale-freshness SALE_EDGE_PORT=18082 SALE_METRICS_A=18083 SALE_METRICS_B=18084 docker compose --env-file /dev/null -f load-tests/compose-global-load-shedding.yaml -f load-tests/compose-sale-boundary.yaml config --quiet
guard="$(git rev-parse --path-format=absolute --git-common-dir)/../.omp/scripts/measure-lock.sh"
env -u ATLAS_MEASURE_NO_DOCKER "$guard" guard
```

**초기 회차에서 실행하지 않음:** PostgreSQL/Redis 통합 테스트, 전체 `clean check`, 실제 앱, 앞단 요청, 장애, 재시작과 k6 O/A/B. 다른 컨테이너를 내리거나 잠금 검사를 우회하지 않았다. 호스트가 비고 독점 사용이 가능해지면 §6의 통합 테스트와 readiness, HTTP smoke부터 실행한다. 실제 Redis 재연결, v1/v2 동시 배포, 동일 응답 ID를 쓰는 A의 늦은 HIT, 15초 원본 한도와 주문 단가 불변은 따로 확인한다. 단축 smoke와 사전 등록한 30건/s × 180초 × 3쌍의 판정은 별개다. 현재 수치로 운영 정책이나 성능 개선을 주장하지 않는다.

### 7.3 기능 smoke와 GUI 계획

호스트 독점 사용이 가능해진 뒤 실행할 절차다. 목적은 판매가 시작과 종료의 정답 및 필터 우회 횟수 확인이며, 부하 성능이나 ADR 채택 판단에는 쓰지 않는다.

- 선행 확인: 실제 PostgreSQL과 Redis 통합 테스트, 남의 컨테이너가 없는 호스트와 같은 로컬 Docker context
- 기능 흐름: 단일 합성 상품과 SKU 2개, 시작 전과 판매가 구간 및 종료 후의 O/A/B 요청
- 정답 기준: O의 원본 결과, A의 캐시 HIT 양성 대조, B의 가격 필터 결과와 변형별 단가 일치 및 검색 응답 공유 0건
- GUI 지표: B의 Prometheus `atlas_catalog_read_cache_bypass_total{reason="filter"}` 누적값, 요청 집계와 대조
- 화면 조건: 첫 표본과 마지막 표본의 epoch ms, 공식 Grafana Image Renderer, 비어 있지 않은 플롯과 축
- 공개 범위: 합성 데이터를 표시한 검토 완료 PNG만 허용, 원자료와 호스트 정보 제외, `sha256`와 검증 범위를 캡션에 명시

`ATLAS_LOCAL`의 `out/issue-1335/` 아래에 실행별 요청 시각, 가격, 상태 및 캐시 분기를 남긴다. 차단된 호스트에서 시험을 시작하지 않으며, 이미지가 비어 있거나 실제 표본과 다른 숫자는 게시하지 않는다.

### 7.4 독점 검증 재실행

- 통합 테스트: 2026-12-16 12:35:45–12:36:26 UTC, JDK 25.0.5.1, 종료 0
- PostgreSQL/Redis 검색: `ProductSearchFreshnessIntegrationTest` 9건, 실패, 오류, 건너뜀 각 0건
- 주문 단가: `BuyerFlowIntegrationTest`의 checkout/capture/refund 1건, 실패, 오류, 건너뜀 각 0건
- 테스트 인프라: Testcontainers PostgreSQL 18.6과 Redis 7.4, 결제 통합은 MockWebServer
- 호스트 보호: 새 점유 ID와 종료 후 소유권 확인, 전역 볼륨 정리 0건
- 의존 이미지: `docker pull nginx:1.29-alpine`과 고정 Temurin JRE pull 각각 종료 0, 인증 정보가 없는 로컬 Docker 설정 사용

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home
export PATH="$JAVA_HOME/bin:$PATH"
export DOCKER_HOST="unix://$HOME/.colima/default/docker.sock"
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
./gradlew --offline --no-daemon --no-parallel --console=plain :Atlas-application:test --tests '*ProductSearchFreshnessIntegrationTest' --tests '*BuyerFlowIntegrationTest.salePriceSnapshotFlowsThroughCheckoutCaptureAndRefundAfterWindowCloses'
docker pull nginx:1.29-alpine
docker pull eclipse-temurin:25-jre@sha256:ecdc0adb37bde1a281c4d245a3cd535004b1fc8322d560f5b09463b248c81df0
```

Nginx 조회 digest는 `sha256:5616878291a2eed594aee8db4dade5878cf7edcb475e59193904b198d9b830de`다. 나머지 이미지와 타 작업 컨테이너에는 손대지 않았다.

### 7.5 기능 smoke와 실제 Grafana

- 실행 창: 2026-12-16 12:38:00–12:40:58 UTC, 종료 0
- 공통 입력: 합성 상품 1개와 SKU 2개, 할인 창 12초, 가격 상한 10,000원, 앱 2대
- 요청: 동일 빌드의 프로필로 O/A/B 분리, 조건당 24건, 전체 HTTP 200 응답 72건
- 실행 기준: `1151d1895241a70de7ffd47144427537153211f5`와 §7.2의 bootJar; 애플리케이션 소스 변경 0건
- 오염 방지: 진짜 호스트 가드 종료 0, 다른 실험 컨테이너 0건, 비실험 BuildKit 유휴 상태 확인
- 앞선 기동 실패: 인증 정보 없는 Docker 설정의 Compose 플러그인 경로 누락, Compose 종료 125와 smoke 종료 1
- 재실행 조치: 플러그인 경로만 로컬 설정에 명시, 타 작업 컨테이너 조작 0건

| 조건 | 가격 필터: 할인 전 / 할인 중 / 종료 후 | 실제 nginx 앞단 | 무필터 SKU a 가격 |
|---|---|---|---|
| O, Redis와 앞단 캐시 우회 | 빈 결과 / 9,000원과 15,000원 변형 / 빈 결과 | `BYPASS` 12건 | 12,000 → 9,000 → 12,000원 |
| A, 기존 결과 캐시 | 빈 결과 / 빈 결과 / 빈 결과 | `HIT` 6건, `MISS` 2건, `EXPIRED` 4건 | 12,000원 유지 |
| B, 후보 프로필 | O와 동일 | `MISS`와 `no-store` 각 12건, `HIT` 0건 | 12,000 → 9,000 → 12,000원 |

B의 실제 할인 구간은 12:40:28.721–12:40:40.721 UTC였다. B에서 가격 조건을 넣은 요청 12건이 캐시를 우회했고, 두 앱이 각각 수집한 원본 표본 7개의 전체 증가량 합계도 12였다. Grafana에는 공통 5초 간격의 6개 표본만 표시했다. 각 앱의 수집 시각이 달라 마지막 화면 값은 10이며 전체 증가량 12와 구분한다.

- 캡처 창: 2026-12-16 12:40:20–12:40:45 UTC, epoch ms `1797424820000`–`1797424845000`
- 표시 값: `0 → 4 → 4 → 8 → 8 → 10`, 실제 Prometheus 조회의 누적 우회 건수
- 이미지: 공식 Grafana Image Renderer 1600×720, `sha256 b308d016a1e834a2aa8f6ff7f21f4c7fd3be3bb3f01b38e7514de3174b32dea6`
- 로컬 이미지 검사: `evidence-check.py --offline --files` 종료 0, 밝은 배경 경고 1건, 축과 범례 및 시계열 직접 확인
- 원자료: `ATLAS_LOCAL`의 `out/issue-1335/` 아래 요청, 응답, 개별 scrape와 그래프 조회 표본

아래 실행기는 이 회차의 로컬 절차를 기록한 것이다. 정식 부하 하네스 §6과 별개이며, 원자료와 실행기는 공개하지 않는다.

```bash
SALE_SMOKE_GO=1 python3 -u "$ATLAS_LOCAL/tmp/issue-1335/sale-functional-gui.py"
RENDER_WIDTH=1600 RENDER_HEIGHT=720 RENDER_TZ=UTC bash load-tests/evidence/render-panel.sh sale-freshness-smoke 1 1797424820000 1797424845000 "$LOAD_OUT/00-B-edge-smoke/sale-filter-cache-bypass.png"
python3 "$EVIDENCE_CHECK" --offline --repo "$PWD" --files "$LOAD_OUT/00-B-edge-smoke/sale-filter-cache-bypass.png"
```

이 절차는 경계의 정답과 캐시 분기만 확인했다. 사전 등록한 30건/s × 180초 × 3쌍, 실시간 Redis 연결 단절, 느린 응답과 혼용 배포는 실행하지 않았다. BuildKit이 실행 중인 호스트의 결과를 성능 근거로 쓰지 않는다. 기본 v1, 운영 ADR과 부하 통과 기준은 그대로다.

## 8. RDD 기록

**이력서 한 줄 초안(실측 전):** 할인 경계의 예산 내 상품 누락, 가격 차이 → 느린 조회와 이중 저장의 영향을 분리해 TTL 단축과 선택 우회를 비교 → 가격 조건 우회와 일괄 단가 조립 우선 → 로컬 10만 상품, 30요청/s에서 경계 1초 이후 오표시 0건, p95 300ms 미만 목표(추정)

1. 왜 현재 보이는 상품의 단가만 다시 계산하면 빈 결과와 상위 K가 그대로인가?
2. 모든 키를 1초만 저장하거나 다음 전환 시각을 전역으로 계산하면 어떤 부하에서 더 유리한가?
3. 할인 취소 직후 저장소가 끊기고 이전 로더가 늦게 도착하면 어떤 순서로 오표시를 막고 복구하는가?
