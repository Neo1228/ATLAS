# ADR-0090: PayPal 거절 규칙과 만료 시각 조건

- 상태: 채택(제안 PR, 병합은 통합 담당)
  - 범위: Sandbox 전용
  - Live 전환 전 아래 `운영 게이트` 항목 재확인
- 날짜: 2026-11-25
- 관련: [ADR-0079](ADR-0079-paypal-definitive-rejection-and-authorization-expiry.md), [ADR-0030](ADR-0030-paypal-currency-boundary.md), [ADR-0026](ADR-0026-paypal-sandbox-payments.md)
- 관련 실험: [EXP-094](../../03-experiments/EXP-094-paypal-sandbox-rejection-rules-and-authorization-webhooks.md), [EXP-081](../../03-experiments/EXP-081-paypal-double-vs-sandbox.md)
- 추적: [Q-004](../../01-requirements/requirements-index.md), [D-160](../../00-governance/decision-log.md#d-160), [Issue #650](https://github.com/Neo1228/ATLAS/issues/650)

## 문제

- ADR-0079: PayPal 거절 3종의 무재시도 종결 근거 = 실제 Sandbox 관측 n=1씩과 일반 규약
- 확인 대상 가정: A2(주문 생성 400, 422의 주문 미생성), A3(만료 거절 규칙)
- 위험: 규칙 오류 시 돈이 잡힌 결제를 거절과 void로 종결
- authorization void와 만료 webhook: 본문은 EXP-094에서 판독, 처리 추가는 `설계상 제외`(ADR-0030: webhook만으로 상태 변경 금지)

## 결정

- 근거: 실제 Sandbox 관측([EXP-094](../../03-experiments/EXP-094-paypal-sandbox-rejection-rules-and-authorization-webhooks.md), 사전 등록 후 실행)
- 결과: ADR-0079 가정의 확인과 수정

- **A2: 주문 생성 400, 422(+이슈)는 주문 부재**
  - 관측: 변이 14개, 42건 모두 거절 본문에 주문 ID 0건
  - 관측: 같은 Request-Id 교정 호출의 새 주문 42/42, 반례 0, 판별기 반응 확인
  - 한계: PayPal 쪽 부재 증명 불가(목록 API 없음)
  - 결정: **유지**, 근거 n=1 → n=14, 상한 3/14(약 21%)로만 표현
- **A3(voided): void된 authorization의 capture 422 `AUTHORIZATION_VOIDED`는 자금 미확보**
  - 관측: authorization 8개, 16건 모두 422, 조회 `VOIDED`, capture 0
  - 단독 반례 1건: 부분 capture 뒤 void 시 새 Request-Id capture가 422 `AUTHORIZATION_VOIDED`이나 주문에 capture 보유
  - 결정: **유지**, "주문 조회에 capture 없음" 조건을 필수 방어선으로 명시
    - 코드 현행 유지, 테스트 고정
- **A3(expired): 만료 거절이면 조회 `CREATED`도 종결**
  - 관측: 실제 만료 미관측, 모의 헤더의 `AUTHORIZATION_EXPIRED` 거절 → authorization `CREATED`, 만료 29일 전, 이후 capture 성공(n=2)
  - 결정: **수정**
    - 만료 거절이고 조회 `CREATED`이면 조회 `expiration_time`이 현재 시각 이전일 때만 `VOIDED` 종결
    - 조회 `VOIDED`이면 종전대로 종결
    - 시각 부재 또는 미래면 UNKNOWN 유지
- **A4: void 422 `PREVIOUSLY_VOIDED`는 이미 void 상태**
  - 관측: 16/16, 조회 `VOIDED` 8/8, 같은 Request-Id 재전송 204 8/8
  - 관측: `PREVIOUSLY_CAPTURED` 별개(n=1, capture)
  - 결정: **유지**
- **A5: 오류 본문의 `details[0].issue` 존재 시 PayPal 발신**
  - 관측: 주문 생성 거절 42/42, 이슈 없는 PayPal 4xx(401 토큰 오류) 확인
  - 관측: 다중 위반 400은 `details`에 이슈 2개
  - 결정: **유지**
- **A1: honor 3일**
  - 관측: 신규 0건(`expiration_time` 생성+696.00시간 8/8 재확인)
  - 결정: 변경 0건

### webhook

- 실제 Sandbox void 시 `PAYMENT.AUTHORIZATION.VOIDED` 도착: 3회 중 2회 6~7초, 1회는 244초 내 미도착
- 만료 전용 이벤트 유형 없음, 문서는 `VOIDED`가 만료 포함이라 기술(관측 미실시)
- 이벤트 순서 미보장, 본문 `resource.status`는 도착 시점 상태
- **처리 미추가**
  - 현재 코드: 서명 검증 뒤 미지 유형 수신 기록만, 상태 불변(실제 본문 테스트 고정)
  - 같은 사실 확인 경로: capture 거절 + 조회(요청 시점)
  - 이득은 `가정` 수준, 복구 신호로도 3회 중 1회 미도착 → 신뢰 곤란
  - ADR-0030: webhook만으로 상태 변경과 자금 이동 금지
- 파서: 실제 `VOIDED` 본문에서 `eventType`, `resourceId`(authorization ID), `resourceStatus`, `providerOrderId` 판독(테스트)

### 변경

- `PayPalPaymentProvider`에 `Clock` 주입, `resolveUnusableAuthorization` 만료 분기에 `hasExpired(expirationTime)` 추가(약 10줄)
- 테스트 자원 `responses.json`에 실제 본문 추가(사용분만)
- 재생 테스트 2종 추가: `PayPalRejectionReplayTest`, `PaymentWebhookProcessorAuthorizationEventTest`
- 변이 9개 실패 확인([EXP-094](../../03-experiments/EXP-094-paypal-sandbox-rejection-rules-and-authorization-webhooks.md#변이-검증-규칙을-깨면-테스트가-실패하는가))

## 대안 비교

- 상세 표: [EXP-094 "결정 대안 비교"](../../03-experiments/EXP-094-paypal-sandbox-rejection-rules-and-authorization-webhooks.md#결정-대안-비교-webhook분류)
- 변경 없음: 기각(모의로 위험한 조합 생성)
- 테스트만: 부족
- 만료 분기 삭제: 기각
- 이슈 허용 목록: 기각(반례 부재)
- webhook 상태 변경: 기각
- webhook 복구 깨우기: 보류
- 채택: 시각 조건 추가

## 가정과 한계

- **B1: 실제 만료 authorization의 조회**
  - 가정: `VOIDED`이거나 과거 `expiration_time` 보유
  - 바뀌는 조건: 만료 뒤 조회의 `expiration_time` 부재 또는 새 상태값(종결 불가, UNKNOWN, 안전 방향)
  - 되돌리기: 관측 발생 시 조건을 그 모양으로 변경
- **B2: 부분 capture 뒤 void 경로**
  - 가정: 운영자의 PayPal 직접 부분 capture 시에만 발생
  - 바뀌는 조건: 앱의 부분 capture 도입
  - 되돌리기: 조회 capture 대조가 기존 방어
- **B3: 중복 `invoice_id` 허용 설정**
  - 가정: 이 Sandbox 계정 설정과 운영 동일
  - 바뀌는 조건: 계정의 `DUPLICATE_INVOICE_ID` 강제(422 확정 이슈, 주문 생성 거절 규칙 그대로 적용)
  - 되돌리기: 변경 불필요
- **B4: webhook 지연과 유실**
  - 가정: PayPal 쪽 문제 가능성, 무료 터널 영향 포함
  - 바뀌는 조건: 관측 추가
  - 되돌리기: webhook 의존 코드 부재로 영향 0

## 결과와 영향

- 확정 거절 3규칙: 실제 Sandbox 관측으로 n 증가, 반례 미발견
- 만료 분기: 보수성 상승(UNKNOWN 증가 가능, 자금 안전)
- 알려진 한계
  - 실제 만료, honor 이후, Live 미관측
  - PayPal 쪽 부재 증명 불가, 표본 소형([EXP-094](../../03-experiments/EXP-094-paypal-sandbox-rejection-rules-and-authorization-webhooks.md#주장과-증거-주장-표))

## 되돌리기

- `git revert`로 `Clock` 인자와 `hasExpired` 조건 제거 → ADR-0079의 `expired && CREATED → VOIDED` 복귀
- migration과 플래그 부재
- 훈련: 되돌린 코드에서 기존 PayPal 단위 테스트 14건 통과 확인(EXP-094)

## 검증 상태

- A2/A4/A5 규칙: `측정`, EXP-094 Sandbox 변이 14개 / 42건, 반례 0
- A3(voided): `측정`, authorization 8개 / 16건, 단독 반례 1건 별도 방어
- 만료 시각 조건: `측정`, 모의 헤더 n=2, 실제 만료는 `추가 검증`(EXP-094)
- 변이 검증: `측정`, 변이 9개에서 테스트 실패 확인
- webhook 상태 변경: `설계상 제외`, ADR-0030 원칙
- Live 전환: `운영 게이트`, Live 자격 / 승인 전 재확인
