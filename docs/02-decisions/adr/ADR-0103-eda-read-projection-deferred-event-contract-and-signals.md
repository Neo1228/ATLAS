# ADR-0103: 투영 보류와 이벤트 계약 버전

- 상태: Accepted(사용자 승인 전 에이전트 제안; 승인 여부는 확인하지 못함)
- 날짜: 2026-11-27
- 관련 결정: [ADR-0067](ADR-0067-event-log-kafka-relay.md)(이벤트 로그, 옵트인 relay), [ADR-0087](ADR-0087-consumer-contract-first-delivery-order-and-rebalance.md)(consumer 규약), D-182
  - 원장, 락: [ADR-0100](ADR-0100-settlement-ledger-guards.md)(원장 추가 전용·균형), [ADR-0057](ADR-0057-financial-operation-outbox-and-payout-reconciliation.md)(판매자 advisory 락)
- 근거: [EXP-114](../../03-experiments/EXP-114-seller-statement-projection-and-transition-signals.md), 이슈 [#719](https://github.com/Neo1228/ATLAS/issues/719)

## 문제

- 범위: 판매자 정산 조회 투영 도입 여부, 공개 이벤트 계약 버전, EDA 전환 신호
- 덮는 인덱스: 쓰기 비용 결정으로 잔류
- 현행 잔액: `sellerBalance`와 환불 분개 보류 잔액 `reserveBalance`가 판매자 원장 이력 전체 합산
- 현행 정산서: 30일 기간 합계의 수수료, 보류 부분은 기간과 무관하게 판매자 모든 항목 조회
- 측정 규모: 합성 원장 970만 행, 판매자 항목 39만 행(EXP-114 A0)
  - 잔액 p50: 241 ms
  - 판매자 락을 쥔 환불 분개 트랜잭션 p50: 191 ms
  - 30일 정산서 1회 p50: 579 ms
- 결정 대상: 조회 투영(EDA 검토 3.2) 도입 여부

## 결정

1. **조회 투영 미도입(같은 트랜잭션 A2, 비동기 A3, materialized view A4)**
   - A2: 원장에 없던 핫 행 생성, 같은 판매자 c = 8 capture 처리량 -66.6%
   - A2 교착: 판매자 둘의 checkout에서 0.417%, 트리거 제거 시 0
   - A4: 새로 고침 16~23 s 동안 오래된 값 → 돈을 정하는 경로(지급 예약, 환불 분개) 사용 불가
   - A3: 정확(투영 + 꼬리 = 원장 합산, 늦은 커밋 유실 0)
     - 비용: 꼬리 인덱스로 capture p50 증가, worker, cursor, 대사 운영
2. **덮는 인덱스(A1)도 기본 미도입**
   - 사전 등록 H4(쓰기 p50 증가 ≤ 10%): 같은 window 쌍 측정에서 반증
   - capture c = 1 p50: 0.324 → 0.411 ms(+27%)
   - 처리량: 2,663.5 → 1,836.7 tps(-31%)
   - 같은 측정 읽기(100k)
     - 환불 분개 p50: 207.6 → 7.1 ms
     - 정산서 1회: 666.2 → 112.9 ms
   - 원인: 새 인덱스가 키 중복 제거(B-tree deduplication) 미적용
     - 크기: 이전 인덱스 68 MB의 약 10배(715 MB)
   - 교환 조건: 쓰기 약 0.09 ms 대 판매자 락 안 읽기 약 200 ms
     - 판단 주체: 사용자, 근거와 선택지는 #719에 기록
3. **공개 이벤트 계약에 `schemaVersion`(1)**
   - 필드 추가: 같은 버전
   - 이름, 형식, 뜻 변경과 삭제: 버전 상향
   - consumer: 모르는 버전에서 정지
   - 계약 시험 고정 대상: 필드 집합, 형식, key, 중복 제거 헤더
   - 재현: 필드 이름 변경에도 기존 시험 8건 전부 통과(H9)
   - Kafka relay: 옵트인 유지, 기본 꺼짐
4. **EDA 전환 신호의 지표화**
   - claim 지연 타이머: `atlas.queue.claim.duration{queue,outcome}`, 기본 켜짐, DB 질의 추가 0건
   - 큐 표 부풀음 지표
   - 락 대기 게이지: `atlas.observability.database-signals.enabled`, 기본 꺼짐, 통계 뷰만 조회
   - 임계값과 검토 전환: 운영 가이드 "EDA 전환 신호" 표 한 곳
   - 새 지표 0건: 원장 삽입 지연, 핫 SKU 경합(EXP-114 표의 이유)

- 기본값 규칙
  - 계약 필드: 추가 필드, 기존 consumer 영향 0건
  - 타이머: 기존 claim 호출 계측만
  - DB 통계 게이지: 주기 질의 발생 → 옵트인

## 대안과 기각 이유

| 안 | 측정(EXP-114) | 결정 |
|---|---|---|
| A0 현행 유지 | 39만 행 p50: 잔액 241 ms, 분개 191 ms, 정산서 579 ms | ✓ 결정: 유지 |
| A1 덮는 인덱스 + 기간 조건 교체 | 읽기 6~29배 감소(쌍 측정), 결과 동일 8/8. 쓰기 p50 +27%, 68 → 715 MB | ✓ 결정(가정): 미도입, H4 반증. 수용 여부는 #719 |
| A2 같은 트랜잭션 투영 | 잔액 0.4 ms(N 무관). 같은 판매자 처리량 -66.6%, 교착 0.417% | ✗ 기각 |
| A3 원장 cursor 비동기 투영 + 꼬리 | 잔액 1.9 ms(1m), 정확, 유실 0. 단순 cursor 음성 대조는 유실, 꼬리 796 MB | ✗ 기각(지금 규모), 재검토 조건은 아래 |
| A4 materialized view | 새로 고침 16~23 s, 그동안 오래된 값 | ✗ 기각 |

## 결과

- 판매자 정산 조회 비용: 현행 동일
  - 재결정 조건: 운영 가이드의 판매자 이력 조회 신호(정산서, 환불 라우트 p95 > 50 ms) 초과 시 A1 또는 A3
- 정산서 독자: 같은 DB의 쓰기 처리량 크게 감소(H3: 독자 4개에서 capture 처리량 -90%)
  - 원인: EXP-114 H3 원인 절
  - 판매자 조회 증가 시: 읽기 분리(replica, distributed-readiness 5절)보다 이 비용 먼저 노출
- 공개 payload: 필드 1개 증가

## 롤백

- 공개 계약: `schemaVersion` 필드 제거 + 계약 시험 기대값, 참조 consumer 검사 수정
- 신호 지표: `atlas.observability.database-signals.enabled=false`(기본)
  - claim 타이머: Micrometer `MeterFilter`로 차단
- 스키마, 데이터 변경: 0건(마이그레이션 0건)

## 재검토 조건

- 판매자 정산서, 환불 라우트 p95 50 ms 초과 15분 지속 시 A1 재결정(쓰기 비용 포함)
- 한 판매자 항목 4만 행(EXP-114 10k 판매자) 초과 판매자 발생 시 A1 재결정
  - 선행 측정: 쓰기 비용이 작은 변형을 같은 쌍 측정으로 계측
    - 변형 1: INCLUDE 없는 `(seller_id, account_code, recorded_at)`
    - 변형 2: 계정별 부분 인덱스
- A1 뒤에도 판매자 하나가 항목 표의 상당 부분(EXP-114 1m 판매자: 40%)이면 A3 재측정
- relay 활성화와 외부 consumer 발생 시 `schemaVersion` 2 필요 변경 전에 consumer 목록과 이관 기간 결정
