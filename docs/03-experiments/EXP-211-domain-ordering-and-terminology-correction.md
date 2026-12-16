# EXP-211 도메인 처리 순서·최신성과 용어 표기 보정 검증

- 상태: 검증 완료(로컬 단위 검증, 통합은 CI 대기)
- 날짜: 2026-12-16
- 관련: [ADR-0190](../02-decisions/adr/ADR-0190-domain-ordering-freshness-and-terminology.md), [도메인별 처리 순서와 조회 최신성](../02-decisions/domain-ordering-and-freshness.md), [용어 표기 기준](../00-governance/terminology.md), [#1318](https://github.com/Neo1228/ATLAS/issues/1318)

## 문제 정의

1. 문서가 `hot SKU`/`핫 SKU`를 관습 용어처럼 사용했지만 국내 사례는 "이벤트 또는 인기 있는 상품", "대기열"이고 엔지니어링에서는 트래픽 집중 대상을 "핫스팟"이라 부른다(REF-173, REF-174).
2. 상품 카테고리 변경이 검색 read model outbox를 기록하지 않아 검색 문서의 카테고리가 낡을 수 있었다.
3. 상품 변경 consumer가 해석 불가한 schemaVersion을 만나면 batch를 되감아 partition 전체가 멎고 뒤의 정상 상품 변경까지 반영되지 않았다.
4. 공개 상품 목록·상세를 read replica 기본 routing에 넣은 이전 변경은 replica lag 중 오래된 상태·가격 노출 위험이 있었다.
5. 알림 이벤트가 중복·DLQ replay로 최신 요청보다 늦게 도착하면 `requestedAt`과 무관하게 새 action token을 발급해 최신 메일 링크를 무효화할 수 있었다.

## 개선 전 상태

기준선 `c70bfcb8` 문서 용어 검색:

```sh
git grep -nE '핫 SKU|hot SKU|Hot SKU|hot-SKU|#핫-sku' HEAD -- README.md docs | wc -l
# 68줄, 34파일
```

상품 카테고리 outbox 회귀 테스트를 먼저 추가하고 실행:

```sh
JAVA_HOME=/opt/homebrew/opt/openjdk@25 ./gradlew :Atlas-catalog:test \
  --tests 'com.atlas.catalog.service.impl.ProductCategoryProductServiceTest' --console=plain
# FAILED: categoryReplacementRecordsSearchReadModelChange
# org.mockito.exceptions.verification.WantedButNotInvoked
# 13 tests completed, 1 failed
```

- `application.yml` 기본 routed transaction 3개: `searchProducts`, `listProductsPage`, `findProduct`.
- `ProductChangeEventConsumer`는 `schemaVersion != SCHEMA_VERSION`에서 `IllegalStateException`을 던지고 `run()`이 batch를 rewind했다.
- `AccountNotificationServiceImpl`은 전달 시 `clock.instant()`로 토큰을 만들어 늦게 온 오래된 요청도 최신 토큰을 대체했다.

## 변경 후 상태

- 문서 용어: 34개 문서 68줄의 `hot SKU`·`핫 SKU` 산문을 `인기 상품`으로 교체하고 [용어 표기 기준](../00-governance/terminology.md)에 한국어 사례와 코드 식별자 유지 규칙을 추가했다.
- 상품 카테고리 변경: `ProductServiceImpl.updateProductCategories`가 같은 transaction에서 `ProductChangeEventRepository.record`를 호출한다.
- 상품 변경 consumer: 모르는 schemaVersion은 DLQ로 보내고 parse 가능한 나머지 레코드를 계속 `search.index`에 넘긴다.
- 공개 상품 routing: 기본 `routed-transactions`를 `searchProducts` 1개로 제한하고 목록·상세는 primary DB를 유지한다.
- 알림 토큰: `ActionTokenIssuer.issueForRequest`가 `requestedAt`을 `account_action_token.created_at`으로 기록하고, 같은 계정·목적의 최신 토큰 생성 시각보다 오래된 요청이면 새 토큰을 만들지 않는다.

## 검증과 결과

| 검증 | 명령 | 결과 |
|---|---|---|
| 문서 용어 검색 | `rg`로 `README.md`와 `docs` 검색 | 9줄. 모두 문제 정의·결정·검증 기록이고 문서 산문 사용 0줄 |
| 카테고리 outbox 회귀 | `./gradlew :Atlas-catalog:test --tests '...ProductCategoryProductServiceTest'` | 13 tests 통과 |
| 알림 토큰 순서 단위 | `./gradlew :Atlas-account:test --tests '...ActionTokenIssuerTest'` | 2 tests 통과 |
| 컴파일 + 테스트 컴파일 | `./gradlew :Atlas-account:compileJava :Atlas-application:compileJava :Atlas-catalog:compileJava :Atlas-application:compileTestJava` | 통과 |
| 문서 lint | `npx markdownlint-cli2@0.24.0` 변경 문서 40개 | 0 issues |

추가한 CI 대상 회귀 시나리오:

- `ProductChangeEventConsumerIntegrationTest`: future schemaVersion 레코드가 같은 batch 뒤의 정상 version event를 막지 않고, 해당 product만 read model에 반영되지 않음.
- `AccountNotificationOutboxIntegrationTest.staleNotificationEventDoesNotReplaceNewerActionToken`: 더 최신 토큰이 있는 상태에서 오래된 `requestedAt` 이벤트를 전달하면 `skipped`이고 메일 수가 늘지 않음.

## 변경 증거

- [ADR-0190](../02-decisions/adr/ADR-0190-domain-ordering-freshness-and-terminology.md) 개선 전후 표
- [도메인별 처리 순서와 조회 최신성](../02-decisions/domain-ordering-and-freshness.md) 도메인 계약표
- [변경 증거 기록 기준](../00-governance/change-evidence-standard.md)

## 한계

- 이번 검증은 코드·설정·문서 계약 검증이며 새 부하·장애 실험이 아니다. 성능 개선 배수는 주장하지 않는다.
- 로컬 Docker 데몬이 내려가 있어 Testcontainers/Kafka 통합 테스트 2건은 로컬에서 실행하지 못했다. 컴파일까지 확인하고 PR CI에서 실행 결과를 확인한다.
- 코드 식별자·API 필드·파일명의 `hotSku`/`hot-sku`는 호환성을 위해 유지했다.
- read replica lag, Kafka rebalance, queue age 운영 분포는 실제 운영 환경 측정이 남아 있다.
