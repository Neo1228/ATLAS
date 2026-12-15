# EXP-077: PayPal 응답 유실 시 지급 1회 보장

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `S0/P0`

- 질문: 생성 응답 유실 후 재시도에도 PayPal 지급 1회 생성과 원장 정합 마무리 여부
- 범위: 정산 원장 지급 승인, 워커의 PayPal Payouts 전송, 원장 반영
- 상태: 통합 테스트 확인(가짜 PayPal 사용 결정적 테스트, 실제 Sandbox 호출 아님)
- 실측 Sandbox 결과: [EXP-073](EXP-073-paypal-sandbox-payouts-response-shapes.md)
- 날짜: 2026-11-25
- 관련: Issue #486, [EXP-073](EXP-073-paypal-sandbox-payouts-response-shapes.md), [ADR-0052](../02-decisions/adr/ADR-0052-settlement-fee-reserve-payout.md)

## 왜 했는가

- EXP-073: Java 클라이언트와 실제 Sandbox 사이 응답 해석 결함 1건 수정
- 클라이언트 다음 단계(워커 응답 분류, 상태 전이와 원장 분개 PostgreSQL 기록): 코드 독해 판단뿐
- 조사 결과: 워커와 provider와 DB 동시 실행 테스트 부재
- 기존 테스트: 워커 테스트는 provider mock, 원장 테스트는 워커 없이 서비스 직접 호출

## 방법

- 테스트 `PayoutDispatchProviderIntegrationTest`(PostgreSQL 18.6 컨테이너 / Spring 컨텍스트 / 실제 `PayoutDispatchScheduler`와 `PayPalPayoutsRestClient` / 지급 플래그 켬 / 폴링 0.2초)
- 시드: 판매자 / 검증된 수취 계정 / `ACTIVE` 지급 프로필(미국·USD) / 10,000원 결제 분개
- 시드 후 `payouts.request`와 `PayoutDispatchApprovalService.approve` 호출
- 환율: 기존 ECOS 가짜(1,332.4원/USD) 사용
- PayPal 가짜: EXP-073 실제 Sandbox 관측 모양과 순서 준수
  - 생성 응답: `items` 부재, `sender_batch_header` 중첩
  - 조회 순서: 배치 `PENDING`과 항목 `PENDING`, 이어 배치 `PROCESSING`과 항목 `SUCCESS`, 이후 배치 `SUCCESS`
  - 같은 `sender_batch_id`: 400 거부, 원래 배치는 `details[0].link` 보관
- 응답 유실: 가짜의 배치 생성 후 연결 종료(`DISCONNECT_AFTER_REQUEST`)로 주입, 클라이언트 응답 미도달

## 결과

| 시나리오 | 관찰 | 단언 |
| --- | --- | --- |
| 정상 | 지급 `CONFIRMED` 종료 | 디스패치 `COMPLETED` / 항목 `SUCCESS` / 수수료 2센트 / PayPal 배치 1건 / 지급 가능 금액 0 |
| 생성 응답 유실 | 첫 응답 유실 후 같은 `sender_batch_id` 재시도, 중복 거부 시 원배치 조회 이어감 | 생성 요청 2회 / **PayPal 배치 1건** / 중복 거부 1회 / 배치 ID 일치 / `CONFIRMED` / 잔액 0 |
| 배치 `SUCCESS`, 항목 `UNCLAIMED` | 배치 `SUCCESS`에도 지급 `UNCLAIMED` 유지 | `CONFIRMED` 아님 / 디스패치 `COMPLETED` 아님 |

각 테스트: 3.5~7.7초 종료
시간 지배 요인: 워커 재시도 간격(`2^(시도-1)`초와 지터)

### 수정 전 클라이언트 rollback 결과

- EXP-073 수정 클라이언트를 수정 전(`d0790ca2`)으로 되돌려 동일 테스트 실행
- 응답 유실 시나리오: 1.3초 만에 실패, 지급 `FAILED`, 디스패치 `FAILED/PROVIDER_REJECTED`, PayPal 배치 기존재
- 같은 시점 **지급 가능 금액 10,000원**: 실패 지급의 예약 해제로 판매자 잔액 재개방
- 정상과 `UNCLAIMED` 시나리오: 수정 전에도 통과, 현재 동작 고정 테스트로 결함 미검출

## 이 결과가 증명하는 것과 아닌 것

- 증명: 이 구성(가짜 PayPal, 실제 워커, 실제 PostgreSQL)에서 생성 응답 1회 유실에도 PayPal 배치 1회 생성과 지급 확정
- 증명: 수정 전 동일 상황의 지급 실패 기록과 판매자 잔액 재개방
- 증명: 배치 `SUCCESS`만으로는 미확정
- 증명 미포함:
  - 가짜 PayPal: EXP-073 관측 응답 모양 모방, 실제 PayPal 전 케이스 동일 모양 증거 아님
  - 가짜 `UNCLAIMED` 항목: 수수료 필드 제외, 실제 응답 수수료 유무 미기록
  - 잔액 재개방 후 동일 판매자 재요청 시 PayPal 두 번째 지급 생성(이중 지급)은 `설계상 제외`(잔액 재개방까지만 확인)
  - `UNCLAIMED` 시나리오 잔액 단언: `음수가 아님`뿐으로 약함, 미수령 지급의 잔액 예약 방식 미고정
  - 응답 유실: 첫 생성 호출 1회 한정. 조회 응답 유실 / 워커 프로세스 종료 / 30일 보호 기간 이후 `NEEDS_REVIEW` 격상 / `BLOCKED` / `RETURNED` / `FAILED` 항목은 범위 제외
  - 운영자 승인 API(HTTP, 인증) 미경유, 서비스 직접 호출

## 후속 제안(적용하지 않음)

- 조회 응답 유실과 워커 종료를 같은 가짜에서 주입
- 실패 지급의 잔액 재개방 조건 의도성 확인: 이번 원인은 PayPal 배치 존재 상태의 실패 기록, 수정 완료
- 미전송 확정 실패만의 재개방 여부: 별도 검증 대상

## 근거 보강

- **주장/결정**: 가짜 PayPal, 실제 `PayoutDispatchScheduler`, PostgreSQL 18.6 컨테이너 조합에서 생성 응답 1회 유실에도 PayPal 배치 1건, 지급 `CONFIRMED`, 지급 가능 금액 0; 수정 전 클라이언트(`d0790ca2`) 롤백 시 지급 `FAILED`와 잔액 10,000원 재개방
- **측정 환경/표본**: PostgreSQL 18.6 Testcontainers, Spring 컨텍스트, 워커 폴링 0.2초, 가짜 ECOS 환율 1,332.4원/USD, 가짜 PayPal(EXP-073 Sandbox 관측 모양); 시나리오 3개 각 1회(n=1), 테스트 1건당 3.5~7.7초, 실제 Sandbox 호출 0건
- **가정**: 가짜 PayPal 응답 모양의 실제 PayPal 전 케이스 동일성 가정 부재; `UNCLAIMED` 항목 수수료 필드 미기록, 판매자 / 검증 수취 계정 / 미국 USD 지급 프로필은 시드 고정값
- **공식/재계산**: 실행 시간 지배 요인 = 워커 재시도 간격 `2^(시도-1)`초 + 지터; 금액 검산: 10,000원 ÷ 1,332.4원/USD ≈ 7.51 USD, 수수료 2센트 ÷ 7.51 USD ≈ 0.27%; 요청 1건 구성으로 RPS/TPS 산정 대상 제외(`S0`/`P0`)
- **신뢰도/한계**: 결정적 통합 테스트(measured, 시나리오별 n=1); 응답 유실 주입은 첫 생성 호출 1회 한정, 조회 응답 유실 / 워커 프로세스 종료 / 30일 보호 기간 / `BLOCKED`/`RETURNED`/`FAILED` 항목 / 재요청 이중 지급은 미시험; 운영자 승인 HTTP API 미경유
- **연결**: 시나리오 / 프로필 정의 [capacity-claim-register](../02-decisions/capacity-claim-register.md), 산정 공식과 측정/추정 구분 [capacity-model](../02-decisions/capacity-model.md);

## 검증 상태

- 응답 유실 1회 지급 보장: `측정`(가짜 PayPal, 실제 워커 / PostgreSQL, 시나리오별 n=1)
- 금액 / 수수료: `계산`(10,000원 ÷ 1,332.4 ≈ 7.51 USD, 2센트 ÷ 7.51 ≈ 0.27%)
- 재요청 이중 지급, 조회 응답 유실, 워커 종료: `설계상 제외`(잔액 재개방까지만 확인)
- 실제 PayPal 동작: `가정`(EXP-073 관측 응답 모양 모방)
- 운영자 승인 API / Live 지급: `운영 게이트`(HTTP API 미경유, 실제 자격)
