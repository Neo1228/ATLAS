# #1344 서버 간 환율 인계 후에도 마지막 정상 조회의 사용 기한 보장

- 상태: 로컬 구현, 단위 검증 및 실제 DB 후보 시험 완료, 운영 적용 보류
- 검증 결과: [EXP-229](../03-experiments/EXP-229-fx-freshness-handoff.md), 기준선 H1과 H2 실패, 후보의 F01~F12 통과
- 추적: Refs #1344, [이슈 원문](https://github.com/Neo1228/ATLAS/issues/1344), `main@5d9d63ac27686c341274003c651ff2b2214ff9a0`
- 기준 경로: `issue/1344-fx-freshness-handoff` 워크트리 루트
- 구분: 아래 설계는 기준선 분석과 사전 계획, 실제 실행 결과를 제외한 표본과 지연은 **추정**

## 구현 결과와 계획 대비 차이

- 반례 커밋: `9b034b72feedad77a0362964170ef1843ec64270`, H1과 H2 모두 만료값 반환으로 실패
- 구현 커밋: `36553780862682008b839e6bbfed200d4e4a643a`, 결제 모듈 126건과 앱 계약 49건 통과
- 시간원: 후보의 벽시계 의존성 제거, 기준선만 시계 편차 주입, 후보는 단조 시계 사용
- 공유 대기: 절대 tick 대신 기준 tick과 경과 허용량으로 같은 만료 경계 표현
- 시험 경계: 합성 주문과 전용 ECOS 대역으로 F01~F12 구성, 공통 시험 파일 2개 양쪽 컴파일 확인
- 판정기: 합성 입력 4건 통과, 실제 성능이나 주문 처리 수치와 별개
- 첫 검증 보류: 타 작업의 Testcontainer로 측정 잠금 확인 2회 모두 종료 코드 6
- 후속 검증: 실제 DB 후보 1회와 Grafana 진단 1회 완료, 6쌍의 정상 적중 지연 측정 보류
- 실행 조건: 다른 측정 종료, 전용 측정 잠금 및 실제 환경 확인 명령의 종료 코드 0

## 목적

**문제:** 마지막으로 확인한 환율을 다른 서버가 넘겨받았다는 이유만으로 사용 기한이 늘어나면, 멈춰야 할 신규 결제가 오래된 금액으로 시작될 위험이 생긴다.

신규 결제에는 “지금 고정해도 되는가”를 묻고, 이미 금액을 고정한 결제에는 “그때의 금액을 그대로 쓰는가”를 묻는다. 두 질문을 섞으면 장애를 고치다가 기존 결제나 환불을 다시 계산하게 된다.

**성공 기준**: 새 정상 조회 없이 마지막 성공 후 600초를 넘긴 값의 **반환, 신규 고정, 그 값에 기반한 새 외부 주문 및 승인 요청**이 각 0건이다. 시간 근거가 명확히 600초이고 마지막 정상값의 사용 조건이 맞으면 허용한다.

정상 조회가 다시 성공하면 신규 시도만 새 기준을 적용한다.

**범위 밖(Non-goals)**: 고시일 정책, 환산 반올림, 환불 규칙, 예전 결제 재산정, 지급 승인 정책, 실제 자금 이동, 새 인프라, 여러 서버의 외부 호출을 전역 한 번으로 제한하는 기능. 실제 결제사와 환율 제공자에는 접속하지 않는다.

**구현 난도**: 짧게 잡으면 정상 결제도 막히고, 길게 잡으면 실패 중 오래된 금액을 허용한다. 서로 다른 시계에서 나온 시각, 이전 갱신 실패의 늦은 반영, DB 행 잠금과 이미 확정된 시도를 한 시험에서 분리해야 한다.

## 변경 범위와 추적

| 근거 | 적용할 계약 |
|---|---|
| [FR-002·FR-017·BR-010·INV-007·INV-014](../01-requirements/requirements-index.md), [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md) | 유효한 환율이 없는 신규 결제 차단, 기존 금액 유지 |
| [ADR-0051](../02-decisions/adr/ADR-0051-payment-fx-cache-single-flight.md), [D-109·D-278·D-290](../00-governance/decision-log.md), [ADR-0196](../02-decisions/adr/ADR-0196-failure-propagation-isolation.md), [ADR-0185](../02-decisions/adr/ADR-0185-event-dlq-shared-fx-and-expiry-cursor.md) | 정상 및 장애 재사용 기준 분리, PostgreSQL 구현 우선 |
| [EXP-041](../03-experiments/EXP-041-payment-external-fx-dependency.md), [EXP-207](../03-experiments/EXP-207-event-dlq-shared-fx-admission.md), [EXP-217](../03-experiments/EXP-217-failure-propagation-verification.md) | 기존 시험과 600초 인계 시험의 검증 범위 분리 |
| [운영 가이드](../operations-guide.md), [실제 provider 시험 규칙](../../load-tests/REAL_PROVIDER.md), [변경 증거 기준](../00-governance/change-evidence-standard.md) | JUnit 안에서만 HTTP 대역 사용, 운영 수치 제외 |

유효한 환율이 없으면 신규 결제를 멈춘다. 결제, 재시도, 환불은 이미 저장한 금액과 통화를 사용한다.

외부 호출을 DB 트랜잭션 안으로 옮기지 않는다.

짧은 정상 재사용과 장애 시 한시 재사용을 구별한다. 실제 구현의 공유 행은 PostgreSQL이다.

다른 문서의 저장소 명칭이나 장애 시 즉시 실패 문구보다 현재 분기를 우선 확인한다.

과거 조회 횟수, 공유 행 사용 단위시험, 장애 전파 점검이다. 인계 후 600초 경계와 신규 저장 시각의 다중 인스턴스 검증을 대신하지 않는다.

실험용 HTTP 대역은 JUnit 계약, 통합시험에서만 사용한다. 과거 부하용 결제 대역을 복원하지 않는다.

운영 용량, 고객 영향 수치가 아니라 통제된 재현 근거를 남긴다.

### 사실(Fact): 기준 코드의 값 출처

**1) 기본 기간과 대기**: [설정](../../Atlas-application/src/main/resources/application.yml)의 `atlas.payment.fx.cache-ttl=PT60S`, `max-stale=PT10M`, `failure-backoff=PT15S`가 기본이다. [CachingExchangeRateProvider](../../Atlas-payment/src/main/java/com/atlas/payment/provider/exchange/CachingExchangeRateProvider.java)의 정상 판정은 나이 **60초 미만**, 장애 시 사용은 **600초 이하**다.

대기 시간은 ±20% 무작위 조정(기본값 계산 12~18초)이며 기한을 늘리는 값이 아니다.

**2) 공급자 고시일**: [BokEcosExchangeRateProvider](../../Atlas-payment/src/main/java/com/atlas/payment/provider/exchange/BokEcosExchangeRateProvider.java)와 [FrankfurterExchangeRateProvider](../../Atlas-payment/src/main/java/com/atlas/payment/provider/exchange/FrankfurterExchangeRateProvider.java)는 고시일 나이가 7일을 초과하면 걸러낸다. 미래일 판정은 각각 서울 기준 오늘 이후와 UTC 기준 내일 이후로 다르다.

연결/읽기 기본 설정은 2초/3초다. `asOfDate`는 고시일이지 정상 조회 시각이 아니다.

**3) 공유 행과 시간원**: [V64](../../Atlas-application/src/main/resources/db/migration/V64__payment_fx_quote.sql)의 `payment_fx_quote`는 `id=1` 한 행이다. [ExchangeRateQuoteRepository.find](../../Atlas-payment/src/main/java/com/atlas/payment/repository/ExchangeRateQuoteRepository.java)는 `fetched_at`, `retry_not_before`와 `clock_timestamp() AS db_now`를 [SharedExchangeRateQuote](../../Atlas-payment/src/main/java/com/atlas/payment/persistence/projection/SharedExchangeRateQuote.java)로 돌려준다.

`saveSuccess`의 충돌 갱신은 쓰는 순간 DB 시각을 새 성공 시각으로 쓰고, `saveFailure`는 성공 세대 확인 없이 id=1의 대기를 갱신한다. 실패 갱신이 0행인 조건의 하나는 행 부재다.

**4) 조회 순서와 실패 분기**: `latestUsdKrwRate`는 로컬 확인→`refreshLock` 획득→로컬 재확인→공유 행 확인→외부 조회 순이다. `rememberShared`는 `min(ageMillis, ttl.toMillis())`로 나이를 잘라낸다.

`cached`, `cachedAt`, `retryNotBefore`는 별개의 volatile 필드다. 외부 실패 시 로컬 값이 먼저이고, 이어서 외부 호출 전의 `shared.dbNow`를 다시 본다.

공유 조회는 내부 try 앞이고 성공 저장은 delegate 호출과 같은 try라 저장 실패까지 조회 실패로 분류될 여지가 있다.

**5) 환산과 응답**: [FxConversionService.convertKrwToUsdCents](../../Atlas-payment/src/main/java/com/atlas/payment/service/impl/FxConversionService.java)는 `KRW ÷ 환율`을 소수 둘째 자리 HALF_UP으로 계산한다. [FxResponse](../../Atlas-payment/src/main/java/com/atlas/payment/dto/response/FxResponse.java)의 quote에는 금액, 출처, 고시일만 있고 유효 시각 정보는 없다.

**6) 신규 금액 고정**: [PaymentServiceImpl.performPhase → ensureFxSnapshot](../../Atlas-payment/src/main/java/com/atlas/payment/service/impl/PaymentServiceImpl.java)는 승인 단계이면서 외부 주문 ID가 없을 때, 기존 스냅샷을 먼저 확인한다. 변환은 잠금 밖에서 하며, 그 뒤 [findWithLockByAttemptId](../../Atlas-payment/src/main/java/com/atlas/payment/repository/PaymentAttemptRepository.java)로 행을 잠그고 금액 재확인 후 [PaymentAttempt.setFxSnapshot](../../Atlas-payment/src/main/java/com/atlas/payment/persistence/entity/PaymentAttempt.java)을 호출한다.

현재 변환 뒤 잠금 대기 시간은 quote의 유효성에 반영되지 않는다. 외부 `reservePhase / psp.perform`은 이 다음이다.

**7) 기존 환불과 오류**: [PaymentRefunds](../../Atlas-payment/src/main/java/com/atlas/payment/service/impl/PaymentRefunds.java)는 기존 고정값으로 누적 환불 센트를 산출한다. [PayoutDispatchApprovalService](../../Atlas-application/src/main/java/com/atlas/application/service/payout/PayoutDispatchApprovalService.java)도 `latestUsdKrwRate`를 호출하므로 기존 조회 인터페이스는 보존한다.

[GlobalExceptionHandler](../../Atlas-application/src/main/java/com/atlas/application/exception/GlobalExceptionHandler.java)의 `PAYMENT_PROVIDER_UNAVAILABLE`은 503, `Retry-After` 1~3초다. 캐시 재조회 대기 15초와 같은 값이 아니다.

## 근거와 설계

### 가정(Assumption)과 첫 실패 시험

| 가설과 코드상 이유 | 주입, 반증 절차 | 통과 조건 |
|---|---|---|
| H1 인계 직후 나이 감소 | 599초 인계 후 601초에 조회 실패 | 599초 허용, 601초의 이전 값 차단 |
| H2 외부 대기 중 나이 누락 | 599초에서 2초 대기 후 조회 실패 | 반환 직전의 601초 기준으로 차단 |
| H3 검사와 저장 사이 만료 | 599초 변환 뒤 결제 행 잠금 2초 | 미고정 시 저장과 외부 요청 각 0건 |
| H4 지연 공유 쓰기의 세대 역전 | B 성공 뒤 A의 지연 쓰기 | B의 값과 대기 유지 |
| H5 동시 접근의 값과 시각 혼합 | 다른 세대의 읽기와 게시 교차 | 같은 세대의 원자적 반환 |

**H1**: A의 성공을 T0으로 두고 B가 T0+599초에 대기 중인 공유 행을 읽는다. T0+601초에는 공유 대기를 끝내고 delegate를 실패시킨다.

기존 계산상 `min(599,60)+2=62초`, 실제 601초다. B가 599초에는 사용하되 601초에는 이전 값을 반환하지 않는다.

기한 초과 뒤 새 조회 성공은 허용한다.

**H2**: 로컬은 비우고 공유 나이 599초, 재시도 대기를 두지 않는다. delegate 안에서 가상 시계 2초 전진 후 실패한다.

H1과 달리 최초 호출 하나로 재현한다. 호출 전 공유값 시각이 아니라 반환 직전 601초로 차단한다.

**H3**: 599초에 정상 반환받은 변환을 별도 트랜잭션이 잠근 payment_attempt 앞에서 기다리게 한다. 가상 시간 2초 전진 후 잠금을 해제한다.

기존 스냅샷이 없으면 저장, 외부 요청 모두 0건, 다른 요청이 이미 저장했다면 그 금액만 쓴다.

**H4**: A가 이전 행을 읽고 멈춘 사이 B가 새 조회를 성공시킨다. A의 지연 실패 또는 더 오래된 성공 저장을 나중에 실행한다.

성공 저장 전에도 DB 잠금 지연을 준다. B의 값, 시각, 대기를 A가 되돌리지 않는다.

저장 지연만으로 기한이 늘지 않는다.

**H5**: 구환율, 신환율과 성공 시각을 다르게 하고 읽기와 게시를 장벽으로 교차한다. 관찰되지 않아도 현재의 분리 필드가 묶음 원자성을 제공한다고 단정하지 않는다.

한 반환의 값, 시각이 항상 같은 세대이고 재시작은 새 조회 성공으로 세지 않는다.

### 선택할 대안

**선택**: 로컬에 성공 근거와 경과 시간을 하나의 불변 객체로 저장한다. 공유값을 받을 때 DB가 계산한 나이와 전달 대기를 합치고, 반환 직전과 신규 결제 잠금 뒤 모두 확인한다.

정상 적중에는 추가 SQL이 없다. 시각 증명, 저장 경합이 있을 때만 한정된 재확인 비용을 낸다.

**제외: 매번 공유 행 조회 또는 TTL만 변경**: 매번 공유 행을 다시 조회하는 대안은 새 값을 볼 가능성이 높지만 정상 경로에 DB 의존을 추가하고 조회 직후의 잠금 대기를 여전히 놓친다. 반대로 TTL 단축 또는 `min` 제거만으로는 기존 공유값을 읽은 뒤의 대기와 저장 경합을 해결하지 못한다.

**제외: 장애 중 이전 값 일괄 차단**: 장애 시 오래된 값 전부 거절은 구현이 가장 단순하지만 600초 이내의 유효한 마지막 값까지 거부한다. 사용 기한의 근거가 없을 때만 이 보수적 동작을 쓴다.

## 시각화

```mermaid
flowchart TD
    A["결제 시도"] --> B{"이미 금액을 고정했나?"}
    B -- 예 --> C["저장한 금액과 출처 유지"]
    B -- 아니오 --> D["한 세대의 값과 나이 근거 확인"]
    D --> E{"정상 재사용 가능?"}
    E -- 예 --> H["반환 직전 나이 재검증"]
    E -- 아니오 --> F{"유효한 재시도 대기와 마지막 값?"}
    F -- 예 --> H
    F -- 아니오 --> G["외부 재조회, 트랜잭션 밖"]
    G -- 새 성공 --> I["성공 세대를 조건부 저장"]
    G -- 실패 --> J["기존 근거로 대기 포함 재판정"]
    I --> H
    J --> H
    H -- 초과 또는 불명 --> X["일시 장애, 신규 승인 없음"]
    H -- 유효 --> K["결제 행 잠금 후 다시 읽기"]
    K -- 다른 요청이 고정 --> C
    K -- 미고정 --> L{"고정 직전에도 유효?"}
    L -- 아니오 --> X
    L -- 예 --> M["스냅샷 1회 저장 후 기존 승인 경로"]
```

## 변경 요약과 후속 구현 순서

### 1. 먼저 실패를 기록할 파일과 비교 방법

**단위 반례**: [CachingExchangeRateProviderTest](../../Atlas-payment/src/test/java/com/atlas/payment/provider/exchange/CachingExchangeRateProviderTest.java)에 H1, H2 독립 테스트를 추가한다. `failureBeyondMaxStaleFailsInsteadOfSilentlyUsingOldRates`, `freshSharedQuoteIsUsedWithoutCallingDelegateAcrossReplicas`, `refreshedQuoteAndFailureBackoffArePersistedToSharedCache`, 동시 콜드 시작 시험은 유지한다.

정상값 Q0, Q1을 출처가 아닌 **서로 다른 금액**으로 구분한다. 같은 환율의 재조회 성공도 별도 사례로 둔다.

**환산과 고정값 시험**: [FxConversionServiceTest](../../Atlas-payment/src/test/java/com/atlas/payment/service/impl/FxConversionServiceTest.java)에서 현재 반올림, 부분 환불 격자, null, 0원 거절을 보존하고 신규 시간 증명과 고정 금액을 분리한다. 기존 테스트의 `MutableClock`을 가상 단조 시계와 함께 전진시키되 벽시계 편차만 별도로 바꾼다.

실패 직전, 직후 시각과 대기 난수는 고정한다.

**통합 시험**: 신규 `Atlas-application/src/test/java/com/atlas/payment/FxQuoteHandoffIntegrationTest.java`와 같은 디렉터리 `FxHandoffFixture.java`로 2개 앱의 공개 동작을 먼저 측정한다. 구현에 추가할 메서드에 의존하지 않는다.

기준선과 후보가 공유할 입력, 관찰기를 먼저 고정하고 H1~H5별 실패 여부를 남긴다. 기준선의 실패를 통과로 바꾸려고 기대값을 완화하지 않는다.

### 2. 환율 나이와 대기의 단일 게시

`Atlas-payment/src/main/java/com/atlas/payment/`를 기준으로 한다. 다음 이름은 제안이며 현재 API와 구별한다.

**1) 단일 세대 객체**: `provider/exchange/CachingExchangeRateProvider.java`의 세 volatile을 `volatile Entry` 하나로 바꾼다. 내부 불변 객체에 `quote, ageAtAnchor, anchorTick, retryUntilTick, generation`을 둔다.

성공 세대가 없는 콜드 상태를 허용한다. 한 읽기는 한 참조를 지역 변수로 고정한다.

쓰기는 기존 `refreshLock` 아래에서만 한다. 락 앞, 뒤와 모든 반환 경로를 동일한 판정 함수에 통과시킨다.

`clear`도 같은 락 아래에서 시험용으로만 동작한다.

**2) 단조 경과 시간**: 생산 시간원은 `System::nanoTime`, 단위시험은 주입한 `LongSupplier`다. 경과 시간만 빼며 절대 tick은 저장, 전송하지 않는다.

DB 조회 **직전** tick `m0`, 행의 원 성공 시각 F, 함께 받은 DB 시각 D에 대해 `ageUpper(now) = (D − F) + (tickNow − m0)`. 두 항은 각각 한 종류의 시계만 쓴다.

전달 경로의 일부가 중복 반영될 여지를 둔 보수적 상한이다. 로컬 직접 성공은 **응답 검증을 마친** tick `mS`에서 나이 0으로 시작한다.

동일 세대 재인계로 이미 입증한 나이를 줄이지 않는다.

**3) 나이 판정 경계**: `Duration.compareTo`로 정상 `age < ttl`, 마지막 값 `age <= maxStale`를 구분한다. 초, ms 내림, TTL 절단, `abs`나 음수→0 보정은 금지한다.

정확히 600초는 허용, 600초+1ns는 거부한다. DB 행은 µs 정밀도로 따로 시험한다.

미래 F, 비정상 시간 역행, 오버플로, 시간원 불연속이 탐지되면 근거 없음으로 분류한다. 새로운 정상 조회로 복구하거나 503을 반환한다.

**4) 재시도 대기**: 공유 대기는 `max(0, retryNotBefore − D − (tickNow − m0))`로 남은 시간을 계산한다. 대기 중이라도 한도를 넘긴 값은 사용하지 않는다.

대기 만료, 콜드, 기한 초과는 기존처럼 잠금 안에서 한 요청당 최대 1회 새 조회한다. 실패한 요청의 재귀 재시도는 없다.

정상 응답에는 대기를 지우고, 실패에만 기존 15초±20%를 적용한다. 다른 서버와 중복 외부 조회는 가능하며, 성공값이 전혀 없을 때 대기 요청 전부가 1회 조회로 합쳐진다고 주장하지 않는다.

**5) 값과 시간 증명**: `latestWithValidity()`가 값과 같은 세대의 나이 근거를 지닌 불변 `TimedQuote`를 발급하게 한다. 기존 [ExchangeRateProvider](../../Atlas-payment/src/main/java/com/atlas/payment/provider/exchange/ExchangeRateProvider.java)의 `latestUsdKrwRate()`는 이 경로에서 검증한 값만 꺼낸다.

증명은 응답 DTO가 아니다. 새 세대가 게시되어도 이전 증명의 만료 시각은 그대로다.

### 3. 공유 행의 갱신 순서 보존

**조회와 쓰기 전 시각**: `repository/ExchangeRateQuoteRepository.java`에서 `find`의 기존 투영을 유지한다. 신규 `databaseNow()`는 `SELECT clock_timestamp()` 한 번이다.

정상 외부 조회 후 이 DB 시각 D를 받은 tick을 mR로 재고 `Fwrite = floorToMicros(D − (mR − mS))`를 계산한다. **쓰기 대기 전** 바인드한다.

왕복 중 계산 오차는 늦추지 않고 앞당기는 쪽으로 남긴다. 성공 시각이 불명확하면 공유하지 않는다.

**성공 경합**: `saveSuccess(rate, source, asOfDate, Fwrite, observedFetchedAt) → int`로 변경한다. 최초 관찰이 빈 행이면 `INSERT ... ON CONFLICT (id) DO NOTHING`, 행이 있었다면 `UPDATE ... SET won_per_usd=?, source=?, as_of_date=?, fetched_at=?, retry_not_before=NULL, updated_at=clock_timestamp() WHERE id=1 AND fetched_at=? AND fetched_at < ?`.

마지막 두 바인드는 관찰한 F와 Fwrite다. 시각이 같으면 먼저 기록한 쪽이 이긴다.

이전 세대의 지연 성공이 최신 행을 밀어내지 못하게 한다.

**실패 경합**: `saveFailure(backoff, observedFetchedAt) → int`도 `WHERE id=1 AND fetched_at=?`에서만 대기를 기록한다. 실패로 F를 바꾸지 않는다.

관찰했던 행이 없으면 쓰지 않는다. 늦은 실패 또는 동시 성공으로 변경 건수가 0이면 **한 번만** 행을 다시 읽고 유효한 승자를 사용한다.

다른 응답이 이긴 세대를 무한 재저장하지 않는다. 재조회 실패 시 독립적으로 증명 가능한 로컬 성공만 허용한다.

**원격과 DB 장애 분리**: 원격 조회 실패와 JDBC 실패를 별도 처리한다. 조회 불가 시 근거가 남은 로컬 또는 새 외부 성공만 사용하고, 저장 실패를 delegate 실패로 오인해 옛 값으로 덮거나 대기를 기록하지 않는다.

저장 응답이 유실되면 다음 조회에서 실제 행을 대조하며 성공 시각을 다시 시작하지 않는다. DB 전체 장애라면 결제 자체의 저장 실패를 숨기지 않는다.

트랜잭션을 잡고 HTTP 요청을 보내지 않는다.

**스키마 유지**: 스키마, 인덱스, 마이그레이션 변경 없음. V64의 `numeric(18,6)`과 결제의 `numeric(20,10)`은 그대로다.

F를 버전으로 쓰려면 운영 중 행을 삭제하거나 과거 F로 덮지 않아야 한다. 이전 바이너리가 쓰는 동안에는 이 전제가 깨지므로 배포 절차에서 분리한다.

기존 저장소 모의 객체의 메서드 서명, 0/1행 응답을 새 계약으로 맞추고 실제 경합은 PostgreSQL로 검증한다.

### 4. 신규 결제 금액 고정 직전 재검증

**1) 환산 서비스**: `service/impl/FxConversionService.java`에 `prepareKrwToUsdCents(long)`를 추가한다. 기존 `FxResponse.FxConversion`과 같은 환율, 센트에 유효성 확인 동작을 붙인 모듈 내부 계산 결과를 반환한다.

`CachingExchangeRateProvider`를 직접 주입하고 `convertKrwToUsdCents`는 기존 반환형을 유지한다. `FxConversionServiceTest`의 중첩 클래스에 있는 `caching`과 `MutableClock`을 바깥 시험 클래스로 옮기고 직접 람다를 주입하던 3곳에 적용한다.

null, 잘못된 금액과 시간 초과 예외를 섞지 않는다.

**2) 기존 금액 우선**: `service/impl/PaymentServiceImpl.ensureFxSnapshot`에서 기존 값이 있으면 즉시 반환한다. 없을 때만 트랜잭션 밖에서 계산한다.

행 잠금 획득 후 이미 다른 요청이 고정했으면 그 값을 유지한다. 그렇지 않으면 총액, 승인 단계, 외부 주문 미생성, 시작 가능 상태를 재확인한다.

시간이 지났으면 `PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE`로 중단한다. 행 잠금 안에서 재조회, 대기, 보상 호출을 하지 않는다.

**3) 저장 전후 검증**: `setFxSnapshot` 직전과 `repository.saveAndFlush(current)` 직후, **같은 트랜잭션 내부**에서 동일한 증명을 확인한다. 두 번째 확인에 실패하면 예외로 롤백한다.

시험에서 flush 자체를 늦춘다. 제안하는 고정 기준은 마지막 트랜잭션 내 판정이다.

실제 COMMIT까지 무한 대기가 없다는 보장은 아니다. 마지막 판정과 COMMIT 사이에 경계를 넘긴 사례도 따로 계수하고, 존재하면 경계 정책을 결정할 때까지 채택하지 않는다.

**4) 주문과 오류 응답**: [OrderServiceImpl.submitPaymentLocked](../../Atlas-order/src/main/java/com/atlas/order/service/impl/OrderServiceImpl.java)는 앞선 트랜잭션에서 `PAYMENT_SUBMITTED` 및 시도를 준비한다. FX 거절 뒤 행 자체가 없어야 하는 것이 아니다.

`NOT_STARTED`, 스냅샷 없음, 외부 ID 없음과 기존 복구 등록을 확인한다. [OrderController](../../Atlas-application/src/main/java/com/atlas/application/controller/order/OrderController.java)의 `POST /api/orders/{orderId}/payment`가 기존 503과 재시도 헤더를 돌려주는지 별도 계약 시험으로 확인한다.

복구되면 같은 주문을 같은 시도로 재시도한다. 새 주문을 만들거나 이미 고정한 시도를 재환산하지 않는다.

[보안 설정](../../Atlas-application/src/main/java/com/atlas/application/config/ApiSecurityConfiguration.java)의 소유권 검사를 끄지 않는다. 실주문 흐름은 서비스에서 검증하고, 별도 HTTP 오류 계약은 `GlobalExceptionHandlerTest`에서 합성 예외를 입력해 대조한다.

**5) 공유 설정**: 신규 설정 제안: `application.yml`의 `atlas.payment.fx.shared-mode`를 `verified / local-only` 두 값으로 제한한다. 긴급 모드 `ATLAS_PAYMENT_FX_SHARED_MODE=local-only`는 공유 행 읽기, 쓰기만 모두 중지한다.

로컬 성공도 원래 상한을 지킨다. 일반 모드의 기한, 조회 대기, HTTP 계약은 그대로다.

설정이 틀리면 기동을 중단한다. 첫 전환과 복구의 절차는 아래에 둔다.

## 검증

### 시험 환경과 독립 판정값

**1) 가상 시간**: 단위시험 가상 시각 T0을 `2026-12-15T00:00:00Z`로 정한다. B 벽시계만 ±30초 이동하고 단조 경과와 DB 시각은 동일하게 둔다.

외부 실패 전후에 가상 시간을 넘겨서 검증한다. 실제 600초를 기다리지 않는다.

H1의 첫 공유 대기 종료는 T0+600.5초로 둔다. 601초에는 대기까지 끝난다.

대기가 남아 있는 601초도 별도 시험한다.

**2) 전용 DB와 두 앱**: 통합시험은 [AtlasApplication](../../Atlas-application/src/main/java/com/atlas/AtlasApplication.java)을 `SpringApplicationBuilder`로 두 번 기동한다. 독립 컨텍스트, 임의 루프백 포트, 별도 DataSource(각 최대 10), 별도 캐시와 `OwnerLocks`, 한 전용 `postgres:18.6` Testcontainer를 쓴다.

`track_commit_timestamp=on`, `lock_timeout=5s`, `statement_timeout=30s`를 시험 인스턴스에 명시하고 SHOW로 확인한다. DB 자격과 URL은 컨테이너에서 주입한다.

복구, 웹훅 worker는 [FxRateCallCostIntegrationTest](../../Atlas-application/src/test/java/com/atlas/payment/FxRateCallCostIntegrationTest.java)와 같은 설정으로 끄고, 주문, 입장 만료 주기는 PT24H로 둔다. 시계 편차는 시험 전용 BeanFactoryPostProcessor에서 캐시 빈의 Clock 생성자 인자에만 `Clock.offset`으로 주고 주문 만료, 고시일은 건드리지 않는다.

가상 경과를 직접 주입하는 시험은 모듈 단위시험에만 둔다. [기존 단일 컨텍스트](../../Atlas-application/src/test/java/com/atlas/payment/ConcurrentPaymentPreparationIntegrationTest.java)는 소유자 잠금을 공유한다.

[기존 다중 잠금 시험](../../Atlas-application/src/test/java/com/atlas/payment/CrossInstancePaymentRaceTest.java)의 별도 소유자 경합을 보존하되 이 시험에서는 두 캐시도 다른 인스턴스임을 assert한다.

**3) 루프백 대역**: [PayPalIntegrationTestSupport](../../Atlas-application/src/test/java/com/atlas/payment/PayPalIntegrationTestSupport.java)의 `paypalTestProperties`와 같은 로컬 전용 설정을 두 앱에 우선 주입한다. PayPal은 기존 `PAYPAL`, `requireBuyerApproval()`을 사용한다.

ECOS는 해당 시험만의 별도 MockWebServer를 두고 순서별 정상, 지연, 503, 끊김을 응답한다. URL이 루프백이 아니면 전송 전에 실패시킨다.

공용 dispatch나 환경 전역 지연을 바꾸지 않는다. 이 별도 ECOS 서버의 요청은 자체 카운터로 센다.

`exchangeRateRequestCount()`만 보면 빠진다. `resetPayPalStubState`와 `clear()`는 공유 행도 비우는 부작용이 있으므로 인계 도중에는 호출하지 않는다.

**4) 금액과 외부 요청**: Q0=1,332.4, Q1=1,340원/USD, 고시일은 시험 당일 서울 날짜다. 기존 `createOrder`와 같은 상품, 캠페인, 입장, 주문 흐름으로 17,200원 주문을 만든다.

**계산** Q0→1,291센트, Q1→1,284센트. `POST /v2/checkout/orders`와 `POST /v2/checkout/orders/{id}/authorize`, 매입을 각각 `providerCalls()`, `captureRequestCount()` 차분으로 센다.

구매자 승인 전 정상 주문도 authorize는 0이므로 **주문 생성 0**까지 확인해야 차단의 근거다.

**5) 오래된 공유값 주입**: 실제 T0 성공 확인 후 A를 내리고, 시험 DB의 한 행만 `fetched_at=clock_timestamp() - interval '599 seconds'` 등으로 옮겨 긴 무응답 기간을 모사한다. 이 경우 **시각을 주입한 합성 성공**이라고 표시한다.

`RETURNING fetched_at, clock_timestamp()`를 별도 파일로 고정해 이후 재조회, 인계로 덮지 않는다. B는 콜드 시작한다.

실제 599초 재현은 두 앱을 미리 준비해 두고 주입 직후 호출한다. 콜드는 앱 재부팅 시각이 아니라 해당 JVM 캐시에 값이 없음을 뜻한다.

정확한 등호 검증은 가상 시간 전용이다. 재기동 시간으로 경계를 넘기면 실제 나이를 따르며 599초 성공 표본으로 세지 않는다.

**6) 나이의 독립 관찰**: 관찰기에서 외부 성공별 일련번호와 실제 응답 검증 시각, 공유 조회 전후, 값 반환 직전, 결제 행 잠금 획득과 최초 금액 설정, flush 후, 외부 전송을 분리한다. 외부 응답 완료 전후에 독립 DB 시각을 양측에서 표본화해 경과 시간의 하한, 상한을 기록한다.

응답과 반환 시점은 동일 JVM의 단조 차이도 병기한다. 판정 구간이 600초에 걸치면 확정 성공이나 위반으로 세지 않고 가상 시험으로 재현한다.

**후보가 스스로 계산한 나이**를 유일한 판정값으로 쓰지 않는다.

### 테스트 케이스와 실패 경로

아래 숫자는 기존 설정, 계산을 제외하면 **추정 시험 입력, 목표**다. 같은 주문 재요청은 새 주문과 분모를 분리한다.

| ID 및 종류 | 입력 순서 | 기대 결과와 불변식 | 기록할 지표와 근거 |
|---|---|---|---|
| F01 정상 | 55초와 65초의 실 DB 대조 | 기한 내 Q0, 이후 새 성공만 갱신 | 외부 횟수, B 공유 읽기, F와 센트 |
| F02 인계 만료 H1 | 599초 인계 후 600초 경계 | 기한 전 허용, 이후 신규 경로 0건 | 원 나이와 계산 나이, 대기 잔량, 503, Retry-After |
| F03 외부 대기 H2 | 2초 지연과 4초 무응답 | 590초 시작 허용 대조, 599초 시작 차단 | 호출 타임라인, timeout 종류, 타이머, stale 허용, 거부 건수 |
| F04 잠금 H3 | 2초 대기와 5초 초과 잠금 | FX 만료와 DB 시간 초과 분리 | `pg_stat_activity`의 잠금 대기와 실제 대기, DB SQLSTATE, 스냅샷 전이 수 |
| F05 부분 실패 | 2초 flush 지연, COMMIT 응답 유실 | 만료 롤백, 재환산 0건 | 별도 연결 관찰, 최초 전이 감사 행, 주문 금액과 반복 횟수 |
| F06 지연 쓰기 H4 | 정상 쓰기와 뒤늦은 이전 세대 쓰기 | 최신 세대 유지 | 갱신 0/1행, F, updated_at 차이, 재독 횟수 |
| F07 저장 장애 | 공유 행 오류와 저장 응답 유실 | 증명 없는 이전 값 차단 | delegate와 DB 예외 분리, 503/500, 신규 고정 수 |
| F08 경합과 멱등성 | 양 노드 각 4개 동시 제출 | 하나의 결제 시도와 한 번의 고정 | DB 전이, 주문 ID 수, 금액, 주문 생성/승인/매입 단계별 횟수 |
| F09 재기동과 배포 | 세 가지 시계 편차와 모드 교차 | 마지막 정상 시각 유지 | 인계별 나이, 모드, F, 앱별 외부 호출 수 |
| F10 복구와 환불 | 거절 후 정상 회복 및 기존 환불 | 새 시도만 새 금액, 기존 금액 유지 | 저장 전후 동일성, 환불 합, 신규/기존별 외부 조회 수 |
| F11 동시 읽기 H5 | 독자 8개, 1,000회 세대 교체 | 값과 시각 혼합 0, 적중 시 추가 I/O 0 | 위반/전체 읽기, 대기 p95, p99, CPU, GC, SQL 수 |
| F12 경계값 | 미래 시각·무효 환율 또는 같은 값 재조회 | 시간 근거를 갖춘 새 성공만 인정 | 거부 사유, 성공 횟수와 F 변화, 사용 가능값 부재 시 503 |

**F01 정상**: 가상 시계에서 A 콜드 Q0 성공 → 59.999초에 A, B 조회 → 정확히 60초에 대기 없이 Q1 성공. 실제 DB 대조에서는 전달 오차를 고려해 각각 55초, 65초를 쓴다.

처음 두 읽기는 Q0를 반환한다. 최초 만료 후 정상 재조회가 성공할 때만 기한을 갱신한다.

같은 60초 안의 결제 3건에서 기존 시험대로 FX 조회가 1회만 발생해야 한다.

**F02 인계 및 만료 H1**: 공유 대기 중 B가 599초에 받고 T0+600초, +1ns, 601초에 각각 실패 조건으로 읽는다. 독립 fixture에서 대기 중과 종료 후를 교차 확인한다.

599초와 정확히 600초에는 허용한다. 그 뒤 Q0 반환과 신규 금액 고정, 신규 외부 주문 모두 0건이어야 한다.

승인 단계로 넘기지 않는다.

**F03 외부 대기 H2**: 최초 로컬 값 없는 B, 공유 599초, 대기 없이 ECOS를 호출한다. 2초 지연 후 503을 돌려준다.

별도 회차에 4초 무응답을 넣어 읽기 timeout을 실제 관찰한다. 601초 이전 조회 근거를 재활용하지 않는다.

590초에서 같은 오류가 나더라도 600초 이내라면 허용하는 양성 대조다.

**F04 잠금 H3**: `prepareInitial` 완료 후 전용 연결에서 결제 행을 `FOR UPDATE`로 잠근다. 단, `submitInitial`의 초기 upsert가 먼저 막히지 않도록 **FX 조회 진입 장벽 이후** 잠근다.

599초 반환 후 2초 기다렸다 해제한다. 별도로 5초 넘게 잠가 만료시킨다.

2초 사례는 FX 만료로 롤백한다. 5초 초과는 DB 잠금 timeout 경로로 구별한다.

두 사례 모두 신규 요청이 0건이며 사전 생성 시도를 보존한다.

**F05 부분 실패**: 저장 전 응답 지연을 넣은 시험용 trigger로 새 금액 flush를 2초 늦춘다. 다음에는 DB COMMIT 응답만 유실시켜 같은 주문을 재요청한다.

전자는 599→601초에 이르면 롤백한다. 후자는 저장 여부 재조회 후 이미 저장됐다면 재환산이 0건이어야 한다.

미저장 시에만 유효성을 재검사한다.

**F06 지연 쓰기 H4**: A의 Q0 정상 조회 뒤 공유 행 쓰기를 막고 B가 Q1을 먼저 저장하게 한다. A의 쓰기 전 장벽과 DB 잠금 지연은 별도 회차다.

A의 늦은 실패도 교차한다. Q1의 F, 금액 유지, 늦은 실패가 대기 플래그를 남기지 않는다.

단독 쓰기 지연은 F를 그만큼 앞당겨야 한다.

**F07 저장 장애**: 시험 역할로 공유 행만 읽기 거부, 쓰기 거부, 저장 응답 유실을 각각 재현한다. 기존 F는 601초, 새 외부 응답을 성공/실패로 나눈다.

Q1 성공 근거가 있는 노드는 로컬 조회로만 진행한다. 증명 없는 B는 새 성공 없이는 거절한다.

저장 오류를 정상 조회로 세거나 실패 대기로 오염시키지 않는다.

**F08 경합 및 멱등**: 같은 합성 주문을 양 노드에 각 4개씩 동시 제출한다. 서로 다른 유효 세대를 제시하고 선점 순서를 뒤집는다.

이미 고정한 주문에 만료 후 다시 제출한다. 결제 시도는 하나이고 빈 값에서 고정값으로 한 번만 전이한다.

대역에 전송된 주문 금액도 모두 같다. 재시도는 현재 결제 상태를 따른다.

신규 외부 **효과**와 전송 시도 수를 따로 센다.

**F09 재기동 및 재배포**: A→콜드 B→재기동 A→재기동 B로 한 행을 넘긴다. 벽시계 (+30,−30), (−30,+30), (0,0)초를 적용한다.

공유 사용 중지 버전과 검증 버전도 교차한다. 성공이 없으면 매번 같은 F를 읽고, 상한 이후 반환은 0건이어야 한다.

재기동으로 새 대기나 사용 기한을 만들지 않는다. 검증되지 않은 구버전의 읽기와 쓰기는 격리한다.

**F10 정상 복구 및 환불**: Q0로 적법하게 고정, 매입한 주문, 거절된 미고정 주문을 준비한다. T0+601초에 Q1 신규 조회에 성공한다.

미고정 주문과 신규 주문, 기존 부분/전액 환불을 이어서 시험한다. 1,284센트는 새로 금액을 고정할 때만 적용한다.

기존 결제의 1,291센트와 환율, 출처, 고시일을 유지한다. 누적 환불이 기존 매입을 넘지 않는다.

**F11 동시 읽기 H5**: 가상 시간에서 독자 8개와 갱신자 1개가 세대 교체 1,000회를 함께 검증한다. 갱신 전과 게시 직후에 장벽을 두어 Q0와 Q1을 교차한다.

두 앱에서 각 8개 독자가 64회씩 로컬 적중을 반복한다. 반환별 세대 혼합, 정상 적중 구간 외부 요청 및 공유 SQL 모두 0건이어야 한다.

새 값이 전혀 없을 때는 조회 순차화로 인한 지연도 기록한다.

**F12 오염 및 경계**: F가 D보다 미래, 빈 응답, 무효 환율, 고시일 8일 전, 같은 Q0 재조회 성공을 분리한다. 지연 중 DB 시간이 역행한 신호도 주입한다.

시간 불명값을 0초로 보정하지 않는다. 고시일 위반은 새 성공으로 세지 않는다.

같은 금액이어도 검증된 새 정상 조회만 새 기한이다.

F04의 실제 DB 시험은 공유 행이 즉시 적중해 ECOS를 호출하지 않는 경우도 있다. `find`가 값을 읽고 반환하기 직전에 테스트 전용 JDBC 관찰기를 멈춰 그 사이 잠금을 잡는다. 이미 599초를 넘긴 상태로 장벽을 잡으면 실제 나이를 다시 확인한다. F06은 A가 행 잠금을 이미 소유한 상태에서 B가 먼저 커밋하길 기다리지 않는다. 늦은 쓰기는 **SQL 실행 전** 차단하며, 지연만 보는 회차는 독립 연결이 잠금을 소유한다.

### DB와 외부 호출을 맞추는 방법

**SQL 관찰과 응답 유실**: 시험 전용 DataSource 프록시로 조회 장벽, SQL 지연, 행 수를 수집한다. F05의 응답 유실은 목표 시도의 금액 UPDATE를 본 연결에서 실제 `commit()`을 한 번 위임한 **뒤** 단 한 번만 연결 오류를 던진다.

별도 연결에서 저장을 확인하고, [기존 중단 시험](../../Atlas-application/src/test/java/com/atlas/payment/PaymentWorkflowCrashWindowIntegrationTest.java)의 intent, capture 복구와 구별한다.

**트랜잭션 감사**: 시험 DB에만 `payment_attempt`의 최초 `provider_amount_minor: NULL → NOT NULL`을 기록하는 AFTER UPDATE 감사 trigger와 `fx_handoff_audit` 임시 실험 스키마 내 표를 둔다. 여러 연결에서 봐야 하므로 세션 TEMP TABLE은 쓰지 않는다.

시도 키, DB 기록 시각, 이전, 이후 센트, 고시일을 같은 트랜잭션에 남긴다. 변경된 기존 고정값도 별도 위반으로 기록한다.

실패로 롤백되면 감사 행도 사라진다.

**최초 고정 커밋**: 최초 고정 시각은 **덮어쓰지 않는 감사 행**의 `pg_xact_commit_timestamp(xmin)`으로 확인한다. 나중에 승인 상태가 갱신된 결제 행의 xmin은 최초 커밋 시각이 아니다.

COMMIT 시각 누락이나 clock 오차는 미확인으로 분리한다. 출력에는 합성 키를 단방향 매핑한다.

아래는 시험 전용 DB에 한정한 대조 SQL이다.

```sql
SELECT fetched_at, retry_not_before, clock_timestamp() AS observed_at,
       won_per_usd, as_of_date, updated_at
FROM payment_fx_quote WHERE id = 1;

SELECT attempt_id, total_won, state, payment_phase, provider_amount_minor,
       provider_currency, fx_rate_won_per_usd, fx_rate_source, fx_rate_as_of,
       provider_order_id IS NOT NULL AS ordered,
       provider_authorization_id IS NOT NULL AS authorized,
       provider_capture_id IS NOT NULL AS captured
FROM payment_attempt WHERE attempt_id = :attempt_id;

SELECT attempt_id, old_cents, new_cents, observed_at,
       pg_xact_commit_timestamp(xmin) AS first_visible_at
FROM fx_handoff_audit.transitions WHERE attempt_id = :attempt_id
ORDER BY observed_at;
```

### 기준선과 판정

**비교 기준**: 기준선 A(미측정)는 `5d9d63ac27686c341274003c651ff2b2214ff9a0`다. 후보 B(미측정)는 구현 커밋의 전체 SHA를 기록한다.

A와 B를 `git archive`로 매번 새 `$ATLAS_LOCAL/tmp/issue-1344/<run>/<arm>`에 푼다. 공통 통합 시험, fixture 두 파일만 A와 B에 동일하게 넣고 해시를 확인한다.

기준선에서 드러난 계약 위반은 별도 실패 기록과 함께 남기고 비교를 계속하되, 시험 코드 컴파일 실패나 DB 기동 실패는 비교 자체를 막으므로 실행을 중단한다. 기준선은 기존 생성자와 공개 API만 쓰고 추가된 내부 로직에 기대지 않는다.

전후가 다른 내부 단위시험은 따로 실행한다.

**재현 순서**: 시드에 20261216을 사용한다. 시계편차, 응답 순서, F, 대기 구간, 동시 요청 묶음과 자원을 고정한다.

가상 경계는 각 조건 단독 실행, 실제 경합, 비용 시험은 **6쌍**(추정, AB, BA 교대 3회씩)이다. A/B라는 비교군 명칭은 두 앱의 A/B 이름과 분리해 원자료에 `arm=base/candidate`와 `node=1/2`로 저장한다.

각 비교군은 새 앱, 독립 DB로 시작한다. F11의 지연 비교는 각 회차에서 유효값, 거절 경로를 예열하고 별도 키로 측정한다.

각 팔에서 F06, F08 선점 순서를 양방향으로 실행한다. 비교에 필요한 재시도 대기는 미리 같은 DB 구간으로 주입한다.

자연 jitter의 실제값은 별도로 기록하고 고정 실험에 섞지 않는다.

**비용 비교**: F11의 노드당 512회, 양쪽 합계 1,024회 로컬 읽기를 회차별로 구분한다. 타이머는 호출 시작→반환 또는 예외, 갱신 락, 공유 SQL, 외부 조회, 결제 행 잠금으로 나눈다.

각 회차의 표본 수, p50, p95, p99(정렬 후 `ceil(p×N)`번째)와 쌍별 B−A를 보고한다. 소표본은 전체값, 최대도 적고 운영 p99로 해석하지 않는다.

정상 적중 SQL/외부 호출 증가 0, 지연 p95가 6쌍 중 5쌍 이상에서 10%를 넘게 악화하면 원인 분리 전 채택을 보류한다(**추정 경보선**, 운영 SLO 아님). 각 지표는 회차 중앙값, [최소,최대], n으로 정리한다.

단일 호스트의 절대 p99와 6쌍의 작은 차이로 성능 향상을 주장하지 않는다. 계측을 줄인 대조 1회로 관찰 비용도 공개한다.

**정합성**: `기한 초과 반환 / 새 성공 없는 기한 초과 조회`, `초과 신규 고정 / 해당 미고정 시도`, `금지된 주문·승인 / 해당 시도`, `기존 금액 변경 / 기존 시도`를 각각 정수와 비율로 쓴다. 분모 0은 미검증이다.

하나라도 위반 시 후보 실패다. 정확히 600초 사용, 정상 복구, 유효값 적중까지 모두 차단한 후보 역시 실패다.

`F06`의 경합에서 새 값이 먼저 커밋되었는데 이전 실패가 대기를 덮으면 실패다.

**반증과 무효 조건**: A에서 반례를 관찰하지 못하면 결함 해결을 주장하지 않는다. 예상 분기 진입, 가상 시계와 실제 대기, 새 성공 개입 여부를 먼저 확인한다.

시드, 공통 fixture 해시 불일치, 장벽 미진입, 잘못된 URL, 자원 혼입, 외부 요청 누락, 시계 구간 모호성은 해당 비교를 무효 보관하고 같은 쌍을 재수행한다. 실제 타임아웃, 기한 초과, 500, 데이터 중복, 교착은 무효로 버리지 않는다.

단순 `min` 제거만으로 H2~H5도 모두 해소되면 더 복잡한 변경은 각각 반증 시험으로 필요성을 다시 따진다.

### 정확한 명령과 산출물

- 기존 명령의 실행 조건: JDK 25, 전용 로컬 Docker, 격리된 테스트 데이터
- 중단 조건: 공유 운영 DB, 실제 자격, 다른 실험의 자원 사용
- 주의: 아래는 재현 순서, 실제 실행 명령과 종료 코드는 [EXP-229](../03-experiments/EXP-229-fx-freshness-handoff.md) 참고

```sh
unset ATLAS_TEST_SHARD FX_STUB_LATENCY_MS
git status --short --branch
git rev-parse HEAD
java -version
docker context show
docker ps
./gradlew --no-daemon :Atlas-application:bootJar
./gradlew --no-daemon :Atlas-payment:test --tests '*CachingExchangeRateProviderTest' --tests '*FxConversionServiceTest' --tests '*PaymentRefundsTest' --tests '*FrankfurterExchangeRateProviderWiringTest'
export FX_LOCK_TAG=issue-1344
LOCK="$(git rev-parse --git-common-dir)/../.omp/scripts/measure-lock.sh"
bash "$LOCK" guard "$FX_LOCK_TAG" || exit $?
ATLAS_TEST_FORKS=1 ./gradlew --no-daemon :Atlas-application:test --tests '*FxRateCallCostIntegrationTest' --tests '*PaymentLifecycleIntegrationTest' --tests '*GlobalExceptionHandlerTest' --tests '*RefundCapConcurrencyIntegrationTest' --tests '*ModuleBoundaryTest' --tests '*ModularDataOwnershipTest'
ATLAS_TEST_FORKS=1 ./gradlew --no-daemon :Atlas-application:test --tests '*ConcurrentPaymentPreparationIntegrationTest' --tests '*CrossInstancePaymentRaceTest' --tests '*PaymentWorkflowCrashWindowIntegrationTest' --tests '*PayoutDispatchApprovalServiceTest'
```

**구현 후에만** 쓸 명령이다. 신규 `Atlas-application/src/test/experiments/fx_handoff.py`는 Python 표준 라이브러리로 위 두 트리와 JUnit 실행을 조율한다. `matrix`는 각 조건을 `FX_HANDOFF=1`, `FX_OUT`, `FX_SEED`와 함께 단일 fork로 실행하고, `report`는 팔별 판단과 무효 이유를 낸다. 독립 부하 서버 대신 통합시험 안에서만 F11 경합을 재현한다. 운영 부하 시험은 실제 거래 금지와 저장소 정책상 N/A다.

```sh
unset ATLAS_TEST_SHARD FX_STUB_LATENCY_MS
export FX_LOCK_TAG=issue-1344
LOCK="$(git rev-parse --git-common-dir)/../.omp/scripts/measure-lock.sh"
bash "$LOCK" guard "$FX_LOCK_TAG" || exit $?
export ATLAS_LOCAL="$PWD/.local"
source load-tests/lib/atlas-local.sh
RUN="$ATLAS_LOCAL/out/issue-1344/$(date -u +%Y%m%dT%H%M%SZ)"
BASE=5d9d63ac27686c341274003c651ff2b2214ff9a0
CANDIDATE="$(git rev-parse HEAD)"
mkdir -p "$RUN"
ATLAS_TEST_FORKS=1 FX_HANDOFF=1 FX_SEED=20261216 FX_OUT="$RUN/pilot" ./gradlew --no-daemon :Atlas-application:test --rerun-tasks --tests '*FxQuoteHandoffIntegrationTest'
python3 -B Atlas-application/src/test/experiments/fx_handoff.py matrix --baseline "$BASE" --candidate "$CANDIDATE" --pairs 6 --seed 20261216 --out "$RUN"
python3 -B Atlas-application/src/test/experiments/fx_handoff.py report --out "$RUN"
bash "$LOCK" guard "$FX_LOCK_TAG" || exit $?
bash observability/test-alert-rules.sh
git diff --check
```

**실행 제한**: 후보가 커밋되지 않았거나 기준선과 같은 생산 코드, 공통 시험 파일 누락, 다른 측정 동시 실행이면 `matrix`가 시작 전 거절한다. 호스트 잠금을 확인하고 독립 프로젝트, 시험 소유 컨테이너만 종료한다.

전역 정리, DB 초기화, 소유하지 않은 프로세스 종료를 금지한다.

**원자료**: 회차별 `manifest.json`(SHA, fixture 해시, 시드, 런타임, Docker 제한, 설정, 주입값), `events.jsonl`(인계, 외부, 잠금, 실패, 시계 구간), `calls.csv`, `snapshots.csv`, JUnit XML, `decision.json`을 `$RUN` 아래 보관한다. 자격, 실제 결제 본문, ECOS 키가 포함된 경로는 저장하지 않는다.

`$ATLAS_LOCAL/out` 원본은 추적하지 않는다.

## 위험, 후속 작업

### 운영 관측과 복구 순서

**제안 관측**: [기존 조립 예](../../Atlas-application/src/main/java/com/atlas/application/config/LlmProviderMetricsConfiguration.java)를 따라 신규 `Atlas-payment/src/main/java/com/atlas/payment/service/FxQuoteObserver.java`의 관측 계약을 `Atlas-application/src/main/java/com/atlas/application/config/FxQuoteMetricsConfiguration.java`에서 연결한다. 시각 판정, SQL은 payment 소유다.

`atlas.payment.fx.decisions`(경로 local/shared/refresh, 결과 fresh/stale/expired/unproven), `atlas.payment.fx.shared.write`(applied/lost/error), `atlas.payment.fx.age`(초), `atlas.payment.fx.wait`(refresh_lock/db/delegate/attempt_lock), `atlas.payment.fx.snapshot`(fixed/reused/blocked)을 제안한다. 금액, 주문 ID, URL을 라벨에 넣지 않는다.

관측 콜백 실패가 결제 성공, 실패를 바꾸지 않게 한다.

**추적**: 기존 요청 trace에 `fx.lookup → fx.refresh → fx.recheck → payment.fx.freeze` 구간을 연결한다. 추적기가 없으면 합성 요청 번호를 넣은 시험 타임라인과 구조화 로그로 대체한다.

판정 직전 나이, 판정 이유, 추가 SQL, 고정 여부만 남긴다. 조회자 수가 적은 시간의 비율 경보는 피한다.

**제안 경보**: [alerts.yml](../../observability/alerts.yml)과 [alerts.test.yml](../../observability/alerts.test.yml)에 최근 5분 신규 고정 판정 100건 이상에서 `blocked / (fixed + blocked)` 비율 5% 초과, 공유 쓰기 실패 5분 지속을 검토한다(모두 추정). 기한 초과 허용 1건은 서비스 자체의 판정 카운터만으로는 드러나지 않으므로 **독립 나이 대조가 가능한 시험에서 필수 중단 조건**으로 둔다.

운영에서는 별도 대조 근거 없이 위반 0이라고 보고하지 않는다. 시계 오차, 저장 지연, 외부 장애, 잠금 폭주를 분리해 살핀다.

**첫 배포**: 기존 프로세스가 계속 쓰는 F는 신뢰하지 않는다. 신규 결제 유입을 전환하고 구버전의 갱신, 잔여 요청이 모두 끝났는지 확인한다.

첫 기동은 전 노드 `local-only`로 제한한다. 마지막 구버전 쓰기 뒤 DB 기준으로 한도 600초를 넘기고 기존 행이 만료됐음을 확인하거나, 독립 검증된 새 성공의 출처가 입증된 뒤에만 한 노드를 `verified`로 연다.

기존 행이 미래라면 시간 동기화와 원인 조사를 우선하며 강제 삭제, 수정하지 않는다. 새 정상 조회 한 번과 다른 노드의 동일 세대 인계를 확인한 후 확장한다.

**롤백**: 먼저 해당 신규 시도만 막고 `local-only`로 교체해 이전 메모리가 남지 않게 한다. 증명 가능한 로컬 정상값도 없으면 503을 유지한다.

이 방법은 노드별 외부 조회 증가 비용이 있으므로 호출량, 락 대기를 관찰한다. 확정 금액, 환불, 기존 주문 ID, 복구 작업을 리셋하지 않는다.

커밋 여부 불명 시 상태 조회로 확인하고 기존 요청을 재개한다. 문제 있는 구버전의 공유 재사용을 되살리는 단순 바이너리 롤백은 하지 않는다.

재개 전 F02, F06, F10과 새 성공 인계를 다시 검증한다.

### 의존성과 미결(Open questions)

**코드 선행 조건 없음**: [#1342](https://github.com/Neo1228/ATLAS/issues/1342)는 승인 화면에서 돌아온 **뒤**의 중복 승인이고 이 계획은 **이전**에 신규 주문 금액을 고정하는 경계다. `PaymentServiceImpl`, `PayPalIntegrationTestSupport`가 겹친다.

이 계획에서는 전용 ECOS fixture를 쓰고 승인 호출 정책은 그대로 둔다. [#1334](https://github.com/Neo1228/ATLAS/issues/1334)와 복구 worker 설정, 결제 대역을 공유하므로 정적 상태를 동시에 사용하지 않는다.

[#1336](https://github.com/Neo1228/ATLAS/issues/1336)과 풀 예산, [#1337](https://github.com/Neo1228/ATLAS/issues/1337)과 교체 절차를 합의한다. 기존 #1327의 전송 재시도와 #1227의 환불 규칙은 수정하지 않는다.

**정책 미결**: 최종 고정 시점이 set, flush 후 확인인지 물리적 COMMIT인지 결정해야 한다. 최종 확인 후 지연이 무시되지 않으면 검증 결과를 근거로 별도 결정한다.

경계에 걸쳐 정상 결제까지 막을 위험이 있는 보수적 시간 오차의 허용 폭도 운영 관찰 전에는 확정하지 않는다.

**기술 미결**: DB 시각 역행, 장시간 호스트 정지나 VM 복원 시 단조 시계가 실제 경과를 얼마나 놓칠지, 공용 행의 6자리 정밀도와 환산의 10자리 정밀도가 센트 경계에 주는 영향은 별도 검증 대상이다. 보장이 깨지면 인계를 중지한다.

이 이슈에서 시간 검증과 반올림 정책 수정을 함께 하지 않는다.

**기록**: [실험 점검표](../03-experiments/experiment-checklist.md)에 맞춰 후속 `docs/03-experiments/EXP-<확정번호>-fx-freshness-handoff.md`에 문제, 기존 반례, 변경, 후보, 오차, 한계를 정리한다. ADR-0051, ADR-0185에는 정정 절과 선택 근거를, 운영 가이드에는 차단, 복구, 기존 금액 대조를 추가한다.

ID는 통합 직전 중복을 검사해 배정한다. [PR 서식](../../.github/PULL_REQUEST_TEMPLATE.md)에 실제 통과, 실패, 미실행과 원자료 식별값을 적는다.

## 정합성 재검토

- 모듈 경계: 관측 계약은 Atlas-payment, Micrometer 연결은 Atlas-application, 신규 의존성 0건
- 기존 계약: DTO와 조회 인터페이스, 오류 코드, 환불 계산식 및 V64 스키마 유지
- 실패 경로: 공유 저장 실패와 외부 장애 분리, 잠금 재조회 뒤 다른 요청의 고정값 우선
- 통합 주의: #1342의 승인 이후 처리, #1334의 결제 대역, 설정과 경보 파일을 합친 뒤 회귀 검증
- 문서 정정: 기존 계획의 미배정 실험 번호는 EXP-229로 확정, 운영 전환은 기한 대조 후 판단

## 검토 체크리스트

- [x] H1과 H2 기준선 반례 재현 및 후보의 단위 계약 검증
- [x] H3~H5 실제 DB 시각과 세대 증거 확보
- [x] 시계 ±30초 조건과 599/600/601초 경계 대조, 정확히 600초는 가상 시험
- [x] 같은 주문의 동시 제출, 기존 금액과 누적 환불 유지, 금지 주문 0건 확인
- [ ] 6개 유효 비교 쌍과 무효 회차 구분, 대기 비용과 외부 호출 횟수 대조
- [x] 모듈 경계와 경보 규칙 확인, 긴급 모드 절차 기록 및 실제 전환 보류

## RDD 기록

**이력서 한 줄 초안(미측정):** 서버를 바꿀 때 오래된 환율로 신규 결제가 시작될 위험 → 인계, 외부 대기, 결제 잠금에서 사라지는 시간을 분리하고 매번 재조회하는 방식과 비교 → 최초 성공의 경과 근거를 보존하고 금액 고정 직전 재확인 → 600초 초과 신규 고정과 기존 결제, 환불 금액 변경 모두 0건 목표

**시간 기준**: 왜 고시일이나 마지막 캐시 적재 시점이 아니라 마지막 정상 조회부터 600초를 세며, 600초와 600초+1ns를 어떻게 구별했나?

**대안 비교**: 매 결제마다 공유 행을 재조회하거나 장애 중 무조건 거절했다면 어떤 정상 요청과 비용이 달라졌을까?

**장애 복구**: 나중에 도착한 실패가 새 성공을 덮거나 고정 직후 서버가 죽었다면, 어떤 기록으로 기존 금액을 확인하고 안전하게 재개할까?
