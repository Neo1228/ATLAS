# EXP-080: seller 정산 명세 index 적용 전후

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 이전 번호: EXP-027
  - 같은 번호 문서가 둘이라 나중에 만든 이 문서의 번호를 변경([#618](https://github.com/Neo1228/ATLAS/issues/618))
  - 이전 Issue와 PR 본문의 EXP-027 인용 일부는 이 문서 지칭

**상태:** 로컬 합성 데이터 측정 ,  운영 부하/SLA 근거 아님

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 200 sellers; 400k captures; 150k journals |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Single-session EXPLAIN; synthetic data |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 목적과 범위

Seller 정산 명세(`sellerStatementTotals`, `sellerStatementRows`)는 `settlement_journal` 을 `seller_id` + `recorded_at` 범위로 3개 branch 에서 조회. 이 실험은 `(seller_id, recorded_at, journal_id)` 와 `settlement_seller_allocation (seller_id, journal_id)` index 의 실제 plan·실행 시간 변화 여부 측정. HTTP latency 와 동시 부하는 측정 범위 외

## 환경·데이터·workload

- macOS arm64 ,  Colima Docker: PostgreSQL 18.6 image `postgres:18.6`, 단일 세션, `-c` override 미적용(image 기본값)
- 일회용 container, 종료 후 제거. named volume 미사용
- 합성 데이터 규모: seller 200명, legacy order capture 400,000행
- checkout journal 100,000행 + seller allocation, refund reversal 50,000행
- 모든 행은 최근 2년에 분포
- workload: seller 1명 기준 최근 30일 구간
  - 전체 3-branch aggregate(`sellerStatementTotals`와 동일 SQL)
  - checkout allocation branch 단독
- 측정: `EXPLAIN (ANALYZE, BUFFERS)`, warm cache, 단일 실행

## 결과

V39 이전 상태는 "index 없음"이 아니라 **V28 의 `settlement_seller_allocation (seller_id, journal_id)` 만 존재하는 상태**. 따라서 V39 의 실제 기여분은 마지막 행과 바로 위 행의 차이

| 조건 | 3-branch seller statement aggregate |
| --- | ---: |
| 어떤 seller index도 미적용 (참고, V28 이전 상태) | 48.918 ms ,  8,257 shared hit |
| **V39 이전 실제 상태**: V28 allocation index만 존재 | **27.333 ms ,  8,257 shared hit** |
| V39 적용: journal seller index 추가 | **7.004 ms ,  2,006 shared hit** |

checkout allocation branch 단독(참고): index 없음 6.774 ms → V28 적용 3.357 ms

V39 적용 후 plan 변화는 branch 1, 3 국한

- branch 1, 3: `Seq Scan on settlement_journal` → `Bitmap Index Scan on settlement_journal_seller_recorded_idx`
- branch 2: V28 index가 이미 적용되어 `Bitmap Index Scan on settlement_seller_allocation_seller_journal_idx`

## 해석과 한계

- V39 이전 `settlement_journal` branch는 **플랫폼 전체 ledger** 조회. 8,257 buffers 유지
- V39 적용 후 journal 접근은 seller 1명의 30일 구간으로 제한. buffers 2,006으로 감소
- 남은 7.004 ms의 상당 부분은 allocation → journal primary key lookup(500회)
  - seller당 allocation 수에 비례
  - 이 실험의 감축 대상 아님
- V28 allocation index의 기여(6.774 → 3.357 ms)는 이번 변경 범위 외
- `sellerStatementTotals`는 여전히 요청마다 재집계. 집계 materialize는 별도 설계 대상
- 단일 세션, warm cache, 합성 분포 측정, 운영 데이터 분포(대형 seller 편중) 및 동시 부하로의 일반화 배제

## 재현

`docs/03-experiments/EXP-080-seller-statement-index.sql` 에 동일 dataset, query 기록
