# 전환 대조 실패 시 광고 일별 마감 보류와 누락일 복구

- Refs #1340 ,  [Issue #1340](https://github.com/Neo1228/ATLAS/issues/1340) ,  △ Proposed ,  난이도 상 ,  2026-12-16
- 기준: `main` `5d9d63ac27686c341274003c651ff2b2214ff9a0`. 계획 시점의 코드 기본값과 기존 근거 외 숫자는 **추정** 실험 조건 또는 목표

## 구현 후 정정

- 2026-12-16 로컬 구현: [ADR-0204](../02-decisions/adr/ADR-0204-ad-daily-close-recovery.md), [EXP-225](../03-experiments/EXP-225-ad-daily-close-recovery.md)
- 아래 본문은 최초 설계 당시의 사실·가정과 시험 목표 기록
- `ModuleBoundaryTest`를 우선하여 `AdDailyClose` 대신 스케줄러의 `AdDailyCloseService` 계약과 `AdDailyCloseServiceImpl` 채택
- `AdServingService`는 회차 보고와 기존 직접 호출 유지, 마감·수동 재개는 별도 계약으로 분리
- 날짜 탐색과 진행 표 대조는 `AdCloseRepository`가 담당, 별도 `AdCloseProperties`에 운영 설정 분리
- V73 신규 표와 기본 `paused` 적용, 기존 V65 원본과 과거 결정을 소급 변경하지 않는 방식
- 구현 당시 단위와 계약 45건, 컴파일과 패키징 통과, 다른 시험 컨테이너 실행으로 실DB와 부하 검증 보류
- 대량 실험은 `ATLAS_1340_LOAD=1 ATLAS_1340_SIZE=full` 두 값 모두 필요, 단독 활성화 시 축소 시험만 실행

## 목적

**전날의 매출과 환불을 다 맞추지 못했는데 실적을 확정하거나 중단한 날을 건너뛰면 광고주는 날짜별 성과를 같은 기준으로 비교할 근거를 잃는다.**

핵심은 실행 횟수가 아니라 **어느 캠페인의 어느 날짜에 어떤 입력까지 맞았다고 설명하는가**다. 틀린 첫 마감은 재시도로 고쳐지지 않는다. 반대로 한 건의 실패로 모든 광고주의 마감을 계속 멈추면 정상 실적도 지연된다.

### 성공 조건

- 미처리 또는 실패가 남은 확정 0건, 복구 뒤 누락일 0건
- 대상 캠페인과 UTC 날짜마다 최초 확정 정확히 1건
- 원금, 보정액, 순액과 건수의 독립 계산 결과 일치
- 후발 입력과 재실행 뒤 기존 확정값 유지, 늦은 차이의 원천별 근거

### 범위 밖(Non-goals)

마감 대상은 **전환 순액·건수**다. 과금, 클릭과 노출까지 확정한다는 주장은 하지 않는다.

- #1338의 한 클릭당 주문 선택 변경, #1339의 보정 탐색 최적화
- 광고비와 환불 및 지급 원장 변경
- 과거 스냅숏 덮어쓰기, 모든 과거 실적 자동 확정
- 외부 전송과 실서비스 배포

## 근거와 설계

루트 기준 `AD` = `Atlas-ad/src/main/java/com/atlas/ad`, `ORD` = `Atlas-order/src/main/java/com/atlas/order`, `APP` = `Atlas-application/src/main/java/com/atlas/application`, `IT` = `Atlas-application/src/test/java/com/atlas`, `RES` = `Atlas-application/src/main/resources`다.

### 사실(Fact)

#### 스케줄러의 전날 고정

- 근거: [AdConversionScheduler.reconcile](../../Atlas-application/src/main/java/com/atlas/application/service/AdConversionScheduler.java) 35–55

전환, 보정, 전날 캡처가 독립 try/catch다. `LocalDate.now(ZoneOffset.UTC).minusDays(1)`을 호출한다. [설정](../../Atlas-application/src/main/resources/application.yml)상 기본 초기 15초, 종료 후 대기 30초다.

앞 단계 예외 후에도 캡처를 시도한다. 이틀 이상 멈췄다면 어제보다 이전 날짜는 자동으로 돌아보지 않는다. 서비스가 쓰는 주입 Clock과 스케줄러의 날짜도 따로 움직인다.

#### 회차 결과의 의미

- 근거: [AdServingServiceImpl](../../Atlas-ad/src/main/java/com/atlas/ad/service/impl/AdServingServiceImpl.java) 672–793

이 기준 커밋의 `reconcileConversions`는 메서드 단위 트랜잭션이다. `reconcileConversionAdjustments`는 전환별 예외를 계수하고 다음 후보로 넘어가며 삽입 수를 반환한다. `captureConversionDailySnapshot`은 날짜 null만 거르고 별도 트랜잭션을 연다.

성공 0건, 실패 뒤 0건, 처리할 것 없음이 같은 숫자다. 후보별 전환 실패 격리가 향후 합쳐져도 로그만으로 마감을 승인하지 않는다.

#### 당일 집계 범위

- 근거: [AdStatsRepository.captureDailySnapshot](../../Atlas-ad/src/main/java/com/atlas/ad/repository/AdStatsRepository.java) 26–53

`ad_event.occurred_at`의 UTC 하루에 원 전환이 있는 캠페인만 모은다. 보정은 날짜 제한 없이 입찰별로 전량을 합친다. 충돌 시 삽입을 건너뛴다.

환불의 거래일이 아니라 **원 전환의 날**에 반영된다. 거래 없는 날에는 현재 행이 없다. 이미 확인한 시각을 인수로 전달하는 것만으로는 그 뒤 들어온 보정을 막지 못한다.

#### 최초 행의 유일성과 불변성

- 근거: [V65](../../Atlas-application/src/main/resources/db/migration/V65__ad_conversion_daily_snapshot.sql), [V62](../../Atlas-application/src/main/resources/db/migration/V62__ad_conversion_adjustment.sql)

마감 PK는 `(campaign_id, snapshot_date)`다. 순액 합 제약과 마감 UPDATE/DELETE 거부 트리거가 있다. V62는 원 전환 불변과 보정 출처 유일성을 제공한다.

유일성과 불변성은 완결성의 증거가 아니다. 잘못된 첫 행도 고정된다.

#### 통계 조회의 고정 범위

- 근거: `AD/repository/AdStatsRepository.java` 55–109, [AdCampaignServiceImpl.listStats](../../Atlas-ad/src/main/java/com/atlas/ad/service/impl/AdCampaignServiceImpl.java) 166–173, 320–326

저장된 순액과 건수는 라이브 집계보다 우선한다. 지출, 노출, 클릭은 라이브로 조회한다.

판매자 소유 확인 뒤 기본 조회 범위는 7일이다. ROAS는 지출이 0이면 0이고, 나머지는 소수점 아래 6자리로 반올림한다.

마감 후에도 지출이 달라지면 ROAS는 고정값이 아니다. 순액 고정과 전체 화면 고정을 구분한다.

#### 기존 통합 시험

- 근거: [AdServingIntegrationTest](../../Atlas-application/src/test/java/com/atlas/ad/AdServingIntegrationTest.java) 428–490, [AdConversionSchedulerTest](../../Atlas-application/src/test/java/com/atlas/application/service/AdConversionSchedulerTest.java) 12–21

기존 통합 시험은 **그날**을 직접 캡처해 두 번째 환불 뒤에도 순액이 고정됨을 검사한다. 단위 시험은 전환 실패 계수만 검사한다.

어제까지만 마감하도록 바꿀 때는 Clock을 다음 날로 이동하고 기존 불변성 검증을 보존한다. 실패 시 미확정·재개 시험은 새로 필요하다.

### 가정(Assumption)과 반증

#### H1. 일부 보정 실패의 오확정

일부 보정이 실패해도 첫 마감이 불완전하게 저장될 위험이 있다. 예외를 내부에서 처리한다.

한 건에만 대기 시간 초과를 주고 정상 캠페인과 함께 실행한다. 기준선에서 미완결 마감이 없다면 실제 트랜잭션·실패 지점을 다시 확인한다.

#### H2. 검증과 저장 사이의 새 입력

성공 여부만 전달하면 분산 실행 중 검증과 저장 사이의 새 입력을 놓친다.

대조가 끝난 직후 다른 연결에서 확정 환불을 커밋한다. 이전 결과를 그대로 쓴 경우와 동일한 읽기 시점에서 다시 판정한 경우를 비교한다.

#### H3. 큰 날짜의 비용

캠페인·날짜별 원천 확인은 격리에 유리하지만 큰 하루에는 처리 지연이 생길 가능성이 있다.

한 캠페인 과부하와 같은 총량의 균등 분포를 비교한다. 장기 트랜잭션, 예약 대기, 정상 날짜 지연이 재현되면 단순 방식을 그대로 확대하지 않는다.

### 미결(Open question)과 실험 기본값

#### 마감 시점

자정 현재를 소급 복원할 것인지, 실제 첫 성공 시점에 알려진 사실까지 포함할 것인지 결정이 필요하다. 실험은 **첫 성공 트랜잭션에서 관측 가능한 확정 사실**을 채택한다. 실패 중 새로 알려진 사실도 재시도 범위에 포함한다. 이미 지난 자정의 상태를 보장하려면 당시의 상태 변경 이력이 필요하다. 현재 `order_refund_request.created_at`은 요청 시각이므로 그 약속을 하지 않는다.

#### 거래 없는 날

대상 기간 내 전환이 0건인 날도 0원·0건으로 확정하는 안을 검증한다. 아무 노출도 없는 날은 기존 조회처럼 빈 결과를 유지한다. 실제 표시 정책은 판매자 화면 계약 확인 전 미승인이다.

#### 복구 시작일

운영 적용 전 별도 승인한 UTC 날짜 `startDay`부터만 신규 확정한다. 미지정이면 쓰기를 중지한다. 과거 확정값이 틀려도 덮어쓰지 않고 `LEGACY_REVIEW`로 분리한다. 소급 재발행 정책은 이 작업이 정하지 않는다.

### 대안

| 방법 | 장점 | 기각 또는 채택 근거 |
|---|---|---|
| 고정 유예 후 전날 저장, 예외 시 전체 중단 | 추가 상태 최소화 | 개별 보정 실패, 장기 중단과 무거래를 구분하지 못하고 한 판매자의 장애로 전체 차단 |
| 같은 행을 계속 다시 집계해 갱신 | 최근 데이터 반영 용이 | V65 불변 계약, 과거 조회와 감사 근거 훼손으로 기각 |
| 캠페인과 날짜별 최초 확정 및 후발 차이 분리 | 실패 범위의 격리와 재개 | **선택 후보**. 원천 재조회 비용과 근거 저장량 측정 전 별도 브로커나 상시 작업자 추가 제외 |

## 시각화

```mermaid
stateDiagram-v2
    [*] --> Pending: 마감 대상 발견
    Pending --> Waiting: 처리 실패 또는 불일치
    Waiting --> Pending: 다음 시도 시각 도래
    Waiting --> Review: 반복 오류 또는 원천 미결
    Review --> Pending: 원천 확인 뒤 승인된 재개
    Pending --> Pending: 커밋 전 종료로 복구
    Pending --> Sealed: 같은 시점의 입력 일치와 최초 저장
    Pending --> LegacyReview: 기존 행에 당시 증거 없음
    Sealed --> Sealed: 중복 시도 또는 후발 차이 별도 기록
    LegacyReview --> LegacyReview: 원본 유지와 운영 검토
```

```mermaid
sequenceDiagram
    participant J as 마감 작업
    participant D as 광고 DB
    participant O as 주문과 결제의 읽기 계약
    participant R as 다른 연결의 환불
    J->>D: 캠페인과 날짜 한 건 잠금, 읽기 시점 S 고정
    J->>O: S에서 보이는 적격 주문과 확정 손실 조회
    R->>O: S 뒤 늦은 완료 커밋
    J->>D: S에서 원 전환과 보정 출처를 양방향 대조
    alt 미처리 또는 불명확
        J->>D: 보류 근거 기록, 확정 행 없음
    else 완결
        J->>D: 근거 목록과 V65 최초 행과 상태를 함께 커밋
        J->>D: 다음 점검에서 S 뒤 차이를 별도 기록
    end
```

## 변경 범위와 구현 순서

### 1. 대상 날짜 목록 작성

#### 회차의 UTC 상한

`APP/service/AdConversionScheduler.java`에 [AtlasApplication.applicationClock](../../Atlas-application/src/main/java/com/atlas/AtlasApplication.java)의 `Clock`을 주입한다. 한 회차의 `today=LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC)`를 한 번 읽고 `d < today`만 대상으로 한다. 자정을 가로질러도 같은 회차의 상한이 변하지 않는다. [V44](../../Atlas-application/src/main/resources/db/migration/V44__ad_openrtb_bidding.sql)의 `starts_at`, `ends_at`과 실제 이벤트를 사용한다. 현재 상태가 ENDED나 PAUSED여도 과거를 생략하지 않는다.

#### 페이지 단위 대상 탐색

`AD/repository/AdCampaignRepository.java`와 신규 `AD/repository/AdCloseRepository.java`에서 `startDay` 이후의 캠페인·UTC 날짜를 작은 페이지로 열거한다. 기본 대상은 `[starts_at, ends_at + attributionWindow)`와 날짜 구간이 겹치는 날이다. 이 범위 밖이라도 그날 실제 전환이 있거나 클릭의 유효 창이 그날과 겹치면 포함한다. 하루 구간은 `[D 00:00:00Z, D+1 00:00:00Z)`, 클릭 창 끝은 포함한다. 시작 전 이력은 조회만 하고 자동 마감하지 않는다.

#### 처리 순서와 재시도 분리

모든 날짜와 모든 캠페인을 한꺼번에 곱하지 않는다. 날짜 오름차순, 같은 날짜는 campaign UUID 순으로 대상과 신규 진행 행을 대조한다. 이미 처리한 최신 날짜를 기준으로 건너뛰지 않는다. **추정** 매 회차 미등록 100쌍까지 추가하고 대기 기한이 된 오래된 쌍부터 최대 20개를 처리한다. 대상 발견과 실패 재시도는 별도 쿼리다. 실패 건이 미등록 검색을 선점하지 않도록 PK가 이미 있으면 검색에서 제외한다. 느린 한 쌍은 다음 시도 시각을 뒤로 보내고 다른 날짜를 처리한다. 허용한 기간 전체의 누락을 다시 검색하므로 중간 날짜의 구멍도 찾는다.

#### 과거 확정 행의 검토

기존 V65만 있고 당시 포함 내역이 없는 건은 `LEGACY_REVIEW`다. “이전 마감 존재”와 “새 기준으로 완결 증명”을 구별한다. 당시 근거가 없는 차이를 전부 후발 환불이라고 추정하지 않는다.

### 2. 원천 입력의 완결성 검증

#### 회차 보고 계약

`AD/service/AdServingService.java`와 기존 `AD/dto/response/AdResponse.java`에 `reconcileForClose`, `closeDueThrough` 및 회차 보고 레코드를 제안한다. 결과는 `stage, campaignId, day, attempted, succeeded, failed, unresolved, reason`이다. 전환·보정 수만 필요한 기존 계약은 호환 래퍼로 유지한다. 전역 조회 장애처럼 범위가 불명확한 예외는 해당 회차 **전체 마감 금지**다. 실패 위치를 알면 해당 쌍만 보류한다. 날짜를 아직 모르는 경우 영향권에 든 해당 캠페인의 클릭 창 전체를 보류한다. 로그와 숫자는 부가 근거일 뿐이다.

#### 예외와 출처 분류

`AD/service/impl/AdServingServiceImpl.java`의 `reconcileConversions`, `reconcileConversionAdjustments`가 예외, 오버플로, 불완전 백필, 불일치 원본을 구별해 반환하도록 한다. 현재 catch 뒤 계속 진행하는 경로에서도 실패 출처를 버리지 않는다. [#1339](https://github.com/Neo1228/ATLAS/issues/1339) 적용 전의 full 대조와 적용 후의 변경 우선 경로 모두 같은 완료 검사를 받는다. `inserted=0`, 진행 위치 전진, 작업 대기열이 비었다는 사실만으로는 통과하지 않는다.

#### 같은 시점의 증명 트랜잭션

신규 `AD/service/impl/AdDailyClose.java`는 `AdServingServiceImpl`이 생성자 의존성을 넘기는 패키지 내부 구체 클래스로 두고 별도 `@Service`를 붙이지 않는다. [패키지 규칙](../../config/archunit/com/atlas/PackageLayoutRulesTest.java)에 따라 외부 모듈 계약은 기존 서비스에 둔다. 이 클래스에서 **조립 작업과 마감 증명을 분리**한다. 전환, 보정 반영을 먼저 커밋한 뒤, 한 campaign/day마다 독립적인 `TransactionTemplate`의 REPEATABLE_READ로 실행한다. 첫 조회에서 진행 행 하나를 `FOR UPDATE SKIP LOCKED`로 잡는다. 그 시점 S의 `pg_current_snapshot()` 표현과 DB 시각, 실행 ID를 남긴다. 시각은 표시용이고 포함 범위는 실제 보인 출처 목록이다. 직렬화 오류, 시간 초과는 해당 트랜잭션 전체를 취소한다.

#### 주문과 결제의 읽기 경계

같은 트랜잭션에 참여하는 `ORD/service/OrderService.java`의 `findPaidAttributions`, `findPaidAttributionsForOrder`, `findAttributionRefunds`, `findAttributionLosses`로 읽는다. [주문 구현](../../Atlas-order/src/main/java/com/atlas/order/service/impl/OrderServiceImpl.java)에서 결제의 확정 손실까지 이어진다. 다른 DataSource, 새 트랜잭션, 외부 HTTP 호출로 나가면 S 공유를 보장하지 않는다. 시험에서 소유자 조회 전후 `pg_backend_pid()`와 스냅숏 동일성을 확인한다. 분리된 DB로 옮길 경우 명시적 입력 경계가 마련될 때까지 마감을 보류한다.

#### 적격 미등록 후보 확인

`AD/repository/AdBidRepository.java`에 날짜, 캠페인별 검사 조회를 추가한다. 기존 `findConversionCandidates`는 전환 완료, 종료 후보를 제외하므로 그대로 쓰지 않는다. 저장된 전환 전체와, C가 D 시작−귀속 창부터 D 끝 직전인 CHARGED 클릭 중 그날 적격 결제가 있는 **미등록 후보**도 조사한다. 예약별 실제 클릭과 토큰을 소유 계약으로 대조하고, 기존 전환은 확정 당시의 선택, 스냅숏을 우선한다. 다른 날 이미 전환된 입찰을 오늘 재선택하지 않는다. 닫힌 후보에서 뒤늦은 적격 결제가 발견되면 자동 확정하지 않고 검토한다. 클릭만 있고 결제가 없으면 열린 창 전체를 기다리지 않는다.

#### 출처별 대조 순서

① 후보 중 당일 귀속되어야 하는 미전환 집합이 비었는지 ② 원 전환과 선택 주문의 일치 항목, 가격 합이 같은지 ③ 완료 환불과 POSTED 분쟁, 역전의 항목별 허용 손실과 실제 `(event_id, source_type, source_id, delta)`가 양방향 일치하는지 ④ 원금, 순액, 건수와 실패 목록까지 확인한다. PENDING, UNKNOWN, FAILED 환불, HOLD, REVIEW 분쟁은 확정 손실이 아니다. 원천 데이터 부재를 빈 손실로 잘못 해석하지 않는다. #1338 정책 미결, 혼합 주문, 부분 스냅숏은 REVIEW 대상이다.

#### 순액과 건수 집계식

- 전환별 순액: `netᵢ = value_microsᵢ + Σdeltaᵢ`, `0 ≤ netᵢ ≤ value_microsᵢ`
- 일별 집계: `gross = Σvalue_microsᵢ`, `adjustment = Σdeltaᵢ`, `net = Σnetᵢ`, `count = Σ1[netᵢ > 0]`

보정을 원 전환에 먼저 합쳐 다건 JOIN으로 원금이 중복되는 일을 막는다. 당일 환불만이 아니라 S에서 보이는 원 전환의 모든 확정 손실을 반영한다. 같은 합이어도 출처가 바뀌면 보류한다.

### 3. 원본과 근거의 원자 저장

#### 캠페인과 날짜별 집계

`AD/repository/AdStatsRepository.java`의 전 캠페인 일괄 INSERT를 캠페인, 날짜 단위로 좁힌다. 마감에 사용할 집계를 **S와 동일한 트랜잭션**에서 다시 구해 위 검증값과 일치할 때만 저장한다. `ad_conversion_adjustment.occurred_at <= captured_at` 같은 시각 필터는 커밋 역전을 해결하지 못한다. 무전환이면 검증된 0원, 0건을 명시적으로 넣는다. 보정이 0인 정상 전환일과 전환 자체가 없는 날을 원금, 근거 개수로 구별한다.

#### 보류와 실패 기록

진행 행이 미완결이면 `WAITING`과 실패 이유·재시도 시각만 커밋한다. SQL 예외로 이미 롤백된 경우에는 새 짧은 트랜잭션에서 같은 시도 세대이며 아직 확정되지 않은 행만 실패 처리한다. 후보 한 건의 오류로 완전성을 입증하지 못한 날짜는 성공으로 간주하지 않는다.

#### 최초 저장의 멱등성

일치하면 V65 한 행, 포함 사실 목록, `SEALED` 전이를 함께 커밋한다. INSERT 0건이면 성공으로 치지 말고 트랜잭션을 끝낸 뒤 새 읽기에서 기존 행, 근거, 상태가 일치하는지 확인한다. 기존 행이 없거나 근거가 다르면 REVIEW로 둔다. 커밋 전 종료는 전부 롤백되며 커밋 후 응답 유실에는 동일한 키로 재조회한다. 진행 행 락 외 별도 장기 점유권은 첫 구현에 넣지 않는다.

#### 직접 호출의 검증 경로

기존 `AdServingService.captureConversionDailySnapshot(LocalDate)`의 직접 호출도 같은 검증을 거치게 한다. 오늘·미래 날짜는 거절하고, 같은 날짜 재호출은 신규 확정 수만 돌려준다. 구형 `captureDailySnapshot(day, capturedAt)`로 검사를 우회하는 호출자를 남기지 않는다. `IT/ad/AdServingIntegrationTest.java`의 직접 호출은 **다음 날로 Clock 이동** 후 실시한다.

#### 통계 조회 계약

[AdCampaignController](../../Atlas-application/src/main/java/com/atlas/application/controller/ad/AdCampaignController.java)의 `GET /api/sellers/{sellerId}/ad-campaigns/{campaignId}/stats`는 읽기 전용이다. 무거래일의 0원 행 때문에 기존 빈 날짜가 노출되지 않게 `AdStatsRepository.stats`에서 라이브 이벤트도 없고 원금, 건수도 0인 스냅숏 전용 날짜를 제외한다. 전액 환불일은 원금이 있으므로 제외하지 않는다. 후발 전환이 나타나도 기존 마감 순액, 건수는 우선한다. 필요한 경우 판매자 화면의 상태 표시는 별도 승인하며 현재 공개 DTO는 바꾸지 않는다.

### 4. 후발 차이와 복구 상태

#### Flyway 버전과 표 소유권

기준 SHA의 마지막 번호는 V67이다. 신규 Flyway 파일 `RES/db/migration/V<다음>__ad_close_evidence.sql`을 추가하기 직전에 빈 번호와 다른 브랜치의 충돌을 확인한다.

V62와 V65는 수정하지 않고, 다음 세 표를 `config/module-table-ownership.txt`에 각각 `app ad` 소유로 등록한다.

#### 진행 표 ad_close_day

- `ad_close_day`의 PK: `(campaign_id, snapshot_date)`
- 열: `state, generation, first_due_at, next_attempt_at, attempts, last_reason, observed_at, input_snapshot, input_count, input_digest, sealed_at, next_audit_at`

`first_due_at`에는 발견 시각이 아니라 D 다음 날의 00:00 UTC를 쓴다. 미확정 탐색은 상태, 다음 시도, 날짜와 캠페인으로 인덱스를 구성하고, 확정일 재점검은 `next_audit_at`순으로 나눈다. `SEALED` 이후에도 최초 확정 근거 열을 보존한다.

#### 포함 명세 ad_close_fact

- `ad_close_fact`의 PK: `(campaign_id, snapshot_date, event_id, kind, source_key)`
- 금액 열: `amount_micros`

원 전환은 event ID, 귀속 항목은 order item ID, 보정은 출처 유형과 출처 ID로 키를 구분한다. 세 종류 모두 같은 캠페인과 날짜의 V65를 참조한다.

목록을 정렬하고 항목 길이를 구분한 뒤 UTF-8과 SHA-256으로 해시를 계산한다. 해시는 대조를 돕되 원천 단위 목록을 대신하지 않는다.

금액은 원 전환과 보정만 합산하고, 광고 토큰이나 구매자 정보는 복제하지 않는다.

#### 차이 표 ad_close_difference

`ad_close_difference`: 위 사실 키에 `difference_kind`와 원천 버전을 포함한 유일 키, `previous_micros, current_micros, first_seen_at, run_id`를 둔다. 추가, 소실, 금액 불일치를 구분한다. 근거와 차이 행은 추가 전용이다. 감사를 위해 서로 다른 관찰의 원본을 UPDATE로 바꾸지 않는다. 과거 V65만 있는 건의 차이는 `UNKNOWN_BASELINE`으로 기록해 “후발”로 단정하지 않는다.

#### 후발 입력 검출

새 전환·보정의 커밋을 아는 광고 쓰기 경로에서 해당 원 전환 날짜의 확정 여부를 확인해 재점검을 앞당긴다. 이때 예약을 쥔 채 마감 행까지 잠그지 않는다. 커밋 후 별도 짧은 처리로만 요청한다. S와 최초 확정 커밋 사이에 다른 입력이 커밋되는 경우 이 요청이 빗나갈 가능성이 있어 **기한순 순환 재점검**도 둔다. 확정 후 첫 점검을 바로 예약하고, 이후에는 최신날만 보지 말고 오래된 마감도 순환한다. 새 순액을 기존 값에 덧붙이는 대신 최초 명세와 현재 출처 집합을 양방향 비교한다. 후발 원천에 대응하는 광고 보정이 아직 없으면 미반영 경보를 내고, 실제 반영 뒤 해당 출처의 차이를 남긴다.

#### 운영 설정과 승인된 재개

`AD/config/AdProperties.java`와 `RES/application.yml`에 `atlas.ad.close-mode`(paused, shadow, guarded), `close-start-day`, `close-discovery-limit`, `close-batch-size`, `close-audit-limit`를 제안한다. 하이픈이 있는 키는 `ATLAS_AD_CLOSE_*`에 명시 연결한다. 기본 paused이며 guarded에서 시작일, 양수 한도가 없거나 잘못되면 활성화하지 않는다. **추정** 재점검 10쌍/회, 1~4번째 실패 후 재시도 간격 30, 60, 120, 240초, 5번째 실패 후 REVIEW로 보낸다. 원천을 대조한 뒤 승인된 캠페인, 날짜만 재개하는 내부 서비스 `resumeClose(campaignId, day, expectedGeneration)`를 두고 사유, 시각을 기록한다. 확정, 과거 미확인 행에는 적용하지 않는다.

#### 모듈 표 소유권 검사

`IT/ModularDataOwnershipTest.java`는 표 소유권을 보지만 현재 81–82행의 도메인 SQL 순회 목록에는 ad가 없다. #1339에서 보강했다면 재사용하고 아니면 이 변경에 ad를 포함한다. `IT/ModuleBoundaryTest.java`의 ad → order → payment 구조를 유지한다. 애플리케이션 스케줄러에서 직접 도메인 SQL을 실행하지 않는다.

## 검증

### 테스트 행렬

**추정 입력:** UTC D = 2026-12-01. 동일한 두 캠페인 A, B, 무전환 캠페인 Z를 설정한다. A의 원 전환은 20,000원(수량 2 × 10,000원), B는 7,000원이다. A의 수량 1개 환불을 확정하면 A는 `20,000,000,000 − 10,000,000,000 = 10,000,000,000` micro-won, 건수 1이다. 각 사례는 독립 DB와 고정 Clock으로 실행한다. 조회, 보정, 시각, 입력 순서는 양쪽 조건이 같다.

| 유형 | 단계별 입력과 장애 지점 | 기대 결과와 관찰 지표 |
|---|---|---|
| 정상 | D의 원 전환과 환불 확정 → D+1 첫 대조 → 같은 회차 재호출 | A와 B 각각 확정 1건, 합계와 출처 및 건수 일치, 반복 신규 0건, 최초 시각과 해시 보존 |
| 무거래와 무전환 | Z의 이벤트 0건, 다른 캠페인은 노출만, 별도 전환은 전액 환불 | 각 대상의 마감 증거, 무거래 GET은 빈 결과, 노출만 있는 날의 지출 유지, 전액 환불일의 양수 원금과 0원·0건 |
| UTC 경계 | D 시작 직전 1µs, 정각, 다음 정각 직전 1µs 및 다음 정각의 전환, 회차 도중 자정 통과 | D 안쪽 두 전환만 포함, 오늘과 미래 호출의 저장 0건, 호스트 시간대 변경에도 같은 결과 |
| 전환 전체 실패 | 전환 조회 예외 뒤 보정은 성공, 다음 회차에서 원천 복구 | 범위를 모르는 실패 회차의 신규 확정 0건, 다음 회차 재검증, 기존 실패 계수와 대기 시간 확인 |
| 일부 미전환 | B는 선행 회차에서 전환 커밋, A의 적격 PAID 주문은 전환 직전 실패 및 A로 범위 한정, 후보별 독립 트랜잭션 도입 시에만 같은 회차 B 성공 검사 | A만 대기, 완결된 B 마감 가능, 원 전환 0건을 무거래로 잘못 분류하면 실패 |
| 전체 롤백 | 현행 `reconcileConversions` 단일 트랜잭션에서 B 신규 전환 INSERT 후 A의 SQL 오류 주입 | B까지 롤백, A와 B 미확정, 범위를 모르면 회차 전체 보류, 다음 회차 두 전환 커밋 후 재판정 |
| 부분 보정 | A의 완료 환불만 롤백, `reconcileConversionAdjustments`에서 예외 처리 뒤 0 반환 | A 미확정, B 정상, 재처리 뒤 A 순액 10,000원, 개별 실패와 전체 예외 계수 분리 |
| 시각 역전 | 요청은 D 이전, 완료 커밋은 ① S 직전, ② S 직후와 마감 커밋 사이, ③ 마감 커밋 후 | ①은 반영 전 확정 금지, ②와 ③은 최초 명세 유지 및 후발 −10,000원 차이 한 건, 첫 시도 실패 시 S 미확정 및 다음 성공까지 새 입력 포함 |
| 동시성 | 두 인스턴스의 같은 날짜와 캠페인 선택, 진입 순서를 바꾼 반복 | 한쪽만 확정, 다른 쪽은 건너뜀 또는 새 시점에서 검증, V65 1행과 명세 한 세트, 충돌과 대기 수 기록 |
| 시간 초과와 중간 실패 | `lock_timeout=500ms`, `statement_timeout=5s`, 마감 INSERT 직후 또는 사실 목록 중간 오류 주입 | 커밋 전 V65, 명세와 SEALED 각 0건, 다음 시도 재개, `SKIP LOCKED` 건너뜀과 일반 쿼리 timeout 계수 분리 |
| 재기동과 응답 유실 | 저장 직전 또는 직후 컨텍스트 종료, DB 유지 뒤 새 인스턴스 시작 | 직전 종료는 다시 처리, 직후 유실은 재조회만, 원 전환과 스냅숏 UPDATE/DELETE 거부 확인 |
| 중단과 누락일 | D부터 3일 중단 후 D+3 재시작, 중간 날짜 한 캠페인만 실패, 최신 날짜 일부는 기존 확정 | 미마감 중 가장 오래된 날짜부터 한도 내 처리, 실패한 쌍만 재시도, 미처리 수와 가장 오래된 미마감 시간 확인 |
| 늦은 입력과 재처리 | A 확정 뒤 나머지 1개 완료 환불, 두 차례 재대조 후 감사 재실행, 별도 군에서 과거 시각 전환 도착 | 최초 순액 10,000원과 1건 유지, 현재 0원·0건 차이와 원천 근거 기록, 중복 차이 0건, 늦은 전환에도 원본 보존 |
| 구버전과 재배포 | 당시 근거 없는 V65 행 적재, 호환 버전 두 대에서 shadow와 guarded를 거쳐 paused 전환 | 구형 캡처 차단, 기존 해시 변화 0건, LEGACY_REVIEW 수 확인, 정책 기동 전 빈 과거 날짜 자동 확정 금지 |
| 부하와 고립 | 30일 × 100캠페인, 일부 무거래, 한 캠페인에 전환 집중, 같은 총량의 균등 분포와 비교 | 한 번에 처리하는 상한, 메모리, 타임아웃과 정상 캠페인 지연 관찰, 큰 날짜를 영구 건너뛰면 실패 |

데이터베이스 오류는 테스트 전용 연결, 대역에서만 주입한다. `CountDownLatch`로 S 직전, 직후를 고정하고 각 연결의 관측 순서와 커밋 결과를 원자료에 남긴다. 암묵적 sleep이나 이벤트 발생 시각만으로 커밋 순서를 판단하지 않는다.

### 측정 방법과 판정

#### 기준선 재현

기준선 A는 현행 전날 일괄 캡처, 후보 B는 검증 후 한 쌍씩 확정이다. 기준선의 날짜가 시스템 UTC에 의존하므로 별도 시험 어댑터로 기존 순서와 `minusDays(1)`만 재현하고, 실제 스케줄러에는 실행 당일 기준 어제 데이터로 동일 동작을 확인한다. 시각 제어 외 변경이 섞이면 기준선을 다시 만든다.

#### 기대표와 비교 지표

독립 기대표는 입력 생성기가 소유한다. 사건별 `expectedDay, campaign, bid, order, source, amountMicros, visibleAtBarrier`를 저장하고 각 S의 barrier 이전에 커밋된 사실로 재구성한다. 후보의 집계 SQL·대조 함수는 재사용하지 않는다. 원천별 양방향 차집합, 누락일 `대상 − 신규 확정 − 기존 확인 가능 확정`, 불완전 확정 수, 중복 수, 최대 미마감 시간 `관측 시각 − D+1 00:00Z`, 복구 시간 `정상 복귀 → 마지막 누락 해소`를 집계한다. LEGACY_REVIEW와 영구 미결은 별도 분모로 공개한다.

#### 반복 조건과 자원 기록

JDK 25, PostgreSQL 18.6, 한 테스트 fork, 동일 Hikari 32와 데이터 시드 1340을 쓴다. **추정** 소형 정상, 실패 각 30회, 경쟁, 저장 중단 경계 각 100회, 대량 10만 전환을 균등 또는 한 캠페인에 80% 집중시켜 조건별 웜업 1회 제외 후 AB, BA, BA, AB 4쌍을 비교한다. 실제 컨테이너 CPU, 메모리 제한, 앱 힙, DB 통계, 스키마 버전, GC, 락 대기, 재점검 쿼리 수와 명세 표의 `pg_total_relation_size`를 함께 기록한다.

#### 수동과 실제 30초 간격

실제 종료 후 대기 30초와 지연 없는 수동 호출을 분리한다. 수동 회차를 실제 복구 시간처럼 쓰지 않는다. 예를 들어 처리 상한 20쌍, 3,000쌍이면 한 작업자에서 최소 150회다. 회차 처리 5초 가정의 단순 계산은 `150 × 5 + 149 × 30 = 5,220초`(추정)이고 첫 기동 지연, 오류, 다른 작업은 별도다. **추정** 무장애 실시간 실험의 목표는 3,000쌍 2시간 이내, 3일 × 3캠페인 중단은 정상화 후 2회차 이내다. 이 한도가 실제 요구에 맞는지는 미결이다.

#### 실패 판정과 규모 상한

미완결 확정, 잘못된 출처, 마감 변경, 복구 후 누락은 한 건이라도 실패다. 시간, 자원 목표를 넘으면 후보 검사와 마감 INSERT, 원천 조회, 날짜 후보 생성의 p50/p95/p99를 분단계로 보고한다. 큰 하루가 반복 실패하면 검증을 생략하지 않는다. 별도 고정 입력 목록을 먼저 내구화한 뒤 여러 페이지로 증명하는 대안을 측정할 때까지 해당 쌍은 REVIEW로 둔다.

### 실행 명령과 증거

해당 worktree 루트에서 실행한다. Docker는 [README](../../README.md)의 Colima 소켓 설정을 따라 로컬 context만 사용한다. 터미널 출력은 `RUN_LOG_DIR`, 합성 부하의 CSV와 JSON은 JUnit에 기록한 실행 폴더에 남긴다.

```bash
set -euo pipefail
: "${JAVA_HOME:?JDK 25 설치 경로 지정}"
export JAVA_HOME ATLAS_TEST_FORKS=1
unset ATLAS_TEST_SHARD
if [[ $(docker context show) == colima* ]]; then
  export DOCKER_HOST="$(docker context inspect --format '{{.Endpoints.docker.Host}}')"
  export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
fi
docker info --format '{{.ServerVersion}}'
source load-tests/lib/atlas-local.sh
RUN_LOG_DIR="$ATLAS_LOCAL/out/issue-1340/$(date -u +%Y%m%dT%H%M%SZ)"
unset ATLAS_OUT
mkdir -p "$RUN_LOG_DIR"
git rev-parse HEAD > "$RUN_LOG_DIR/revision.txt"
./gradlew :Atlas-ad:check :Atlas-application:bootJar --console=plain
./gradlew :Atlas-application:test --rerun-tasks --console=plain \
  --tests 'com.atlas.application.service.AdConversionSchedulerTest' \
  --tests 'com.atlas.ad.AdServingIntegrationTest' | tee "$RUN_LOG_DIR/baseline.log"
```

**후속 추가 후:** `Atlas-ad/src/test/java/com/atlas/ad/service/impl/AdDailyCloseTest.java`에 대상, 경계, 재시도 계산, `IT/ad/AdDailyCloseIntegrationTest.java`에 동시성, 소유자 시점, 원자성, `IT/ad/AdDailyCloseRecoveryTest.java`에 중단, 재개, 후발 차이, `IT/ad/AdDailyCloseLoadTest.java`에 비교 부하를 넣는다. 기존 `IT/application/service/AdConversionSchedulerTest.java`는 생성자에 Clock을 전달하고 전역 실패, 부분 실패, 예외 없는 0건을 분리한다. 부하 테스트만 `System.getenv("ATLAS_1340_LOAD")`로 명시 활성화한다. 부하 시험이 JUnit 출력에 기록한 실행별 경로에 `input.csv`, `barriers.csv`, `snapshots.csv`, `late-diff.csv`, `timeline.csv`, `resources.json`을 남긴다.

```bash
./gradlew :Atlas-ad:test --rerun-tasks --tests 'com.atlas.ad.service.impl.AdDailyCloseTest'
./gradlew :Atlas-application:test --rerun-tasks --console=plain \
  --tests 'com.atlas.ad.AdDailyCloseIntegrationTest' --tests 'com.atlas.ad.AdDailyCloseRecoveryTest' \
  --tests 'com.atlas.ad.AdServingIntegrationTest' --tests 'com.atlas.application.service.AdConversionSchedulerTest' \
  --tests 'com.atlas.ModularDataOwnershipTest' --tests 'com.atlas.ModuleBoundaryTest' \
  --tests 'com.atlas.schema.FlywayConcurrentMigrationIntegrationTest' | tee "$RUN_LOG_DIR/recovery.log"
ATLAS_1340_LOAD=1 ./gradlew :Atlas-application:test --rerun-tasks \
  --tests 'com.atlas.ad.AdDailyCloseLoadTest' --console=plain | tee "$RUN_LOG_DIR/load.log"
python3 scripts/db/migration-lint.py --base origin/main --head HEAD
./gradlew clean check --console=plain
```

마이그레이션 검사는 구현 커밋을 포함한 HEAD에서만 증빙이 된다. `load-tests/ad-bid-load.js`는 광고 입찰 부하이므로 마감 복구 시험을 대체하지 않는다.

## 위험·후속 작업

### 관측 범위

기존 `atlas.ad.conversion.reconcile.failed`, `atlas.ad.conversion.adjustment.failed`, `atlas.ad.conversion.snapshot.failed`는 예외 지표다.

`grafana/dashboards/atlas-ad.json`에는 `atlas.ad.close.pending{state}`, `atlas.ad.close.oldest.age`, `atlas.ad.close.result{outcome,reason}`, `atlas.ad.close.duration{stage}`와 `atlas.ad.close.difference{kind}`를 둔다. 처리 완료는 커밋 이후 기록한다.

로그와 트레이스에는 run ID와 UTC 날짜, 처리 단계, 오류 분류, 대조 건수와 시도 횟수만 남긴다. 구매자 및 결제 정보와 토큰, 고유 주문 번호를 라벨로 넣지 않는다.

### 경보와 진단

불완전 확정, 근거 없는 신규 확정 1건, 두 회차 연속 정상 대상 미진행, REVIEW 발생, 최고 대기 2시간 초과를 경보 후보(추정)로 둔다. `ad_close_day`의 사유별 대기 수 → 해당 날짜, 캠페인의 원천/전환 차이 → 잠금과 스케줄러 지연 → 복구 확인 순으로 좁힌다. 미완료가 있는데도 신호가 끊기면 마지막 성공 시각과 발견 작업의 정지 여부부터 본다.

### 배포 순서

기존 코드는 기능 플래그를 모른다. 구버전의 캡처 경로가 열린 상태에서 새 검증을 신뢰하지 않는다. 격리 환경에서 기존 캡처가 실행되지 않는 구간을 확보하고 모든 노드에 마감만 보류하는 호환 버전을 먼저 배치한다. 신규 표 생성 → shadow로만 대조 → 정상, 실패, 기존 이력 확인 → guarded 순이다. `atlas.scheduling.enabled=false`는 다른 업무까지 멈추므로 전체 운영 스위치로 쓰지 않는다.

### 롤백

마감 쓰기만 paused로 바꾸고 진행 중 트랜잭션 종료를 확인한다. 환불·전환 보정과 읽기는 계속한다. 기존 V65와 근거는 보존하고, 잘못된 확정은 변경 없이 차이 명세와 검토 사유를 남긴다. 구형의 무조건 캡처를 재활성화하지 않는다. 장애 원천 수리 → 원천 재대조 → 시험 대상 1쌍의 shadow 일치 → 가장 오래된 미확정부터 한도를 둬 재개한다. 반복 오류가 남으면 자동 마감으로 강등하지 않는다.

### 통합 의존성

권장 순서는 **#1338 → #1339 → #1340**이다. #1338의 선택 주문, 귀속일, 기존 혼합 행 분류는 독립 기대표를 결정한다. #1339는 공통 `AdServingServiceImpl`, `AdServingService`, 스케줄러의 결과 전달과 실패 건을 공유한다. #1339의 최적화 채택은 선행 조건이 아니다. 후보별 트랜잭션 격리가 다른 작업에서 먼저 병합되면 통합 SHA에서 반환 계약과 실패 전달을 재검증한다. #1334의 공용 스케줄러, #1336의 연결 예산, #1337의 재배포와 측정 환경이 겹치므로 동시 부하 실행을 피한다.

## 추적과 완료 조건

[FR-028~030 및 전환 보정 요구](../01-requirements/requirements-index.md), [D-276·D-279](../00-governance/decision-log.md), [ADR-0183](../02-decisions/adr/ADR-0183-ad-conversion-refund-adjustment.md)의 완료 환불과 불변 원본, [ADR-0186](../02-decisions/adr/ADR-0186-ad-dispute-allocation-and-daily-snapshot.md)의 첫 마감 불변을 유지한다. [EXP-205](../03-experiments/EXP-205-ad-conversion-adjustment.md)의 순차 환불, [EXP-208](../03-experiments/EXP-208-remaining-limits-measurement.md)의 소규모 처리량은 이번 완결성·중단 복구 결과가 아니다. [변경 증거 기준](../00-governance/change-evidence-standard.md)에 따라 기존 기록을 소급 교체하지 않는다.

- [ ] 최초 성공 시점, 후발, 무거래 및 복구 시작일 정책과 예외 검토, 통합 직전 빈 번호의 `docs/02-decisions/adr/`에 기록
- [ ] 원천별 검증표와 실패 뒤 보류 로그, 캠페인별 날짜의 최초 확정 증거, 변경 방지와 후발 차이 추적 확인
- [ ] 미완료와 최고 대기를 포함한 전후 수치, 컨테이너 자원, 저장 증가량과 실시간·수동 복구의 구분, `docs/03-experiments/`의 다음 빈 번호에 기록
- [ ] 구버전 차단과 paused 복귀, 미결 재개, 무거래와 누락일 식별의 [운영 가이드](../operations-guide.md) 반영
- [ ] 미실행 검증의 [PR 양식](../../.github/PULL_REQUEST_TEMPLATE.md) 명시

## 구현 뒤 검증 기록

- 적용 근거: [ADR-0204](../02-decisions/adr/ADR-0204-ad-daily-close-recovery.md), [EXP-225](../03-experiments/EXP-225-ad-daily-close-recovery.md), [운영 가이드](../operations-guide.md#광고-귀속과-마감의-통합-점검)
- 시험 결과: 단위, 계약 45건, PostgreSQL 통합 40건, 축소 재생 시험 1건, 실패, 건너뜀 0건
- 축소 정합성: 비교 대상 96쌍 중 기준선 20쌍 저장과 후보 96쌍 저장, 처리량과 지연 개선 주장 제외
- 로컬 장애, 복구: V67→V73, `shadow` 무쓰기와 `guarded` 첫 마감, 앱, VM 재기동 뒤 최초 순액 20,000원 유지, 후발 환불 −10,000원 1건 분리
- 운영 적용 보류: 전체 `clean check`, 본부하와 실제 재시도 30초 간격, #1338·#1339 통합 회귀 및 승인 시작일 미충족
- 화면 증거: [후속 합성 재현](../03-experiments/EXP-225-ad-daily-close-recovery.md#후속-합성-재현의-실제-grafana-화면)에서 원본 `up` 11점과 후발 `ADDED` 4점, 실제 Grafana PNG 두 장 검증

## RDD 기록

**이력서 한 줄 초안:** 대조 실패와 장기 중단으로 광고 실적이 틀린 채 고정될 위험 → 시간 유예와 원천별 완료 증명을 비교 → 캠페인·날짜별 최초 확정과 후발 차이 분리 → 로컬 재기동 뒤 최초 순액과 명세 보존, 축소 합성 재생의 마감 대상 96쌍 중 누락 0건 확인. 운영 처리량은 측정하지 않았다.

1. 왜 스케줄러가 성공했어도 최초 마감을 보류해야 하는가?
2. 자정 기준 재계산이나 일괄 덮어쓰기와 비교할 때 첫 성공 시점의 어떤 한계를 감수했는가?
3. 검증 직후 환불이 끝나거나 최초 저장 직후 서버가 종료되면 어떤 증거로 복구 범위를 정하는가?
