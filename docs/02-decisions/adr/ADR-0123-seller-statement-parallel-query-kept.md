# ADR-0123: 판매자 정산서 읽기의 병렬 질의 유지

- 상태: 채택(2026-12-01)
- 관련:
  - [#817](https://github.com/Neo1228/ATLAS/issues/817)
  - [EXP-137](../../03-experiments/EXP-137-statement-parallel-query-vs-writes.md)
  - [EXP-115](../../03-experiments/EXP-115-seller-ledger-scale-hardening-and-growth-table-sweep.md)
  - [ADR-0104](ADR-0104-seller-balance-checkpoint-and-bounded-statement-reads.md)
  - [D-213](../../00-governance/decision-log.md)

## 검증 상태

- 판정 비(쓰기 p95, tps, 락 대기): `측정`(100k/1m 시드, 4독자 + 4쓰기 셀, clean 4쌍+4쌍 중앙값, EXP-137)
- 병렬 계획 생성: `측정`(100k 합계 104.72ms 병렬 노드 3, 1m 858.04ms 노드 7)
- 정산서 요청 p95 비: `측정`(B/A 1.011 / 1.032, 1.25 이하)
- 운영 3대 / 동시 요청 4 초과: `설계상 제외`(빠진 가정, 재검토 조건에 등록)
- PG 메이저 업그레이드 비용 모델: `설계상 제외`(재검토 조건)

## 결정

**정산서 읽기 트랜잭션의 병렬 질의 유지. 4독자, 4쓰기 셀의 쓰기 p95, tps, 락 대기 비 모두 1.10 미만.**

- `SET LOCAL max_parallel_workers_per_gather = 0` 미적용
- 문장, 인덱스, 서버 GUC도 변경 0건

## 근거

### 맥락

- `GET /api/sellers/{sellerId}/settlement-statement` → REPEATABLE READ READ ONLY 트랜잭션에서 세 문장 실행
  - 기간 합계: `sellerStatementTotals`
  - 잔액: `sellerBalance`
  - 행 첫 페이지: `sellerStatementRows`
- ADR-0104 → 합계, 잔액을 마감(checkpoint) + 꼬리로 축소, 배분에 `recorded_at` 인덱스 추가
- 남은 질문: 같은 판매자의 원장 쓰기(advisory 락 + 잔액 읽기)가 병렬 계획에서 유의하게 지연되는지 여부
- ADR-0104 5항 → 이 판정을 EXP-115 H8에 위임. H8은 오염된 쌍 때문에 미결

### 측정

- 병렬 계획 생성 여부: 100k 판매자에서 합계 문장 104.72 ms(병렬 노드 3), 행 20.73 ms(3), 병렬 끔 53.85 ms, 10.89 ms
- 1m 판매자: 합계 858.04 ms(7), 행 76.86 ms(5), 병렬 끔 644.27 ms, 120.35 ms
  - 병렬 계획은 실제로 생성 → 4독자 동시 요청에서 그 차이가 요청 p95로 나타나지 않은 상태
- 4독자, 4쓰기 셀, arm A(기본)와 B(병렬 끔)의 비(clean 4쌍+4쌍 중앙값):

| 시드 | 쓰기 p95 A/B | tps B/A | 락 대기 p95 A/B |
|---|---:|---:|---:|
| 100k | 0.986 | 0.966 | 1.000 |
| 1m | 0.994 | 0.961 | 0.991 |

- 두 비 모두 1.10 미만
- 정산서 자체 지연 비: 요청 p95 B/A 1.011(100k read), 1.032(1m read) → 1.25 이하

### 판정 규칙(측정 전 등록)

- A의 쓰기 p95가 B의 1.25배 이상이거나 B의 tps가 A의 1.20배 이상 → 끄는 수정 적용
- 두 비가 모두 1.10 미만 → 미적용
- 측정값이 반증 구간(둘 다 1.10 미만)에 들어 H2 반증 → 끄는 수정 미적용
- 단일 실행 EXPLAIN에서는 합계 문장이 병렬에서 더 느렸으나(1m 858 대 644 ms), 요청 p95 차이는 0
- 결정 근거로 쓰지 않고 재검토 조건 2로 유보

### 결과·영향

- 코드 변경 0. 정산서 p95, 쓰기 tps 모두 불변
- 정산서 읽기는 병렬 워커를 계속 사용 → 이력이 큰 판매자의 조회 지연 0

## 대안

| 대안 | 판단 |
| --- | --- |
| 정산서 트랜잭션에 `SET LOCAL max_parallel_workers_per_gather = 0` 적용 | 쓰기 p95, tps, 락 대기 비 모두 1.10 미만(반증 구간) → 이득 근거 없음, 미적용 |

## 재검토 조건

- 조건: 정산서 라우트 동시 요청 > 4에서 쓰기 라우트 p50 25% 초과 상승
- 조건: 락 대기(`pg_locks` advisory) 0이 10분 이상 지속
- 재측정: 같은 하네스(`load-tests/settlement/statement-parallel-load.sh`)
- 시드 규모가 바뀌어 정산서 문장이 원장 표 전체를 읽게 될 때(예: 기간 조건이 빠지거나 마감 worker가 10분 넘게 멈춰 꼬리가 커질 때)
- PostgreSQL 메이저 업그레이드로 병렬 계획 비용 모델이 바뀔 때

## 되돌리기

- 결정을 뒤집으려면 `SettlementServiceImpl.getSellerStatement` 트랜잭션 시작에 `SET LOCAL max_parallel_workers_per_gather = 0`을 넣고, EXP-137과 같은 쌍 측정으로 쓰기 p95 개선과 정산서 p95 악화를 함께 확인
- 서버 GUC 변경 0건

## 용량 가정

- 프로필: `P5` / `S4`; 등록부 [adr-0123](../capacity-claim-register.md#5-문서별-등록)
- 조건: 100k / 1m 판매자 시드, 4독자 + 4쓰기 셀, 정산서 트랜잭션 3문장(합계 / 잔액 / 행 첫 페이지), clean 4쌍+4쌍 중앙값
- 산정: 병렬 이득 `병렬 ÷ 병렬끔`; 100k 합계 `104.72 ÷ 53.85 = 1.94배` 느림, 1m `858.04 ÷ 644.27 = 1.33배` 느림; 그래도 요청 p95 B/A `1.011`(100k) / `1.032`(1m), 1.25 이하
- 산정 2: 판정 규칙 `A p95 ÷ B p95 ≥ 1.25` 또는 `B tps ÷ A tps ≥ 1.20`이면 적용; 실측 쓰기 p95 A/B `0.986` / `0.994`, tps B/A `0.966` / `0.961`, 락 대기 `1.000` / `0.991` → 전부 1.10 미만, 반증 구간
- 신뢰도: 측정(쌍 중앙값); 빠진 가정: 정산서 동시 요청 4 초과, 마감 worker 정지로 꼬리 성장, PG 메이저 업그레이드, 운영 3대 검증
