# ADR-0025: 한정 coupon 발급 수량과 상환 수명주기

- 상태: ✓ 구현
- 날짜: 2026-11-09
- 관련 작업: [Issue #189](https://github.com/Neo1228/ATLAS/issues/189)
- 선행 결정: [ADR-0024](ADR-0024-seller-coupon-allocation.md)
- 검증: full Gradle check 통과
  - 42 suites, 218 tests, 0 failures/errors/skips
  - `bootJar` 성공
- 검증 근거: [EXP-023](../../03-experiments/EXP-023-coupon-redemption-capacity.md) — local k6, Prometheus/Grafana/Postgres exporter, measured limitations

## 배경

- ADR-0024의 Seller coupon은 제한 없이 재사용
- 총 사용 횟수 제한에는 단순 카운터 부족
- 동시 checkout과 PSP unknown/pending, 취소, 만료, reconciliation의 위험
  - 같은 redemption 중복 차감
  - 조기 반환
- 상태와 transaction 경계 정의 필수

## 결정

- `maxRedemptions`: 선택 값, `null`은 ADR-0024 unlimited 동작 유지, 양수는 Coupon 전체 global cap
- Seller-scoped GET: configured cap과 current reserved/redeemed/remaining counts 보고
- Unlimited V1 coupon: usage count null, redemption ledger row 미생성
- Per-customer cap 제외: 현재 `buyerRef`는 인증 customer identity 미해당
- Capped Coupon: SellerOrder 생성 transaction 내 PostgreSQL 조건부 `UPDATE`로 1건 예약
- 조건: `reserved_count + redeemed_count < max_redemptions`
- counter update와 redemption row 저장: 같은 transaction
- 여러 SellerOrder coupon 예약: checkout과 atomic, 하나라도 한도 초과 시 전체 checkout rollback

### Redemption state

```mermaid
  stateDiagram-v2
      [*] --> RESERVED: checkout cap 확보
      RESERVED --> REDEEMED: payment capture 확인
      RESERVED --> RELEASED: 결제 불가 확정
      RESERVED --> RESERVED: pending / unknown / void pending
      REDEEMED --> REDEEMED: refund는 cap 복원 안 함
      RELEASED --> [*]
```

- `CAPTURED`에서만 `reserved_count--`, `redeemed_count++`
- 명확한 pre-payment cancel/expiry 또는 최종 decline/void에서만 reservation 반환
- `PAYMENT_PENDING`, `UNKNOWN`, `VOID_PENDING`: capacity 유지, in-flight PSP 결제 과발급 방지
- Deactivate: 신규 reservation만 차단, 기존 예약 주문은 capture/reconciliation 가능 상태
- Idempotent reserve/redeem/release, 같은 order replay는 counter 재변경 0건
- Refund: redemption 미반환, cap은 성공 capture 횟수 정의
- Redis, distributed lock, broker, shard counter 미도입
- 새 dependency 미도입
- Primary-key row lock/conditional update 우선
- Hot-row 한계: local k6 및 PostgreSQL 지표 측정 후 판단

## 근거와 대안

| 안 | 이점 | 위험/비용 | 결정 |
|---|---|---|---|
| Capture 때만 cap 차감 | 예약 상태 부재 | 결제 전에 capacity를 초과 예약해 capture 시점에 처리 불가 주문 발생 | 기각 |
| Checkout에서 즉시 최종 차감 | 구현 단순 | 결제 실패, 취소, unknown 복구가 cap을 과소/과다 계산 | 기각 |
| Checkout reservation + capture finalization | 초과 발급 차단, 결제 실패, reconciliation을 상태로 표현 | PSP 미확정 동안 capacity가 일시 점유되고 counter/ledger 필요 | 채택 |
| Per-customer limit | 개인별 반복 사용 제어 | 현재 buyer 식별자는 인증 identity 미해당 | 보류 |
| Redis/distributed lock | 여러 DB shard/worker에 확장 가능 | 현재 단일 local PostgreSQL 범위에 불필요한 consistency plane 추가 | 기각 |

## 판단 근거

- [Meituan: InnoDB locks and transaction isolation](https://tech.meituan.com/2014/08/20/innodb-lock.html): indexed 조건과 lock footprint 관계
  - PostgreSQL 구현은 Coupon primary key에만 조건부 update 적용
- [PostgreSQL transaction isolation](https://www.postgresql.org/docs/current/transaction-iso.html): concurrent update row-lock 대기와 READ COMMITTED predicate 재평가
  - Counter: read-then-write 아닌 단일 conditional update 보호
- [Shopify discount-code FAQ](https://help.shopify.com/en/manual/discounts/discounts-faq): total-use와 customer-use 제한 구분
  - V2: 현재 도메인에 맞는 global cap만 적용
- [Meituan promotion capacity evaluation](https://tech.meituan.com/2016/09/28/stress-test-before-promotion.html): controlled baseline과 load evidence 필요성
  - 해당 수치는 ATLAS 운영 capacity로 미사용
- Limited code: counter row 1개 직렬화, 인기 code의 hot row 가능성
- k6, Prometheus/Grafana, Postgres exporter로 unlimited/capped 경로 비교
- Threshold: 측정 전 미설정
- No Tempo/Alloy/Toxiproxy: trace pipeline, network fault proxy 미도입
- 근거: 단일 application→PostgreSQL lock-contention 가설
- 해당 가설에 trace pipeline과 fault proxy 불필요

## 검증

- Concurrent checkout: cap 초과 reservation 미허용, counter와 ledger row 수 일치
- Multi-seller checkout에서 coupon 1건 거절 시 전체 rollback
  - 주문, cart clear, inventory
  - 다른 coupon counter
- Counter transition 검증 범위
  - Capture, definitive decline/void, cancel
  - expiry, pending/unknown, reconciliation
- PSP outcome unknown 시 예약 유지, capture 후 refund는 redeemed count 유지
- Same idempotency key, duplicate capture/reconcile, repeated release의 중복 변경 0건
- Local Testcontainers PostgreSQL concurrency/failure tests
- full Gradle check, short matched k6 baseline/candidate, application bootJar
- 실험 문서 기록
  - exact workload, hardware, environment
  - counters, latency/error summaries
- JSON traces/artifacts는 commit 배제
