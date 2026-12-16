# 누적 이력 증가에 따른 광고 환불 보정 지연 검증

- 추적: Refs #1339, [Issue #1339](https://github.com/Neo1228/ATLAS/issues/1339)
- 상태: △ Proposed, 난이도 상, 2026-12-16
- 출발점: `main` `5d9d63ac27686c341274003c651ff2b2214ff9a0`

최초 계획 시점에는 측정, 장애 주입과 구현 모두 미실행이었다. 과거 EXP 인용과 코드의 기본값을 제외한 아래 수치 및 목표는 **추정**이다.

## 진행 상태

[EXP-224](../03-experiments/EXP-224-ad-adjustment-scaling.md)에 A/B 실행기와 독립 대조, 복구 시험 및 판정 명령을 기록했다. 2026-12-16 빌드와 단위 시험, 경계 검사는 통과했다. 다른 실험의 PostgreSQL이 실행 중이라 자원 검사 두 번 모두 종료 코드 6을 반환했다. 독점 슬롯 확보 뒤 PostgreSQL 복구와 H=10 소량 정합성 시험을 실행했다. 전체 용량 행렬은 미실행이다.

- 구현 범위: 전체 순회 A 200건, B 600건 비교. 모듈 소유권, 환불 경로 독립성, 실패 복구 시험
- 변경 보류: A/B 한계와 상태 시각 열 승인 확인 전 C, 진행 위치, 신규 마이그레이션 및 운영 설정 변경 제외
- 근거 구분: 아래 수치는 추정, 실제 명령과 결과 및 후속 절차는 EXP-224 기준

## 목적

**오늘 끝난 환불 건수가 같아도 과거 주문이 쌓이면 광고주의 매출 화면에 환불액이 늦게 반영될 위험이 있다.**

먼저 현 방식이 늦어지는 규모와 그 원인을 찾는다. 변경이 없는 과거 전환을 읽는 비용과 신규 보정이 보일 때까지의 지연을 따로 잰다. 주문 환불에 광고 장애의 영향이 번지는 변경은 하지 않는다.

### 성공 기준

독립 대조에서 누락, 중복, 순액 차이 및 원 전환 변경이 모두 0이어야 한다. 정상군의 환불 완료 커밋부터 보정 가시화까지 p95 목표는 **60초 이하(추정)**이며, 미완료 건수, 최장 대기 시간과 원천 쓰기 비용도 함께 판단한다. 이 목표를 만족하고 비용 절감도 작으면 현행을 유지한다.

### 범위 밖(Non-goals)

- #1338의 주문 선택 변경과 #1340의 마감 정책 및 누락일 채우기
- 고객 환불이나 분쟁 금액의 변경, 외부 결제 호출과 운영 DB 변경
- 단순 스케줄러 증설 또는 이벤트 시스템 전환

이슈 #1295는 아직 전환하지 않은 광고의 후보 독점 문제였다. 여기서는 전환이 끝난 뒤의 탐색만 다룬다.

## 근거와 설계

### 사실(Fact)

경로 약칭은 루트 기준이다. `AD` = `Atlas-ad/src/main/java/com/atlas/ad`, `ORD` = `Atlas-order/src/main/java/com/atlas/order`, `PAY` = `Atlas-payment/src/main/java/com/atlas/payment`, `APP` = `Atlas-application/src/main/java/com/atlas/application`, `IT` = `Atlas-application/src/test/java/com/atlas`, `RES` = `Atlas-application/src/main/resources`.

#### 스케줄러 간격

[AdConversionScheduler.reconcile](../../Atlas-application/src/main/java/com/atlas/application/service/AdConversionScheduler.java) 35–55와 [application.yml](../../Atlas-application/src/main/resources/application.yml) 116–130 기준으로 첫 실행까지 기본 15초를 기다린다. 이후 전환, 보정, 전날 캡처를 마치고 30초를 쉰다. 30초마다 시작하는 고정 주기가 아니므로 앞선 작업에 밀린 시간과 보정 실행 시간을 분리한다.

#### 조회 범위와 예외

[AdServingServiceImpl](../../Atlas-ad/src/main/java/com/atlas/ad/service/impl/AdServingServiceImpl.java) 759–784의 `reconcileConversionAdjustments`는 매번 null 커서에서 시작한다. [AdBidRepository](../../Atlas-ad/src/main/java/com/atlas/ad/repository/AdBidRepository.java) 127–155의 `findConvertedCandidates`는 CHARGED, CONVERSION, 주문 ID가 모두 있는 후보를 `(occurred_at, bid_id)` 순으로 읽는다. 각 후보는 `TransactionTemplate.execute`에서 따로 처리하고, 예외를 계수한 뒤 다음 건으로 넘어간다.

`atlas.ad.conversion-batch-size=200`은 페이지 크기다. 600개를 3번의 주기로 제한하지 않으며, 삽입 건수 0은 완료 증명이 아니다.

#### 잔액과 멱등성

`AD/service/impl/AdServingServiceImpl.java` 796–882와 [AdConversionAdjustmentRepository](../../Atlas-ad/src/main/java/com/atlas/ad/repository/AdConversionAdjustmentRepository.java)는 예약을 잠근 뒤 항목과 누적 보정을 읽는다. 잔액이 남았다면 주문 서비스에서 환불, 분쟁 및 역전을 재구성한다. 원장 키와 출처는 각각 유일 제약을 적용한다. 순액이 0인 건은 일찍 끝나므로 이력 전체를 전액 차감으로 채우면 비용을 낮게 추정한다.

#### 환불 속성과 커밋 시각

[OrderAttributionRepository.findRefundRows](../../Atlas-order/src/main/java/com/atlas/order/repository/OrderAttributionRepository.java), [OrderRefundRepository.updatePaymentStatus](../../Atlas-order/src/main/java/com/atlas/order/repository/OrderRefundRepository.java) 256–260 및 [V1](../../Atlas-application/src/main/resources/db/migration/V1__baseline.sql) 603–621은 환불 사실 시각으로 `created_at`을 읽으며, 완료 전환 시 상태만 바꾼다. 오래전 PENDING으로 기록한 환불도 오늘 COMPLETED로 바뀌는 구조다. `created_at`, 환불 UUID, `ad_conversion_adjustment.recorded_at` 모두 환불 **커밋** 시각이 아니다.

#### 반영할 환불과 손실

[OrderServiceImpl](../../Atlas-order/src/main/java/com/atlas/order/service/impl/OrderServiceImpl.java) 656–746은 FAILED를 제외한 이전 수량을 고려하고 COMPLETED와 NOT_APPLICABLE만 반영한다. [PaymentProviderAdjustmentRepository](../../Atlas-payment/src/main/java/com/atlas/payment/repository/PaymentProviderAdjustmentRepository.java) 49–70의 `findPostedLosses`는 주문 또는 checkout 소유 시도에서 POSTED인 DISPUTE와 REVERSAL만 조회한다. HOLD, REVIEW 및 PENDING은 손실이 아니지만 checkout 소유의 확정 손실을 빼면 누락된다. 후보 탐색은 이 금액 계산과 별도다.

#### 과거 실험과 해석 제한

[EXP-205](../03-experiments/EXP-205-ad-conversion-adjustment.md)의 초기 3 poll 가정은 현재 페이지 반복 방식과 다르다. [EXP-208](../03-experiments/EXP-208-remaining-limits-measurement.md)은 PostgreSQL 18.6 및 JDK 25에서 600개를 처음 읽을 때 4,450.4ms, 같은 데이터 재실행 시 1,591.1ms, 추가 0건을 기록했다. 각 1회 측정 뒤 일회성 probe는 삭제했다.

4.45초는 전체 처리 시간이지 개별 건의 p95가 아니며, 30초를 더한 34.45초도 지연을 보장하지 않는다.

### 가정(Assumption)과 반증 계획

| 가정 | 근거와 검증 | 기각 조건 |
|---|---|---|
| H1. 누적 이력에 따른 무변경 조회와 잠금 증가 | 매번 처음부터 대조. 변경 600개를 고정하고 이력별 후보 수, 조회 수, 쿼리 시간, 읽은 블록과 정렬 임시 파일 비교 | 신규 입력의 트랜잭션 잠금이나 GC, 수집기가 지연의 원인인 경우 |
| H2. 페이지 확대만으로 건별 왕복 절감 곤란 | 전환마다 별도 트랜잭션. 200과 600을 맞비교하고 페이지 SELECT와 주문 및 손실 조회 분해 | 600에서 목표 충족 및 원천 쓰기 비용과 메모리 안전 |
| H3. 변경 주문과 신규 전환 우선 대조로 누적 이력과 지연 분리 | 환불, 손실과 전환은 다른 시점에 확정. 변경 우선 경로와 순환 재검사를 각각 끄고 역순과 누락 비교 | 순액 차이, 무기한 대기, 환불 지연 악화 또는 조회 비용 절감 부족 |

### 미결(Open question)과 선택 기준

운영 유입과 이력, 환불 지연 허용치는 확인 전이다. 아래 수치는 [용량 프로필](../01-requirements/capacity-profiles.md)의 offered/완료 구분을 따른 합성 비교 조건이며 운영 약속이 아니다. 주문 소유 표에 환불 상태 변경 시각을 더해도 되는지, 비용 대비 효과가 있는지 확인하기 전에는 A/B만 실행한다. 시각 추가가 허용되지 않으면 C 대신 페이징과 일괄 조회 대조의 한계를 기록한다.

하나의 checkout에 여러 주문과 손실이 묶여 배분이 모호하면 금액 정책을 새로 만들지 않는다. #1338의 주문 선택과 주문 모듈의 승인된 배분을 고정하고, 정책 미결 건은 별도 표본군으로 둔다.

| 비교군 | 변경과 의미 | 비용과 판단 |
|---|---|---|
| A(기준선) | 현재 전체 순회를 200개씩 조회 | 추가 상태 없는 누락 재검사, 하중과 지연이 기준 안이면 유지 |
| B(단순 대안) | 같은 전체 순회를 600개씩 조회 | 페이지 왕복만 절감, 건별 트랜잭션 유지, 미전환 대조에도 같은 설정이 적용되므로 통합 영향 확인 |
| C(조건부 후보) | 변경 주문과 확정 손실, 신규 전환 힌트 및 제한된 순환 재검사 | 표와 진행 위치 및 실패 격리 추가 비용, A/B 한계 확인 후 구현 |
| 최근 전환 시각만 사용 | 짧은 구현 | 늦은 환불, 역순 커밋, 전환 전 환불 누락으로 비교용 오류 주입 외 미채택 |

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

### 입력과 대조 조건

`IT/ad/AdAdjustmentScaleIntegrationTest.java`와 `IT/ad/AdAdjustmentDataset.java`가 실행기와 시드를 맡는다. [기존 통합 시험](../../Atlas-application/src/test/java/com/atlas/ad/AdServingIntegrationTest.java)의 `paidOrder`, `insertRefund`, `insertProviderLoss`를 기준으로 예약, 광고주, 소재, PAID 주문, 전환 및 스냅숏의 유효한 행을 만든다. 소량을 실제 서비스에서 만든 결과와 대량 JDBC 배치 시드의 FK, 상태 및 금액을 먼저 비교한다. 거래 원장 제약과 트리거는 유지한다.

#### 자원과 초기화

JDK 25, 테스트 전용 PostgreSQL 18.6, 동일한 Flyway 버전, 고정 CPU와 메모리 및 JVM 힙을 사용한다. Hikari 한도 32, 테스트 fork 1개로 통일한다. 자원은 **추정** DB 2 vCPU/4GiB, 시험 JVM 힙 1GiB다. Testcontainers 전용 DB에서 설정과 실제 제한을 저장한다. 한도를 통제하지 못하면 실제 노출 자원과 제한을 쓰고 다른 기기와 합산하지 않는다. 공유 컨테이너 설정은 바꾸지 않는다.

#### 이력과 일괄 변경

- 이력(추정): 시드 1339, 이력 H = 0 / 10,000 / 100,000개. 이력의 미차감 70%, 부분 차감 20%, 순액 0은 10%
- 변경과 유휴군: 각 군의 H에 600개 추가. 무변경일 때도 H+600개 유지
- 금액: 한 항목 10,000원 × 수량 2에서 수량 1 환불, 신규 보정 600행, 합계 −6,000,000,000,000 micro-won
- 배치 위치: 처리 순서 앞, 중간 및 끝 각 200개. H=0이면 변경 대상 안에서 세 구간 구분

#### 연속 유입

연속군은 **추정** 20행/초 × 180초 = 3,600행이다. 추가 3,600전환을 만들고 직전 요청 완료를 기다리지 않는 고정 도착 방식으로 입력한다. 1차는 50ms마다 한 환불(3,600건 × 한 항목), 2차는 EXP-205 가정처럼 100ms마다 한 환불(1,800건 × 두 항목)이다. 2차의 나머지 전환 1,800건은 원천 총량을 맞추는 무변경 대조군이다.

제출 지연, 완료, 거절 및 미완료는 각각 기록한다. 환불 확정은 실제 `OrderRefundRepository.updatePaymentStatus`를 호출해 별도 연결에서 커밋한다. 환불 서비스 전체 시간은 `OrderRefundLifecycleIntegrationTest`를 확장한 JUnit 통합 시험에서 로컬 대역으로만 확인하고 외부 결제망은 호출하지 않는다.

#### 반복과 비교 조건

각 조건은 독립 DB를 초기 상태로 맞추고 시드 후 `ANALYZE`로 통계를 복원한다. 다른 데이터 1회 웜업은 집계에서 제외한다. 교차 순서와 반복 수는 아래 **추정**을 적용한다.

- A/B: AB, BA, BA, AB 순서로 4쌍
- C 비교 추가 시: ABC, BCA, CAB, CBA, BAC, ACB 순서로 6회씩 재실행

시드별 행 수와 체크섬, JDK, 이미지 digest, 환경 및 시작과 종료 시각을 보관한다. 예열한 실행과 재기동 직후 실행은 섞지 않는다.

### 측정과 독립 판정

#### 커밋과 최초 관측

테스트 DB에만 시작 시 `track_commit_timestamp=on`을 적용하고 값을 확인한다. 환불 상태 변경 행과 보정 행의 `xmin`을 `pg_xact_commit_timestamp(xmin)`에 전달해 각 커밋 뒤 독립 연결에서 읽는다. 읽은 뒤 그 행을 다시 고치지 않는다. 한 환불의 지연은 마지막 필수 보정 행까지의 커밋 시간과 독립 연결에서 처음 모두 보인 시간으로 각각 기록한다.

타임스탬프 미지원, 동결 또는 NULL은 보조군으로 분리한다. 같은 JVM의 단조 시계로 원천 commit 직전과 반환 직후, 관측 직전과 직후를 기록해 오차 구간을 제시한다.

#### 관측 범위와 집계

관측자는 별도 연결에서 보이지 않은 키를 묶어 100ms마다 확인한다(**추정**). 관측 마감은 마지막 입력 뒤 300초이며 손실과 복구 시험은 별도 복구 제한을 쓴다. 환불이 전환보다 먼저인 경우 환불 시각 기준과 두 사실이 모두 보인 시점 기준을 구분한다. 마감된 `/stats`의 고정값과 원장 반영도 구분한다.

분위수 p50/p95/p99는 오름차순 `ceil(p × N)`번째다. 미완료를 +∞로 포함한 분포와 완료군 분포를 나란히 표기한다. 미완료 건수, 최고 대기, 지연 기준 초과율과 누적 backlog 기울기도 집계한다. 입력이 0이면 지연은 N/A로 두고 작업 시간과 자원만 비교한다.

#### 원인 분해 조건

1. 스케줄러 없이 `reconcileConversionAdjustments` 단독 호출의 첫 처리와 재실행
2. 실제 `AdConversionScheduler.reconcile` 순서 및 fixed delay의 전환, 보정, 캡처별 시간과 호출 대기 기록
3. 별도 타 작업이 있는 대조군

각 군에서 실행 시작 직전 유입과 직후 유입을 나눠 가장 불리한 시점을 찾는다. 목표 달성 여부는 전체 경로로만 판정한다.

#### 자원과 질의 계획

`Atlas-application/build.gradle`의 datasource-proxy로 SQL 유형별 실행 횟수, 반환 건수와 예약 잠금을 계수한다. PostgreSQL의 `pg_stat_user_tables`와 `pg_stat_database` 전후 차이, `pg_stat_activity` 대기 이벤트와 Hikari pending을 보관한다. CPU와 GC, 힙, 작업 표 크기 및 WAL 바이트도 기록한다.

`EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)`은 **별도 진단 회차**에 첫 페이지, 중간 및 끝 페이지 SELECT로 실행한다. 결과 행 수와 실제 스캔량은 다르며, 관측자를 끈 대조군에서 수집 비용을 추정한다.

#### 독립 대조

독립 판정기는 테스트에만 두고 주문 및 결제 원천의 확정 상태와 사전 입력표에서 기대 `(event, source_type, source_id, delta)` 집합을 만든다. 기존 광고 코드나 후보 쿼리로 기대값을 만들지 않는다. 양방향 차집합과 전환별 순액, 원본 해시를 비교한다. 정상 입력 뒤 충분히 기다려 전체 대조를 다시 실행하고, 이때 보정에 성공한 건은 **복구 가능하지만 후보가 누락한 건**으로 분류한다.

### 채택과 중단 기준

- 정상군 필수 목표(추정): 매 반복 p95 ≤ 60초, 관찰 종료 미완료 0, 중복과 누락 및 잘못된 손실과 원본 변경 0
- 원천 보호: 기준선보다 환불 처리 p95가 10% 초과 악화하거나 새 타임아웃 발생 시 후보 보류, 장애 복구 시간은 정상 지연과 분리
- 단순 대안 우선: A 통과 뒤 B의 효과 확인, 차이가 작으면 A 유지
- C의 비용 절감(추정): 가장 단순한 통과군에 비해 10만 이력 유휴 시 SQL 수와 DB CPU가 모두 30% 이상 감소한 쌍이 6쌍 중 5쌍 이상일 때만 주장
- C의 지연 채택: A/B가 지연 기준 미달이면 C는 지연, 정합성 및 원천 보호 기준을 모두 통과

공유 작업자 대기가 주원인이면 C를 보류하고 #1334의 스케줄러 격리 실험과 결과를 분리한다. 모든 후보가 실패하면 실패 자료와 한계 규모를 기록하고 목표를 낮추지 않는다.

## 조건부 변경 범위와 구현 순서

**A/B의 한계 확인과 시각 열 승인 뒤에만** C를 설계한다. 공개 API는 유지하고 환불 처리의 호출 방향, 금액 계산기 및 광고 원장 키를 바꾸지 않는다. 광고는 주문과 결제 테이블을 직접 조회하지 않는다.

### 1. 입력 소유자

`ORD/repository/OrderRefundRepository.java`의 `updatePaymentStatus`가 상태 변경 시 업무용 `payment_status_changed_at`을 DB 시각으로 남긴다. `insertRequest`는 최초 PENDING을 기록한다. 다른 환불의 수량 계산에 영향을 주는 FAILED 전환도 재조회 힌트에 포함한다. 기존 행이나 구버전 writer의 null은 재검사로 복구한다.

동기 광고 호출, 광고 표 갱신 또는 원격 요청을 추가하지 않는다. 열 추가의 쓰기 비용은 B와 별도로 비교한다.

### 2. 조회 계약

`PAY/repository/PaymentProviderAdjustmentRepository.java`는 POSTED인 DISPUTE와 REVERSAL을 `(updated_at, adjustment_id)` 순서로 조회한다. `PAY/service/PaymentService.java` 및 `PAY/service/impl/PaymentServiceImpl.java`가 `PAY/dto/response/PaymentLossChangeResponse.java`로 소유 주문 또는 checkout 한쪽만 반환한다.

`ORD/repository/OrderAttributionRepository.java`는 `(payment_status_changed_at, refund_id)` 순으로 환불 변경을 읽고 checkout ID를 `purchase_order`의 주문 ID 집합으로 변환한다. `ORD/service/OrderService.java`와 `ORD/service/impl/OrderServiceImpl.java`에 `findAttributionChanges(source, afterTime, afterId, through, limit)`을 제안한다. `ORD/dto/response/OrderViewResponse.java`의 응답은 `source, changedAt, sourceId, orderIds`다. 한 출처의 checkout에 연결된 주문을 자르지 않도록 **출처 단위**로 페이지를 제한한다.

### 3. 광고 후보

`AD/repository/AdBidRepository.java`에 주문 ID 묶음으로 전환 찾기와 `(received_at, event_id)`에 따른 신규 전환 조회를 추가한다. `occurred_at`은 과거 값도 허용하며 `received_at`도 실제 커밋 시각이 아니므로 두 시각은 힌트로만 사용한다. 주문에 아직 전환이 없으면 신규 전환 스트림과 재검사로 따라잡는다. 토큰 여러 개가 한 주문에 대응해도 그 주문의 모든 전환을 찾고 전환별 저장 항목만 차감한다.

### 4. 등록과 진행 위치

`AD/repository/AdAdjustmentWorkRepository.java`를 추가하고 `AD/persistence/projection/AdProjections.java`에 페이지와 작업 조회 레코드를 둔다. REFUND, LOSS, CONVERSION 및 REPAIR별 진행 행을 짧게 잠그고 이미 커밋한 페이지 다음부터 읽는다. 스트림별 회차 상한은 처음 시작한 DB 시각이다.

최근 5초 재독은 **완전히 끝난 회차 사이에만** 적용한다(추정). 페이지마다 커서를 되감지 않는다. 시각이 같으면 원천 ID를 두 번째 키로 사용하고 정렬과 비교를 같은 DB에서 한다. 작업 등록과 진행 기록을 한 트랜잭션으로 처리해 페이지 실패 시 함께 롤백한다. 등록 트랜잭션은 읽기 계약(광고 → 주문 → 결제)까지 전파하되 소비를 분리한다. 단일 작업 실패가 이미 커밋한 진행 위치를 되돌려서는 안 된다.

### 5. 작업 소비

`AD/service/impl/AdServingServiceImpl.java`의 `reconcileConversionAdjustments`는 full을 남기고 조건부로 후보 등록 뒤 소비를 실행한다. `FOR UPDATE SKIP LOCKED`로 기한이 된 작업 1개와 해당 예약을 차례로 잠그고, 기존 `reconcileAdjustmentsFor`로 현재 원천을 다시 읽는다. 보정 삽입과 작업 삭제는 한 트랜잭션이다.

등록은 `ON CONFLICT (bid_id) DO UPDATE`로 합치며, 처리 중일 때는 소비가 커밋한 뒤 다시 등록한다. 뒤늦은 힌트를 잃는 `DO NOTHING`만의 구현은 피한다.

### 6. 실패 격리와 재개

작업과 보정을 롤백한 뒤 새 트랜잭션에서 기존 작업 세대 번호와 일치할 때만 시도 횟수 및 다음 시각을 바꾼다. 등록과 재시도마다 세대를 높이고, 재등록으로 기존 실패 대기나 최초 감지 시각을 지우지 않는다.

재시도 간격은 30, 60, 120, 240초(추정), 5회 실패 시 REVIEW다. 실패 기록을 못 남겨도 기존 작업을 보존하고 같은 회차에 그 건을 재선택하지 않는다. 재개는 원천 상태를 확인한 뒤 같은 키로 처리하는 제한된 관리 작업이다.

### 7. 누락 재검사

REPAIR는 현재 `findConvertedCandidates`를 다시 쓴다. 한 바퀴의 최대 `(occurred_at, bid_id)`를 고정해 유입 중에도 끝나게 하고 다음 바퀴는 맨 앞에서 다시 시작한다. 커서 뒤에 늦게 커밋된 과거 건은 다음 바퀴에서 발견한다.

- 회차별 추정 한도: 스트림마다 신규 힌트 1,200개, 변경 우선 소비 1,200건, 재검사 200건의 각 한도 보장
- 대기열 제어: 조회 힌트와 확장 전환 수 별도 기록, 소비 한도 초과 시 등록 지연 및 진행 위치 보존

재검사에서만 잡히는 10만 건의 최악 위치는 500회 이상을 기다린다. 1회 40초라면 약 5시간 33분이므로 60초 지연을 보장하지 못한다. 그 상한을 수용하지 못하면 C를 기각하고 전체 대조를 유지한다.

### 8. 상태 전달

`AD/service/AdServingService.java`의 int 결과는 호환용으로 둔다. `AD/dto/response/AdResponse.java`에 회차 요약 `scanned, enqueued, applied, failed, pending, oldestPendingAt, repairCompletedThrough`를 정의해 `APP/service/AdConversionScheduler.java`에서 기록한다. 진행 위치와 inserted=0만으로 #1340의 마감을 허가하지 않는다. #1340은 같은 시점의 원천과 실제 반영 집합을 별도로 확인한다.

### 스키마와 소유권

`RES/db/migration/`의 신규 파일은 통합 직전에 번호를 배정한다. 기준선의 마지막 버전은 V67이다. `V<다음>__refund_status_changed_at.sql`은 기존 표 하나에 nullable `timestamptz`만 추가하며 일괄 갱신은 하지 않는다.

다음 `__ad_adjustment_work.sql`에서 `ad_adjustment_progress(stream PK, cycle_start, through_time, through_id, after_time, after_id)`와 `ad_adjustment_work(bid_id uuid PK, generation bigint, priority, first_seen_at, next_at, attempts, state, last_error_code)`를 만든다. 진행 ID는 전환 문자열과 UUID 키를 구분해 직렬화하고 원래 타입으로 비교한다. 작업 세대 시퀀스는 삭제 후 재생성과도 중복되지 않아야 한다.

C를 도입하면 `config/module-table-ownership.txt`에 `app ad ad_adjustment_progress`, `app ad ad_adjustment_work`를 등록한다. 주문과 결제 상태 조회는 소유 모듈에만 둔다. 출발점의 [ModularDataOwnershipTest](../../Atlas-application/src/test/java/com/atlas/ModularDataOwnershipTest.java) 81–82에 ad가 없었고 A/B에서 추가했다. [ModuleBoundaryTest](../../Atlas-application/src/test/java/com/atlas/ModuleBoundaryTest.java)의 ad → order → payment 방향을 유지한다.

### 인덱스와 마이그레이션

작업 표의 `(state, priority, next_at, first_seen_at, bid_id)` 실행 계획을 먼저 확인한다. 아래 인덱스는 실제 조회 비용이 확인된 것만 채택한다.

- 환불 변경 조회: `order_refund_request(payment_status_changed_at, refund_id)`
- POSTED 손실 부분 인덱스: `payment_provider_adjustment(updated_at, adjustment_id)`
- 전환 조회: `ad_event(order_id)` 및 `(received_at, event_id)` 부분 인덱스

인덱스별 `CREATE INDEX CONCURRENTLY` 마이그레이션과 유효성 검사를 따로 둔다. 다른 DDL을 섞지 않고 [EXP-188](../03-experiments/EXP-188-online-migration-lock-safety.md)의 잠금 제한을 따른다.

### 설정과 적용 순서

`RES/application.yml`에 `atlas.ad.adjustment-mode`(`ATLAS_AD_ADJUSTMENT_MODE`, 기본 full), `adjustment-change-limit`, `adjustment-repair-limit`, `adjustment-lookback-millis`를 제안한다. `AD/config/AdProperties.java`에서 시작 시 설정 오류를 막는다. 전환 순서는 full, shadow(후보만 비교하고 쓰기는 full), incremental이다.

확장 DDL 뒤 전 노드의 상태 시각을 기록한다. 전체 대조 및 기존 누락 확인 뒤 shadow 결과를 비교하고 한 노드씩 교체한다. 구버전이 한 대라도 남으면 null과 누락을 전제로 full 검사를 유지한다.

## 테스트 행렬과 장애 복구

| 유형 | 단계별 입력 | 기대 결과와 관측 |
|---|---|---|
| 정상 및 경계 | H별 변경 0과 600에서 반복 실행. 페이지 크기−1, 동일, +1과 같은 시각의 서로 다른 ID | 첫 실행 기대 합계 일치, 재실행 추가 0. 마지막 행과 다음 페이지의 누락, 중복 및 쿼리 수 확인 |
| 늦은 완료 | 30일 전 PENDING을 지금 COMPLETED로 변경, NOT_APPLICABLE 포함, UNKNOWN과 FAILED 분리 | 완료 및 해당 없음만 차감. 생성 시각이 오래된 건도 포함하고 원천 commit부터 기록 |
| 역순 | 환불 확정, 전환 없음, 과거 시각의 전환 저장 순서와 반대 순서 각각 입력 | 순서와 무관한 최종 금액, 출처당 한 번, 최초 가시화와 양쪽 입력 준비 뒤 지연 구분 |
| 분쟁 및 역전 | HOLD 후 POSTED, 독립 REVERSAL, 부분 환불 뒤 잔액 초과 손실. 주문과 checkout 소유 각각 | 승인 잔액 한도, 출처별 델타와 수량 일치, 원금 초과 차감 금지, 다중 판매자 미결 격리 |
| 커밋 역전 | 연결 A의 오래된 변경을 5초 초과 보류. B의 뒷시각을 먼저 커밋하고 진행 위치 저장 뒤 A 커밋 | 최근 조회만 쓰면 누락 가능. REPAIR 위치와 회차를 추적해 다음 완전 회차까지 반영 확인 |
| 경합 및 중복 | 같은 DB에 두 앱 연결, 같은 페이지 및 bid 경합, 처리 중 새 환불 커밋 | 원천당 한 행, 두 번째 환불의 손실 없는 후속 처리, 작업 세대와 락 대기 및 커밋 수 기록 |
| 저장 중단 | 작업 등록 전, 등록 후 진행 저장 전, 작업 커밋 직후, 보정 INSERT 후 완료 전, 완료 커밋 후 응답 유실 각각 주입 | 진행만 앞선 상태 0. DB 유지한 채 컨텍스트 재생성, 미커밋은 재발견하고 커밋 건은 멱등 재처리 |
| 부분 실패 및 타임아웃 | 외부 연결에서 한 예약을 잠가 `lock_timeout=500ms` 도달, 다른 예약에는 오류 지속 주입 | 정상 건 진행, 실패 건의 지연 재시도 후 격리, 알람과 최초 감지 시각 보존, 장애 해제 후 대조 차이 0 |
| 배포와 일 경계 | UTC 자정의 old/new 중첩, 노드 재기동, full로 복귀, 전날 확정 행 포함 | 늦은 보정은 원장에만 반영, 확정 일별 값 불변, #1340 마감 완료 신호와 분리 |
| 대량 및 유휴 | 10만 이력에 20행/초 유입, 종료, backlog 배출, 무변경 | 회차별 신규 처리와 재검사, 마지막 완료 시각, 미완료, CPU, 메모리 및 저장량 연속 기록 |

### 중단과 롤백

원천 지연이 한도를 넘거나 대조 차이 또는 진행 손실이 1건이라도 있으면 incremental의 등록과 소비를 멈춘다. 진행 중 트랜잭션을 확인한 뒤 full로 복귀한다. 큰 이력에서 full이 과부하를 만들면 격리 환경의 한 작업자로 제한하고 고객 환불을 우선한다. 기존 작업과 진행 표는 유지한다.

복구는 원천 전체 대조, 누락 출처의 멱등 반영, 독립 차집합 0 확인, 미결 격리표 대조 순서다.

반영된 금액을 UPDATE로 고치지 않으며, 차이가 남으면 #1340 마감을 보류한다.

### 관측성과 증거

`atlas.ad.conversion.adjustment`와 `atlas.ad.conversion.adjustment.failed`는 커밋 증빙이나 지연 분포가 아니다. 실패 카운터는 항목과 스케줄러 예외 모두를 센다.

C를 도입할 때 `AD/service/impl/AdServingServiceImpl.java`와 `grafana/dashboards/atlas-ad.json`에 아래 계측을 제안한다.

- 회차 시간: `atlas.ad.adjustment.cycle{mode,stage}`
- 적체 건수와 최고 나이: `atlas.ad.adjustment.pending{state}`, `atlas.ad.adjustment.oldest.age`
- 출처별 스캔과 재검사 나이: `atlas.ad.adjustment.scan{source}`, `atlas.ad.adjustment.repair.age`

최초 감지 이후 나이와 원천 커밋 지연은 구분한다. 추정 경보 조건은 대기 2회 연속 증가, 격리 1건, 재검사 정지 2회다. 실행 ID와 단계, 오류 유형 및 대기 시간은 추적 로그에 남기고 합성 ID별 시간은 시험 원자료에만 둔다. 토큰, 고객 정보 및 주문 식별자는 라벨이나 화면에 표시하지 않는다.

## 실행 명령

해당 worktree 루트에서 첫 블록으로 기준 코드를 검증한다. Docker는 [README](../../README.md)의 Colima 소켓 원칙에 따라 로컬 context만 사용한다.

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

[FR-028~030 및 전환 보정 요구](../01-requirements/requirements-index.md), [D-276·D-279](../00-governance/decision-log.md), [ADR-0183](../02-decisions/adr/ADR-0183-ad-conversion-refund-adjustment.md), [ADR-0186](../02-decisions/adr/ADR-0186-ad-dispute-allocation-and-daily-snapshot.md)의 기준은 원 전환 불변, 확정 손실의 비동기 반영 및 순액 상한이다. [ADR-0189](../02-decisions/adr/ADR-0189-scale-out-lifecycle-and-lease-durability.md)의 가장 오래된 작업 나이와 인계 기준도 적용한다.

통합 순서는 **#1338 → #1339 → #1340**이다. #1339 기준선은 독립 실행하며, #1338의 다주문 시험을 후보 경로에도 적용한다. 미전환 대조가 후보별 트랜잭션으로 바뀌면 통합 기준 SHA에서 전체 스케줄러 지연을 다시 잰다. 미전환 단계의 변경과 보정 단계의 건별 처리는 효과를 합치지 않는다.

이슈 #1340과 `AdServingService`, `AdServingServiceImpl`, `AdConversionScheduler` 및 진행 요약을 조정하되, 최적화 채택은 마감의 선행 조건이 아니다. #1336 및 #1343의 DB 부하와 동시에 측정하지 않는다.

- [ ] 사전 가설과 판정 기준 고정, 같은 조건의 전후 데이터와 질의 계획 및 자원과 오류, 미완료 보고
- [ ] 전체 대조 차이와 원천 쓰기 비용, 늦은 입력 및 재기동의 최악 복구 시간 별도 보고
- [ ] C 기각 시 안전 구간, 재검토 조건과 재현 명령 기록. 채택 시 소유권과 마이그레이션 충돌 및 full 복귀 확인
- [ ] [증거 기준](../00-governance/change-evidence-standard.md)에 맞춰 `docs/03-experiments/`에 결과와 한계 기록
- [ ] 결정 변경 시 `docs/02-decisions/adr/`에 추가 기록, 통합 직전 기존 문서와 번호 중복 확인
- [ ] [운영 가이드](../operations-guide.md)에 재개 조건 추가, [PR 양식](../../.github/PULL_REQUEST_TEMPLATE.md)에 실제 검증 범위만 기록

## RDD 기록

- **이력서 한 줄 초안:** 누적 이력에서 광고 환불 반영 지연 위험 분석, 변경량을 고정한 페이지 확대와 변경 우선 대조 비교, 누락 복구가 검증된 가장 단순한 방식 선택, 10만 이력·초당 20행 합성 부하에서 p95 60초 이하와 미완료 0건 목표(추정, 미측정)

1. 600건을 4.45초에 처리한 결과를 환불 반영 p95로 해석하면 왜 틀리는가?
2. 페이지 확대나 신규 전환 우선 방식은 어느 입력에서 충분하고 어느 입력을 놓치는가?
3. 진행 기록 뒤의 늦은 환불과 보정 도중 종료를 어떤 증거로 검증하는가?
