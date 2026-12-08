# EXP-048: 오류 응답 상세 문구 정책과 반품 환불 재시도

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**추적 이슈:** [#437](https://github.com/Neo1228/ATLAS/issues/437)

**상태:** 코드 감사 + 회귀 테스트

## 두 가지 발견

DB, 성능 작업 후 제품·API 표면 점검에서 두 가지 발견 — **앞서 잘못 고친 것**과 **고치지 않기로 한 것**

## 1. 반품 환불은 실패하면 영구히 재시도 불가 (수정 완료)

### 문제

`OrderRefundServiceImpl`은 반품 환불 idempotency key를 **파생값**으로 생성

```java
return new OrderRefundRequest(row.sellerId(), row.orderId(), "return-" + returnId, passed);
```

provider 호출 실패 시 상태 `FAILED` 기록

```java
} catch (PaymentException exception) {
    refunds.updatePaymentStatus(reserved.refundId(), OrderRefundPaymentStatus.FAILED);
    throw exception;
}
```

payment 계층은 terminal `FAILED` 즉시 반환(`executeRefundOperation`)

```java
if (state == COMPLETED || state == FAILED) { markRefundForApplication(...); return; }
```

**결과:** 판매자의 같은 검수 재호출에도 같은 키 조회로 terminal `FAILED` 반환, 실제 송금 재시도 배제. 구매자 수령액의 영구 차단

### 앞서 남긴 잘못된 주석

PR #438의 기존 서술:

> "여기서 충돌로 남겨 반품을 RECEIVED 에 두면, **새 idempotency key 로 다시 시도할 수 있다.**"

**오류.** 키는 파생값이라 호출자 결정 불가. 재시도 가능성 확인 전 작성한 주석, 감사 에이전트가 이 모순 지적

### 수정

1. **재시도 가능한 실패는 비영구화.** `PAYMENT_PROVIDER_DISABLED`/`UNAVAILABLE`은 상태 불변. provider 일시 중단만으로 자금 차단 배제
2. **영구 실패는 새 회차 키 생성.** `countByKeyPrefix(baseKey + "-r")`로 기존 회차 계수 후 `"return-<id>-r<n>"` 생성

### 접두사 충돌 버그 (구현 중 발견)

초기 구현의 `countByKeyPrefix(baseKey)` 사용. `LIKE 'return-<uuid>%'`의 **다른 반품 키 매칭**으로 회차 오류, 기존 반품 테스트 21개 실패

`"-r"` 구분자 포함 계수로 수정, 회귀 테스트 `returnRefundRetryKeysDoNotCollideWithOtherReturns`로 고정

## 2. 오류 상세 문구 비노출 (미수정)

### 발견

`GlobalExceptionHandler`는 도메인 예외 메시지 전부 폐기

```java
private static ResponseEntity<ProblemDetail> response(
        HttpStatusCode status, String code, String ignoredInternalDetail) {
    ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, koreanDetail(status, code));
```

클라이언트 수신은 `"현재 상태에서는 요청을 처리할 수 없습니다."` 한정, 수정 대상 판별 불가

### 미수정 사유

도메인 메시지 노출 변경 시 **기존 테스트 실패**

```java
assertThat(invalid.getBody().getDetail()).isEqualTo("요청 정보를 확인해 주세요.");
```

이 테스트는 `"invalid ticket request"` 같은 내부 메시지의 **은폐를 명시 검증**. 의도된 보안 계약이며 내부 구현, SQL, 클래스명의 클라이언트 유출 방지 설계

**기존 변경의 이 계약 위반.** 4xx 한정 메시지 노출과 내부 흔적 필터링 절충안 시도, 그러나 "어떤 메시지가 안전한가"의 자동 판정은 신뢰 곤란

따라서 **철회**, 이 결정의 기록으로 대체

### 남은 문제 (미해결)

운영자의 `CONFLICT` 단일 코드로 여러 원인 구분 불가. 개선 방향은 **코드 세분화** — 메시지 노출 대신 `REFUND_PROVIDER_FAILED`, `PAYMENT_ALREADY_SETTLED`처럼 클라이언트 분기 가능 코드 확대. API 계약 변경이라 별도 결정 선행

## 근거 보강

- 주장: 반품 환불 실패의 영구 차단 제거(재시도 가능 실패 비영구화 + `return-<id>-r<n>` 회차 키), 오류 상세 문구는 보안 계약 유지로 미수정; - 측정 환경/표본: 코드 감사 + `OrderRefundLifecycleIntegrationTest` 22 tests / 0 failures, PostgreSQL 18.6 Testcontainers, provider 실패 인위 재현 통합 시나리오 미작성; - 가설: provider 오류를 일시(`PAYMENT_PROVIDER_DISABLED`/`UNAVAILABLE`)와 영구로 이분, 접두사 `-r` 구분자로 `return-<uuid>%` 오매칭 차단; - 공식/재계산: 용량 공식 미해당; 회차 키는 `baseKey + "-r"` 기준 `countByKeyPrefix` 후 `return-<id>-r<n>` 생성, 구분자 미포함 시 기존 반품 테스트 21개 실패로 회귀 확인; - 신뢰도/한계: 단위 / 통합 수준 실측, 실제 provider 실패 E2E 부재, 오류 코드 세분화는 API 계약 결정 선행; - 연결: 재시도 가능/영구 실패 구분은 [external-capacity-review](../02-decisions/external-capacity-review.md) §4.2 재시도; ## 검증

- `OrderRefundLifecycleIntegrationTest`: 22 tests, 0 failures
- 접두사 충돌 회귀 테스트 포함
- 전체 check 통과

## 검증 상태

- `측정`: `OrderRefundLifecycleIntegrationTest` 22 tests / 0 failures, PostgreSQL 18.6 Testcontainers
- `측정`: 전체 check 통과, 접두사 충돌 회귀 테스트 포함
- `계산`: 회차 키 `return-<id>-r<n>`, 구분자 미포함 시 반품 테스트 21개 실패
- `가정`: provider 오류를 일시 / 영구로 이분
- `설계상 제외`: 실제 provider 실패 E2E, 오류 코드 세분화(API 계약 결정 선행)

## 한계

- provider 실패의 **인위적 재현 통합 시나리오는 미작성** — stub provider 동작 의존으로 불안정
- 대신 키 계산 규칙을 단위 수준에서 고정. 실제 provider 실패 경로의 end-to-end 검증은 별도 과제
- 오류 코드 세분화는 계약 결정 선행 후로 보류
