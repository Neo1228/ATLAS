# EXP-047: 웹훅 재시도 이력 요약의 전체 스캔 제거

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**추적 이슈:** [#434](https://github.com/Neo1228/ATLAS/issues/434)

**상태:** 실측 완료, 로컬, PostgreSQL 18.6

## 왜 이 실험을 했는가

- 대상: 운영자 대시보드의 최근 24시간 재시도 outcome 별 건수 요약(`PayPalWebhookRetryHistoryService.summary()`)
- `COALESCE(...)` 술어의 인덱스 사용 불가
- append-only 이력 테이블의 행 수 감소 0

```sql
SELECT outcome, COUNT(*) AS outcome_count
FROM paypal_webhook_retry_attempt_history
WHERE COALESCE(finished_at, claimed_at) >= CURRENT_TIMESTAMP - INTERVAL '24 hours'
  AND COALESCE(finished_at, claimed_at) <= CURRENT_TIMESTAMP
GROUP BY outcome
```

## 측정

- 200,000행 입력 후 `EXPLAIN (ANALYZE, BUFFERS)` 비교

### 수정 전

```text
->  Seq Scan on paypal_webhook_retry_attempt_history
      Buffers: shared hit=2705
```

- 수정 전 결과: 2,705 버퍼, Seq Scan

### 수정 후

생성 컬럼 + 인덱스:

```sql
ALTER TABLE paypal_webhook_retry_attempt_history
    ADD COLUMN recorded_at TIMESTAMPTZ
        GENERATED ALWAYS AS (COALESCE(finished_at, claimed_at)) STORED;

CREATE INDEX paypal_webhook_retry_history_recorded_idx
    ON paypal_webhook_retry_attempt_history (recorded_at, outcome);
```

쿼리를 `recorded_at` 으로 바꾼 뒤:

```text
->  Index Only Scan using paypal_webhook_retry_history_recorded_idx
      Buffers: shared hit=24 read=7
```

- 수정 후 결과: 31 버퍼, Index Only Scan, 약 87배 감소

## 왜 생성 컬럼인가

- `COALESCE`의 SQL 제거 시 인덱스 동작
- 저장 생성 컬럼 유지 시:
  - 애플리케이션 쓰기 경로 변경 불필요(`finished_at` 갱신 시 자동 반영)
  - 기존 행도 `ALTER TABLE` 시점에 기입
  - 트리거식 갱신 누락 위험 0으로 값 항상 일관
- `(recorded_at, outcome)` 두 컬럼 인덱스 포함 이유: `WHERE`는 `recorded_at` 범위, `GROUP BY`는 `outcome` 컬럼
- 두 컬럼 모두 포함 시 heap 접근 없는 Index Only Scan

## 근거 보강

- 주장: `COALESCE` 술어로 24시간 요약이 Seq Scan, 생성 컬럼 `recorded_at` + `(recorded_at, outcome)` 인덱스로 2,705 → 31 버퍼; - 측정 환경/표본: 로컬 PostgreSQL 18.6, `paypal_webhook_retry_attempt_history` 200,000행, `EXPLAIN (ANALYZE, BUFFERS)`, 워밍 캐시, 반복 n 미기재; - 가정: 24시간 창 해당 행 수가 전체의 일부, 이력 테이블 append-only, 생성 컬럼 8바이트/행; - 공식/재계산: 버퍼 감소 2,705 ÷ 31 ≈ 87.3배; 저장 공간 8 B × 200,000 = 1,600,000 B ≈ 1.53 MiB; 전체 행당 버퍼 2,705 ÷ 200,000 ≈ 0.014; - 신뢰도/한계: 첫 번째 쿼리만 측정, 두 번째 `COUNT(*) FILTER` 전체 스캔 잔존, 단일 노드 / 워밍 캐시; - 연결: 인덱스 / 버퍼 지표는 [capacity-model](../02-decisions/capacity-model.md) §7, 이력 테이블 성장은 같은 문서 §7 저장소; ## 한계 (정직하게)

1. **2쿼리 중 첫 번째만 수정**
   - `summary()`의 두 번째 쿼리(`paypal_webhook_retry` 전체 `COUNT(*) FILTER`)는 여전히 전체 스캔
   - 해당 테이블은 `PENDING`/`EXHAUSTED` 부분 인덱스로 상황 상이, 별도 측정 대상
2. **로컬 단일 노드, 워밍된 캐시**
3. **일반 `CREATE INDEX` 사용**: 운영 무중단 필요 시 `CONCURRENTLY` 분리 필수
4. **생성 컬럼의 저장 공간 사용**: 8바이트 × 행 수
   - 이력 테이블 크기 감안 시 수용 범위
   - 아카이빙 정책 신설 시 함께 재검토

## 후속 후보

- `paypal_webhook_retry`의 `COUNT(*) FILTER` 집계도 단일 `GROUP BY state` 전환
- 완료·소진 행 아카이빙 정책 확정이 다음 단계
