# EXP-045: 판매자 정산 잔액 조회의 전체 스캔 제거

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**추적 이슈:** [#434](https://github.com/Neo1228/ATLAS/issues/434)

**상태:** 실측 완료, 로컬, PostgreSQL 18.6

## 왜 이 실험을 했는가

- 호출 경로: `SettlementPayoutService.summary`와 `balance`는 판매자의 지급 화면 진입마다 호출
- 구현: `SettlementJournalRepository.sellerBalance`가 판매자의 **모든** `settlement_entry`를 SUM

```sql
SELECT COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE' THEN ... END), 0) AS payable,
       ...
FROM settlement_entry
WHERE seller_id = ?
```

- 기존 인덱스: `(entry_id)` PK와 `(journal_id, account_code, seller_id)` 유니크뿐
- **`seller_id` 단독 인덱스 부재**

## 측정

- 규모: 4,600행
- 대상: 같은 판매자의 잔액 집계
- 도구: `EXPLAIN (ANALYZE, BUFFERS)`

### 인덱스 미적용 (수정 전)

```text
Aggregate  (cost=2993.51..2993.52 rows=1) (actual time=9.770..9.774 rows=1)
  Buffers: shared hit=2936
  ->  Seq Scan on settlement_entry  (cost=0.00..2993.50 rows=2) (actual time=9.221..9.758 rows=2)
        Buffers: shared hit=2936
```

- 실행 계획: Seq Scan
- 버퍼: 2,936
- 판매자 1명의 잔액 계산에 테이블 전체 읽기

### 인덱스 추가 후

```text
->  Bitmap Heap Scan on settlement_entry  (actual time=0.032..0.034 rows=2)
      Buffers: shared hit=4
      ->  Bitmap Index Scan on settlement_entry_seller_account_side_idx  (actual time=0.024..0.024)
```

- 버퍼: 4
- 2,936 → 4, **734배 감소**

## 왜 문제가 심각한가

- Seq Scan 비용: 테이블 크기에 선형
- 원장 크기: **단조 증가**
- 누적: 모든 판매자의 모든 capture, refund, payout이 영원히 적재

따라서:

- 판매자의 활동 기간에 비례한 자기 잔액 조회 지연
- 판매자 수 증가 → 테이블 증가
- 테이블 증가 → **모든** 판매자의 조회 지연
- 지급 화면 = 판매자의 수령 창구 → 조회 지연 = 정산 지연
- 4,600행에서 9.8ms, 100배 규모(46만 행)에서 같은 비율로 약 1초, 그 이상에서 지급 화면 사실상 무응답

## 수정

- V53 마이그레이션으로 `(seller_id, account_code, entry_side)` 인덱스 추가
- 세 컬럼 포함 이유: `sellerBalance`의 `WHERE`는 `seller_id`, `CASE`는 `account_code`, `entry_side`로 분기
- 세 컬럼 인덱스로 Index Only Scan 확보, heap 접근 제거

## 근거 보강

- 주장: `seller_id` 단독 인덱스 부재로 판매자 잔액 집계가 전체 스캔, V53 `(seller_id, account_code, entry_side)` 인덱스로 버퍼 2,936 → 4; - 측정 환경/표본: 로컬 PostgreSQL 18.6, `settlement_entry` 4,600행, 같은 판매자 2행, `EXPLAIN (ANALYZE, BUFFERS)`, 워밍 캐시(`shared hit`), 반복 n 미기재; - 가정: 원장 단조 증가, Seq Scan 비용의 테이블 크기 선형 비례, 인덱스 적용 후에도 판매자 entry 수에 선형; - 공식/재계산: 버퍼 감소 2,936 ÷ 4 = 734배; 행당 버퍼 2,936 ÷ 4,600 ≈ 0.64; 4,600행 9.774ms를 100배(46만 행)로 선형 외삽 시 977ms; 워밍 캐시 히트율 2,936 ÷ (2,936 + 0) = 1.00; - 신뢰도/한계: 단일 EXPLAIN / 단일 규모, 46만 / 460만 행 측정 0건, 콜드 캐시 / 디스크 IO 미포함, 비동시 `CREATE INDEX`; - 연결: 버퍼 히트율 지표는 [capacity-model](../02-decisions/capacity-model.md) §7, 집계 선형성은 같은 문서 §6의 TPS와 별개인 읽기 비용; ## 한계 (정직하게)

1. **집계 자체의 선형성**
   - 인덱스 사용에도 판매자 entry 수에 비례
   - 판매자당 수십만 건에서 여전히 느림 → 증분 잔액 테이블(rollup) 요구
2. **측정 규모 4,600행**
   - 46만, 460만 행 실측 미실시
   - 근거는 "선형" 구조 판단과 4,600행 실측뿐
3. **로컬 단일 노드**
   - 캐시 워밍 상태(`shared hit`)
   - 콜드 캐시와 디스크 IO는 다름
4. **일반 `CREATE INDEX` 사용**
   - 저장소 기존 마이그레이션(V1 baseline(구 V39/V41/V42))과 같은 방식
   - 운영 무중단 요구 시 `CONCURRENTLY` 분리 대상

## 후속 후보

- 판매자당 entry 수십만 건 초과 시 `settlement_seller_balance` rollup 테이블(증분 갱신)이 다음 단계
- 현재 측정 규모에서는 인덱스로 충분

## 검증 상태

- `측정`: `settlement_entry` 4,600행, 버퍼 2,936→4, 9.774ms
- `계산`: 버퍼 감소 734배, 46만 행 선형 외삽 977ms
- `가정`: 원장 단조 증가, Seq Scan 비용의 테이블 크기 선형 비례
- `설계상 제외`: 46만 행과 460만 행, 콜드 캐시와 디스크 IO
