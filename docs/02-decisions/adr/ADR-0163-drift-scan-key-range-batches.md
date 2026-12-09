# ADR-0163: drift scan 키 구간 batch

- 상태: Accepted
- 날짜: 2026-12-10
- 관련 결정: [ADR-0161](ADR-0161-keyset-row-comparison-and-refund-partial-indexes.md), [ADR-0135](ADR-0135-reconciliation-finding-operator-review.md)
- 근거: [EXP-183](../../03-experiments/EXP-183-scale-cold-cache-and-partial-index-write-cost.md)
- 추적: [Issue #1231](https://github.com/Neo1228/ATLAS/issues/1231)

## 문제

| 항목 | 값 |
|---|---|
| 점검 문장 | `ReconciliationFindingRepository.findDrifts`의 `UNION ALL` 3개 문장, 표 전체 1회 읽기 |
| 데이터소스 한도 | 기본 URL 옵션 `statement_timeout=30000` |
| 3M 주문 | warm 1.7초, cold 4.7초 |
| 10M 주문 | warm 10.9초(반복 블록)와 22.2초(첫 블록, 최대 60.0초), cold 14.7초(최대 25.2초) |
| 규모 의존 | 읽는 양은 3.37배(규모 3.33배)이나 warm 시간은 6.4배, hash batch 32 → 128 |

- 30초를 넘기면 점검 전체가 결과 없이 실패하고, 한도까지 거리는 규모와 호스트 상태에 따라 달라짐(ADR-0161 재검토 조건 "scan 1회가 30초 초과")

## 결정

- 세 문장을 기본 키(`refund_id`, `attempt_id`, `journal_id`) 구간 100,000행 batch로 나눠 구간마다 별도 문장으로 실행
- 구간 경계는 기본 키 인덱스의 `OFFSET batch-1` 조회로 획득, 결과 집합은 단일 문장과 동일(10M 152건 일치)
- scanner 기본 비활성(`atlas.reconciliation.scanner.enabled=false`) 유지
- 롤백: 코드 되돌리기(스키마 변경 0건)

## 대안과 trade-off

| 대안 | 측정(10M) | 판단 |
|---|---|---|
| 현행 단일 문장 유지 | warm 10.9초, cold 14.7초, 한도 근접 | 30초 절벽이 남아 기각 |
| `payment_attempt (attempt_id) WHERE state='CAPTURED' AND order_id IS NOT NULL` 부분 인덱스 | warm 6.8초, cold 9.2초 | 가장 큰 쓰기 표에 인덱스 추가, 쓰기 비용 미측정이라 기각 |
| 키 구간 batch(채택) | warm 11.6초, cold 15.4초, 문장 최대 0.56초 | 총 시간은 같고 문장당 시간이 규모와 무관, 쓰기 비용 0 |

## 결과

- 문장 하나의 시간이 cold 최대 0.56초로 30초 한도와 규모에서 분리
- 총 scan 시간은 규모에 선형으로 유지(10M에서 약 12–15초 · 5분 주기이면 약 4–5%)
- 한 `@Transactional` 안 batch 문장 반복이라 점검 시간 동안 트랜잭션 유지(문장별 snapshot, READ COMMITTED)
- 재검토 조건: scan 총 시간이 주기(5분)의 20%(60초)를 넘을 때 증분 scan(마지막 점검 이후 키 구간만) 검토
