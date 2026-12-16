# 누적 이력 증가에 따른 광고 환불 보정 지연 검증

- Refs #1339 · [Issue #1339](https://github.com/Neo1228/ATLAS/issues/1339) · △ Proposed · 난이도 상 · 2026-12-16
- 출발점: `main` `5d9d63ac27686c341274003c651ff2b2214ff9a0`. 최초 계획 시점 기준으로 신규 측정, 장애 주입 및 구현 모두 미실행. 아래 과거 EXP 인용·코드 기본값 외 새 수치와 목표는 **추정**이다.

## 진행 상태

[EXP-224](../03-experiments/EXP-224-ad-adjustment-scaling.md)에 A/B 실행기, 독립 대조, 복구 시험과 판정 명령을 기록했다. 2026-12-16 빌드와 단위·경계 검사는 통과했다. 다른 실험의 PostgreSQL이 실행 중이라 로컬 자원 검사에서 두 번 모두 종료 코드 6을 반환했다. 신규 DB 통합·복구·부하 시험은 실행하지 않았다.

- 구현 범위: A 전체 순회 200건과 B 전체 순회 600건의 비교, 모듈 소유권 검사, 환불 경로 독립성·실패 복구 시험
- 변경 보류: A/B 한계 미확인과 상태 시각 열 미승인으로 C, 진행 위치, 신규 마이그레이션과 운영 설정 변경 제외
- 근거 구분: 아래 제안값은 추정, 실제 실행 명령, 검증 건수 및 후속 절차는 EXP-224 기준

## 목적

**오늘 끝난 환불 건수가 같아도 과거 주문이 쌓일수록 광고 매출에서 환불액이 늦게 빠져 광고주가 낡은 실적을 볼 수 있다.**

첫 질문은 “더 빠른 방법이 있는가”가 아니라 “현재 방식은 어느 규모에서 늦어지며 그 시간을 어디에 쓰는가”다. 변경이 없는 과거 전환을 읽는 비용과 신규 보정의 가시화 지연을 분리한다. 주문 환불이 광고 장애를 기다리는 변경은 허용하지 않는다.

- 성공: 독립 대조 대비 누락·중복·순액 차이·원 전환 변경이 모두 0이다. 정상 유입군의 완료 커밋 → 보정 가시화 p95 목표는 **60초 이하(추정)**다. 미완료, 최장 대기, 원천 쓰기 비용을 함께 판정한다. 목표를 만족하고 비용 절감도 작다면 새 경로를 도입하지 않는 것이 유효한 결론이다.
- 범위 밖(Non-goals): #1338의 주문 선택 변경, #1340의 마감 정책·누락일 채우기, 고객 환불·분쟁 금액 변경, 외부 결제 호출, 운영 DB 변경, 단순 스케줄러 증설이나 이벤트 시스템 전환. #1295는 아직 전환되지 않은 광고의 후보 독점 문제였다. 여기서는 **전환이 끝난 뒤**의 탐색만 다룬다.

## 근거와 설계

### 사실(Fact)

경로 약칭은 루트 기준이다. `AD` = `Atlas-ad/src/main/java/com/atlas/ad`, `ORD` = `Atlas-order/src/main/java/com/atlas/order`, `PAY` = `Atlas-payment/src/main/java/com/atlas/payment`, `APP` = `Atlas-application/src/main/java/com/atlas/application`, `IT` = `Atlas-application/src/test/java/com/atlas`, `RES` = `Atlas-application/src/main/resources`.

| 코드·근거 | 관찰한 사실 | 잘못된 해석 방지 |
|---|---|---|
| [AdConversionScheduler.reconcile](../../Atlas-application/src/main/java/com/atlas/application/service/AdConversionScheduler.java) 35–55, [application.yml](../../Atlas-application/src/main/resources/application.yml) 116–130 | 첫 실행 기본 15초, 전환 → 보정 → 전날 캡처를 순서대로 실행한 **뒤** 30초 대기한다. | 30초마다 시작하는 고정 주기가 아니다. 다른 작업의 대기와 본 실행 시간을 분리해야 한다. |
| [AdServingServiceImpl](../../Atlas-ad/src/main/java/com/atlas/ad/service/impl/AdServingServiceImpl.java) 759–784, [AdBidRepository](../../Atlas-ad/src/main/java/com/atlas/ad/repository/AdBidRepository.java) 127–155 | `reconcileConversionAdjustments`는 매번 null 커서로 시작한다. `findConvertedCandidates`는 CHARGED, CONVERSION, 주문 ID가 있는 전체 후보를 `(occurred_at, bid_id)` 순으로 페이지 처리한다. 후보마다 별도 `TransactionTemplate.execute`를 호출하고 예외는 계수 후 다음 건으로 넘어간다. | `atlas.ad.conversion-batch-size=200`은 페이지 크기다. 대상 600개를 3번의 주기로 나누는 상한이 아니다. 반환값 0은 성공 증명이 아니다. |
| `AD/service/impl/AdServingServiceImpl.java` 796–882, [AdConversionAdjustmentRepository](../../Atlas-ad/src/main/java/com/atlas/ad/repository/AdConversionAdjustmentRepository.java) | 예약을 잠그고 항목·누적 보정을 읽는다. 잔여가 있으면 주문 서비스로 환불·분쟁·역전을 재구성한다. 원장 키와 출처에 유일 제약이 있다. | 이미 모두 차감된 전환은 일찍 끝난다. 이력을 전부 순액 0으로 만들면 비용을 낮게 추정한다. |
| [OrderAttributionRepository.findRefundRows](../../Atlas-order/src/main/java/com/atlas/order/repository/OrderAttributionRepository.java), [OrderRefundRepository.updatePaymentStatus](../../Atlas-order/src/main/java/com/atlas/order/repository/OrderRefundRepository.java) 256–260, [V1](../../Atlas-application/src/main/resources/db/migration/V1__baseline.sql) 603–621 | 환불 사실의 시각은 `created_at`이다. 완료 전환 시 현재 SQL은 상태만 바꾼다. 오래된 PENDING이 오늘 COMPLETED가 될 수 있다. | `created_at`, 환불 UUID, `ad_conversion_adjustment.recorded_at` 중 어느 것도 환불 **커밋** 시각이 아니다. |
| [OrderServiceImpl](../../Atlas-order/src/main/java/com/atlas/order/service/impl/OrderServiceImpl.java) 656–746, [PaymentProviderAdjustmentRepository](../../Atlas-payment/src/main/java/com/atlas/payment/repository/PaymentProviderAdjustmentRepository.java) 49–70 | 주문은 FAILED를 제외한 이전 수량을 고려하고 COMPLETED·NOT_APPLICABLE만 반영한다. `findPostedLosses`는 주문 또는 checkout 소유 시도의 POSTED DISPUTE·REVERSAL만 조회한다. | 후보 탐색과 금액 계산을 분리한다. HOLD·REVIEW·PENDING은 손실이 아니며 checkout 소유 건을 빼면 누락된다. |
| [EXP-205](../03-experiments/EXP-205-ad-conversion-adjustment.md), [EXP-208](../03-experiments/EXP-208-remaining-limits-measurement.md) | 과거 PostgreSQL 18.6·JDK 25 실험에서 600개 첫 실행 4,450.4ms, 같은 데이터 재실행 1,591.1ms(각 1회), 추가 0건. 일회성 probe는 삭제됐다. | 4.45초는 전체 처리 시간이지 개별 p95가 아니다. 30초를 더한 34.45초도 지연 보장이 아니다. EXP-205의 초기 3 poll 가정은 현 코드의 페이지 반복과 다르다. |

### 가정(Assumption)과 반증 계획

| 가정 | 근거 → 검증 | 기각하는 경우 |
|---|---|---|
| H1. 이력 증가가 변경 없는 조회와 예약 잠금을 늘린다. | 매번 처음부터 대조한다. 동일한 600개 변경을 놓고 이력별 후보 수·조회 수·쿼리별 시간·읽은 블록·정렬 임시 파일을 비교한다. | 시간이 늘어도 원인이 신규 입력 트랜잭션의 잠금·GC·수집기라면 이력 문제로 돌리지 않는다. |
| H2. 페이지 확대만으로는 개별 거래 왕복 수가 줄지 않는다. | 전환당 transaction이 분리된다. 200과 600을 맞비교하고 페이지 SELECT와 주문·손실 조회를 분해한다. | 600에서 기준을 만족하고 원천 쓰기 비용과 메모리가 안전하면 복잡한 증분 경로를 기각한다. |
| H3. 바뀐 주문과 새 전환을 먼저 보면 지연을 누적 건수에서 분리할 수 있다. | 환불·손실·전환은 서로 다른 시점에 확정된다. 변경 우선 경로와 순환 재검사를 각각 끄고 역순·누락 실험으로 분리한다. | 순액 차이, 무기한 대기, 환불 지연 악화가 생기거나 총 조회 비용이 충분히 줄지 않으면 도입하지 않는다. |

### 미결(Open question)과 선택 기준

- 운영 유입·이력·환불 지연 허용치는 미확인이다. 아래 수치는 [용량 프로필](../01-requirements/capacity-profiles.md)의 offered/완료 구분을 따르는 **합성 비교 조건**이다. 운영 약속으로 쓰지 않는다.
- 환불 상태 변경 시각을 주문 소유 표에 추가할 수 있는가? 승인·효과 확인 전에는 아래 A/B만 실행한다. 시각 추가가 허용되지 않으면 C를 강행하지 않고 페이징/일괄 조회 대조의 한계를 기록한다.
- 한 checkout에 여러 주문과 손실이 묶인 경우 원천 배분 결과 자체가 모호하면 금액 정책을 새로 만들지 않는다. #1338 선택 결과와 주문 모듈의 승인된 손실 배분을 고정하고, 정책 미결 건은 별도 표본군으로 표시한다.

| 비교군 | 변경과 의미 | 비용·판정 |
|---|---|---|
| A(기준선) | 현재 전체 순회, 200개씩 읽기 | 추가 상태 없이 누락을 재검사한다. 하중이 낮고 목표를 지키면 유지한다. |
| B(단순 대안) | 같은 순회, 600개씩 읽기 | 페이지 왕복만 줄이고 기존 건별 트랜잭션은 유지한다. 설정이 미전환 대조에도 적용되므로 통합 실험에서 그 영향도 본다. |
| C(조건부 후보) | 바뀐 주문·확정 손실·신규 전환 힌트와 제한된 순환 재검사 | 신규 표·진행 위치·실패 격리, 쓰기 비용이 생긴다. A/B가 한계를 보인 조건에서만 구현한다. |
| 최근 전환 시각만 따라가기 | 구현이 가장 짧다 | 과거 주문의 늦은 환불, 역순 커밋, 전환 전에 끝난 환불을 잃는다. 비교용 오류 주입 이외에는 채택하지 않는다. |

## 시각화

```mermaid
flowchart TD
    R[주문 소유 환불 상태 변경] --> H[주문 서비스의 변경 힌트]
    P[결제 소유 확정 손실] --> H
    H --> E[주문 ID로 광고 전환 검색]
    N[늦게 등록된 전환] --> Q[광고 작업 등록과 진행 위치를 함께 커밋]
    E --> Q
    S[제한된 전체 순환 재검사] --> Q
    Q --> L[한 작업 잠금 뒤 해당 예약 잠금]
    L --> O[주문 서비스에서 현재 확정 사실 재조회]
    O --> I[잔액과 고유 키로 보정]
    I --> D[보정과 작업 완료 동시 커밋]
    O -->|오류| F[롤백 후 실패 건만 지연 재시도]
    F --> L
    D --> V[독립 전체 대조와 가시화 시간 측정]
```

## 측정 계획: 후보 구현보다 먼저 실행

### 1. 같은 비용을 비교할 수 있는 입력

1. `IT/ad/AdAdjustmentScaleIntegrationTest.java`와 `IT/ad/AdAdjustmentDataset.java`를 **후속 추가**한다. [기존 통합 시험](../../Atlas-application/src/test/java/com/atlas/ad/AdServingIntegrationTest.java)의 `paidOrder`·`insertRefund`·`insertProviderLoss`를 기준으로 예약, 광고주, 소재, PAID 주문, 전환, 스냅숏의 유효한 행을 만든다. 소량에서 실제 서비스로 만든 결과와 대량 JDBC 배치 시드의 FK·상태·금액이 일치하는지 먼저 확인한다. 거래 원장 제약·트리거를 끄지 않는다.
2. JDK 25, 테스트 전용 PostgreSQL 18.6, 같은 Flyway 버전, 고정 CPU·메모리와 JVM 힙, 동일 Hikari 한도 32, 단일 테스트 fork다. **추정** 시험 자원은 DB 2 vCPU/4GiB, 시험 JVM 힙 1GiB다. Testcontainers 전용 인스턴스에서 제한을 설정·조회해 저장한다. 한도를 통제하지 못하면 실제 노출 자원과 제한을 쓰고 다른 기기 결과와 섞지 않는다. 공유 컨테이너 설정은 수정하지 않는다.
3. **추정** 테스트 데이터 난수 시드 1339. 이력 H = 0·10,000·100,000개. 각 군에 변경 대상 600개를 **별도**로 넣는다. 무변경도 H+600개다. 이력의 70%는 미차감, 20%는 부분 차감, 10%는 순액 0으로 고정한다. 변경 600개는 기본 한 항목 10,000원 × 수량 2, 환불 수량 1, 신규 보정 600행, 합계 −6,000,000,000,000 micro-won이다. 처리 순서 앞·중간·끝에 200개씩 배치한다. H=0은 변경 대상 내 세 구간으로 나눈다.
4. 따로 20행/초 × 180초 = 3,600행의 연속 유입군을 둔다(**추정**). 추가 3,600전환을 먼저 만들고, 직전 요청 완료를 기다리지 않는 고정 도착 방식이다. 1차는 50ms마다 한 환불(3,600건 × 한 항목), 2차는 EXP-205 가정처럼 100ms마다 한 환불(1,800건 × 두 항목)이다. 2차의 나머지 전환 1,800건은 원천 총량을 맞추는 무변경 대조군이다. 제출 지연, 완료, 거절, 미완료를 각각 기록한다. 환불 확정은 실제 `OrderRefundRepository.updatePaymentStatus`를 호출해 별도 연결에서 커밋한다. 원천 서비스 전체 지연 검증은 `OrderRefundLifecycleIntegrationTest`를 확장한 JUnit 통합 시험에서 로컬 대역으로만 확인한다. 외부 결제망을 호출하지 않는다.
5. 각 조건은 독립 DB에서 동일 초기 상태·통계를 복원한다. 시드 후 `ANALYZE`하고 다른 데이터 1회 웜업은 제외한다. A/B는 AB·BA·BA·AB 순으로 4쌍, C까지 비교할 때는 ABC·BCA·CAB·CBA·BAC·ACB로 6회씩 재실행한다(**추정**). 시드별 행 수·체크섬·JDK·이미지 digest·환경·시작 및 종료 시각을 보관한다. 캐시가 찬 실행과 재기동 직후를 분리한다.

### 2. 무엇을 재는가

- **주 판정:** 테스트 DB에만 `track_commit_timestamp=on`을 시작 시 설정하고 실제 값을 확인한다. 상태 변경 결과와 보정 행의 `xmin`에 대한 `pg_xact_commit_timestamp(xmin)`을 각 커밋 직후 독립 연결에서 읽는다. 테스트 데이터의 해당 행은 이후 수정하지 않는다. 한 환불이 여러 행이면 마지막 필수 보정 행의 가시화까지가 환불 지연이다. 보정 커밋 시각 차이와 독립 연결에서 최초 관측한 시각을 모두 남긴다. 타임스탬프 미지원·동결·NULL이면 별도 보조군으로 분리한다. 그때는 같은 JVM의 단조 시계로 원천 commit 호출 직전/반환 직후와 관측 직전/후를 모두 기록하고 오차 구간을 제시한다.
- 관측자는 별도 연결에서 마지막으로 못 본 키만 100ms마다 묶어 확인한다(**추정**). 관측 종료는 마지막 입력 뒤 300초, 손실·복구 시험은 별도 복구 제한을 사용한다. 새 전환보다 환불이 먼저인 군은 환불 기준 전체 지연과 두 사실이 모두 보인 시점 기준 처리 지연을 따로 보고한다. 마감된 `/stats`가 달라지지 않아도 원장 반영과 조회 고정을 혼동하지 않는다.
- 소스별 완료 분포 p50/p95/p99는 오름차순 `ceil(p × N)` 번째로 계산한다. 미완료는 +∞로 둔 전체 분포와 완료군 분포를 나란히 표기한다. 미완료 건수, 최고 대기, 지연 기준 초과율, 누적 backlog 기울기를 함께 낸다. 입력이 0이면 지연은 N/A, 작업 시간과 자원만 비교한다.
- **원인 분해:** ① 스케줄러를 끄고 `reconcileConversionAdjustments`만 호출해 첫 처리·재실행 ② 실제 `AdConversionScheduler.reconcile` 순서와 fixed delay를 동일하게 적용해 전환·보정·캡처별 소요 시간과 호출 대기 기록 ③ 타 작업이 있는 별도 군. 각 군에서 실행 시작 직후와 직전 유입을 나눠 최악 위상을 본다. 전체 경로의 결과로만 목표를 판정한다.
- `Atlas-application/build.gradle`의 datasource-proxy로 SQL 종류별 실행·반환 건수, 예약 락 횟수를 모은다. PostgreSQL의 `pg_stat_user_tables`·`pg_stat_database` 전후 차이, `pg_stat_activity`의 대기 이벤트, Hikari pending, CPU·GC·힙, 작업 표 크기와 WAL 바이트를 보관한다. `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)`은 첫/중간/끝 페이지 SELECT를 **별도 진단 회차**에서 실행한다. 결과 행 수와 실제 스캔한 행을 혼동하지 않는다. 관측자를 끈 대조군으로 수집 비용을 추정한다.
- 독립 판정기는 테스트 전용으로 주문·결제 원천의 확정 상태와 사전 입력표에서 예상 `(event, source_type, source_id, delta)` 집합을 생성한다. 기존 광고 코드나 후보 쿼리로 기대값을 만들지 않는다. 양방향 차집합과 전환별 순액·원본 해시를 비교한다. 정상 입력이 끝나면 충분히 기다린 뒤 기존 전체 대조를 한 번 더 실행한다. 이때 보정이 추가되면 **복구 가능했지만 후보가 누락한 것**으로 분류한다.

### 3. 채택·중단 판정

- **사전 등록할 추정 기준:** 정상군 각 반복에서 p95 ≤ 60초, 관찰 종료 미완료 0, 중복·누락·잘못된 손실·원본 변경 0이 필수다. 대조군보다 원천 환불 처리 p95가 10% 초과 악화되거나 새로운 타임아웃이 생기면 후보를 보류한다. 장애군의 복구 시간은 정상 지연과 섞지 않는다.
- A가 통과하면 B의 효과를 확인하고, 차이가 작은 경우 A를 유지한다. 가장 단순한 통과군 대비 C의 10만 이력 무변경 SQL 수·DB CPU가 모두 30% 이상 줄어드는 쌍이 6쌍 중 5쌍 미만이면 비용 절감을 주장하지 않는다(**추정**). A/B가 지연 기준을 못 지키는 경우 C는 지연·정합성·원천 보호 기준을 모두 통과해야 한다.
- 이력이 늘 때 헛도는 비용이 아니라 공유 작업자의 대기가 문제면 C 도입을 보류하고 #1334의 스케줄러 격리 실험과 결과를 분리한다. 후보가 모두 실패하면 실패 자료와 한계 규모를 결과로 남긴다. 목표를 사후에 낮추지 않는다.

## 조건부 변경 범위와 구현 순서

**A/B의 한계가 확인됐을 때만** 다음 순서로 C를 만든다. 공개 API, 환불 처리의 호출 방향, 금액 계산기와 광고 원장 키는 바꾸지 않는다. 광고에서 주문·결제 테이블을 직접 조회하지 않는다.

1. **입력 소유자.** `ORD/repository/OrderRefundRepository.java`의 `updatePaymentStatus`에서 상태가 바뀔 때만 일반 업무용 `payment_status_changed_at`을 DB 시각으로 함께 남긴다. `insertRequest`는 최초 PENDING을 기록한다. 이전 FAILED 전환도 다른 환불의 수량 계산에 영향을 줄 수 있어 재조회 힌트로 포함한다. 기존 행·구버전 writer의 null은 재검사로 처리한다. 동기 광고 호출, 광고 표 갱신, 별도 원격 요청은 없다. 이 열 추가로 생기는 쓰기 비용을 B와 따로 비교한다.
2. **조회 계약.** `PAY/repository/PaymentProviderAdjustmentRepository.java`에 POSTED DISPUTE·REVERSAL을 `(updated_at, adjustment_id)` 순으로 읽는 쿼리를 추가한다. `PAY/service/PaymentService.java`와 `PAY/service/impl/PaymentServiceImpl.java`는 새 `PAY/dto/response/PaymentLossChangeResponse.java`로 소유 주문 또는 checkout 한쪽만 반환한다. `ORD/repository/OrderAttributionRepository.java`는 `(payment_status_changed_at, refund_id)`의 환불 변경을 읽고 checkout ID를 `purchase_order`의 주문 ID 집합으로 변환한다. `ORD/service/OrderService.java`·`ORD/service/impl/OrderServiceImpl.java`에 `findAttributionChanges(source, afterTime, afterId, through, limit)`를 제안한다. `ORD/dto/response/OrderViewResponse.java`의 신규 응답은 `source, changedAt, sourceId, orderIds`다. 페이지 제한은 **출처 단위**로 걸고 한 checkout의 주문 집합을 잘라 커서를 전진시키지 않는다.
3. **광고 후보.** `AD/repository/AdBidRepository.java`에 주문 ID 묶음으로 전환을 찾는 조회, `(received_at, event_id)` 순의 새 전환 조회를 더한다. `occurred_at`은 과거일 수 있다. `received_at` 또한 실제 커밋 시각이 아니므로 힌트일 뿐이다. 주문에 아직 전환이 없다면 새 전환 스트림과 재검사로 따라잡는다. 여러 토큰이 한 주문에 대응할 수 있으므로 해당 주문의 모든 전환을 찾아 각자 저장된 항목만 차감한다.
4. **진행 위치와 재시도.** `AD/repository/AdAdjustmentWorkRepository.java`를 추가하고 기존 `AD/persistence/projection/AdProjections.java`에 페이지·작업 조회 결과 레코드를 추가한다. REFUND, LOSS, CONVERSION, REPAIR별 진행 행을 짧게 잠그고 이미 커밋한 페이지 다음부터 읽는다. 각 스트림의 회차 상한을 최초 시작 DB 시각으로 고정한다. 최근 5초 재독은 **완전히 끝난 회차 사이에만** 적용한다(추정). 페이지마다 되감지 않는다. 같은 시각에서는 원천 ID를 두 번째 키로 쓰고 정렬·비교는 같은 DB에서 수행한다. 작업 등록과 진행 기록은 같은 트랜잭션이다. 페이지 처리 실패는 둘 다 롤백한다. 등록 트랜잭션은 읽기 계약(광고 → 주문 → 결제)까지 전파하고 종료한다. 각 소비는 등록과 분리해 특정 건의 처리 실패가 이미 저장한 페이지의 진행 위치를 되돌리지 않게 한다.
5. **소비.** `AD/service/impl/AdServingServiceImpl.java`의 `reconcileConversionAdjustments`에서 현재 full 경로를 남기고 조건부로 위 후보 등록 → 소비를 실행한다. `FOR UPDATE SKIP LOCKED`로 기한이 된 작업 1개를 먼저 잡고 예약을 잠근 뒤 기존 `reconcileAdjustmentsFor`로 현재 원천 사실을 다시 읽는다. 보정 삽입과 해당 작업 삭제는 같은 트랜잭션이다. 작업 등록은 `ON CONFLICT (bid_id) DO UPDATE`로 합치며 진행 중이면 커밋까지 대기 후 다시 등록되게 한다. 소비 도중 새 사실이 들어왔을 때 뒤의 힌트까지 유실되는 `DO NOTHING`만의 구현은 피한다.
6. **부분 실패.** 작업·보정 롤백 후 새 트랜잭션에서 읽어 둔 작업 세대 번호가 같을 때만 시도 횟수와 다음 시각을 변경한다. 등록·재시도마다 세대를 높인다. 재등록은 기존 실패 대기·최초 감지 시각을 지우지 않는다. **추정** 재시도 간격 30·60·120·240초, 5회 실패 시 REVIEW로 분리한다. 실패 기록 자체가 실패하면 원 작업을 그대로 유지한다. 고장 난 한 건이 같은 회차를 독점하지 않도록 이번 회차의 재선택 대상에서 제외한다. 재개는 원천 상태를 확인하고 동일 키를 쓰는 제한된 관리 작업으로만 한다.
7. **누락 재검사.** 현재 `findConvertedCandidates`를 REPAIR의 순환 조회에 그대로 쓴다. 한 바퀴의 최대 `(occurred_at, bid_id)`를 고정해 유입 중에도 끝이 나게 하고 맨 앞부터 다시 돈다. 이전 위치보다 뒤늦게 커밋된 과거 건도 다음 바퀴에 들어온다. **추정** 정상 한도는 스트림당 신규 힌트 1,200개, 변경 우선 소비 1,200건, 재검사 200건을 각 실행에서 별도 보장한다. 조회 힌트 수와 실제 확장된 전환 수를 따로 기록한다. 재검사 대기열이 소비 한도를 초과하면 등록을 늦추고 진행 위치를 보존한다. 재검사로만 발견되는 10만 건의 최악 위치는 500회 이상 걸릴 수 있다. 1회 40초 가정이면 약 5시간 33분이다. 이는 60초 지연 보장의 근거가 아니다. 지연 상한을 허용할 수 없다면 C를 기각하고 전체 대조를 유지한다.
8. **상태 전달.** `AD/service/AdServingService.java`의 기존 int 결과는 호환용으로 두고 기존 `AD/dto/response/AdResponse.java`에 신규 회차 요약 레코드 `scanned, enqueued, applied, failed, pending, oldestPendingAt, repairCompletedThrough`를 정의한다. `APP/service/AdConversionScheduler.java`에서는 이 요약을 기록한다. 진행 위치나 inserted=0만으로는 #1340의 마감 허가를 내지 않는다. #1340은 같은 시점에 원천과 실제 반영 집합을 따로 확인한다.

### 스키마·설정·배포 순서

- 신규 파일은 `RES/db/migration/` 아래에서 통합 직전 다음 번호로 배정한다. 기준선의 마지막 버전은 V67이다. `V<다음>__refund_status_changed_at.sql`은 기존 표 하나에 nullable `timestamptz`만 추가한다. 기존 행 일괄 갱신은 없다. 다음 `__ad_adjustment_work.sql`에서 `ad_adjustment_progress(stream PK, cycle_start, through_time, through_id, after_time, after_id)`와 `ad_adjustment_work(bid_id uuid PK, generation bigint, priority, first_seen_at, next_at, attempts, state, last_error_code)`를 만든다. 진행 ID는 전환의 문자열 ID와 다른 UUID 키를 구분해 직렬화하고 조회할 때 원래 타입으로 비교한다. 작업 세대는 삭제·재생성 뒤에도 겹치지 않게 시퀀스를 사용한다.
- `config/module-table-ownership.txt`에 `app ad ad_adjustment_progress`, `app ad ad_adjustment_work`를 추가한다. 주문·결제 상태는 소유 모듈만 조회한다. [ModularDataOwnershipTest](../../Atlas-application/src/test/java/com/atlas/ModularDataOwnershipTest.java) 81–82의 도메인 SQL 검사 순회에 현재 ad가 빠져 있다. 해당 목록에 ad를 포함하고 [ModuleBoundaryTest](../../Atlas-application/src/test/java/com/atlas/ModuleBoundaryTest.java)의 ad → order → payment 방향을 유지한다.
- 새 작업 표의 `(state, priority, next_at, first_seen_at, bid_id)` 조회 계획을 본다. 기존 표의 `order_refund_request(payment_status_changed_at, refund_id)`, `payment_provider_adjustment(updated_at, adjustment_id)`의 POSTED 손실 부분 인덱스, 전환 대상 `ad_event(order_id)` 및 `(received_at, event_id)` 부분 인덱스는 실제 계획에서 비용을 확인한 것만 채택한다. 각각 별도 `CREATE INDEX CONCURRENTLY` 마이그레이션과 유효성 검사로 분리한다. 한 파일에 다른 DDL을 섞지 않는다. [EXP-188](../03-experiments/EXP-188-online-migration-lock-safety.md)의 잠금 제한을 따른다.
- `RES/application.yml`에 `atlas.ad.adjustment-mode`(`ATLAS_AD_ADJUSTMENT_MODE`, 기본 full), `adjustment-change-limit`, `adjustment-repair-limit`, `adjustment-lookback-millis`를 제안하고 `AD/config/AdProperties.java`에서 검증한다. 모드는 full → shadow(후보만 비교, 쓰기는 full만) → incremental 순이다. 설정 오류는 시작 시 막는다. 확장 DDL → 전 노드 상태 시각 기록 → 전체 대조·기존 누락 확인 → shadow 비교 → 한 노드씩 교체한다. 구버전이 한 대라도 남으면 null·누락을 전제로 full 검사를 유지한다.

## 테스트 행렬과 장애 복구

| 유형 | 단계별 입력 | 기대 결과·관측 |
|---|---|---|
| 정상·경계 | H별 변경 0·600 → 반복 실행. 페이지 크기−1, 동일, +1, 같은 시각의 서로 다른 ID | 첫 실행 기대 합계 일치, 재실행 추가 0. 마지막·다음 페이지 행의 누락·중복, 쿼리 수 확인 |
| 늦은 완료 | 30일 전 PENDING → 지금 COMPLETED. NOT_APPLICABLE도 포함. UNKNOWN·FAILED는 분리 | 완료·해당 없음만 차감한다. 생성 시각 기준으로 누락되지 않는다. 원천 commit부터 기록한다. |
| 역순 | 환불 확정 → 아직 전환 없음 → 과거 시각의 전환 저장. 반대로 순서 교환 | 두 경우 최종 금액 동일, 한 출처 한 번. 최초 가시 지연과 양쪽 입력 준비 후 지연 구분 |
| 분쟁·역전 | HOLD → POSTED, 독립 REVERSAL, 기존 부분 환불 뒤 남은 금액 초과 손실. 주문/checkout 소유 각각 | 승인된 잔액까지만 반영. 출처별 델타·수량 일치, 총 차감이 원금 이하. 다중 판매자 미결은 격리 |
| 커밋 역전 | 연결 A의 오래된 변경을 5초 초과 보류 → B의 뒷시각 먼저 커밋·진행 위치 저장 → A 커밋 | 최근 조회만으로 놓칠 수 있다. REPAIR 위치·회차를 추적하고 늦어도 다음 완전한 한 바퀴 뒤 반영되는지 검증 |
| 경합·중복 | 두 앱 컨텍스트가 같은 DB에 연결, 동일 페이지·같은 bid 경합, 처리 중 새 환불 커밋 | 한 원천 한 행, 두 번째 실제 환불은 손실 없이 후속 처리. 작업 세대·락 대기·커밋 수 기록 |
| 저장 중단 | 작업 등록 전, 등록 후 진행 저장 전, 작업 커밋 직후, 보정 INSERT 뒤 완료 전, 완료 커밋 후 응답 유실을 각각 주입 | 진행만 앞선 상태 0. 미커밋은 재시작 때 다시 발견하고 커밋된 건은 멱등. DB를 유지한 채 컨텍스트 재생성 |
| 부분 실패·타임아웃 | 하나의 예약만 다른 연결로 잠가 시험 `lock_timeout=500ms`, 다른 하나는 오류를 지속 주입 | 정상 건은 계속 진행. 장애 건은 지연 재시도 후 격리, 알람·최초 감지 시각 유지. 장애 해제 후 대조 차이 0 |
| 배포·일 경계 | UTC 자정에 old/new 중첩 → 노드 재기동 → full로 복귀. 전날 확정 행도 넣는다. | 지연 도착분은 원장에만 보이고 이미 확정한 일별 값은 불변. #1340의 마감 완료 신호와 분리 |
| 대량·유휴 | 10만 이력에 20행/초 유입 → 종료 → backlog 배출 → 무변경 상태 | 회차당 신규·재검사 진행, 마지막 완료 시각, 미완료·CPU·메모리·저장량을 연속 기록 |

**중단과 롤백:** 원천 지연이 한도를 넘거나 대조 차이·진행 손실이 1건이라도 나오면 incremental 등록·소비를 멈춘다. 진행 중 트랜잭션을 확인하고 full로 돌아간다. 큰 이력에서 full이 부담이면 격리 환경의 단일 작업자로 제한하고 고객 환불에 우선권을 준다. 기존 작업과 진행 표는 삭제하지 않는다. 원천 전체 대조 → 누락 출처 멱등 반영 → 독립 차집합 0 확인 → 미결 격리표와 대조 순으로 복구한다. 이미 반영된 금액을 UPDATE로 고치지 않는다. 금액 오차가 남으면 #1340 마감을 보류한다.

### 관측성과 증거

기존 `atlas.ad.conversion.adjustment`와 `atlas.ad.conversion.adjustment.failed`는 커밋 증빙이나 지연 분포가 아니다. 후자는 항목 예외와 스케줄러 예외 양쪽에서 쓰인다. `AD/service/impl/AdServingServiceImpl.java`와 `grafana/dashboards/atlas-ad.json`에 `atlas.ad.adjustment.cycle{mode,stage}` 타이머, `atlas.ad.adjustment.pending{state}`, `atlas.ad.adjustment.oldest.age`, `atlas.ad.adjustment.scan{source}`, `atlas.ad.adjustment.repair.age`를 제안한다. 최초 감지 이후 나이를 원천 커밋 지연으로 표시하지 않는다. 2회 연속 대기 증가·격리 1건·재검사 정지 2회는 경보 후보(추정)다. 실행 ID, 단계, 오류 유형, 대기 시간은 추적 로그에, 합성 ID별 시간은 시험 원자료에만 둔다. 토큰·고객 정보·주문 식별자를 라벨이나 화면에 싣지 않는다.

## 실행 명령

해당 worktree 루트에서 실행한다. 첫 블록은 현재 존재하는 코드 기준이다. Docker는 로컬 context만 쓴다. [README](../../README.md)의 Colima 소켓 원칙을 따른다.

```bash
set -euo pipefail
export JAVA_HOME=/opt/homebrew/opt/openjdk@25
export ATLAS_TEST_FORKS=1
unset ATLAS_TEST_SHARD
if [[ $(docker context show) == colima* ]]; then
  export DOCKER_HOST="$(docker context inspect --format '{{.Endpoints.docker.Host}}')"
  export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
fi
docker info --format '{{.ServerVersion}}'
export ATLAS_OUT="$PWD/.local/out/issue-1339/$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$ATLAS_OUT"
git rev-parse HEAD > "$ATLAS_OUT/revision.txt"
./gradlew :Atlas-application:bootJar :Atlas-ad:check :Atlas-order:check :Atlas-payment:check --console=plain
./gradlew :Atlas-application:test --rerun-tasks --console=plain \
  --tests 'com.atlas.ad.AdServingIntegrationTest' \
  --tests 'com.atlas.application.service.AdConversionSchedulerTest' \
  --tests 'com.atlas.order.OrderRefundLifecycleIntegrationTest' \
  --tests 'com.atlas.application.repository.PaymentProviderAdjustmentPullOriginIntegrationTest' \
  | tee "$ATLAS_OUT/baseline.log"
```

**A/B 실행기:** `AdAdjustmentScaleIntegrationTest`는 `System.getenv`로 `ATLAS_1339_MATRIX`를 읽고 값이 없으면 부하를 건너뛴다. `pilot`은 소량 계측 확인이며 `ab`는 현행과 배치 확대 비교다. 아래 명령은 기본 일괄군만 실행하며 전체 정상군과 원인 분해군 명령은 [EXP-224](../03-experiments/EXP-224-ad-adjustment-scaling.md)에 있다.

`IT/ad/AdAdjustmentRecoveryIntegrationTest.java`는 A/B 오류와 재시작 시험이다. `abc`와 `Atlas-ad/src/test/java/com/atlas/ad/service/impl/AdAdjustmentProgressTest.java`는 C 채택 시에만 추가한다.

결과 파일은 조건별 고유 하위 디렉터리의 `config.json`, `input.csv`, `commits.csv`, `cycles.csv`, `diff.csv`, `plans.json`으로 고정한다.

```bash
ATLAS_1339_MATRIX=ab ./gradlew :Atlas-application:test --rerun-tasks \
  --tests 'com.atlas.ad.AdAdjustmentScaleIntegrationTest' --console=plain | tee "$ATLAS_OUT/ab.log"
```

다음 명령은 C를 구현한 경우에만 실행한다. 마이그레이션 린트는 구현 커밋을 비교하므로 미커밋 변경만 있는 단계에서는 증빙으로 쓰지 않는다.

```bash
./gradlew :Atlas-ad:test --tests 'com.atlas.ad.service.impl.AdAdjustmentProgressTest' --rerun-tasks
./gradlew :Atlas-application:test --rerun-tasks --tests 'com.atlas.ad.AdAdjustmentRecoveryIntegrationTest' \
  --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.ModularDataOwnershipTest' \
  --tests 'com.atlas.PackageLayoutRulesTest' --tests 'com.atlas.schema.FlywayConcurrentMigrationIntegrationTest'
ATLAS_1339_MATRIX=abc ./gradlew :Atlas-application:test --rerun-tasks \
  --tests 'com.atlas.ad.AdAdjustmentScaleIntegrationTest' --console=plain | tee "$ATLAS_OUT/abc.log"
python3 scripts/db/migration-lint.py --base origin/main --head HEAD
./gradlew clean check --console=plain
```

## 추적과 완료 조건

- [FR-028~030 및 전환 보정 요구](../01-requirements/requirements-index.md), [D-276·D-279](../00-governance/decision-log.md), [ADR-0183](../02-decisions/adr/ADR-0183-ad-conversion-refund-adjustment.md), [ADR-0186](../02-decisions/adr/ADR-0186-ad-dispute-allocation-and-daily-snapshot.md): 원본 불변, 확정 손실만 비동기 반영, 순액 상한이 기준이다. [ADR-0189](../02-decisions/adr/ADR-0189-scale-out-lifecycle-and-lease-durability.md)의 가장 오래된 작업 나이와 인계 기준도 적용한다.
- 다른 작업의 미전환 대조가 후보별 트랜잭션으로 바뀌었다면 통합 기준 SHA에서 스케줄러 전체 지연을 다시 잰다. 보정 단계의 건별 처리와 미전환 단계 변경을 같은 효과로 합치지 않는다.
- 통합 순서는 **#1338 → #1339 → #1340**이다. 기준선은 지금부터 독립 실행 가능하다. #1338의 다주문 테스트를 후보 경로에도 적용한다. #1340과 `AdServingService`, `AdServingServiceImpl`, `AdConversionScheduler`, 진행 요약을 함께 조정한다. 최적화 채택이 마감의 선행 조건은 아니다. #1336·#1343의 DB 부하와 동시 측정하지 않는다.
- [ ] 가설과 판정 기준을 먼저 고정하고 동일 조건의 전후 데이터·질의 계획·자원·오류·미완료를 제출했다.
- [ ] 전체 대조 차이, 원천 쓰기 비용, 늦은 입력과 재기동의 최악 복구 시간을 따로 보고했다.
- [ ] C 기각 시에도 현재 안전 구간·재검토 조건과 재현 명령을 남겼다. 채택 시에는 스키마 소유권, 마이그레이션 충돌, full 복귀를 확인했다.
- [ ] [증거 기준](../00-governance/change-evidence-standard.md)에 맞춰 `docs/03-experiments/`에 결과와 한계를 기록했다. 결정 변경 시 `docs/02-decisions/adr/`에 새 기록을 추가한다. 번호는 각 통합 직전 최신 문서와 겹치지 않게 확인한다. [운영 가이드](../operations-guide.md)에 재개 조건을 추가하고 [PR 양식](../../.github/PULL_REQUEST_TEMPLATE.md)에 실제 검증 범위만 적는다.

## RDD 기록

**이력서 한 줄 초안:** 누적 이력 때문에 광고 환불 반영이 늦어질 위험 → 변경량 고정 실험으로 페이지 확대와 변경 우선 대조 비교 → 누락 복구가 검증된 가장 단순한 방식 선택 → 10만 이력·초당 20행 합성 부하에서 p95 60초 이하, 미완료 0건 목표(추정, 미측정).

1. 왜 600건을 4.45초에 처리한 결과로 환불 반영 p95를 설명할 수 없나?
2. 페이지 크기만 키우거나 새로운 전환부터 읽는 방식은 어떤 입력에서 충분하고 언제 틀리나?
3. 진행 기록 뒤 늦은 환불이 커밋되거나 소비자가 보정 도중 종료되면 어떤 증거로 누락이 없음을 보이나?
