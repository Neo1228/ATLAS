# EXP-024: PostgreSQL 경합 관측

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 상태: 4회 반복 관측 완료, 성능 튜닝 근거 불충분
- 관련 작업: [Issue #246](https://github.com/Neo1228/ATLAS/issues/246), [ADR-0005](../02-decisions/adr/ADR-0005-seller-sku-inventory-global-admission.md), [ADR-0025](../02-decisions/adr/ADR-0025-limited-coupon-redemption.md), [ADR-0031](../02-decisions/adr/ADR-0031-bounded-application-scheduler.md)

## 질문과 범위

- 확인 대상: admission expiry, inventory batch, coupon reservation의 row contention
- 확인 대상: 의도한 row contention의 실제 blocker/waiter 관계 출현 여부
- 범위 제외: throughput, API latency, 용량 한계 산정, 운영 설정 변경
- Admission: 서로 다른 Seller-SKU counter를 처리하는 expiry sweep
- Inventory: 2개 pool을 선택하는 `reserveAll` batch
- Coupon: cap이 설정된 `seller_coupon` row 예약
- 테스트 전용 blocker와 [`PostgresLockWaitProbe`](../../atlas-application/src/test/java/com/atlas/PostgresLockWaitProbe.java) 사용

## 환경과 실행

| 항목 | 값 |
|---|---|
| Host | macOS 27.2 arm64, 11 logical CPU, 18 GiB RAM |
| Container | Colima, Docker Engine 29.5.2, 4 CPU, 9.69 GiB RAM |
| Runtime / DB | JDK 25.0.5, PostgreSQL 18.6 Testcontainers |
| Observer | `pg_stat_activity` + `pg_blocking_pids`; 100 ms poll interval |
| Repeats | 각 시나리오 4회 관측; 동일한 local test profile |

재현 명령:

```sh
./gradlew --no-daemon --rerun-tasks :atlas-application:test \
  --tests com.atlas.admission.AdmissionExpiryTransactionIntegrationTest \
  --tests com.atlas.SellerCouponRedemptionIntegrationTest \
  --tests com.atlas.inventory.InventoryLockWaitIntegrationTest
```

## 관측 결과

- `query elapsed`: observer의 waiter 첫 발견 시점 `clock_timestamp() - query_start`
- 포함 구간: statement 시작부터 lock 대기 전까지
- 해석 주의: 정확한 lock-held duration이나 endpoint latency 미해당

| 경로 | 관측값 (ms, 4회) | 대기 이벤트 | 상태 불변조건 |
|---|---:|---|---|
| Admission expiry counter | 23.719, 25.443, 25.712, 22.396 | `transactionid` 4/4 | 첫 key commit, 다음 key 대기; blocker 해제 후 due ticket 2건 정확히 만료 |
| Inventory selector | 93.747, 100.952, 96.688, 103.212 | `transactionid` 4/4 | 대기 중 partial reservation 0건; 해제 후 2건 예약, pool capacity 보존 |
| Coupon reservation | 47.229, 23.007, 56.788, 82.041 | `transactionid` 4/4 | blocker 전 checkout 완료 0건; 해제 후 reserved·ledger 일치, cap 보존 |

- 각 경로 sample 수: 4
- 기술 범위: 관측값 범위 한정, percentile, 평균, 성능 순위 추론 배제
- 세 경로 공통: 지정 blocker와 waiter PID 관계 확인, blocker 해제 후 invariant 통과
- `transactionid`: PostgreSQL에서 관측된 wait event
- 이 결과만으로 lock 경합의 실제 서비스 병목 결론: 불가
- 전체 검증: `./gradlew --no-daemon clean check :atlas-application:bootJar` 성공, 57 test suites, 273 tests, failure/error/skip 0

## 해석과 다음 판단

- 현재 증거: 테스트의 row contention·transaction 결과 관측 가능성
- 이 증거의 한계: sampled query age 4회로 p95, RPS/TPS, connection-pool 한계 정당화 불가
- 범위 밖 판단: index 변경, 인프라 도입 정당화 불가
- 다음 성능 비교: 최신 JWT/API 계약 반영 [Issue #248](https://github.com/Neo1228/ATLAS/issues/248)의 k6 workload 준비 후 별도 통제 환경 비교
- `pg_blocking_pids` 용도: blocker backend 확인, 참고 [PostgreSQL — System Information Functions](https://www.postgresql.org/docs/current/functions-info.html)
- 이전 inventory lock-wait 시나리오: [EXP-021](EXP-021-inventory-lock-wait.md)

## 보안과 소유권 후속

- HMAC signature 비교: timing-sensitive 비교 회피를 위해 `MessageDigest.isEqual` 사용
- 구매 대상의 `/api/sellers/{sellerId}` 누락: fail closed
- 암묵적 seller 추론·수용: 금지

## 검증 상태

- 측정: 3 경로 각 4회 관측, `transactionid` 4/4, observer 100 ms poll
- 계산: query elapsed 범위 Admission 22.4~25.7 ms, Inventory 93.7~103.2 ms, Coupon 23.0~82.0 ms
- 가정: 동일 local test profile, blocker 해제 후 불변식 대조
- 설계상 제외: throughput, API latency, 용량 한계, p95, 평균, 성능 순위
- 추가 검증: [#248](https://github.com/Neo1228/ATLAS/issues/248) k6 workload, EXP-021
