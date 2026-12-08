# EXP-022: 정산 애플리케이션 쓰기 비용 A/B

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `1`, S/P `P5/S4`

> **원자료 보관 정책:** 이 문서의 표가 측정 결과의 정본. k6 summary와 EXPLAIN JSON 원자료는 재현 시 로컬 재생성, 저장소 미커밋(용량과 노이즈 때문)

**상태:** 역사적 측정 완료, production index 미채택, 현재 PayPal flow와 비교 불가

## 목적과 범위

- `settlement_journal(recorded_at, journal_id)` 후보 index가 기존 checkout capture 쓰기 경로의 latency, WAL, 저장 공간에 미치는 영향 비교
- 실행: baseline/candidate 각 3회, 회차별 100건, 1 VU
- 회차 중앙값의 중앙값: 양 arm 모두 **27 ms**
- Candidate WAL 추가량: 100건당 **8,056–8,344 bytes**
- Paired median **8,312 bytes**
- Candidate index: 측정 전 **8,192 bytes**, 100 journal 이후 **16,384 bytes**
- **결론:** write-path latency 개선 확인 부재
- WAL과 저장 공간 증가 확인, production index 채택 근거 부족

## 검증된 경로와 범위

- Existing API: seller/product/SKU 생성에서 Cart 등록, checkout, checkout payment 순
- `CAPTURED` 응답 검증, [기존 k6 setup/checkout 패턴](../../load-tests/buyer-checkout.js), [Settlement ledger integration test](../../atlas-application/src/test/java/com/atlas/settlement/SettlementLedgerIntegrationTest.java)
- 합성 fixture: 판매자 1곳, SKU 1개, 단가 100 KRW, 재고 100
- 회차별 고유 buyer와 checkout `Idempotency-Key` 사용
- Setup은 별도 k6 `PHASE=seed`
- SQL `prepare` snapshot 이후 `PHASE=measure`로 100회 직렬 checkout/capture 수행, 마지막에 SQL `snapshot`
- `설계상 제외`: Refund HTTP는 end-to-end request/response 계약 검증 범위 밖, capture 경로 근거로 대체
- 새 route와 direct SQL business write 부재

```mermaid
flowchart LR
A[Run-owned PostgreSQL DB와 app] --> B[기존 API로 Seller/SKU seed]
B --> C[SQL prepare · 초기 WAL/크기 snapshot]
C --> D[1 VU × checkout capture 100회]
D --> E[SQL snapshot · journal 무결성]
E --> F[baseline/candidate paired 비교]
```

## 환경·데이터·workload

- Host: macOS 27.2 arm64, Docker Engine 29.5.2, Linux Ubuntu 24.04.4
- Resource: 4 CPU
- Memory: 10,405,494,784 bytes
- PostgreSQL 18.6 `sha256:3a4264520e121176619f54ff867d12774bc81e95e7b84db58d63bccdb6144b81`
- k6 2.3.0 `sha256:2dd4756ec6e14e62778916e1eb850108e4b499304c02df56760fa0bdb0fba0b8`
- Java Temurin 25.0.5 runtime image `sha256:ecdc0adb37bde1a281c4d245a3cd535004b1fc8322d560f5b09463b248c81df0`
- Application JAR SHA-256: `19452d7965390f339cd206b29b8463e5c689d9a6ae895f3efc3f869ebad04dd4`
- PostgreSQL buffer/cache: `shared_buffers=128MB`, `work_mem=4MB`, `effective_cache_size=4GB`
- PostgreSQL planner: `random_page_cost=4`, `max_connections=100`
- Durability: `synchronous_commit=on`, `fsync=on`, `full_page_writes=on`
- Run별 DB/container/network 신규 생성, Docker internal network, host port 미공개
- Named volume 미사용, 기본 `atlas` DB 미사용
- SQL은 `expected_arm`, `expected_phase`, 정확한 `expected_database` 요구
- `prepare`는 빈 ledger 확인, candidate에만 index 생성
- `snapshot`은 arm/index 상태 일치 확인
- Candidate DB는 1회 100 capture 이후 `journal=100`, `entry=200`
- Journal별 entry 수 2건, 차변/대변 불균형 0건

## 결과

| Arm | 회차 | Capture latency median [min–max] ms | p95 ms* | WAL bytes | DB bytes Δ | Journal bytes Δ | Candidate index bytes 후 |
|---|---:|---:|---:|---:|---:|---:|---:|
| Baseline | 1 | 26 [20–244] | 43.6 | 1,109,224 | 884,736 | 73,728 | — |
| Candidate | 1 | 27 [21–293] | 60.5 | 1,117,568 | 892,928 | 81,920 | 16,384 |
| Baseline | 2 | 27 [19–219] | 50.1 | 1,109,256 | 884,736 | 73,728 | — |
| Candidate | 2 | 27 [19–251] | 46.1 | 1,117,312 | 892,928 | 81,920 | 16,384 |
| Baseline | 3 | 27 [20–233] | 53.1 | 1,109,080 | 884,736 | 73,728 | — |
| Candidate | 3 | 26 [20–199] | 47.0 | 1,117,392 | 892,928 | 81,920 | 16,384 |

- Paired WAL Δ per 100 capture: **+8,344 / +8,056 / +8,312 bytes**
- Paired latency median Δ: **+1 / 0 / −1 ms**, no consistent improvement
- Candidate index: prepare 후 8,192 bytes, measured writes 후 16,384 bytes
- K6: 회차별 100 operations, 300 HTTP requests, 500/500 checks 통과
- K6 failed rate 0
- SQL integrity: 회차별 100 journal, 200 entry, wrong entry-count 0, unbalanced journal 0

\* 100회 표본의 기술 통계, p95는 SLO/capacity 기준 아님

- WAL byte delta는 SQL prepare snapshot 뒤부터 capture 후 snapshot까지 측정
- Commit/transaction duration은 직접적 대칭 DB 측정법 부재로 `설계상 제외`

## 제외한 사전 실행

- 초기 baseline 사전 실행에서 capture 100회 완료
- k6 metric SQL after-snapshot 확보 실패
- 실험 전용 DB/container/network 정리, A/B 결과에서 제외
- `제외 기록`

## 해석과 한계

- EXP-020의 좁은 조회 개선과 별개로 이번 실험은 정산 path 비용만 평가
- 측정 표본: Seller 1곳, SKU 1개, 1 VU, 합성 checkout 100회
- 결과로 동시 처리량과 TPS/RPS, SLO, capacity 추정 금지
- App latency는 Cart/Order/Inventory/payment 전체 경로, Settlement 전용 시간 아님
- Seed setup은 WAL 기준선 전에 실행
- SQL snapshot은 누적 LSN과 크기, peak/rate 아님
- 실험에서 migration, index, configuration, runtime 설정 변경 부재
- Prometheus, Grafana 사용
- Tempo, Alloy, Toxiproxy 미사용
- 근거: 동시 부하, network fault, distributed trace 가설 부재, 직렬 비교
- K6 latency와 PostgreSQL WAL/크기/ledger snapshot만 사용

## 용량 가정

- 프로필: `P5` / `S4`; 등록부 [exp-022](../02-decisions/capacity-claim-register.md#5-문서별-등록)
- 프로필 불일치: 본문은 1 VU × 100 capture, 4 CPU 단일 호스트, 데이터 100 journal / 200 entry; `S4`의 392k/9.7M 데이터 규모와 `P5`의 4 vCPU/6GiB에 미해당, 실제 조건은 `P0`/`S0`
- 산정: RPS / TPS 미해당(직렬 100회); 쓰기 비용 `WAL Δ ÷ 100 capture` = paired median `8,312 bytes/capture`, 후보 index `8,192 → 16,384 bytes`
- 산정 2: latency paired median Δ `+1 / 0 / −1 ms` → write-path 개선 `측정` 결과 0건; 3회 중앙값 27 ms 양 arm 동일
- 신뢰도: 측정(3회 × 100건, 1 VU, 합성); p95는 100회 표본 기술 통계이고 SLO 기준 미해당
- 빠진 가정: 동시 부하 / 커넥션 풀 / TPS / commit duration은 `추가 검증`(직렬 1 VU 범위 밖), 후보 index는 production 미채택으로 `운영 게이트`

## 재현 방법

[!NOTE]

- 결과는 이전 checkout/capture 경로의 기록
- PayPal provider `PENDING`은 API `AUTHORIZATION_PENDING` 매핑, checkout은 `PAYMENT_PENDING` 반환
- Capture는 Buyer approval 이후, 기존 100-capture workload와 현재 Sandbox smoke는 직접 비교 불가

현재 order-submission smoke:

- [buyer-checkout.js](../../load-tests/buyer-checkout.js), [gate4.js](../../load-tests/gate4.js)은 `AUTHORIZATION_PENDING`, `PAYMENT_PENDING`, approval URL 확인
- Buyer approval, capture, settlement write 미수행, 최신 K6 근거는 [EXP-027](EXP-027-k6-current-auth-and-paypal-order-smoke.md)

- 아래 원자료는 과거 결과 보존용, 현재 PayPal 흐름의 재현 가능한 baseline 아님

## 재현 산출물

- 과거 K6 harness retired, 현재 smoke는 기존 100-capture workload 미재현
- `요약 JSON`
- Per-run SQL/K6 원자료: 요약 JSON의 `rawResultFile`, `rawK6SummaryFile` 경로
- 스키마/entry-side 근거: [V10 settlement ledger migration](https://github.com/Neo1228/ATLAS/blob/8bfc366bb23647993518591b06c3b9c8f6034adf/ATLAS-application/src/main/resources/db/migration/V10__gross_capture_settlement_ledger.sql) (#529 기준 스키마 통합 전 커밋)
- [EXP-020 정산 read/index 기준 실험](EXP-020-settlement-index-selectivity-cost.md)

## 참고 자료

- [GitLab — Database layout and patterns](https://docs.gitlab.com/development/database/layout_and_access_patterns/): hot-row 경합, transaction 대기, index write/WAL 비용 질적 참고
- 수치 목표의 ATLAS 기준치 일반화 금지
- [Datadog Debugging PostgreSQL performance](https://www.datadoghq.com/blog/engineering/debugging-postgres-performance/): no-op `ON CONFLICT DO UPDATE`의 row lock/WAL 관측 사례
- ATLAS와 동일 쿼리·workload 간주 금지

## 검증 상태

- WAL, ledger, 지연: `측정`(3회 × 100 capture, 1 VU, 합성 fixture)
- 동시 부하, 커넥션 풀, TPS: `추가 검증`(직렬 1 VU 범위 밖 별도 하네스)
- Commit/transaction duration, Refund HTTP 계약: `설계상 제외`(대칭 DB 측정법 / 계약 검증 부재)
- 후보 index production 채택: `운영 게이트`(배포 승인, 실데이터 규모)
- 처리량 / SLO 일반화: `가정`(100회 표본, p95는 SLO 기준 아님)
