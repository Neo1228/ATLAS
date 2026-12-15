# EXP-042: 동시성 보호 장치 전수 점검

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `P1/S1`

**추적 이슈:** [#422](https://github.com/Neo1228/ATLAS/issues/422), [#424](https://github.com/Neo1228/ATLAS/issues/424)

**상태:** 실측 완료, 로컬, PostgreSQL 18.6 컨테이너

## 왜 이 실험을 했는가

- 출발 가설: 다중 인스턴스에서 JVM 로컬 락 무효, 보호 붕괴
- 위험: 가설 그대로의 코드 변경은 DB가 이미 막는 보호의 중복 구현
- 측정 대상: **경로별 "DB 만으로 충분한가"**

## 결과 요약

| 경로 | 보호 장치 | 측정 결과 | 판정 |
|---|---|---|---|
| 재고 차감 | `UPDATE … WHERE available >= ?` | 8 client 63,537 tps / 32 client **194,219 tps** | DB 충분 |
| 결제 제출 동시 4건 | 상태 commit 후 early-return | attempt **1개**, create-order **1회** | DB 충분 |
| 동시 전액 환불 4건 | `lockAttempt` + `FOR UPDATE` + 누적 상한 | 환불 합계 **17,200원 = 정확히 1건** | DB 충분 |
| 쿠폰 사용 | `findWithLock` + `reserveIfCapacity` | 코드 확인 | DB 충분 |
| 반품 검수 | `lockOrder` + 상태 검사 | 코드 확인 | DB 충분 |
| 만료 sweep cursor | 소비 지점까지만 전진 | 코드 확인 | starvation 미발생 |

## 측정 1: 재고 핫 로우 (가설 반증)

- 가설: `inventory_pool` 단일 행 동시 요청 집중, row lock 직렬화

| 동시 client | latency avg | tps |
|---:|---:|---:|
| 1 | 0.106 ms | 9,394 |
| 8 | 0.126 ms | 63,537 |
| 32 | 0.165 ms | **194,219** |
| 64 | 0.353 ms | 181,245 |

- **가설 반증**: 단일 행 UPDATE, 이 규모에서 병목 아님
- 조건: 로컬 overlay fs, `synchronous_commit=on`, 운영 SLA 주장 근거 아님
- 판단: 핫 로우를 이유로 샤딩·큐 도입할 근거 부재

## 측정 2: 동시 결제 제출

- 동시 4 요청

```text
attempts=1 calls={POST /v2/checkout/orders=1, POST /v1/oauth2/token=1}
```

- 주의: 최초 측정 오독
- 오독 경로: `takeRequest`로 stub 큐 전체를 비우며 개수 집계, `2` 획득
- 잘못된 판정: create-order 2회
- 실제 구성: create-order 1 + oauth token 1
- 수정 후: 경로별 집계로 `1` 확인

## 측정 3: 동시 전액 환불

- 대상: 같은 결제 17,200원, 서로 다른 idempotency key의 전액 환불 4건 동시 시도

```text
captured_won=17200 refunded_won=17200
```

- **환불 합계: 정확히 1건**
- 직렬화 장치: `lockAttempt` + `refundedAmountForAttempt` 누적 상한
- JVM 락 무효 조건에서도 금전 사고 0

## 해석

- `OwnerLockRegistry`: **정합성 필수 아닌 경쟁 완화 장치**
- 근거: 경로별 DB 조건부 갱신, row lock, 누적 상한의 최종 방어선
- "JVM 락을 `pg_advisory_xact_lock`으로 교체" 작업: **정합성 개선 아님**
- 검토 시점: 경쟁 빈도 측정에서 지연이 문제일 때만
- 이번 실험의 실제 수정 2건: 결제 환율 API 캐시(#421), 구매자 반품 목록 API(#427)
- 두 수정의 공통 성격: 동시성 아닌 **외부 의존과 접근성** 문제

## 용량 가정

- 프로필: `P1` / `S1`; 등록부 [exp-042](../02-decisions/capacity-claim-register.md#5-문서별-등록)
- 프로필 불일치: 단일 JVM / 단일 DB 컨테이너 로컬, overlay fs, `synchronous_commit=on`; `P1` 고정 노드와 `S1` 463 RPS 부하 미해당, 배정은 형식상 값
- 조건: 재고 단일 행 `UPDATE … WHERE available >= ?` 1~64 client, 결제 제출 4요청 동시, 같은 결제 17,200원 전액 환불 4건 동시
- 산정: 처리량 `client ÷ latency`; 8 client `8 ÷ 0.126 ms ≈ 63,537 tps`, 32 client `32 ÷ 0.165 ms ≈ 194,219 tps`, 64 client `64 ÷ 0.353 ms ≈ 181,245 tps` → 32 client 정점
- 산정 2: 환불 합계 `17,200원 = 1건`, 결제 attempt 1개 / create-order 1회 → 중복 0건; 정합성 판정은 DB 조건부 갱신 / row lock / 누적 상한
- 신뢰도: 측정(로컬, 경로별 1회), 운영 SLA 근거 미해당; 빠진 가정: 네트워크 / 커넥션 풀 / 다중 인스턴스, replica 3대 경쟁, 풀 포화 시 락 대기

## 한계

- 모든 측정: 단일 JVM 또는 단일 DB 컨테이너 로컬 환경
- replica 3대 이상 네트워크 지연 경쟁: `설계상 제외`(단일 JVM·단일 DB 컨테이너 로컬 환경)
- "DB 충분": 로컬 조건 관측
- 운영 조건(커넥션 풀 포화)의 락 대기 지연: 상이
- 쿠폰, 반품 검수, sweep cursor: 코드 확인만, 부하 측정 미수행
- 코드 경로의 조건부 갱신과 row lock: 확인

## 교훈

- 가설 수립 시 **기존 보호 장치 확인** 우선
- 이 실험 전 가설 3개(핫 로우, provider 중복, owner 락) 중 실제 결함 **0**
- 측정 부재 시 불필요한 샤딩, fence 컬럼, advisory lock 도입 위험
- provider fence 컬럼과 V51 마이그레이션: 구현 후 rollback, 기록은 #424

## 검증 상태

- 재고 핫 로우, 동시 결제, 전액 환불: `측정`(로컬 단일 JVM / 단일 DB 컨테이너, 경로별 1회)
- 중복 / 정합성 판정: `계산`(DB 조건부 갱신, row lock, 누적 상한)
- replica 3대 이상 경쟁 / 풀 포화 락 대기: `설계상 제외`(로컬 환경 범위 밖)
- 운영 SLA: `가정`(로컬 관측값, 운영 조건 상이)
