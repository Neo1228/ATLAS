# ADR-0101: 폴링 인덱스와 환불 교착 수정

- 상태: Accepted(에이전트 제안, 사용자 승인 2026-12-14)
- 날짜: 2026-11-27
- 관련 결정: [ADR-0038](ADR-0038-durable-payment-recovery-workflow.md), [ADR-0046](ADR-0046-order-payment-transactional-outbox.md), [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md)
- 근거: [EXP-112](../../03-experiments/EXP-112-queue-wakeup-lock-crossdb-alternatives.md), 이슈 [#715](https://github.com/Neo1228/ATLAS/issues/715)

## 문제

- 측정 대상: 큐 테이블 레이아웃(HOT 갱신, `fillfactor`, 자동 vacuum), 1초 폴링
- 측정 대상: 락 구성, 두 DB 사이 원자성
- 측정 질문: 더 나은 대안의 존재 여부
- 결제 복구 worker의 1초 주기 질의 하나와 지급 worker의 claim 질의 하나: 완료된 이력 행 수에 비례한 읽기(EXP-112 Q9)
- 락 순서 순열 시험: 같은 멱등 키 동시 환불에서 교착 1건
- 그 외 후보: 수치가 현행 유지를 지지

## 결정

1. **V8 마이그레이션으로 부분 인덱스 2개 추가.** 열, 제약, 행 의미는 그대로
   - `ix_payment_recovery_job_waiting_for_buyer ON payment_recovery_job (recovery_job_id) WHERE status = 'WAITING_FOR_BUYER'`
   - `ix_settlement_payout_dispatch_leased ON settlement_payout_dispatch_outbox (lease_until) WHERE status = 'LEASED'`
2. **같은 멱등 키 동시 환불의 교착 수정.** `PaymentRefundRepository.updateResult`가 UPDATE 앞에서 같은 행을 `SELECT 1 ... FOR UPDATE`로 먼저 잡음
   - 근거: 약한 락을 쥔 채 `FOR UPDATE`로 올리는 순열 제거
   - 락 순서 순열 시험(실코드 6,780 겹침): `40P01` 1건, 수정 뒤 1,500회 0건
   - 동작, 스키마, 설정: 그대로
   - 회귀: `RefundOperationRowLockIntegrationTest`가 수정을 되돌리면 250쌍 중 7쌍 실패
3. **현행 유지**(수치와 재검토 조건은 EXP-112)
   - 폴링: `LISTEN/NOTIFY` 커밋 처리량 8 클라이언트 0.37배, 32 클라이언트 0.21배
   - advisory 락 키 구성: 64비트 충돌 0쌍
   - 지급 예약 advisory 락: SERIALIZABLE 처리량 0.351배, 40001 89.8%
   - 두 DB 사이 workflow, outbox

- 2PC 시제품: 코디네이터 사망 시 같은 SKU 쓰기가 `lock_timeout`까지 100% 막힘
- 2PC 부작용: 고아 prepared 트랜잭션이 vacuum 기준점 고정
- 큐 테이블 `fillfactor` 75: HOT +0.1%p, 크기 1.9배
- 자동 vacuum 임계: p99 개선 0
- 임대 열 분리: WAL 0.99–1.00배
- 배치 claim: 호출 4.7–5.0배 감소, 절대 약 3 호출/s
- 판정 조건: 깨끗한 window n=2(window 3, 4는 오염으로 분리, 같은 방향), 사전 등록 기준 미달 → 변경 0건

## 근거 (EXP-112, 깨끗한 같은 window A0·A5 4쌍)

- 조건: 쌍 run 2개 load1 7.9→11.6
- 조건: 6팔 동시 window 2개 load1 4.9→9.0
- 조건: 6팔 동시 window load1 8.1→7.5, 라벨은 `queuetx`뿐

| 측정 | A0 현행 | A5 인덱스 2개 |
|---|---|---|
| `resumeExpiredApprovalWaits` 호출 p50 | 62.3–72.4 ms | 1.2–1.4 ms (약 52–60배) |
| 지급 `claim` 호출 p50 | 41.0–49.4 ms | 5.1–6.8 ms (약 6.0–9.3배) |
| `resume` 호출당 블록(57.5만 행) | 10,584 | 7 |
| 지급 `claim` 호출당 블록(20만 / 100만 행) | 7,402 / 36,030 | 10 / 11 |
| 결제 복구 claim p99 | 17.6–33.6 ms | 17.4–35.2 ms |
| WAL(KB/완료 일감) | 5.11–6.06 | 5.09–5.90 |

- **사전 등록 규칙 이탈**: EXP-112 결정 규칙은 Q9~Q11 모두 성립과 회귀 0건이 조건
  - Q11 "지급 claim p50 ≤ A0의 10%" 발동
    - 쌍 run 6.4–6.8 ms 대 41.0–41.3 ms = 15.6–16.6%
    - 6팔 동시 window 5.1–5.3 대 44.2–49.4 ms = 10.7–11.5%
    - 4쌍 전체 10.7–16.6%
  - Q7(p99 악화 ≤ 10%) 발동: 한 window A5 p99 비 1.41
    - 같은 window A0도 17.6 → 22.7 ms로 흔들리는 꼬리 값
    - claim p50 비 0.91–1.15, 쌍 run p99 비 0.98, 1.05
  - 남은 시간: backlog(약 1,900행) 읽기와 정렬 비용, 이력 크기와 무관
  - 같은 질의: 6.0–9.3배 단축
  - 임계 설정: backlog 하한을 모르고 결정
  - 결론: 출하, 규칙 이탈 기록
- **바꾸지 않는 것의 근거**
  - 실제 부하 `payment_recovery_job` HOT 비율 3.4%, claim 단독 78%(Q2)
  - 10분 죽은 튜플: 라이브 행의 14.1%, 자동 vacuum 실행 없음에도 claim p99 영향 0(Q8, A2 p99 비 0.98–1.11)
  - 깨우기(`LISTEN/NOTIFY`): 지연 0.69–0.77 ms 대 폴링 402–510 ms
  - 깨우기 미출하 이유: 커밋 처리량 8 클라이언트 0.51배, 체크아웃 경로가 worker를 거치지 않는 구조(EXP-112 결과 2)

## 운영 절차 (이미 채워진 큰 테이블)

- 일반 `CREATE INDEX`: 생성 중 그 표의 쓰기 차단
- Flyway: 마이그레이션을 트랜잭션 안에서 실행, `CONCURRENTLY` 직접 사용 불가
- 큰 운영 DB: **배포 전에** 같은 이름, 같은 정의로 먼저 생성
- V8 `CREATE INDEX IF NOT EXISTS`: 그 뒤에는 건너뜀

```sql
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_payment_recovery_job_waiting_for_buyer
    ON payment_recovery_job (recovery_job_id) WHERE status = 'WAITING_FOR_BUYER';
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_settlement_payout_dispatch_leased
    ON settlement_payout_dispatch_outbox (lease_until) WHERE status = 'LEASED';
```

- 확인: `SELECT indexrelid::regclass FROM pg_index WHERE NOT indisvalid;` 0행
  - 실패로 INVALID 잔존 시: `DROP INDEX CONCURRENTLY` 후 재실행
- 사용 확인: EXPLAIN의 새 인덱스 선택 여부
- V7과 독립: V8은 V7 내용에 기대지 않아 병합 순서가 바뀌어도 각각 적용
- V8 적용 DB에 V7 나중 적용: Flyway 순서 어긋남 검증 실패(`outOfOrder` 기본 꺼짐)
- 병합 순서: V7, V8 권장

## 실패 경로와 되돌리기

- 되돌리기(교착 수정): `PaymentRefundRepository.updateResult`의 추가 `SELECT 1 ... FOR UPDATE` 문장 하나 삭제, 마이그레이션·설정 변경 0건
  - 되돌리면 같은 키 동시 환불 교착 재발, 회귀 시험이 검출
- 인덱스 생성 중 잠금 대기: `lock_timeout`(앱 연결 5초) 초과 시 마이그레이션 실패, 앱 기동 불가
  - 회피: 같은 문장 `CONCURRENTLY` 선실행
- 되돌리기(인덱스): `DROP INDEX IF EXISTS ix_payment_recovery_job_waiting_for_buyer; DROP INDEX IF EXISTS ix_settlement_payout_dispatch_leased;`
  - 이전 코드: 인덱스 없이 같은 결과(질의 문장 불변)
  - Flyway 이력 행: 잔존, 인덱스 부재는 기능 영향 0
  - 재적용: 위 `CREATE INDEX IF NOT EXISTS` 직접 실행

## 한계

- 시간 값: 단일 호스트 가짜 일감(PayPal, 위치 호출은 200 ms, 10 ms 대기로 대체)
- 깨끗한 같은 window 비교: A0 대 A5 4쌍, A1~A4 2window
- 3 run씩 두 묶음: 호스트 load1 29~33, 6팔 동시 window 3은 끝에 다른 에이전트 스택이 보여 오염으로 분리
- 블록 수, HOT, WAL: 호스트 부하와 무관한 서버 쪽 개수
- 측정 0건: 이력 50만(결제 복구), 10만(지급) 초과 규모의 인덱스 크기와 갱신 비용
  - 지급 인덱스: `LEASED` 행만 담아 크기가 backlog에 비례(8 KB)
- 사용자 승인: 2026-12-14 확인

## 검증 상태

- 측정: EXP-112 A0와 A5 4쌍, resume p50 62.3~72.4 → 1.2~1.4 ms, claim p50 41.0~49.4 → 5.1~6.8 ms
- 계산: Q11 비 10.7~16.6%, resume 호출당 블록 10,584 → 7, claim 7,402 → 10
- 가정: 단일 호스트, PayPal과 위치 호출 200 ms, 10 ms 대체
- 설계상 제외: 이력 50만, 10만 초과 규모의 인덱스 크기와 갱신 비용
- 운영 게이트: 배포 전 대형 테이블 `CONCURRENTLY` 선실행, 사용자 승인 확인
- 추가 검증: EXP-112, [#715](https://github.com/Neo1228/ATLAS/issues/715)
