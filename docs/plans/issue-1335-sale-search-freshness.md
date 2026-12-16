# #1335 할인 시작·종료 시 검색 가격과 가격대 결과의 오차 제한

- 상태: △ B 후보 구현 · 채택 보류 · 빌드·시험·부하·측정 실행하지 않음 · [이슈 #1335](https://github.com/Neo1228/ATLAS/issues/1335) · Refs #1335
- 기준: `main@5d9d63ac27686c341274003c651ff2b2214ff9a0`. 아래 사실 표와 행 번호는 기준 SHA를 가리킨다. 실제 변경·편차는 §7.1, 실측 전 실행 명령은 §6에 둔다. 고정된 설정·과거 실측·산식 이외의 수치(입력, 자원, 반복, 임계 포함)는 **추정**이다.
- 시작점: `Atlas-catalog/src/test/java/com/atlas/catalog/service/impl/ProductSearchCacheTest.java`에서 **할인 시작 직전 빈 결과를 채운 뒤 같은 가격대의 시작 정각에 SKU가 진입하는 실패**부터 고정한다. 느린 조회와 앞단은 그다음에 분리한다.

## 1. 해결할 문제와 성공 기준

**할인 시각이 지나도 구매자가 예산에 맞는 상품을 못 찾거나, 검색에서 본 가격과 장바구니의 가격이 다를 수 있다.**

- 정가 12,000원, 할인가 9,000원, 상한 10,000원. 시작 직전 `[]` → 시작 정각 `[P]` → 종료 정각 `[]`이어야 한다. 이미 보이는 P의 가격만 다시 계산해서는 첫 전환을 복구할 수 없다.
- **계약:** 같은 가격 판정 시각 `t`의 무캐시 검색을 정답으로 한다. 원본에서 기한 지난 결과의 재사용 0건. 앞단 포함 경계 1초 뒤부터 시작한 요청의 잘못된 포함·누락·단가·순서 0건. 이전 주문의 단가 변경 0건. 성능은 p95 < 300ms, drop < 1%를 별도 통과선으로 둔다(모두 추정 목표). 정확성 실패를 빠른 응답으로 상쇄하지 않는다.
- **Non-goals:** 주문·쿠폰·환불 금액 재산정, 상품 목록·상세·검색용 별도 읽기 모델 변경, 관련도 재설계, 복제본 지연 교정, 외부 CDN 도입. 실거래·운영 실험 없음. 매출 손실이나 잘못된 청구가 관측됐다는 주장이 아니다.

## 2. 사실·가정·미결과 추적

### Fact: 기준 브랜치에서 확인한 것

| 근거 | 동작과 이번 검증의 의미 |
|---|---|
| [FR-014, BR-014, INV-011, FR-020](../01-requirements/requirements-index.md), [ADR-0023](../02-decisions/adr/ADR-0023-seller-sku-time-bounded-sale-price.md) | 한 SKU의 할인은 `[startsAt, endsAt)`. 장바구니는 현재가, 주문은 하나의 `pricingAt`에 고정한 단가를 보존한다. 검색은 별도의 관련도 상위 K 경로다. |
| [ProductServiceImpl](../../Atlas-catalog/src/main/java/com/atlas/catalog/service/impl/ProductServiceImpl.java) 217–246, 347–412, 503–506 | `setSkuSalePrice`·`clearSkuSalePrice`는 커밋 후 무효화 요청. `searchProducts` 키는 v1·버전·검색어·가격 범위·개수이며 시간은 없다. `searchInTransaction`이 마이크로초로 절삭한 시각으로 순위와 `toListings`를 조립한다. 단순 시간 경과에는 쓰기가 없다. |
| [ProductRepository](../../Atlas-catalog/src/main/java/com/atlas/catalog/repository/ProductRepository.java) 220–242, 300–321, [SellerSku](../../Atlas-catalog/src/main/java/com/atlas/catalog/persistence/entity/SellerSku.java) 77–80 | `searchPublic`과 `searchPublicKnownStageOneHits` 모두 가격 범위 안의 SKU가 **하나라도** 있으면 후보이며, 경계는 시작 포함·종료 제외다. 가격 미지정 시 가격으로 순위를 바꾸지 않는다. 출력은 일치한 SKU만이 아니라 상품의 모든 변형이다. |
| [CatalogReadCache](../../Atlas-catalog/src/main/java/com/atlas/catalog/service/CatalogReadCache.java), [RedisCatalogReadCache](../../Atlas-application/src/main/java/com/atlas/application/provider/catalog/RedisCatalogReadCache.java) 126–196, 217–235 | 기본 no-op. 활성화 시 2초 선점·20ms × 6회 대기 후 직접 조회 가능. 선점자는 **로더 완료 후** 30초 + 0~20% 지터를 저장한다. 늦은 선점자의 쓰기와 토큰을 비교하는 잠금 해제는 서로 다른 연산이다. 오류 후 1초 우회 중 무효화도 건너뛸 수 있다. |
| [CatalogCacheConfiguration](../../Atlas-application/src/main/java/com/atlas/application/config/CatalogCacheConfiguration.java), [운영 가이드](../operations-guide.md) 공개 상품 검색 | 기본 비활성, 선택 Redis 연결·명령 각각 0.2초 설정. 응답 TTL과 명령 시간 제한은 별개다. |
| [PublicReadCacheHeaderWriter](../../Atlas-application/src/main/java/com/atlas/application/security/PublicReadCacheHeaderWriter.java), [앞단 설정](../../config/nginx/catalog-cache.conf.template), [ADR-0125](../02-decisions/adr/ADR-0125-public-search-shared-cache.md) | 허용 파라미터만 있는 익명 GET 200은 `s-maxage=1`. 이 1초는 저장한 응답의 잔여 유효성을 보장하지 않는다. 인증·쿠키·오류는 공유 금지다. |
| [EXP-165](../03-experiments/EXP-165-catalog-cache-singleflight.md), [용량 프로필 P2/P3](../01-requirements/capacity-profiles.md) | 과거 단일 호스트 30초 창의 2초/30초 TTL에서 p95 7,384.2/16.4ms, drop 158/1건. 할인 경계·장시간 재측정이 아니다. P2의 사용자 도착률과 이번 검색 단일 요청률도 다르다. |

### Assumption: 반증 가능한 가정

| 가정 | 근거 → 검증 → 기각 조건 |
|---|---|
| H1. 누락·오포함은 쓰기가 아닌 시각 경과만으로 생긴다. | 시작 전 빈 결과와 종료 전 양성 결과를 별도로 채우고 버전을 고정한다. 동일 키 hit가 실제로 있었는데 무캐시 정답과 끝까지 같다면 기각한다. miss뿐이면 무효 표본이다. |
| H2. 가격 필터 없는 검색은 순위 재사용과 SKU 일괄 재조회로 충분하다. | 순위는 가격과 독립이다. 상품 1·5·최대 허용 개수에서 일괄 SQL 수와 p99, 누락/순위를 대조한다. SKU별 쿼리·순위 변화·마감 오차가 생기면 기각한다. |
| H3. 가격 필터만 우회해도 부하 목표를 지킨다. | 고비용 광범위 검색의 비중을 0/30/100% 가격 필터와 교차한다. 실제 완료 요청과 DB 대기를 함께 세고, 대표 30%에서 반복 실패하면 다음 후보를 비교한다. |
| H4. 앞단의 1초 설정만으로 충분하지 않다. | 원본 판정 전후를 기록하고 경계 전 시작한 느린 응답을 경계 뒤에 저장시킨다. 이후 원본은 정답인데 앞단만 틀리는 창을 찾는다. 캐시 HIT 증명 없이 통과로 보지 않는다. |

### Open question: 착수 시 고정할 기본값

- 시각 기준: 원본은 최초 일관된 읽기의 `asOf`, 앞단은 요청 시작 시각을 기준으로 한다. **경계를 걸친 진행 중 요청**은 시작·판정·종료 시각을 모두 기록해 따로 공시한다. 반환 순간 최신성이 필수라면 결과를 한 번만 새로 읽고 재경계 시 기존 오류 계약을 검토한다. 무한 재시도는 금지한다.
- 가격 변경과 동시에 상품 비공개 전환이 일어나는 경우는 쓰기 무효화 문제다. 이번 합격은 시간 경과 및 명시한 할인 변경만 해당한다. 변경 이벤트 누락을 허용할 수 없는 상품에는 무캐시를 유지한다.
- 필터 비중과 실제 사용자별 쿼리 분포는 미확인이다. 30%는 P2의 가격 필터 행동에서 가져온 **추정**이지 실트래픽이 아니다.

## 3. 제안과 대안

| 군 | 전략 | 트레이드오프와 채택 규칙 |
|---|---|---|
| A | 기준 SHA의 결과 전체 캐시와 공유 1초 | 미측정 기준선. 캐시를 끈 O는 정답·비용 대조군이다. A가 모든 경계에서 실제 hit와 함께 통과하면 변경 없이 근거만 남긴다. |
| B, 우선 | 가격 조건이 하나라도 있으면 결과 캐시를 건너뛴다. 무조건 검색은 기존 순위·상품 메타데이터만 재사용하고 가격을 일괄 조립한다. 검색 GET은 앞단 `no-store`. | 새 스키마 없이 누락과 재저장을 동시에 막는다. hit마다 SKU 조회 1회 및 앞단 흡수율 손실이 비용이다. 대표 부하를 통과하면 C를 도입하지 않는다. |
| C, 조건부 | 모든 SKU의 다음 시작/종료 중 최솟값을 보수적 만료 경계로 삼아 가격 범위 결과도 저장한다. | 빈 결과도 안전하지만 관련 없는 할인 하나에도 모든 키가 만료될 수 있다. B가 성능에서만 실패하고 전환 빈도·쿼리 비용을 감당할 때만 비교한다. |
| 기각 | 전체 TTL을 1초로 축소하거나 상위 K의 표시가만 교체 | 첫 안은 느린 로더 뒤에 새 1초를 부여하고 중복 조회가 늘어난다. 둘째는 아직 결과에 없는 상품을 복원하지 못한다. |

```mermaid
flowchart TD
    R["검색어·가격 범위·개수 검증"] --> F{"가격 조건이 있는가?"}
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
    N --> O["무캐시 결과와 ID·순위·변형별 단가 대조"]
```

## 4. 구현 순서와 수정 위치

경로 기준은 저장소 루트. `C` = `Atlas-catalog/src/main/java/com/atlas/catalog`, `A` = `Atlas-application/src/main/java/com/atlas/application`. 아래는 당초 구현 순서다. B의 구현 범위와 조건부 C의 진입 기준을 구분한다.

1. **재현 전용 변경부터 분리.** 기존 `ProductSearchCacheTest`의 `FakeCache.version`은 기본 0이므로 정상 hit 시험은 1부터 시작하고 0은 no-op/단절 전용으로 분리한다. 고정 `Clock`을 테스트 내 가변 시계로 대체한 fixture를 추가한다. 같은 객체에서 시간을 전진시키고 `FakeCache`에 넣은 값과 DB 정답을 비교한다. `Atlas-application/src/test/java/com/atlas/catalog/ProductSearchFreshnessIntegrationTest.java`(신규)는 `CatalogIntegrationTest`의 PostgreSQL fixture 및 실제 Redis 7.4 컨테이너, 테스트 전용 시계·장벽을 사용한다. 무캐시 O와 각 군은 별도 컨텍스트/프로세스로 띄워 싱글턴 시계가 섞이지 않게 한다.
2. **가격 조건 우회.** `C/service/impl/ProductServiceImpl.java`의 기존 검증 뒤, `minPriceWon != null || maxPriceWon != null`이면 버전 조회 전 `searchInTransaction`으로 직행한다. 0도 조건이다. 가시성, 점수·정렬, `limit`, 원본 SQL 2종은 유지한다. 쓰기 취소와 rollback에는 현재 `invalidateAfterCommit` 의미를 보존한다.
3. **조건이 없을 때만 순위 재사용.** `C/service/CatalogReadCache.java`의 기존 `getOrLoad` 계약으로 로더가 `ProductListingPage`의 상품 메타와 빈 `variants`만 반환하도록 하고, v2 전용 키로 기존 값과 격리한다. `toListings`에서 메타 조립과 SKU 조립을 분리한다. 로딩·hit 뒤 공통으로 `searchTransactions.execute` 안에서 한 번만 `asOf`를 정하고 [SellerSkuRepository.findAllByProductIdIn](../../Atlas-catalog/src/main/java/com/atlas/catalog/repository/SellerSkuRepository.java)으로 일괄 조회한다. `effectivePriceAt(asOf)`를 재사용해 `CatalogResponse.SellerSku`로 변환하고 기존 상품 순서, SKU ID 정렬을 지킨다. 빈 결과는 즉시 반환한다. 누락·불일치 ID는 캐시를 무시하고 기존 전체 조회 한 번으로 제한한다. no-op·버전 0은 처음부터 원본 한 번이다.
4. **경합 처리.** `A/provider/catalog/RedisCatalogReadCache.java`에서는 v2 순위에 유효 가격을 저장하지 않는다. 버전이 다른 키를 읽지 않고, 선점권을 잃은 로더는 새 결과를 덮어쓰지 않는다. v2는 단일 Redis에서 `GET lock == token`과 세대 일치 후에만 쓰는 원자적 조건부 저장으로 검증한다. 2초보다 느린 조회의 선점권 상실이 반복되면, **가격 없는 순위**에 한해 동일 세대·기존 값 부재 조건부 저장과 순수 우회 비용을 다시 비교한다. Redis 호출을 DB 트랜잭션 안으로 옮기지 않는다.
5. **앞단.** `A/security/PublicReadCacheHeaderWriter.java`의 정확한 검색 경로에서 우선 공유 금지로 반환한다. 상세 정규식으로 흘러가면 안 된다. 다른 공개 API는 기존 정책 유지. `Atlas-application/src/test/java/com/atlas/application/security/PublicReadCacheHeaderWriterTest.java`의 검색 전용 기대와 `provider/catalog/RedisCatalogReadCacheTest.java`(같은 application 테스트 루트)의 선점권·재접속 기대를 각각 검증한다. HTTP 경로·필드·오류·상태 코드, DB 스키마·마이그레이션 변경 없음.
6. **C 진입 시에만** `C/repository/ProductRepository.java`에 활성 결과 집합에 한정하지 않은 `nextSaleBoundary(asOf)`를 추가한다. `seller_sku`의 미래 시작 및 종료를 각각 `MIN` 후 더 이른 값으로 선택한다. 순위·경계·SKU가 같은 읽기 스냅샷을 쓰도록 전용 읽기 격리와 실행 계획을 확인한다. `CatalogReadCache`와 어댑터의 신규 내부 값에 `asOf, validUntil, page, generation`을 묶는다. `validUntil=min(asOf+jitteredTTL, nextBoundary)`, 시각 미확정이면 저장 금지. 저장 직전 잔여 ms를 내림하고 1ms 미만은 포기하며, 모든 hit와 follower도 `now < validUntil`을 재검사한다. 선점·세대 검사와 만료를 원자화하고 늦은 쓰기를 차단한다. 무효화 누락이나 복제 지연을 배제하지 못하면 C를 기각하고 B로 돌아간다. 인덱스나 새 테이블은 실행 계획·쓰기 비용 측정 전 추가하지 않는다.
7. **하네스.** [run-catalog-cache.sh](../../load-tests/run-catalog-cache.sh)에 명시적으로 선택하는 경계 모드를 추가한다. [기존 mix.js](../../load-tests/catalog-search/mix.js)는 상태와 배열 길이만 보는 대조용이다. `load-tests/catalog-search/sale-boundary.js`, `sale-boundary.sql`, `compare-boundary.py`(같은 디렉터리, 모두 신규)로 아래 데이터·요청 기록·판정기를 구현한다. [기존 nginx](../../load-tests/evidence/exp159/nginx.conf)는 두 앱을 연결할 뿐 캐시가 없다. `load-tests/compose-sale-boundary.yaml`(신규 override)로 [2대 구성](../../load-tests/compose-global-load-shedding.yaml)에 실제 `config/nginx/catalog-cache.conf.template`을 마운트한 별도 edge를 두고, `ATLAS_CACHE_UPSTREAM=nginx:8080`으로 설정한다. 원본 경로는 기존 nginx, 공유 경로는 추가한 edge다. A에서 `X-Cache-Status: HIT`를 먼저 증명한다.

## 5. 구체적 시나리오와 판정표

입력은 UTC 합성 데이터다. P의 SKU a는 12,000→9,000원, b는 15,000원 고정, Q는 9,500원이다. 같은 검색어에서 P가 Q보다 먼저 오도록 점수 차이를 만들고 O에서 확인한다. S=2026-12-17T01:00:00Z, E=S+60초, ε=1µs. 한 셀에서는 같은 데이터·같은 판정 시각을 쓴다.

| 종류 | 입력·순서 | 기대 결과·불변식 | 관찰 |
|---|---|---|---|
| 정상·무필터 | S−ε에 K=5 예열 → S → E−ε → E → E+ε | 순서 고정, a는 12,000→9,000→9,000→12,000→12,000, b는 항상 15,000 | ID·변형별 가격·일괄 SQL 수 |
| 빈 결과 진입 | Q 없는 셀에서 상한 10,000, S−ε 두 번 → S, S+ε → E | `[] → [P] → []`. a가 일치해도 b까지 표시 | 누락·초과 포함 건수, 버전 |
| 상위 K 교체 | Q 포함, K=1, 상한 10,000. S 전후 및 E 전후 조회 | Q→P→Q. K=5, 20 및 최소·최대 모두 9,000, 하한만 10,000도 반복. 한 SKU라도 충족하면 포함 | 첫 순위 차이, SQL 변형별 집합 |
| 범위 오류·공유 금지 | min > max, 미지원 매개변수, 인증·쿠키, 오류 응답 | 기존 검증·오류 유지, 공유 HIT 없음. 목록·상세 계약 유지 | 응답 상태·Cache-Control·Vary |
| 부분 실패·순서 역전 | 앱 A가 S−ε에 로드 후 중지 → 2초 초과 → 앱 B가 S 뒤 재조회 → A 복귀 | 이전 로더가 새 가격을 덮지 않음. 다음 동일 요청이 정답. 만료 리더는 새 잠금을 해제하지 않음 | 잠금 토큰 일치 여부, 저장 거절, 후속 hit |
| 경합·재시도 | 두 앱 합산 32개 동시 miss, 같은 GET 반복, 120ms 대기 초과 유도 | 대기 실패 후 원본으로 수렴, 검색 쓰기 효과 0. 리더 1건을 무조건 가정하지 않음 | leader/wait/fallback, DB 횟수, p99 |
| 할인 취소·rollback | S 뒤 할인 취소하고 커밋한 경우와 강제 롤백한 경우 분리 | 커밋 후 12,000, 롤백 후 9,000. 이전 주문 `OrderItem.unitPriceWon()`은 고정 | 버전 증분, Cart 가격, 주문 전후 행 |
| 단절·복귀 | Redis 연결 0.2초 초과 → 단절 중 할인 변경 → 1초 뒤 복구 → 캐시 키 유실·재기동 | 오래된 유효 가격 재사용 없음. 새 버전 확보 전 우회. 원본도 실패하면 기존 오류를 전달 | 오류·fallback·재연결·잘못된 가격 |
| 재배포·앞단 | v1을 예열한 채 v2 투입 → 구 버전 응답 지연 → 새 인스턴스로만 전환 | v2가 v1을 읽지 않음. 전환 중 구 버전은 별도 집계. 마지막 구 응답과 앞단 만료 뒤 재검증 | 응답 세대·HIT·마지막 오차 시각 |
| 대량·장애 | 광범위 질의와 동시 할인, 원본 지연·장애로 15초 읽기 한도 접근 | 오류를 정상 빈 값으로 대체하지 않음. stale 제공·중복 집계 금지 | 완료·drop·5xx·DB CPU·pool 대기 |

## 6. 측정 조건과 명령

### 실험 설계

- 독립 로컬 환경, JDK 25, 두 앱 각 풀 20, 동일 PostgreSQL·Redis와 nginx. `load-tests/seed-catalog-read.sql`의 200 seller × 500 product × 2 SKU = 100,000상품·200,000 SKU. 이 시드는 재고가 없으므로 주문 불변식은 별도 통합 fixture로 검증한다. 측정용 SQL은 행을 추가하지 않고 결정적 ID의 기존 SKU 가격·창만 갱신한다. 키워드별 K와 대상 SKU가 바뀌는지 O로 사전 대조한다.
- **추정 입력:** seed 1335, 기존 스크립트의 8개 질의를 같은 순환 순서로 재생한다. `i % 8`로 검색어, `floor(i/8) % 10 < 3`으로 가격 필터를 배정해 특정 질의에만 필터가 몰리지 않게 한다. 광고성 매출 등 외부 분포 가정 없음. 각 키 4회 예열 제외, 측정 시작 +45초/105초에 시작·종료. 실제 시계 오차를 기록하고 전환 주변은 별도 고정 시계 시험과 대조한다.
- **추정 표본:** 경로별 독립 실행으로 원본/앞단 각각 30건/s × 180초 = 5,400회 제안, 24 VU 고정(기존 `mix.js`는 최대가 3배이므로 신규 하네스에서 사전/최대 둘 다 고정). A/B 순서 AB, BA, AB 최소 3쌍, O는 각 질의·필터·시간 구간마다 별도 재생한다. C는 필요할 때만 BC, CB, BC로 추가한다. 동일 데이터 복원, 캐시 격리, 동일 이미지 자원 제한·GC·pool·read pool 비활성, 다른 실험과 동시 실행 금지. 시간 편차·에러가 드러난 실행을 삭제하지 말고 무효 원인과 재측정 번호를 남긴다.
- 요청별 `run, arm, route, seq, queryIndex, min, max, start, asOf, end, status, layer, orderedIDs, SKU prices`를 로컬에 기록한다. 사전 생성한 O의 시간 구간별 정답과 비교한다. 정답 생성 쿼리는 부하 창에서 제외한다. 경계 ±1초는 100ms 간격의 별도 저부하 탐침으로 확인하고 마지막 오차까지의 관측 지속 시간과 다음 정상까지의 상한을 함께 표기한다.
- 기존 [RequestCorrelationFilter](../../Atlas-application/src/main/java/com/atlas/application/filter/RequestCorrelationFilter.java)는 `X-Request-ID`를 직접 발급하고 MDC에 `requestId`를 둔다. 신규 `load-tests/catalog-search/trace-fixture.py`로 격리한 A/O/B 소스 사본에만 동일 계측을 적용한다. `find`의 hit·miss와 `getOrLoad` 최종 경로(첫 hit, 대기 hit, leader, fallback)를 구분하고, `searchInTransaction`의 `asOf` 및 B 재조립 시각을 MDC와 묶어 로컬 JSONL로 남긴다. 값 저장은 키·내용의 실행별 해시, 저장 시각, 생산자 ID와 묶어 A hit의 원래 가격 시각을 복원한다. A hit의 **정답**은 저장 때가 아니라 이번 요청의 조회 시각이고, B의 정답은 일괄 가격 판정 시각이다. 앞단 HIT는 원본이 새로 실행되지 않으므로 응답의 기존 ID로 최초 충전 기록을 찾고 각 소비자의 `seq/start`로 다시 판정한다. 공개 응답 필드는 추가하지 않는다. 같은 값의 연속 충전으로 원본이 모호하거나 시계 오차 구간이 경계에 닿으면 미분류로 남기고 해당 셀을 다시 잰다. 합계 카운터로 요청별 지연을 역산하지 않는다.
- 불일치율 = 불일치 응답 / 비교 가능한 200 응답. 완료율 = 정답인 200 / offered. drop = 미시작 / offered. 시작했지만 미완료·오류·시계 미확정도 별도 분모로 보존한다. p50/p95/p99는 군·hit/miss·필터별 요청 단위로, 반복간에는 쌍별 차이와 최솟값·중앙값·최댓값으로 보고한다. 오차 0건도 표본 한정이다.
- 기준선에 전환 대상·실제 HIT가 없거나, 짝 간 데이터 해시·도착률 설정이 다르거나, 관측 유실·다른 부하 개입이 있으면 무효다. 목표 미달은 무효가 아니라 실패다. 100% 필터 스트레스에서 실패한 한계를 대표 30% 통과와 섞지 않는다.

### 현재 실행 가능한 회귀 명령

워크트리 루트, JDK 25·Docker 준비 후 실행한다. 아래 **모든** 빌드·검증·부하는 이번 구현 단계에서 **실행하지 않음**. 실행 결과가 아니라 후속 검증 절차다.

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

```sh
./gradlew :Atlas-application:test --tests '*ProductSearchFreshnessIntegrationTest' --rerun-tasks
./gradlew clean check
export ATLAS_MEASURE_LOCK="$(git rev-parse --path-format=absolute --git-common-dir)/../.omp/scripts/measure-lock.sh"
test -x "$ATLAS_MEASURE_LOCK" || exit 1
export SALE_BASE_REF=5d9d63ac27686c341274003c651ff2b2214ff9a0
export LOAD_OUT="$PWD/.local/out/issue-1335/$(date -u +%Y%m%dT%H%M%SZ)"
SALE_MODE=boundary SALE_ARMS=O,A,B SALE_SEED=1335 SALE_PAIRS=3 SALE_FILTER_PCT=30 LOAD_RATE=30 LOAD_DURATION=180s SEARCH_VUS=24 bash load-tests/run-catalog-cache.sh
python3 load-tests/catalog-search/compare-boundary.py --input "$LOAD_OUT" --edge-grace-ms 1000
```

`SALE_MODE=boundary` 진입점은 기존 `trap`과 스택 기동 **전**에 분기한다. `ATLAS_MEASURE_LOCK`의 acquire·guard·heartbeat·release를 적용하고 run별 독립 compose 프로젝트·포트·이미지명을 사용한다. 실패 시 해당 run 소유 자원만 종료한다. 측정 잠금은 acquire·heartbeat·release 호출에 `ATLAS_MEASURE_NO_DOCKER=1`을 붙여 호스트 전체 볼륨 정리를 막는다. `docker ps` 성공과 동일한 Docker 컨텍스트를 먼저 확인하고 `env -u ATLAS_MEASURE_NO_DOCKER "$ATLAS_MEASURE_LOCK" guard "$TAG"`로 실제 소유 라벨을 검사한다. 타 작업·소유권 불명·잠금 부재 시 중단한다. 주기적 heartbeat와 종료 시 소유 태그 확인을 유지하며 전역 prune은 금지한다. `SALE_FILTER_PCT=0` 및 `100`으로 별도 출력 경로에서 민감도를 측정한다.

## 7. 실패 시 조치·관측·완료 조건

- **관측:** `atlas.catalog.read_cache.{hit,miss,error,invalidate}` 및 `singleflight.{leader,wait,fallback}`의 구간 차이, `pg_stat_statements`의 검색·SKU SQL 실행 수(미설치 시 시험 전용 쿼리 카운터), 앱 CPU·GC·획득 대기, `X-Cache-Status`를 수집한다. `grafana/dashboards/atlas-catalog-cache.json`에 원본 우회 이유와 만료 쓰기 거절을 분리한다. 신규 지표는 `reason=filter|expired|generation|lock_lost|unavailable` 등 유한한 값만 허용한다. 검색어·인증 헤더·원문 키 대신 시나리오 번호와 임의 trace ID를 사용한다.
- **중단/복구:** 기준 위반 1건도 해당 셀을 보류한다. 먼저 앞단에서 검색만 조회·저장 우회 → `ATLAS_CATALOG_CACHE_ENABLED=false`로 차례로 재기동 → readiness와 O를 대조한다. 이전 응답이 남은 동안 공유를 다시 켜지 않는다. DB 과부하 시 추가 유입을 줄이고 기존 오류 계약을 유지한다. 전체 Redis 삭제, stale 강제 제공, 주문 재가격 산정 금지. C 문제는 B로, B 문제는 우회 유지 후 이전 빌드로 복귀한다.
- **의존성:** 별도 로컬 작업 `f0b2da1e`는 기준 SHA에 포함되지 않았다. 통합될 경우 `ProductServiceImpl`의 시각·캐시 계약을 재확인하고 비교군을 모두 다시 고정한다. 선행 코드 없음. #1336과 `ProductSearchReadPoolConfiguration`·동일 DB·측정 자원을 공유하므로 이 실험에서는 전용 풀과 복제본을 끈다. #1337의 교체 부하와 동시 실행 금지. #1170 쓰기 무효화, #1176 동시 miss, #1326 키 재생성, #1327 통신 정책과 별개다.
- [ ] A·O 차이 또는 반증, 앞단과 원본의 분리 근거, 변경한 테스트와 이유 및 실제 명령·JUnit XML 보관
- [ ] 정답 비교 실패 행, 주문 단가 대조, 시간축과 무효 실행, p95·p99 및 완료 분모를 `.local/out/issue-1335/`에 보관
- [ ] 변경 전후·한계·기각 근거를 [증거 기준](../00-governance/change-evidence-standard.md)대로 새 EXP, 결정한 경우 후속 ADR 및 `docs/operations-guide.md`에 기록. 번호는 통합 직전 중복 확인 후 배정. 새 EXP의 `docs/03-experiments/traffic-audit-2026-12.jsonl` 행과 `python3 load-tests/generate-traffic-inventory.py` 결과를 동기화
- [ ] [PR 양식](../../.github/PULL_REQUEST_TEMPLATE.md)에 실제 확인한 항목과 미측정을 구분. 정상 전환, 캐시 단절, 롤백 및 성능 판정이 모두 남기 전 완료 처리 금지

### 7.1 구현 인계와 편차

- **적용 범위:** `application-sale-freshness.yml`의 `sale-freshness` 프로필에서 후보 B를 켠다. 공개 검색에만 `no-store`를 적용한다. 기본값은 [ADR-0125](../02-decisions/adr/ADR-0125-public-search-shared-cache.md)의 공개 검색 정책과 v1을 그대로 쓴다. 성능 게이트 전에는 운영 기본값·ADR을 바꾸지 않는다. API, 테이블, 마이그레이션 변경 없음.
- **판정 시점:** `ProductServiceImpl.searchInTransaction`은 B에서 가격 조건이 있으면 같은 이름의 읽기 전용 `REPEATABLE_READ` 트랜잭션을 쓴다. 시각 하나만 넘기면 후보 조회와 SKU 조회 사이에 할인 취소가 커밋돼 응답과 범위가 달라질 수 있기 때문이다. 기존 외부 트랜잭션에 참여하면 바깥 격리가 적용되고, 공유 결과는 읽거나 쓰지 않는다. HTTP 검색은 자체 트랜잭션을 연다.
- **무필터:** 순위 miss의 읽기와 최신 변형 조회는 분리한다. Redis 대기 중 연결을 점유하지 않으며 가격은 마지막 일괄 조회에 쓰는 시각으로 정한다. 누락·판매자 불일치 때만 원본 경로 한 번으로 확인한다. SKU가 없는 정상 상품은 빈 변형을 유지하되 반복 조회 비용이 남는다. 무효화 실패에 따른 비공개·상품명 변경의 즉시성은 보장하지 않는다.
- **펜싱:** 기존 v1 계약을 깨지 않고 `CatalogReadCache.getOrLoadRank`에 세대를 명시했다. B에서 세대와 순위를 한 번에 조회하고, 단일 Redis에서 세대·토큰 일치와 저장을 원자적으로 처리한다. B의 세대 유실은 임의 양수로 재초기화해 1로 돌아가는 경우를 피한다. 이는 엄밀한 단조 ID가 아니다. 세대 선점 경합 후 값 자체가 사라지면 A/B 모두 확인할 수 없는 조회를 DB로 돌린다. 클러스터 다중 슬롯 및 영속 복구 시나리오는 범위 밖이다.
- **회귀 코드:** `ProductSearchCacheTest`는 같은 버전의 A/O 양성 대조, B의 빈 결과 진입/이탈과 0원 조건, 일괄 횟수와 잘못된 판매자 복구를 다룬다. `ProductSearchFreshnessIntegrationTest`는 실제 PostgreSQL·Redis fixture로 두 SQL 및 K=1/5/20, 장바구니·범위·1µs, 롤백·미커밋 노출, 세대 유실, 2초 lease 만료와 소유권 교체·대기 만료, 32개 동시 요청 재시도를 다룬다. 32개 요청은 한 서비스 인스턴스에서 경쟁시키고, 두 어댑터의 리더 교체는 장벽으로 별도 제어한다. 서로 다른 두 JVM의 실부하는 아래 하네스로만 확인한다.
- **비교:** [실행기](../../load-tests/catalog-search/run-boundary.py)가 고정 기준 SHA와 커밋된 후보를 각각 격리하고 [요청별 관측기](../../load-tests/catalog-search/trace-fixture.py)를 사본에만 적용한다. `X-Atlas-Probe` 지연이나 로그가 실제 앱에 들어가지 않는다. O의 시간 구간별 48개 정답·대상 ID 교체를 먼저 확인한다. 가격 창은 예열 전에 한 번만 설치한다. 동일한 `SALE_WARM_SECONDS`(기본 120초, 추정) 내 4회 예열 및 사전 수집을 마치지 못하면 모든 군을 더 긴 공통 예산으로 다시 시작한다. 탐침은 경계 정각 시계 오차와 섞이지 않도록 100ms 격자를 25ms 늦춘다(추정). 정각 자체는 고정 시계 시험에 둔다.
- **판독:** `design.json`, `oracle.json`, 각 셀의 `meta.json`, `requests.jsonl`, `trace.jsonl`, 부하의 `k6.json`, `*.prom`, `statements-*.txt`, `cpu-*.txt`가 원자료다. CPU 전후 값은 지속 구간의 CPU 총량이 아니다. [판정기](../../load-tests/catalog-search/compare-boundary.py)는 `joined.jsonl`, `exceptions.jsonl`, `comparison.json`을 만든다. `INVALID`는 재측정, `FAIL`은 오차·오류·부하 한계 조사, `KEEP_BASELINE`은 A 반증 실패, `CANDIDATE_ONLY`는 B 검토 가능일 뿐 채택이 아니다. 0/100%와 30%를 합산하지 않는다. 기한을 걸친 응답, 알 수 없는 생산자, 잘못된 공유, 미완료를 정상 응답으로 바꾸지 않는다.
- **실행하지 않음:** 빌드·JUnit·통합·Docker 기동·k6·분석기 실행 및 성능 측정 전부. 커밋 후 §6 순서로 실행하고 두 앱의 readiness, 지연된 A의 동일 응답 ID HIT, 재배포 중 v1/v2 혼용, 실제 Redis 단절·재연결, 느린 DB·15초 앞단 한도와 주문 단가 불변을 별도 확인한다. 현재 단절은 mock, 세대 소실과 선점 만료는 컨테이너 시험 코드이며 장애 회복을 관측한 것이 아니다.
- **보류 사유:** C는 B의 정확성이 입증되고 대표 부하에서 성능만 반복 실패해야 시작한다. 이 근거가 없으므로 전역 경계 SQL, 새 인덱스, C 저장 형식을 추가하지 않았다. EXP·traffic inventory·채택 ADR도 실측 후 작성한다. §7의 증거 체크리스트는 미완료로 유지한다.

## 8. RDD 기록

**이력서 한 줄 초안(실측 전):** 할인 경계의 예산 내 상품 누락·가격 차이 → 느린 조회와 이중 저장의 영향을 분리해 TTL 단축과 선택 우회를 비교 → 가격 조건 우회와 일괄 단가 조립 우선 → 로컬 10만 상품·30요청/s에서 1초 이후 오표시 0건, p95 300ms 미만 목표(추정).

1. 왜 현재 보이는 상품의 단가만 다시 계산해서는 빈 결과와 상위 K를 복구할 수 없는가?
2. 모든 키를 1초만 저장하거나 다음 전환 시각을 전역으로 계산하면 어떤 부하에서 더 유리한가?
3. 할인 취소 직후 저장소가 끊기고 이전 로더가 늦게 도착하면 어떤 순서로 오표시를 막고 복구하는가?
