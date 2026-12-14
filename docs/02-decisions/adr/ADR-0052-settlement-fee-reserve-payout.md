# ADR-0052: 정산 원장 4계정 구조와 지급 상태 기계

- 상태: Accepted — 구현 추적: [#432](https://github.com/Neo1228/ATLAS/issues/432)
- 날짜: 2026-11-20
- 관련 결정: [ADR-0011](ADR-0011-gross-capture-settlement-ledger.md), [ADR-0013](ADR-0013-pre-shipment-refund-recording.md), [ADR-0016](ADR-0016-buyer-wide-cart-multi-seller-checkout.md)

## 맥락

- 정산 원장 기록 범위: capture, refund만. `settlement_entry` 계정은 `PSP_CLEARING`, `SELLER_PAYABLE` 2개
- ADR-0011 미구현 명시 항목: 수수료/보류금/순지급액/지급 일정/실행/실제 송금
- 판매자 확인 가능 정보: "얼마가 팔렸다(gross)"뿐. **"수수료를 떼면 얼마를 언제 받는가"** 답변 부재

## 결정

### 1. 4계정 복식부기

| 계정 | 의미 | 차변 | 대변 |
|---|---|---|---|
| `PSP_CLEARING` | PSP 에서 받을 돈 | refund | capture |
| `SELLER_PAYABLE` | 판매자에게 줄 돈 | refund 잔여분, 지급 확정 | capture 잔여분 |
| `PLATFORM_FEE` | 플랫폼 수수료 수익 | — | capture 시 수수료 |
| `SELLER_RESERVE` | 보류금 | refund 우선 차감 | capture 시 보류 |

capture 분개:

```text
PSP_CLEARING   차변 gross
SELLER_PAYABLE 대변 (gross - fee - reserve)
PLATFORM_FEE   대변 fee
SELLER_RESERVE 대변 reserve
```

차변 합 = 대변 합 = gross. 금액 0 계정은 entry 미생성 → 요율 0이면 기존 2계정 구조와 동일(`SettlementZeroRateIntegrationTest` 고정)

### 2. 정책은 capture 시점에 스냅샷

- 수수료율, 보류율 주입: `atlas.settlement.fee-rate-bps` / `reserve-rate-bps`
- 적용 결과와 **적용 요율**을 `settlement_journal`에 기록
- 정책 변경 시에도 과거 분개 재계산 없음 — 환율 스냅샷(ADR-0030)과 같은 원칙
- 버림(floor) 채택: 반올림 시 판매자 몫 > gross 또는 플랫폼의 원 단위 미만 임의 취득 여지

### 3. refund 는 보류에서 먼저 차감

- 보류금: 환불, 분쟁 대비 재원
- refund 발생 시 `SELLER_RESERVE` 우선 차감, 부족분만 `SELLER_PAYABLE` 차감
- 보류 충분 시 지급 가능 잔액 불변

### 4. 지급은 별도 상태 기계

```text
REQUESTED → APPROVED → DISPATCHING → SENT → CONFIRMED
  ↘ CANCELLED (dispatch 전 취소/refund 우선)
  ↘ FAILED (외부 전송 전 확정 미지급)
DISPATCHING → UNKNOWN (응답 유실, 예약 유지·같은 ID 재시도)
UNKNOWN → DISPATCHING
SENT → UNCLAIMED → CONFIRMED
NEEDS_REVIEW → DISPATCHING (operator requeue만)
DISPATCHING/SENT/UNKNOWN/UNCLAIMED → NEEDS_REVIEW
DISPATCHING/SENT/UNKNOWN/UNCLAIMED/NEEDS_REVIEW → FAILED (provider 또는 감사된 수동 미송금 근거)
```

- 현재 enum: `SettlementPayoutState`의 `REQUESTED`, `APPROVED`, `DISPATCHING`, `SENT`, `UNKNOWN`, `UNCLAIMED`, `NEEDS_REVIEW`, `CANCELLED`, `CONFIRMED`, `FAILED`
- 전이, 예약 유지, provider 대조 세부는 [ADR-0057](ADR-0057-financial-operation-outbox-and-payout-reconciliation.md)이 확장; 보류 지급의 재시도 소모 규칙은 [ADR-0118](ADR-0118-payout-hold-does-not-consume-dispatch-attempts.md) 담당

- `settlement_payout` 상태 소유, `(seller_id, period_start, period_end)` unique로 같은 기간 중복 지급 차단
- 전이는 **조건부 UPDATE**만(`WHERE state = expected`). 두 replica 동시 확정 시에도 1건만 성공
- 지급 확정 시 `SELLER_PAYABLE` 차변 / `PSP_CLEARING` 대변 분개를 **같은 transaction**에 기록. 원장 밖 상태만으로는 statement 잔액 영구 미감소
- 지급 금액은 호출자 지정 대상 아님. **원장 잔액이 결정**(보류 제외)

### 5. 미확정 지급 잔액 예약

- 지급 journal 기록 시점: 확정 시점만
- 확정 전 지급의 잔액 예약 부재 시 서로 다른 기간 요청이 같은 잔액을 각각 예약, 총 지급액 > 잔액
- `payable = 원장 SELLER_PAYABLE 잔액 − (REQUESTED/APPROVED/SENT 합계)`
- 같은 seller 지급 요청은 `pg_advisory_xact_lock` 직렬화, 잔액 확인과 예약 사이 경쟁 차단
- 같은 (seller, 기간) 또는 같은 idempotency key 재요청은 **잔액 검사 선행**으로 기존 지급 반환. 아니면 첫 요청 예약 잔액 때문에 재요청이 "잔액 없음"으로 실패

## 검증 (실제 PostgreSQL, mock 없음)

`SettlementFeeReservePayoutIntegrationTest`: 실제 분개 기록, 합계 직접 계산

| 시나리오 | 검증 내용 |
|---|---|
| capture 분해 | fee/reserve/seller 몫, 차변 합 = 대변 합, journal 요율 스냅샷 |
| checkout 다중 seller | seller 별 자기 몫, journal 전체 복식부기 |
| refund 순서 | 보류 우선 차감, 잔여는 payable |
| 지급 요청 | 금액은 원장이 결정, 같은 기간 중복 요청은 기존 지급 반환 |
| 지급 확정 | 분개 생성, payable 0, 멱등 |
| 동시 확정 | journal 1건만 생성 |
| 잔액 예약 | 다른 기간 요청의 같은 잔액 이중 예약 불가, 동시 요청도 1건 |
| 0% 요율 | 기존 두 계정 구조 유지(회귀) |

`SettlementPolicyTest`: 반올림 경계·정책 검증 고정

## 검증 상태

- `측정`: `SettlementFeeReservePayoutIntegrationTest` 실제 PostgreSQL, 8개 시나리오
- `측정`: `SettlementPolicyTest` 반올림 경계 고정
- `계산`: 차변 합 = 대변 합, payable 0, 잔액 이중 예약 0건
- `설계상 제외`: 운영 데이터 규모 성능, Live/production 송금
- `운영 게이트`: Live/production 송금은 별도 출시 gate

## 대안과 trade-off

| 대안 | 채택하지 않은 이유 |
|---|---|
| 지급을 원장 밖 상태로만 관리 | statement 잔액 미감소, "지급했는데 아직 줘야 할 돈" 잔존 |
| 수수료를 별도 테이블로 | 복식부기 항등식 파괴, 잔액 계산 두 곳 분리 |
| 지급 금액을 호출자가 지정 | 잔액 초과 지급 요청 차단 불가 |
| 지급 전 잔액을 materialized view 로 | 환불, 수수료 변경 시 재계산 시점 불일치. 항상 entry 계산이 정확 |
| 외부 송금 API 연동 | 송금 주체와 정산 주기 결정 전. 이 ADR 책임 범위는 원장과 상태까지 |

## 한계

- **실제 송금은 이 결정 당시 미구현.** 당시 원장은 provider 송금 결과를 가장하지 않았고 상태 기계만 정의
  - 후속 Sandbox-only provider execution과 reconciliation 계약: [ADR-0057](ADR-0057-financial-operation-outbox-and-payout-reconciliation.md)
  - Live/production 송금: 별도 출시 gate
- 수수료율, 보류율 기본값 0(기존 동작 보존). 실제 값 확정에는 정산 정책 결정 선행
- 지급 주기(월/주) 자동화 0건. 기간은 호출자 지정
- 과거 checkout journal seller 귀속: `V1__baseline.sql`의 `settlement_seller_allocation`으로 보완(구 V52 migration은 baseline에 squash). 운영 데이터 규모 성능은 `설계상 제외`
