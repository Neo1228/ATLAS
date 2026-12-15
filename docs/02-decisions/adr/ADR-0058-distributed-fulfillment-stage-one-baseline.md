# ADR-0058: 분산 이행 1단계 저장소 기준선

- 상태: Accepted — 1단계 범위 결정
- 날짜: 2026-11-20
- 관련 결정: [ADR-0010](ADR-0010-order-fulfillment-lifecycle.md)(주문 이행 상태), [ADR-0013](ADR-0013-pre-shipment-refund-recording.md)(배송 전 환불), [ADR-0017](ADR-0017-seller-fulfillment-locations.md)(Seller 이행 위치), [ADR-0018](ADR-0018-seller-order-shipments.md)(Seller 주문 출고)
- 관련 결정: [ADR-0026](ADR-0026-paypal-sandbox-payments.md)(결제), [ADR-0038](ADR-0038-durable-payment-recovery-workflow.md)(결제 복구), [ADR-0046](ADR-0046-order-payment-transactional-outbox.md)(주문, 결제 복구 경계)

## 문제

제안 프로젝트 1단계: 주문 제출부터 재고 예약/결제/출고/배송/취소/환불까지 상태·불변식 검증

ATLAS에 흐름 대부분 기존재. 새 시스템 재구현 시 같은 업무 규칙 중복과 기존 동작 차이 검증 난이도 상승

반대로 현행 기능 존재만으로 분산 환경 장애 복구 검증 간주 배제

## 확인한 사실

- `atlas-order`, `atlas-inventory`, `atlas-payment`, `atlas-settlement` 모듈: 주문/재고/결제/정산 책임 분리 modular monolith
- 주문 진입: `CartCheckoutService`/`CheckoutPaymentService`, 이행: `OrderFulfillmentService`. Seller fulfillment location·shipment 개념 기존재
- 기존 통합 테스트: `LocationRoutedCheckoutIntegrationTest`, `InventoryConcurrencyIntegrationTest`, `OrderShipmentIntegrationTest`
- 기존 통합 테스트: `OrderRefundLifecycleIntegrationTest`, `BuyerFlowIntegrationTest`, `PaymentWorkflowCrashWindowIntegrationTest`
- 기존 coverage: 주문/위치/동시성/shipment/refund. Refund provider 응답 유실 후 owner-side 적용 recovery worker 완료 crash-window 회귀 테스트 부재
- JDK: 기본 PATH 21.0.13.1, Java 25 `/opt/homebrew/opt/openjdk@25` 설치, Gradle 자동 탐지 실패
- 최초 `:atlas-application:test`: `languageVersion=25` toolchain 미탐색, 테스트 실행 전 중단. `JAVA_HOME` 지정 재실행

## 결정

1. 1단계: 현행 PostgreSQL 기반 애플리케이션의 정상/실패 경로 기준선, 누락 정책·불변식 발견 시에만 구현
2. 검증 경계: BuyerCheckout 전체가 아닌 SellerOrder 단위
   - 한 SellerOrder 전 품목: persisted fulfillment location 단일 사용
   - multi-seller checkout의 seller별 주문: location 상이 허용
3. 흐름(주문 생성/재고 예약/결제/출고와 배송/취소와 환불): 기존 구현·테스트 재사용
4. 경쟁 재고 예약과 요청 멱등성: 기존 구현·테스트 재사용
   - Refund provider 응답 유실: worker 재조회/재시도와 owner 적용 검증 회귀 테스트만 추가
   - 추가 구현: 테스트 확인 결함 시에만
5. 1단계 범위 제외: 독립 inventory service, 별도 database, broker, Saga framework. 독립 transaction boundary·부분 실패 필요 다음 단계 설계는 별도 결정 기록
6. 통합 테스트: JDK 25 + 현재 Docker context Testcontainers socket 설정 실행, 다음 단계 전 대상 테스트 결과 기록
7. `PaymentWorkflowCrashWindowIntegrationTest.lostRefundResponseIsRecoveredAndAppliedExactlyOnce`: provider refund 성공 후 응답 유실 시 같은 provider request ID 재시도, 재고 복원·정산 reversal 각 1회 적용 검증

## 대안과 trade-off

| 대안 | 채택하지 않은 이유 |
| --- | --- |
| 별도 프로젝트 신규 생성과 주문 흐름 재구현 | 현행 checkout/inventory/shipment/refund 경로 중복, 동일 기능 정책 차이 증가 |
| 1단계부터 창고별 DB와 메시지 브로커 도입 | 단일 저장소 해결 가능 정합성 문제와 분산 경계 고유 문제 구분 난이도, 운영 복잡도 선증가 |
| 현재 구현을 테스트 없이 완료 간주 | 코드·테스트 클래스 존재는 실행 결과 아님. 2026-11-20 Java 25 부재로 실행 0건 |

## 검증 및 완료 기준

6개 대상 클래스: Java 25 + Colima Testcontainers 환경 두 시점 실행. 두 결과 모두 기능 회귀 결과, 부하 성능 지표 아님

| 시점 | 코드 상태 | 통과 테스트 수 | test case 시간 합계(JUnit XML) |
| --- | --- | ---: | ---: |
| 2026-11-20 (최초 기준선) | main 병합, id 재번호 전 | 83 (failure/error/skipped 0) | 26.834초 |
| 2026-11-23 (현재 기준선) | main 병합, 재번호, 테스트 정리 후, 전체 `clean check`(no-cache) 중 실행 | 90 (failure/error/skipped 0) | 19.701초 |

두 시점은 코드·실행 환경 상이로 83/90, 두 시간 합계 상호 비교 배제. 증가분 7개의 변경 출처는 시점별 클래스별 수 미기록으로 분리 불가

최초 기준선(83, 26.834초)은 당시 근거만, 현재 값은 아래 표 기준

최초 기준선 이후 변경점. 6개 클래스 이름·실행 명령 동일

- main 18개 commit 병합
- Flyway/ADR/EXP/decision-log id: main 번호 뒤 재번호
- 재번호 범위: Flyway V62~V74, ADR-0058~0064, EXP-053~057, D-124~D-130
- 병합 뒤 실패 회귀 테스트 재현·수정 결함 3건
- 결함 목록: claim 응답 유실 뒤 취소, 위치 조회 실패와 재고 0 구분, restock 늦은 worker 덮어쓰기
- 근거: [D-129](../../00-governance/decision-log.md), [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md)
- 곁가지·탐색용 test 정리
- 삭제 대상: Buyer NFR 러너, Compose, 운영 jar 내 loadtest 결제 provider
- 삭제 대상: 일회성 capacity probe, migration plan test
- 삭제 harness 수치: 해당 EXP 문서의 일회성 측정만. 6개 대상 클래스 삭제 대상 아님

2026-11-23 현재 기준선 클래스별 테스트 수(JUnit XML, 합계 90):

| 클래스 | 테스트 수 |
| --- | ---: |
| `LocationRoutedCheckoutIntegrationTest` | 5 |
| `InventoryConcurrencyIntegrationTest` | 3 |
| `OrderShipmentIntegrationTest` | 5 |
| `OrderRefundLifecycleIntegrationTest` | 24 |
| `BuyerFlowIntegrationTest` | 50 |
| `PaymentWorkflowCrashWindowIntegrationTest` | 3 |

같은 2026-11-23 no-cache `clean check` 전체: 11개 모듈 **746개 테스트**, skipped/failure/error 0

모듈별 테스트 수(합 746):

- `atlas-account` 29, `atlas-admission` 19, `atlas-application` 507
- `ATLAS-campaign` 10, `ATLAS-cart` 7, `atlas-catalog` 37
- `atlas-inventory` 5, `atlas-inventory-location` 20, `atlas-order` 48
- `atlas-payment` 38, `atlas-settlement` 26

이 ADR 이후 분산 이행 단계(ADR-0059~0064) 추가/변경 테스트 클래스의 같은 실행 기준 수. 위 6개 클래스와 별개, 단일 실행 기준 수로 이후 변경 여지

| 클래스 | 테스트 수 | 관련 ADR |
| --- | ---: | --- |
| `InventoryReservationIntegrationTest` | 13 | [ADR-0059](ADR-0059-independent-inventory-location-service.md) |
| `InventoryLocationLayerBoundaryTest` | 6 | [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md) |
| `LocationReservationServiceIntegrationTest` | 15 | ADR-0060, [ADR-0064](ADR-0064-order-inventory-just-in-time-lease-claims.md) |
| `RemoteReservationCheckoutIntegrationTest` | 15 | ADR-0060, [ADR-0061](ADR-0061-return-restock-source-shipment.md) |
| `SplitAllocationCheckoutIntegrationTest` | 2 | ADR-0060 ([EXP-054](../../03-experiments/EXP-054-location-split-allocation.md)) |
| `CartCheckoutAllocationPolicyTest` | 2 | ADR-0060 (EXP-054) |
| `LocationRestockServiceImplTest` | 2 | ADR-0061 |
| `CheckoutCancelWithoutAttemptIntegrationTest` | 3 | ADR-0060 |
| `CheckoutCaptureFencePostgresIntegrationTest` | 4 | ADR-0060 |

이전 ADR 본문의 다른 테스트 수(예: 604, 이후 제거 probe)는 해당 시점 값, 현재 값 아님. 현재 코드 통과 여부는 최신 `./gradlew clean check` 재확인 대상

```sh
export JAVA_HOME="$(brew --prefix openjdk@25)"
export PATH="$JAVA_HOME/bin:$PATH"
# 아래 두 줄은 macOS에서 Colima로 Docker를 쓰는 환경에만 필요하다. Docker Desktop이나 Linux에서는 생략한다.
export DOCKER_HOST="$(docker context inspect colima --format '{{ .Endpoints.docker.Host }}')"
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
./gradlew --no-daemon :atlas-application:test \
  --tests 'com.atlas.inventory.InventoryConcurrencyIntegrationTest' \
  --tests 'com.atlas.order.LocationRoutedCheckoutIntegrationTest' \
  --tests 'com.atlas.order.OrderShipmentIntegrationTest' \
  --tests 'com.atlas.order.OrderRefundLifecycleIntegrationTest' \
  --tests 'com.atlas.BuyerFlowIntegrationTest' \
  --tests 'com.atlas.payment.PaymentWorkflowCrashWindowIntegrationTest'
```

- `lostRefundResponseIsRecoveredAndAppliedExactlyOnce` 검증: PSP refund 처리 후 응답 유실로 결과 `UNKNOWN` 동안 재고·정산 효과 미적용
- Recovery worker: 같은 provider request ID 결과 재확인 후 재고 복원·refund journal 각 1회 적용

6개 클래스 결과: 기존 단일 애플리케이션/PostgreSQL 경로 1단계 회귀 기준선. 별도 창고 DB, 브로커, 독립 시스템 장애 복구·성능 목표 미증명

## 재검토 조건

- 기존 테스트의 주문-재고-결제-이행 불변식 증명 실패 또는 재현 회귀 시 1단계 범위 테스트·최소 구현 추가
- 독립 창고 장애/상태 불일치의 단일 저장소 경계 미재현 시 별도 창고 DB 도입 앞당김 배제
- 단계별 구현의 기존 프로젝트 목적 충돌 또는 제안 사용자 문제 미제시 시 프로젝트 방향 재검토

## 검증 상태

- `측정`: 기존 단일 애플리케이션 / PostgreSQL 경로 1단계 회귀 기준선 6개 클래스
- `계산`: 주문-재고-결제-이행 불변식의 테스트 커버리지
- `설계상 제외`: 별도 창고 DB, 브로커, 독립 시스템 장애 복구 / 성능 목표(미증명)
- `운영 게이트`: Java 25 환경에서 전체 테스트 실행(2026-11-20 실행 0건, 환경 복구가 수용 기준)
