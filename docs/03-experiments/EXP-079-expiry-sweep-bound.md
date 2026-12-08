# EXP-079: 만료 sweep 상한 적용 전후 비교

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 이전 번호: EXP-026
  - 같은 번호 문서가 둘이라 나중에 만든 이 문서의 번호를 변경([#618](https://github.com/Neo1228/ATLAS/issues/618))
  - 이전 Issue와 PR 본문의 EXP-026 인용 일부는 이 문서 지칭

**상태:** 로컬 합성 데이터 측정 ,  운영 부하/SLA 근거 아님

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 120,000 sweep rows |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Single-session EXPLAIN; no concurrency |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 목적과 범위

`expireDueOrders`/`expireDueCheckouts` 는 매 tick(기본 `PT1S`)마다 만료 후보 전체 조회, 후보별 transaction 은 개별 개시
후보 조회 상한 부재로 backlog 증가 시 한 tick 이 공유 scheduler thread 무기한 점유
이 실험은 후보 조회 `Limit` 상한 적용 시의 비용 차이만 측정. 후보 1건당 transaction 비용은 ADR-0031 기존 측정(만료 주문 300건 중앙값 ≈ 5.225 s) 인용, 재측정 제외

## 환경·데이터·workload

- macOS arm64 ,  Colima Docker: PostgreSQL 18.6 image `postgres:18.6`, 단일 세션, image 기본 설정(`-c` override 없음)
- `sweep_t` 테이블에 120,000행: 이미 만료된 `RESERVED` 60,000행 + 아직 만료되지 않은 60,000행
- `CREATE INDEX ... (checkout_expires_at) WHERE state='RESERVED'` — 실제 `purchase_order_expiry_idx`(V3)와 동일한 형태
- 비교 workload: 같은 후보 조건의 `ORDER BY checkout_expires_at`에 (A) 상한 없음 vs (B) `LIMIT 25`
- 측정 항목: `EXPLAIN (ANALYZE, BUFFERS, TIMING)`의 Execution Time과 shared buffer 수

## 측정 결과

| 조건 | Execution Time | Shared buffers |
| --- | --- | --- |
| A. 상한 미적용 | 8.842 ms | 613 (hit 561 + read 52) |
| B. `LIMIT 25` | 0.055 ms | 3 |

두 조건 모두 index scan 1회 사용, 차이는 **읽는 행 수**. 상한 부재 시 만료된 60,000행 전체 읽기·정렬, 상한 적용 시 25행에서 정지

## 해석과 한계

- 후보 조회 비용은 backlog 비례, 상한 적용 시 batch 크기 비례하며 60,000행 기준 약 160배 차이(이 합성 데이터 크기 한정 값)
- 위 값은 **후보 조회만** 측정한 것
  - 실제 tick 시간의 대부분은 후보별 개별 transaction(잠금, 상태 전이, 재고 해제)
  - 그 비용은 ADR-0031의 300건 ≈ 5.225 s 측정 참고
  - 상한의 실제 효과는 "한 tick의 작업량이 batch/time budget으로 잘린다"는 구조적 보장이지, 위 배수만큼 tick이 빨라진다는 주장 대상 아님
- 단일 세션과 warm cache 측정이며 동시 부하, cold cache, 운영 규모로 일반화 불가

## 재현

`docs/03-experiments/EXP-079-expiry-sweep-bound.sql` 은 동일 비교의 실행 가능 형태 기록
