# EXP-054: location 분산 재고의 분할 출고 수락 수

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 질문: 전체 재고 잔존에도 한 location이 주문의 모든 SKU를 갖지 못할 때 주문 실패 여부
- 질문: 분할 출고 허용 시 수락 주문 수와 분할 주문 수의 변화
- 상태: 결정적 입력의 정책 비교 실험(1회 실행으로 결과 고정), 처리량·지연 측정 아님
- 날짜: 최초 실행일 미기록
- 재실행: 2026-11-23의 no-cache `clean check` 통과(`SplitAllocationCheckoutIntegrationTest` 2건, `CartCheckoutAllocationPolicyTest` 2건)
- 관련: [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md), [ADR-0061](../02-decisions/adr/ADR-0061-return-restock-source-shipment.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 70 orders; 3 locations; A70/B65 |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Policy comparison, no load or timing measured |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 검증 상태

- 정책 비교 계수: `측정`(결정적 입력, 70건, 1회 실행, 테스트 assertion과 동일)
- 단일 location 정책: `측정`(수락 30 / 거절 40, W3 잔여 0, 초과 판매 0)
- 분할 정책: `측정`(수락 65 / 거절 5 / 분할 35, 이론 상한 65 도달)
- 배송비, 배송 기한, 출고 용량: `설계상 제외`(입력 0, 정책 선택 비용 데이터 별도)
- 원격 조회 지연: `설계상 제외`(in-memory fake, 처리량 / 지연 측정 아님)

## 환경과 입력

- 환경: 주문 DB는 Testcontainers PostgreSQL 18.6(`postgres:18.6`)
- application은 같은 JVM의 Spring Boot test(MockMvc)
- 원격 location 3곳은 원격 예약·취소로만 재고를 바꾸는 in-memory fake
- 네트워크·부하 조건 0이므로 host 사양 미기록, 결과는 시간 비의존 계수
- 데이터: Seller 1명; location 3곳(우선순위 W1, W2, W3 순); SKU A와 B
- 재고: W1은 A 40/B 0; W2는 A 0/B 35; W3는 A 30/B 30(합계 A 70/B 65)
- 입력: 모든 주문은 A 1개와 B 1개, 70건을 순서대로 cart, checkout, 주문 소유 예약 workflow 경로로 생성(`SplitAllocationCheckoutIntegrationTest`)
- 정책 순수 로직은 `CartCheckoutAllocationPolicyTest`에서 같은 데이터로 별도 검증
- 이론 상한: 단일 location만 허용하면 두 SKU를 모두 가진 W3로만 처리해 30건
- 이론 상한: 분할 허용 시 B 총량 65가 상한, 출고 용량·배송 제약은 0 가정
- 지표 수락: `RESERVED`로 승격된 checkout 수
- 지표 거절: checkout 단계의 계획 불가(409) 종료 수
- 지표 분할 주문: 둘 이상 location에 SKU를 나눠 예약한 수락 주문 수
- 지표 W3 잔여: 70건 처리 뒤 W3의 A+B 재고 합
- 지표 초과 판매: 원격 fake 재고가 음수가 된 횟수
- 반복: 1회(n = 1), 결정적 입력으로 통계적 분산 추정 0

## 먼저 발견한 결함

- 원격 재고 모드에서 checkout의 location 선택 근거는 로컬 `inventory_pool`의 판매 가능 수량
- 원격 모드는 원격 예약만 재고를 차감하므로 로컬 pool은 판매량 미반영
- `CartCheckoutServiceImpl`, `CheckoutPaymentServiceImpl`의 원격 주문은 로컬 `reserveAll`, `claimAll` 미호출 확인
- 따라서 원격 location 매진 뒤에도 같은 location routing, 원격에서 `INSUFFICIENT_STOCK` 실패
- 조치: checkout transaction 밖에서 Seller의 활성 location별 원격 판매 가능 수량 조회(`GET /availability/{sellerId}/{skuId}`)
- 미등록 SKU는 0 반환, 판매 가능 여부가 확정되지 않은 location·일시 장애는 계획 제외
- snapshot으로 location 선택, snapshot과 실제 예약의 경쟁은 원격 예약이 최종 판단
- 재고가 그 사이 소진되면 checkout 실패

## 결과

| 정책 | 수락 | 거절 | 분할 주문 | W3 잔여(A+B) | 초과 판매 |
|---|---:|---:|---:|---:|---:|
| 단일 location만 | 30 | 40 | 0 | 0 | 0 |
| 단일 우선, 불가하면 분할 | 65 | 5 | 35 | 0 | 0 |

- 단일 정책: W3 소진 뒤 W1 A 40, W2 B 35 잔존에도 40건 거절
- 거절은 원격 예약 실패 아닌 checkout 단계의 계획 불가(409) 종료
- 분할 정책: 이론 상한 65건 도달
- 단일 location 우선 사용으로 처음 30건은 W3 단일 출고, 이후 35건은 W1(A), W2(B) 분배
- 수락 주문 65건 중 35건이 출고 2건 생성

## 해석과 한계

- 분할 출고: 수락 주문 증가와 함께 배송 건수, 배송비, 부분 실패 범위(한 location만 예약 성공) 증가
- 부분 실패는 기존 workflow 보상으로 정리([ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md))
- 단일 우선 정책: 두 SKU를 모두 가진 W3 우선 소진, 이후 주문 전부 분할
- 분할 주문 감소 정책 후보: "분할 불가피 SKU 조합용 공용 location 비축"
- 해당 정책은 주문 도착 순서 필요로 이번 범위 비교 0
- 배송비, 배송 기한, location별 출고 용량은 입력 0 — 실제 정책 선택의 비용 데이터 필수
- 원격 재고 조회는 checkout마다 location 수 × SKU 수 HTTP 호출 추가, 이번 실험의 지연 측정 0
- 분할 허용 여부는 `ATLAS_ORDER_INVENTORY_RESERVATION_SPLIT_ALLOCATION_ENABLED`(기본 `false`)
- 분할 주문의 `fulfillmentLocationId`는 빈 값, location별 내역은 예약 workflow 보유
- 분할 주문은 출고마다 location 지정 필수, location 할당 SKU 수량 초과 출고 불가(V71, `splitOrderShipsPerLocationWithinEachAllocation`)
- 지정 누락, 미할당 location, 초과 수량은 거절; W1, W2 각 출고 시 주문 출고 상태 `SHIPPED`

## 재현

- 저장소 명령만으로 재현
- 표 계수는 `SplitAllocationCheckoutIntegrationTest.singleLocationPolicyStopsAtThirtyWhileSplitReachesSixtyFive` assertion과 동일
- 단일 정책 값: 수락 30 / 거절 40 / W3 잔여 0 / 초과 판매 0 / 분할 0
- 분할 허용 정책 값: 수락 65 / 거절 5 / W3 잔여 0 / 초과 판매 0 / 분할 35
- 명령: `./gradlew :atlas-application:test --tests 'com.atlas.order.SplitAllocationCheckoutIntegrationTest'`
- 명령: `./gradlew :atlas-order:test --tests 'com.atlas.order.service.impl.CartCheckoutAllocationPolicyTest'`
- JDK 25와 Testcontainers 설정은 [ADR-0058](../02-decisions/adr/ADR-0058-distributed-fulfillment-stage-one-baseline.md) 명령 준수
- 별도 측정 결과 파일 0; 값은 테스트 assertion이므로 git-ignore 원본 불필요
