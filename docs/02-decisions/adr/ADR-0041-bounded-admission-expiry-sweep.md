# ADR-0041: Admission 만료 sweep keyset 상한

- 상태: Accepted
- 날짜: 2026-11-17
- 추적: [Issue #309](https://github.com/Neo1228/ATLAS/issues/309), follow-up [Issue #315](https://github.com/Neo1228/ATLAS/issues/315)

## 맥락

- Order/checkout expiry의 ADR-0039 batch, 시간 예산 제한
- admission queue expiry(`AdmissionServiceImpl.expireDueTickets`)의 모든 due seller ID 조회, seller별 due SKU 추가 조회
- pair별 `REQUIRES_NEW` transaction의 counter lock, bulk expiry, FIFO promotion 실행
- Candidate list, transaction fan-out 상한 부재
- 여러 application instance의 같은 counter lock blocking 대기
- 이 결정 이전 partial index `admission_ticket_expiry_idx (expires_at)`의 만료 시각 조회 지원, `(expires_at, ticket_id)` cursor tie-break 부재
- 이후 migration 이력은 `V1__baseline.sql`로 squash, 현재 baseline에 composite index 반영
- ordered pagination의 incremental sort 요건

## 결정

### Candidate scan과 progression

- `V1__baseline.sql`의 `admission_ticket_expiry_idx`를 `(expires_at, ticket_id)` composite B-tree partial index로 정의(구 V41 migration은 baseline에 squash)
- Candidate query 반환 seller/SKU의 bounded page 한정 heap-fetch
- index INCLUDE 배제, footprint 제한
- Worker의 due ticket rows `ORDER BY expires_at, ticket_id LIMIT candidateWindow` 읽기
- Cursor는 마지막 consumed `(expires_at, ticket_id)`, 다음 tick tuple comparison `> (cursorExpiresAt, cursorTicketId)` 재개
- Candidate window `2 × batchSize`, batch 기본 100, 허용 범위 1–1,000
- 같은 window ticket rows의 seller-SKU key deduplicate
- Cursor의 row 단위 진행, hot seller-SKU 중복 rows의 이후 pairs 영구 starvation 배제
- Cursor의 process memory 저장, scheduler method `synchronized`
- Empty page의 cursor 초기화
- Process restart의 cursor 초기화, per-pair expiry idempotent replay 안전

### Budget, locking, transaction

- 설정 키: `atlas.admission.expiry-sweep-batch-size`, `atlas.admission.expiry-sweep-time-budget`; 환경 변수 `ATLAS_ADMISSION_EXPIRY_SWEEP_BATCH_SIZE`, `ATLAS_ADMISSION_EXPIRY_SWEEP_TIME_BUDGET`
- Batch 기본 100, time budget 기본 PT2S. Budget 허용은 1초 이상 정수 초
- Spring/JDBC transaction/query timeout API 초 단위 resolution 미만 설정의 실제 bound 차이, 거부
- Candidate query의 configured time budget JDBC statement timeout 적용
- Query 성공 후 deadline 경과 시에도 첫 candidate pair 처리/skip, cursor 진전
- 미처리 시 느린 성공 첫 page의 매 tick deadline 소진, 영구 반복 위험
- 첫 pair, 이후 pair `REQUIRES_NEW` transaction timeout의 각 실행 시점 남은 deadline seconds 기준
- 정수초 resolution 최소 1초 보장
- Deadline 경과 후 첫 pair 최대 1초 transaction timeout, 이후 pair 미시작
- Tick의 configured budget + 최대 약 1초 pair-timeout allowance + commit/scheduler overhead
- PT2S의 strict wall-clock ceiling 아님
- 다른 instance counter row 점유 시 `FOR UPDATE SKIP LOCKED` 비대기, pair skip, cursor 전진
- Missing counter, pair-specific transaction failure의 해당 pair 로그, batch 나머지 처리 지속
- Candidate query statement timeout/error 실패 시 무결과, cursor 유지, 다음 tick 재시도
- 반복 failure WARN의 instance당 최대 1분 1회 출력, 1초 polling 비례 로그 flood 방지
- DB candidate 1 row timeout 내 미독 시 안전 cursor advance 불가, expiry progress의 query 회복까지 정지
- 각 pair의 기존 counter row serialization, bulk expiry update, FIFO promotion 순서 유지

## Index와 측정

- `V1__baseline.sql`의 `admission_ticket_expiry_idx` partial index

```sql
CREATE INDEX admission_ticket_expiry_idx
    ON admission_ticket (expires_at, ticket_id)
    WHERE status IN ('WAITING', 'CHECKOUT_ACTIVE');
```

- Candidate query seller/SKU columns의 bounded page rows 한정 heap read
- EXP-029 1,000,000 synthetic rows(500k due + 500k future)
- old timestamp-only index first page 176.840 ms, cursor page 188.910 ms(Incremental Sort)
- composite index 각각 2.369 ms / 2.585 ms(Index Scan, Sort 없음), index size 39 MB

## 대안과 절충

- **Group by seller-SKU + LIMIT:** full due ticket range 매 tick scan/aggregate. 500k due row measurement 약 118 ms
  - LIMIT의 output 한정, scan/progression 문제 미해결, 기각
- **Ticket-row LIMIT + JVM distinct:** hot/busy pair 중복 rows의 window 점유
  - 다른 pair starvation, Keyset cursor로 scan position 진전
- **All pairs in one transaction**
  - counter/queue row lock 다수, rollback scope 확대
  - per-pair transaction 유지
- **INCLUDE seller_id/sku_id**: 1M active rows covering index 72 MB
  - no-INCLUDE composite index 39 MB
  - 최대 2k row heap fetch 감수, 작은 index 선택
- **Strictly abort at deadline even after query:** query budget 소진 후 성공 시 첫 page 매 tick 재독
  - Cursor progress 위한 첫 candidate pair 한정 최대 1초 timeout allowance

## 한계

- Query timeout 매회 발생 시 cursor 안전 이동 불가, 작업의 DB 회복 전까지 미진행
- WARN 1분 단위 제한, metrics/alerting 별도 운영 이슈
- Pair transaction의 deadline 직전 시작
- deadline 이후 first-candidate allowance 사용 시 budget 대비 최대 약 1초 추가 소요
- JDBC/Spring timeout보다 오래 blocking하는 외부 작업의 pair transaction 내부 배제
- Keyset cursor process-local, restart 초기화
- EXP-029 로컬 warm-cache SQL-only synthetic data, production SLA, 동시 처리량 evidence 아님

## 검증

- `AdmissionExpiryIndexIntegrationTest`: baseline composite index의 first/cursor `EXPLAIN` plan이 composite index 사용, `Sort`/`Seq Scan` 회피
- `ScheduledExpiryMultiInstanceIntegrationTest`: 25 due seller-SKU pairs 3 ticks drain(batch 10)
- 두 application context의 held counter 비대기 skip, later tick 완료
- `AdmissionExpiryTransactionIntegrationTest`: unlocked pair commit, another pair counter lock 중, later tick skipped pair 만료
- `AdmissionServiceTest`: missing counter isolation, deadline 이후 반환 candidate query의 first-pair progress
- `AdmissionExpirySweepPolicyTest`: batch/time configuration validation, whole-second minimum 포함
- EXP-029 old/new first/cursor query plans reproduction

## 정정

- 정정: 구 `AdmissionExpiryCandidateIndexMigrationIntegrationTest`는 현재 저장소에 없고, EXPLAIN 검증은 `추가 검증`
