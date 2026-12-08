# EXP-023: Coupon redemption cap 동시성 검증

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `32`, S/P `P2/S2`

- 상태: 측정 결과 보존, 현재 JWT API와 provider 동작 미반영
- 관련 작업: [Issue #189](https://github.com/Neo1228/ATLAS/issues/189), [ADR-0025](../02-decisions/adr/ADR-0025-limited-coupon-redemption.md)

[!WARNING]

- run의 k6 script는 authenticated Buyer/Seller 요청 미전송, test adapter 사용
- 최신 API 재실행 전 JWT setup 갱신 선행, PayPal Sandbox 결과와 혼합 금지

## 목적과 범위

- 같은 capped Coupon을 여러 checkout이 동시에 사용해도 `reserved_count + redeemed_count`가 `max_redemptions`를 넘지 않는가?
- PSP pending/unknown 상태에서 reservation 유지와 결과별 정확한 소비·반환 검증?
- 제한 없는 Coupon 대비 counter/ledger 쓰기 비용의 local 관찰 가능성?
- [Meituan: InnoDB lock 범위](https://tech.meituan.com/2014/08/20/innodb-lock.html): indexed predicate로 lock 범위 축소 방향
- [PostgreSQL transaction isolation](https://www.postgresql.org/docs/current/transaction-iso.html): concurrent row update는 기존 row lock 대기 후 READ COMMITTED predicate 재평가
- [Shopify discount code limits](https://help.shopify.com/en/manual/discounts/discounts-faq): total-use와 per-customer cap은 서로 다른 정책, ATLAS는 global cap만 적용

## 환경·데이터·workload

| 항목 | 값 |
|---|---|
| Host | macOS 27.2 arm64, 11 logical CPU, 18 GiB RAM |
| Container/runtime | Colima 0.10.3, Docker Server 29.5.2, JDK 25.0.5 |
| Stack | PostgreSQL 18.6, k6 2.3.0, Prometheus 3.5.0 |
| Monitoring | Grafana 12.1.1, postgres-exporter 0.17.1 |
| Fixture | Seller 1곳, SKU 1개, 1,000 KRW, coupon 100 KRW |
| A/B | 32 VU × 4 iteration/VU, unlimited vs cap 128, 128 attempts |
| Saturation | 32 VU × 4 iteration/VU; `maxRedemptions=100`; 128 attempts expected |

- A/B 모드: unlimited, `maxRedemptions=128`
- 각 run은 별도 Compose project와 고유 Seller/SKU/Coupon 사용
- Payment 완료 응답은 test adapter 제공, PayPal endpoint 미호출
- Unlimited와 cap=128 profile은 각각 128건 checkout/capture 성공
- Capacity saturation은 별도 cap=100 profile에서 측정

## 용량 가정

- 프로필: `P2` / `S2`; 등록부 [exp-023](../02-decisions/capacity-claim-register.md#5-문서별-등록)
- 프로필 불일치: 32 VU × 4 iteration, 128 attempts, 실측 HTTP `193.68~633.90 req/s`; `S2`의 5,000 RPS / 50 TPS와 `P2`의 `PRE_VUS=600` / 2,000/s 미해당, 버스트 1회로 TPS 산정 불가
- 조건: unlimited vs cap 128 A/B, saturation cap 100(128 attempts), fixture 1,000 KRW / coupon 100 KRW, Prometheus scrape 5초
- 산정: `max_redemptions` 준수 `100 winners + 28 × HTTP 409 = 128 attempts`; 처리량은 run 길이 미기록으로 k6 관측 HTTP req/s만
- 산정 2: Checkout p95 median unlimited `137.12 ms` vs cap 128 `258.03 ms`(범위 96–359 / 151–327 중첩), Accepted-session p95 `316.05` vs `552.20 ms`
- 신뢰도: 측정(기능 invariant), p95는 run 편차 커 용량 / SLO 근거 미해당; 빠진 가정: row-wait percentile, peak concurrency(버스트가 scrape 전 완료), CPU / memory quota

## 재현 방법

- Script: [`load-tests/coupon-redemption.js`](../../load-tests/coupon-redemption.js)
- Profile: 32 VU × 4 iterations, unlimited/cap=128, saturation cap=100
- Fixture: price 1,000 KRW, discount 100 KRW
- 현재 Seller/API 요청은 JWT 필요, script 갱신 선행

## 결과

- 단위는 ms
- 각 matched run에서 128건 reservation/capture 완료, conflict와 예상 밖 오류 0건

| Run | Mode | Checkout p95 | Accepted session p95 | Measured HTTP req/s |
|---|---|---:|---:|---:|
| `exp189v2-unlimited-b` | Unlimited | 359.32 | 690.95 | 193.68 |
| `exp189v2-limited-full-a` | Cap 128 | 258.03 | 552.20 | 209.92 |
| `exp189v2-unlimited-c` | Unlimited | 137.12 | 316.05 | 501.77 |
| `exp189v2-limited-full-b` | Cap 128 | 327.00 | 570.30 | 286.32 |
| `exp189v2-limited-full-c` | Cap 128 | 150.85 | 330.65 | 366.86 |
| `exp189v2-unlimited-d` | Unlimited | 96.29 | 212.65 | 633.90 |

- Checkout p95 median: unlimited **137.12 ms**, cap=128 **258.03 ms**
- 범위 중첩(96–359 ms vs 151–327 ms)으로 안정적 차이 단정 금지
- Accepted-session p95 median: unlimited **316.05 ms**, cap=128 **552.20 ms**, run 간 편차 큼
- RPS 편차 큼, run만으로 성능 저하나 SLO 확정 금지
- 별도 infrastructure tuning 근거로 사용 금지

### 한도 포화와 database state

- `exp189v2-cap100-a`: 128 attempts → 100 winners/captures
- 28 expected HTTP 409 conflicts, 0 unexpected errors
- PostgreSQL run: `max_redemptions=100`, `reserved_count=0`, `redeemed_count=100`
- Ledger `RESERVED=0`, `REDEEMED=100`, `RELEASED=0`
- Cap=128 ledgers: 128 `REDEEMED` each
- Unlimited coupon은 `max_redemptions=NULL`, counter `0`, ledger row 0건
- JUnit Testcontainers: 32-way cap=10 race, transaction rollback ledger-insert failure 검증
- 추가: pending/unknown hold, capture finalization 검증
- 추가: void confirmation, cancellation, expiry 검증
- 추가: refund non-replenishment, multi-Seller atomic rollback

## 해석과 한계

### 관측 지표

- Prometheus scrape interval **5초**, 128-attempt burst 대부분 다음 scrape 전 완료
- Metric은 peak concurrency 미표시
- `pg_locks_count`는 lock object 수, wait duration 아님
- Row-wait percentile: `설계상 제외`(관측 지표는 `pg_locks_count`, wait duration 아님)
- Tempo/Alloy는 한 application→PostgreSQL path라 미사용
- Toxiproxy는 failure hypothesis가 DB contention이라 미사용
- 다른 local container 동시 실행 중, CPU/memory quota 부재
- 결과는 해당 환경의 관측값
- Raw k6 JSON과 generated metric file 미커밋, Markdown summary가 보존 evidence

### 결론

- Concurrent checkout/payment에서 `reserved_count + redeemed_count <= max_redemptions` 유지
- Cap 100 run은 100 capture와 28 expected 409 기록, counter와 ledger 일치
- PostgreSQL update와 transactional ledger가 test scenario 대응
- 다른 lock/cache 구조와 비교 근거 부재
- Throughput conclusion에는 host와 row-wait metrics 전제
- 기능 invariant와는 별도 검증 항목

## 검증 상태

- Cap 100 동시성: `측정`(128-attempt burst, 100 capture + 28 expected 409)
- Counter / ledger 일치: `측정`(transactional ledger)
- Row-wait percentile / peak concurrency: `설계상 제외`(5초 scrape, `pg_locks_count`는 object 수)
- 처리량 일반화: `가정`(단일 호스트, 다른 lock/cache 구조 비교 부재)
