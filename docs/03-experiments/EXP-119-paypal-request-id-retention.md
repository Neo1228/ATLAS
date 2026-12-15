# EXP-119: PayPal-Request-Id 보관 기간보다 늦은 재시도의 돈 이중 이동 여부 확인

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 상태: ✓ 완료. 가설과 반증 조건은 첫 실행 전 커밋(`3d7ed7de`). 결과: H1 ✓(현행 코드 3/3에서 부분 환불 두 번), H2 ✓(수정 뒤 3/3에서 추가 POST 0건), H3 ✓(30일 안 재시도는 같은 키로 완료 3/3). 결정: [ADR-0108](../02-decisions/adr/ADR-0108-paypal-request-id-reuse-limit.md)
- 날짜: 2026-11-28
- 관련: [#735](https://github.com/Neo1228/ATLAS/issues/735), [EXP-118](EXP-118-multi-instance-assumption-audit.md), [ADR-0106](../02-decisions/adr/ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md), [ADR-0107](../02-decisions/adr/ADR-0107-multi-instance-shared-state-guards.md), [ADR-0108](../02-decisions/adr/ADR-0108-paypal-request-id-reuse-limit.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | n=3 runs |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Correctness runs; no rate |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 문제 한 문장

결제와 환불 재시도는 처음 만든 `PayPal-Request-Id`를 계속 쓰는데, PayPal이 그 키를 잊은 뒤 같은 요청을 다시 보내면 돈이 한 번 더 움직이는 엔드포인트가 있는지 확인이 이 실험의 질문

```mermaid
sequenceDiagram
    participant W as 환불 worker
    participant S as PayPal stub
    W->>S: 환불 POST 1회(0.09, PayPal-Request-Id)
    S-->>W: stub 기록 후 응답 없이 연결 끊김
    Note over W: 결과 UNKNOWN
    Note over W,S: created_at 46일 앞으로 이동 + forgetRefundRequestIds()
    alt 현행 코드(나이 상한 없음)
        W->>S: 같은 키로 환불 재요청
        S-->>W: 두 번째 환불 처리
        Note over W,S: stub 환불 누계 0.18
    else 수정 코드(작업 나이 30일 이상)
        Note over W: 46일 ≥ 30일, 재전송 없음
        Note over W,S: 결과 UNKNOWN, stub 환불 누계 0.09
    end
```

## 가설과 반증 조건 (첫 실행 전에 커밋)

코드 읽기로 고른 위험 경로: 환불 POST(`/v2/payments/captures/{id}/refund`)는 금액 명시 전송, 결과 `UNKNOWN`에 PayPal 환불 id 부재 시 같은 키 재전송. 재전송 경로(같은 멱등 키로 환불 재요청, 운영자 재큐)에 나이 상한 부재

칸 하나: 2개 주문 품목 중 1개 부분 환불. 첫 POST는 stub 기록 뒤 응답 없이 연결 종료(`UNKNOWN`). 환불 작업 행의 `created_at`을 46일 앞으로 이동, stub의 해당 키 망각(PayPal의 45일 보관 끝 흉내). 같은 멱등 키로 환불 재요청. 센 값: stub이 받은 환불 POST 수와 stub의 환불 누계(첫 환불 금액의 배수). n = 3(시험을 3번 실행)

- **H1(현행 코드).** 재요청 시 POST 한 건 추가, stub의 환불 누계는 첫 금액의 2배. 반증: 3회 중 한 번이라도 POST 1건 또는 누계 1배
- **H2(수정 코드: 작업 나이 30일 이상 시 재전송 없이 `UNKNOWN` 유지).** 같은 칸에서 추가 POST 0건, 누계 1배, 결과 `UNKNOWN`. 반증: 3회 중 한 번이라도 POST 2건 또는 누계 2배
- **H3(회귀).** 30일보다 젊은 `UNKNOWN` 환불은 지금처럼 같은 키 재전송으로 완료(기존 시험 `lostRefundResponseStaysUnknownAndSameKeyReplayReusesProviderRequestId`). 반증: 수정 뒤 그 시험 실패

## 문서 확인 (요약)

엔드포인트별 보관 기간, 만료 뒤 응답, 인용과 URL의 정본은 ADR-0108 표. 요약: Orders v2 주문 생성, authorize, capture 6시간(최대 72시간, PayPal GitHub OpenAPI 2.32. 개발자 사이트 현행 2.36에서 문장 누락), capture refund 45일(API requests 페이지), Payments v2 authorization capture, void는 문서상 값 부재. 만료 뒤 같은 키의 응답은 어느 문서에도 미기재. 돈이 두 번 움직이는 엔드포인트는 금액 명시 refund뿐(authorize는 주문당 하나 `ORDER_ALREADY_AUTHORIZED`, capture는 `final_capture: true`라 `AUTHORIZATION_ALREADY_CAPTURED`, void는 돈 이동 없는 경로)

코드 경로(같은 키 재전송 지점과 최대 나이)도 ADR-0108 표. refund의 나이 상한 없는 경로는 둘(같은 멱등 키 재요청, 운영자 재큐 뒤 worker)

## 방법

- stub: 통합 시험의 PayPal stub(`PayPalIntegrationTestSupport`, MockWebServer). 환불은 `PayPal-Request-Id`마다 한 번만 처리, capture별 환불 누계 초과 시 `REFUND_AMOUNT_EXCEEDED`, `CAPTURE_FULLY_REFUNDED`로 거절. 보관 기간 끝은 `forgetRefundRequestIds()`(키 기억만 삭제, 누계 유지)로 흉내
- 칸: 시험 `OrderRefundLifecycleIntegrationTest.unknownRefundOlderThanPayPalRequestIdRetentionIsNotResent`. 수량 2 주문(단가 125원)에서 1개 환불(stub 환불 금액 0.09 USD). 첫 POST는 stub 처리 뒤 연결 종료. 작업 행 `created_at`을 46일 앞으로 이동, 키 망각 뒤 같은 멱등 키로 환불 재요청. 센 값: stub 환불 누계, 환불 POST 수(`providerCalls`)
- 실행: `./gradlew :atlas-application:test --tests '<시험>' --rerun` 3번. 수가 결정적이라 호스트 잠금 없이 실행(시간 값 미사용)

## 결과

| 칸 | 코드 | n | stub 환불 누계(첫 환불 0.09) | 결과 | 판정 |
|---|---|---|---|---|---|
| H1 | 현행(`f00412d3` + 시험) | 3 | 0.18, 0.18, 0.18 | 3/3 실패: "expected: 0.09 but was: 0.18" | ✓ H1 섬 |
| H2 | 수정 | 3 | 0.09, 0.09, 0.09, 추가 POST 0, `PayPal refund was not resent` 로그 1건씩 | 3/3 통과 | ✓ H2 섬 |
| H3 | 수정 | 3 | 기존 시험 `lostRefundResponseStaysUnknownAndSameKeyReplayReusesProviderRequestId` | 3/3 통과 | ✓ H3 섬 |

사전 등록과 다른 점: 첫 H1 3회는 시험 fixture를 수량 1 주문으로 잘못 만들어 전액 환불로 처리. 그때 두 번째 POST는 stub의 `CAPTURE_FULLY_REFUNDED`(422) 거절로 3/3 모두 누계 1배. 사전 등록 칸(부분 환불)과 다르므로 판정 제외, fixture를 수량 2로 수정한 뒤 위 3회 실행. 이 3회는 "전액 환불은 PayPal의 잔액 검사가 두 번째 환불을 막는다"는 문서 내용과 일치

실제 스택 캡처(#742, WireMock GUI 요청 기록을 `capture/refund`로 거른 Matched 화면):

| 수정 전 `f00412d3` | 수정 뒤 `main` |
|---|---|
| ![wiremock-journal-old](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-742/wiremock-journal-old.png) | ![wiremock-journal-new](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-742/wiremock-journal-new.png) |

*도구: WireMock GUI(`holomekc/wiremock-gui:3.13.217`) 요청 기록과 psql. window: 주문 20,000원(14.29 USD, 환율 stub 1,400), 1개 부분 환불 7.14 USD, 환불 작업 `created_at` 46일 이동 뒤 같은 `Idempotency-Key` 재요청, 결제 복구 worker 정지. 수정 전 같은 capture의 환불 POST 2건(status 200은 연결을 끊은 첫 요청, 201은 재전송), 수정 뒤 1건. 한계: 이 캡처의 금액은 7.14 USD로, 이 문서 결과 표의 0.09 USD, n = 3과 다른 수동 스택 실행. 판정의 정본은 위 표.*

## 변이 확인

| 변이 | 새 시험 결과 |
|---|---|
| 상한 검사 제거(= 현행 코드) | 실패, 0.18 (H1) |
| workflow의 첫 요청 시각 대신 현재 시각 전달 | 실패, 0.18 |
| 상한 30일 → 50일 | 실패, 0.18 |

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| PayPal이 키를 잊은 뒤 같은 키로 부분 환불 재전송 시 돈이 두 번 나가는 경로 | stub 재현 3/3. PayPal 문서의 만료 뒤 동작 미기재. 실제 PayPal에서는 45일 대기 필요로 미재현 | 중간(stub 모델과 보수적 가정) |
| 수정 뒤 첫 요청에서 30일 지난 환불의 재전송 차단 | H2 3/3, 변이 3개 모두 실패 | 높음 수준 |
| 결제 시도 쪽 재전송(authorize, capture, void)의 만료 뒤 돈 이중 이동 미발생 | PayPal 오류 목록 인용(ADR-0108 표)과 `final_capture: true` 코드 읽기. 측정 0건 | 중간(문서 근거) |
| EXP-118의 중복 capture 호출 10~26%는 다른 JVM의 두 요청이 같은 `CAPTURE_PENDING`에서 capture를 예약한 결과 | 코드 읽기(`OwnerLockRegistry`는 JVM 안, `canExecutePhase`가 `CAPTURE_PENDING` 허용)와 1대 100건 대 2대 110~126건 | 중간(이 실험에서 미재측정) |

## 한계

- stub의 키 망각은 실제 PayPal 동작이 아닌 "만료 뒤 같은 키는 새 요청"이라는 보수적 가정
- 결제 시도 쪽 엔드포인트의 만료 뒤 응답은 문서 인용뿐, 미재현. 우선순위(돈이 두 번 움직이는 경로만 재현)에 따른 범위 밖 결정. 재검토 조건은 ADR-0108
- 원자료(gradle 로그, 시험 결과 XML)는 미커밋. 표의 수가 정본

## 검증 상태

- 측정: H1, H2, H3 각 n=3, stub 환불 누계 0.18과 0.09, 변이 3개 실패
- 계산: 46일 ≥ 30일 재전송 차단, PayPal 보관 45일 기준
- 가정: stub 키 망각은 보수적 가정, PayPal 만료 뒤 동작은 문서 미기재
- 설계상 제외: 실제 PayPal 45일 대기, authorize, capture, void 이중 이동 재현
- 운영 게이트: 실제 PayPal 검증은 45일 대기 필요, ADR-0108
- 추가 검증: [#735](https://github.com/Neo1228/ATLAS/issues/735), EXP-118
