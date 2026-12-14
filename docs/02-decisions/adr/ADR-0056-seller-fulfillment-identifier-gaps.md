# ADR-0056: 판매자 이행 식별자 공백과 API 계약

- 상태: Accepted
- 날짜: 2026-11-20
- 관련: [ADR-0052](ADR-0052-settlement-fee-reserve-payout.md), [ADR-0055](ADR-0055-extreme-load-boundaries-and-infra-gates.md)
- 추적: [#437](https://github.com/Neo1228/ATLAS/issues/437)

## 검증 상태

- 식별자 공백 4건: `측정`(저장소 HEAD 정적 조사, 통합 테스트 15개 파일 / 24개 호출)
- 런타임 / 판매자 행동 표본: `가정`(테스트 JDBC 우회를 API 부재 근거로 사용, 트래픽 로그 0건)
- 계약 회귀: `측정`(`SellerOrderDiscoveryIntegrationTest` 타 판매자 비노출, `CheckoutAmountOverflowIntegrationTest` 400)
- 성능 영향: `설계상 제외`(계약 공백, 용량 주장 부재로 [capacity-claim-register](../capacity-claim-register.md) 등록 제외)
- 페이지네이션 방언 5종 / 경로별 403/404/409 불일치: `설계상 제외`(측정 또는 정책 결정 선행, 별도 트랙)

## 배경

DB 성능, 동시성 작업 완료 후 **제품과 API 표면** 점검. 성능이 아니라 "고객의 흐름 완주 가능성" 관점

발견 3건, 모두 성능과 무관한 **계약 공백**

## 1. 판매자 orderId·orderItemId 미제공

모든 이행 API가 이 식별자 요구

| 엔드포인트 | 요구 식별자 |
|---|---|
| `POST /sellers/{sellerId}/orders/{orderId}/shipments` | `orderId` + 본문 `orderItemId` |
| `POST /sellers/{sellerId}/orders/{orderId}/refund-records` | `orderId` + `orderItemId` |
| `PUT .../returns/{returnId}/inspection` | `orderItemId` |

그런데(조사 당시, #438 이전):

- 당시 응답 DTO `OrderItemResponse`에 **`orderItemId` 부재** — 현재는 `OrderViewResponse.Item`으로 통합되며 필드 존재(#567)
- **판매자 주문 목록 API 부재**(구매자 목록만 존재)

증거 명확. 통합 테스트 **15개 파일 / 24개 호출**이 이 값 **JDBC 직접 조회**

```java
// LocationRoutedCheckoutIntegrationTest.java:265
jdbc.queryForObject("SELECT order_item_id FROM order_item WHERE order_id=?", UUID.class, ...);
```

테스트 우회 = API 불가능 의미. 판매자는 HTTP만으로 **첫 이행 호출조차 불가능**

## 2. 지급 REQUESTED 영구 잔류

`SettlementPayoutService`: `approve`/`markSent`/`confirm`/`fail` 구현, **컨트롤러 노출 0건**

지급 가능 잔액 계산:

```java
available = balance.payableAmountWon − payouts.pendingAmount(sellerId)
// pendingAmount = SUM(REQUESTED, APPROVED, SENT)
```

요청 지급의 영구 `REQUESTED` 잔류 시 해당 판매자 **잔액 영구 감소·묶임**. 돈의 지급 불가 상태 전환

`SellerPayoutController` javadoc의 누락 인정("지급 실행 주체 확정 시 추가"). 인정에도 **돈 묶임 결과** 잔존

## 3. 환불 실패의 "환불 완료" 기록

`OrderReturnServiceImpl`: 조사 당시 검수 성공 후 provider 환불 결과를 확인하지 않고 반품을 `REFUND_RECORDED`로 확정했다. 현재는 `paymentStatus == FAILED`면 `CONFLICT`를 던져 반품을 `RECEIVED`에 남긴다.

```java
RefundResponse.Refund refund = refunds.processInspectedReturnRefund(returnId);
if (refund.paymentStatus() == OrderRefundPaymentStatus.FAILED) {
    throw conflict("환불 송금이 실패했습니다. 환불을 다시 시도한 뒤 검수를 완료해야 합니다.");
}
```

provider 환불 `FAILED` 시:

- 판매자 화면: "환불 완료"
- 구매자: **돈 미수령**
- 재시도: `executeRefundOperation`의 terminal `FAILED` 즉시 반환으로 **자동 재시도 부재**

### 금전 상태와 다른 거짓 기록

## 4. 캠페인 주문의 PayPal 리다이렉트가 401

`PaymentServiceImpl`: 주문형과 checkout형 return URL 모두 생성

```java
String returnPath = attempt.getCheckoutId() == null
    ? "/api/orders/" + ownerText + "/payment/return"
    : "/api/checkouts/" + ownerText + "/payment/return";
```

보안 설정은 **checkout 경로만** `permitAll`.

구매자는 PayPal 승인 완료 후 브라우저 리다이렉트에서 **401** 수신. provider 결제 성사, 우리 완료 처리는 인증 차단

## 결정

네 가지 모두 수정

| 결함 | 수정 |
|---|---|
| orderItemId 누락 | `OrderViewResponse.Item`(당시 `OrderItemResponse`) 에 `orderItemId` 추가 |
| 판매자 목록 부재 | `GET /api/sellers/{sellerId}/orders` (keyset), V55 인덱스 |
| 지급 전이 불가 | 운영자 API 4개 + 별도 Basic 인증, 역할 |
| 환불 실패 오기록 | `paymentStatus == FAILED` 시 `CONFLICT` 기록, 재시도 가능 |
| 리다이렉트 401 | 주문형 return/cancel 경로도 `permitAll` |

### 지급 전이를 판매자 API 가 아니라 운영자 API 로 둔 이유

판매자의 자기 지급 "송금 완료" 표시 배제. 이 전이는 **외부 송금 결과와 결합되는 운영 절차**. 기존 `PaymentRecoveryOperatorController` 패턴(Basic 인증, 별도 역할, `ConditionalOnProperty`) 준수

실제 송금 주체, 주기 결정 전. 이 API는 **운영자의 외부 송금 완료 후 결과 기록 경로**, 송금 자체 미수행

## 소유권

새 판매자 목록 엔드포인트는 `/api/sellers/**` 경로, 기존 `AccountOwnershipInterceptor`의 `ownsSeller` 자동 검증. 별도 코드 미추가, 타 판매자 주문 비혼입 테스트 고정

## 검증

- 정정: 예시 인용 위치를 `LocationRoutedCheckoutIntegrationTest.java:270`에서 265로 수정
- `SellerOrderDiscoveryIntegrationTest`: 판매자 목록 `orderId` 발견 → 상세 `orderItemId` 획득, 타 판매자 주문 비노출
- `CheckoutAmountOverflowIntegrationTest`: 금액 오버플로 500이 아닌 400(별도 PR #437)

## 남은 공백 (정직하게)

이 ADR은 발견 4건만 처리. 조사 나머지는 **미수정**:

- 같은 "내 것이 아님" 응답도 경로별 403/404/409 상이
- 페이지네이션 방언 다섯 종(의도 구분 혼재, 일괄 변경 위험)
- 장바구니 수량과 항목 수 상한 부재(오버플로 400 차단, 근본 상한은 업무 정책 결정 선행)
- PayPal 토큰 경로 외 타 외부 호출 타임아웃 감사

이들은 **측정 또는 정책 결정 선행** 대상, 별도 트랙

## 근거 보강

- 주장: 판매자 이행 API 식별자 공백 4건을 계약 수정으로 해소하고, 성능 문제와 분리
- 측정 환경/표본: 저장소 HEAD 정적 조사, `git grep 'SELECT order_item_id'` 기준 통합 테스트 15개 파일 / 24개 호출(전체 25개 중 1개는 운영 repository), 런타임 표본 0건
- 가정: 판매자 HTTP만으로 첫 이행 호출 불가 — 테스트의 JDBC 우회를 API 부재 근거로 사용, 실제 판매자 트래픽 로그 0건
- 공식/재계산: 용량 공식 미해당(계약 공백), 정량 지표는 결함 4건과 테스트 파일 수
- 신뢰도/한계: 코드 읽기 / 통합 테스트 근거, 운영 API 호출 로그 / 판매자 행동 표본 0건; 페이지네이션 방언 5종 등 잔여 공백
- 정본: 용량 주장 부재로 [capacity-claim-register](../capacity-claim-register.md) 등록 대상 제외, 측정 라벨은 [capacity-model](../capacity-model.md) §11
