# EXP-057: Checkout recovery index 검증

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**상태:** 측정 완료 — final clean-check 포함 PostgreSQL 합성 데이터 1회 실행. 운영 SLO 아님

**날짜:** 2026-11-22 (측정일은 아래 환경 표와 같다.)

**관련:** [ADR-0062](../02-decisions/adr/ADR-0062-order-recovery-backlog-observability.md), [EXP-056](EXP-056-order-inventory-recovery-capacity.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 100,000 checkouts; 50,000 cancel-pending |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Query plans only; no load parameters |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 검증 상태

- V73 read path: `측정`(합성 100,000행, 4.174→0.049 ms, 78.0–85.2배, 5-sample median)
- V74 age index: `측정`(취소 backlog 50,000행, 20.163→19.114 ms, 5.2–12.5%)
- 실행 조건: `측정`(같은 호스트 단독 test / 전체 clean check 각 1회, PostgreSQL 18.6 Testcontainers)
- storage / write amplification: `설계상 제외`(access path 확인 범위, 측정 대상 아님)
- 장시간 write, production latency, SLO: `설계상 제외`(로컬 2회 관측, 운영 분포 예측 아님)

## 목적과 방법

주문 재고 finalizer는 `RESERVATION_PENDING` checkout을 `created_at` 순으로 bounded 조회. 이력 누적 시에도 전체 scan, sort 비의존을 위한 V73 state/created index 검증

또한 취소 재시도마다 바뀌는 `updated_at` 대신 최초 `CANCEL_PENDING` 진입 시각 저장 기반 backlog age 관측용 V74 변경과 partial age index 검증

측정 사용 `BuyerCheckoutRecoveryIndexMigrationIntegrationTest`는 일회성 탐색 test로 저장소 미보존. 이 test의 역할은 PostgreSQL 18.6 Testcontainers에서 100,000 checkout 생성

분포: `RESERVATION_PENDING` 100건과 `CANCEL_PENDING` 50,000건, `PAID` 49,900건
각 취소 checkout에 remote `purchase_order` 연결. `ANALYZE` 뒤 finalizer 예약 query와 취소 age query에 `EXPLAIN (ANALYZE, BUFFERS)` 실행

예약 query는 V73 index 적용 전후 비교. 취소 age query는 V74 timestamp migration 뒤 age index 제거 상태와 적용 상태 비교
경과 시간은 성능 gate 미사용, plan의 access path와 함께 관찰

| 항목 | 환경 |
|---|---|
| 측정일 | 2026-11-22 |
| 호스트 | macOS 27.2, Apple Silicon arm64, 11 논리 CPU, 18 GiB |
| JVM | OpenJDK 25.0.5.1 (2026-11-17) |
| Docker | client 29.10.0 / server 29.5.2 |
| PostgreSQL 자원 제한 | Testcontainer 별도 CPU, memory limit 미설정 |

### 지표 정의와 반복

- 시간 값(ms)은 PostgreSQL `EXPLAIN (ANALYZE, BUFFERS, COSTS OFF)`가 보고한 `Execution Time`(planning time 제외). 클라이언트 왕복과 application 지연은 미포함
- 각 access path는 warm-up 1회 뒤 같은 `EXPLAIN` 5회 실행과 median 기록(실행당 n = 5)
- 이 측정을 같은 호스트에서 두 번 실행(실행 n = 2)
- "단독"은 harness test만 실행한 값, "전체 check"는 전체 `clean check` 안에서 실행한 값
- 두 실행은 같은 분포로 데이터를 각각 새로 생성
- "배"는 변경 전 ÷ 적용 후 값(4.174 ÷ 0.049 = 85.2, 4.367 ÷ 0.056 = 78.0)
- "% 낮은 median"은 (변경 전 − 적용 후) ÷ 변경 전
- 계산: (20.163 − 19.114) ÷ 20.163 = 5.2%, (20.941 − 18.315) ÷ 20.941 = 12.5%
- 실측 행은 당시 테스트 실행 결과 XML의 `system-out`에 남았고 보존 미적용

## 결과

| Query | 변경 전 | 적용 후 | 관찰 |
|---|---:|---:|---|
| `RESERVATION_PENDING` `ORDER BY LIMIT 100` | 4.174 ms (단독) / 4.367 ms (전체 check) | 0.049 ms / 0.056 ms | V73 인덱스 사용, 78.0–85.2배 |
| `CANCEL_PENDING`의 `MIN(cancellation_requested_at)` | 20.163 ms / 20.941 ms | 19.114 ms / 18.315 ms | V74 migration 인덱스 사용, 두 실행에서 5.2–12.5% 낮은 median |

표의 "변경 전"은 해당 index 부재 상태, "적용 후"는 index 존재 상태

취소 age query의 "변경 전"은 V74 timestamp migration 적용 상태에서 age index만 제거한 상태. 관찰 열의 "인덱스 사용"은 `EXPLAIN` 계획의 해당 index 선택 의미

## 해석과 한계

- 같은 호스트에서 단독 test와 전체 clean check로 두 번 실행
- 5-sample median도 JVM, buffer cache, Testcontainer host load 영향으로 실행 간 값 변동
- 100,000행 synthetic checkout history와 50,000행 취소 backlog는 access path 확인용 workload
- 운영 거래 분포나 backlog 예측 아님
- Plan과 read path는 측정, V73/V74 index의 storage, write amplification 비용은 `설계상 제외`(access path 확인 범위)
- 장시간 write workload도 `설계상 제외`(일회성 탐색 test, 저장소 미보존)
- 78.0–85.2배 및 5.2–12.5%는 이 두 로컬 실행에서만 관측, 반복 workload와 production latency, SLO는 미보장
- Multi-replica contention, downstream network latency, failure/retry 혼합 workload는 [EXP-056](EXP-056-order-inventory-recovery-capacity.md) 한계를 따름

## 재현

- 재현 명령은 미제공
- 측정 harness `BuyerCheckoutRecoveryIndexMigrationIntegrationTest`는 일회성 탐색 test로 저장소에서 제거, 원본 결과(`system-out`)도 미보존
- 분포: `RESERVATION_PENDING` 100건, `CANCEL_PENDING` 50,000건
- `PAID` 49,900건
- 분포 데이터를 PostgreSQL 18.6에 생성, `ANALYZE` 뒤 `EXPLAIN (ANALYZE, BUFFERS)` 직접 실행 대상
- 구 `V73__buyer_checkout_recovery_index.sql`, `V74__buyer_checkout_cancellation_requested_at.sql`은 `V1__baseline.sql`로 squash; 현재 인덱스는 baseline 확인
