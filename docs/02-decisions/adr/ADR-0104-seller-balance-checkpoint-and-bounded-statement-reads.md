# ADR-0104: 잔액 마감 행과 기간 한정 정산서

- 상태: Accepted(사용자 지시 "실 데이터 규모에 모자르는 부분들 전부 보강"에 따른 에이전트 결정. 사용자 승인 여부는 확인하지 못함)
- 날짜: 2026-11-27
- 관련 결정: [ADR-0103](ADR-0103-eda-read-projection-deferred-event-contract-and-signals.md)(투영, 덮는 인덱스 보류), D-183
  - 원장, 큐: [ADR-0100](ADR-0100-settlement-ledger-guards.md)(원장 추가 전용·균형), [ADR-0101](ADR-0101-queue-poll-partial-indexes-and-keep-queue-layout.md)(큐 폴링 부분 인덱스)
- 근거: [EXP-115](../../03-experiments/EXP-115-seller-ledger-scale-hardening-and-growth-table-sweep.md), 이슈 [#723](https://github.com/Neo1228/ATLAS/issues/723), [#727](https://github.com/Neo1228/ATLAS/issues/727)(동시성 8 쓰기 칸과 마감 worker)

## 문제

- 범위: 판매자 잔액 읽기 경로, 30일 정산서 기간 조건, 배분 날짜 인덱스
- 판매자 advisory 락 안 경로: 환불 분개(보류 잔액), 지급 예약(지급 가능 잔액)
- 정산서 잔액: 판매자 원장 이력 전체 합산
- 30일 정산서: 수수료, 보류 갈래, checkout 배분 갈래가 기간 무관 판매자 이력 조회
- 노출 지표: 30초 주기 `PayoutRiskMetrics`가 플랫폼 원장 전체를 판매자별 집계
- EXP-114 재현 비용
  - 39.2만 건: 환불 분개 p50 191 ms
  - 392만 건: 환불 분개 p50 999 ms
- 측정한 대안: A1 덮는 인덱스 1건, 쓰기 예산 초과

## 결정

1. **판매자 잔액 = 마감 행 + 꼬리(EXP-115 Ae)**
   - 마감 표: `settlement_seller_balance_checkpoint`(판매자별 지급 가능, 보류, 수수료)
     - 정의: 커서(`entry_id`) 아래 항목의 합
   - worker: `SettlementBalanceCheckpointScheduler`, 쓰기 경로 밖에서 10초마다 커서 이동
   - 잔액 읽기 1문장: 마감 행과 커서 조회
   - 잔액 읽기 2문장: 커서 이후 항목을 커서 리터럴로 합산
   - 불변: 항목 기록 문장, 인덱스, 잠금은 V10 전과 동일
   - 변경: 항목 id 기본값만 xid를 먼저 받는 `settlement_entry_next_id()`
   - 커서 경계: DB 역할과 무관한 트랜잭션 번호
     - 마감 1회: (tx 시작 시각 − 안전 지연의 UUIDv7 하한, 자기 xid)를 pending으로 기록
     - 다음 마감: `pg_snapshot_xmin(pg_current_snapshot())`이 그 xid를 넘을 때만 커서를 pending까지 이동
     - 결과: 어느 역할의 늦은 커밋도 커서 아래 진입 0건(시험 2건, 변이 M7, M9, M10)
     - 처음 설계(`pg_stat_activity`의 `xact_start`): 비슈퍼유저 역할이 다른 역할 세션 시작 시각 조회 불가
     - 대체: 5분 안전 지연 의존
     - 잔여 틈: 첫 쓰기가 항목인 트랜잭션은 id 시계 읽은 뒤 xid 수령 — 어느 역할에서도 발생
     - 근거: EXP-115 "추가 사전 등록"
2. **정산서 기간 읽기(Ac)**
   - 배분 날짜: checkout 배분의 `recorded_at`을 BEFORE INSERT 트리거가 기록, 앱 값도 덮어쓰는 방식
   - 배분 인덱스: `(seller_id, recorded_at, journal_id)`
   - 30일 합계 수수료, 보류: 기간 안 판매자 분개(분개, 배분 인덱스)에서 `journal_id`로 항목 조회
3. **기각**
   - A1 덮는 인덱스, Aa INCLUDE 없는 키 인덱스, Ab 계정별 부분 인덱스
     - 사유: 사전 등록 쓰기 예산 초과(같은 window 쌍 p50 비 ≤ 1.10, 처리량 비 ≥ 0.90)
   - Ad 같은 트랜잭션 판매자 잔액 행, Ad16 16칸 잔액 행
     - 사유: 예산 초과 + 잔액 행 경합으로 처리량 감소
     - 경합 조건: 같은 판매자 동시 쓰기, 판매자 20명 checkout
   - 시간 분할(`settlement_entry` 기간 분할): 고유 보장 약화, V7 트리거 재구성 비용
     - 대체: Ae가 같은 목적을 쓰기 비용 없이 달성
4. **원장 점검 3개 추가**
   - `ENTRY_SELLER_OUTSIDE_JOURNAL`: 정산서 기간 합계가 기대는 규칙
   - `ALLOCATION_RECORDED_AT_MISMATCH`
   - `BALANCE_CHECKPOINT_DRIFT`
5. **정산서 세션 병렬 질의 제한**: EXP-115 H8 판정 준수

## 대안과 기각 이유

| 안 | 측정(EXP-115) | 결정 |
|---|---|---|
| A0 현행 | 기준선 | ✗ 기각(락 안 이력 합산) |
| A1 덮는 인덱스 + 항목 날짜 조건 | 인덱스 749.8 MB, 쓰기 예산 4칸 탈락 | ✗ 기각 |
| Aa `(seller_id, account_code, entry_side, amount_won)` | 인덱스 387.0 MB(중복 제거 거의 0건), 쓰기 예산 탈락 | ✗ 기각 |
| Ab 계정별 부분 인덱스 3개 | 합 205.1 MB, 쓰기 예산 탈락. 읽기는 이력 비례(인덱스만 스캔) | ✗ 기각 |
| Ac 기간 조건 + 배분 날짜(X1) | 결과 A0와 같음, checkout 쓰기 예산 통과 | ✓ 채택 |
| Ad 같은 트랜잭션 잔액 행(문장 트리거, 판매자 순서) | 환불 p50 이력 무관, 교착 0, 쓰기 예산 탈락 | ✗ 기각 |
| Ad16 16칸 잔액 행 | 쓰기 예산 탈락 | ✗ 기각 |
| Ae 마감 행 + 꼬리(쓰기 경로 밖 worker) | 꼬리 버퍼 100k 101, 1m 25, 지표 68, 예산 안 | ✓ 채택 |

- Ae 읽기 버퍼: A0 100k 71,888, 1m 138,633
- Ae 노출 지표: 138,647 → 68 버퍼
- Ae 쓰기 차이: 항목 id 기본값 함수 1개, 진단 쌍 W8s, W8, K8 n=3/4/7 예산 안
- Ae 동시성 8 대칭 쌍(#727, 라운드 201~206): V10 + 운영 주기 worker 대 V9 p50 비
  - W8 0.543, W8s 0.878, K8 1.054(n=6/5/6)
  - W1(c = 1): 등록 쌍 n=2

## 결과

- 읽기 대상: 환불 분개, 지급 예약, 정산서 잔액, 노출 지표
- 읽기 양: 판매자 이력이 아니라 마감 이후 꼬리에 비례
  - 꼬리 정의: 기본 안전 지연 5분 + 주기 10초 2번분의 플랫폼 항목, pending 경계로 한 주기 지연
- 배포 직후: 커서 0이라 worker가 이력을 따라잡을 때까지 V10 전과 같은 양 조회
  - 따라잡기 상한: 한 주기 최대 100만 항목
- 마감 표: 원장에서 재생성 가능한 파생 데이터, 원천은 `settlement_entry` 하나
  - 어긋남: `BALANCE_CHECKPOINT_DRIFT` ≠ 0, 운영 가이드 절차로 재생성
- 정산서 30일 읽기: 기간 안 분개 수 비례(판매자 이력 무관)
- V10: 배분 표 기존 행을 한 번 채우는 동안 배분 표 `ACCESS EXCLUSIVE` 잠금, checkout 기록 대기
- 마감 worker: 판매자 advisory 락 미획득, 마감 표와 커서 행만 기록
  - 근거: EXP-115 H12, 72칸 표본의 advisory 락 0건
  - 한 주기 비용: 초당 항목 1.6만~4.9만 건에서 0.22~0.74초
    - 동시 쓰기 p50: 1.08~2.33배
    - 10초 주기 안 쓰기 p50 기여: 최대 2.3%(같은 칸 비교, 등록 밖 진단)
  - 사전 등록 칸 쌍 통계(worker 운영 대 정지): K8 1.201(n=5, 라운드별 0.52~2.53) 탈락
    - 같은 칸 비교 K8 worker 몫: 최대 1.7%
    - 비 최대 라운드(2.53): worker window 밖까지 칸 전체 저하 → 호스트 잡음 판정, worker 설정 유지
- 라운드 121~125 등록 쌍 W8, W8s 차이(1.147, 1.639배): V10 쓰기 경로나 worker 원인 0건
  - 근거: 그 칸에서 worker 미가동
  - 등록 하네스 재현(마감 두 번 + 원장 전체 비교, Ae 칸 앞): W8s 1.621배(n=4)
  - 대칭 하네스: 차이 0건(EXP-115 H13, H14)

## 롤백

- 앱을 V10 이전 이미지로 복귀 후 `scripts/db/rollback/V10__undo_seller_ledger_history_bounded_reads.sql` 실행
  - 범위: 마감 표 2개, 배분 열과 트리거, 인덱스 rollback, 원장 금액 행 유지
  - 시험 `documentedRollbackScriptRemovesTheV10ObjectsAndKeepsLedgerRows`가 실행
- worker만 끄기: `atlas.settlement.balance-checkpoint.enabled=false`
  - 결과: 잔액 정확, 읽는 양만 V10 전과 동일

## 재검토 조건

- 마감 커서 지연 10분 초과가 15분 넘게 지속 or `atlas.settlement.balance_checkpoint.failures` 증가 시
  - 검토 대상: worker, 잠금, 긴 쓰기 트랜잭션
  - 근거: xid를 가진 열린 트랜잭션은 클러스터 어느 DB에 있든 마감 정지(운영 가이드 "판매자 잔액 마감" 절)
- 플랫폼 항목 쓰기 초당 1,000건 초과로 꼬리(안전 지연 5분 + 주기 2번) 30만 항목 초과 시
  - 안전 지연 축소: 이제 늦은 커밋이 아니라 DB 서버 시계 역행 여유
  - 대안: 꼬리 범위 인덱스 재측정
- 플랫폼 항목 쓰기 초당 4.9만 건 초과 시(EXP-115 H12 측정 범위 상한)
  - 선행: 운영 가이드 "판매자 잔액 마감" 절의 분당 항목 수 질의
  - 재측정: 같은 칸 진단(worker 주기 window 대 앞뒤 2초의 쓰기 p50, 칸 기여)
  - 조정: 기여 5% 초과 시 batch 크기나 주기 축소
- 원장 정정이 `entry_id` 직접 전달 필요 시: 그 id가 xid 경계 규칙을 깨는 상태
  - 강제: 정정 절차에 worker 정지와 마감 재생성
