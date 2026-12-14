EXP-147: outbox 5종 성격별 bloat·retention 60분 측정

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `1,000 writes/s`, VU `VU 미해당: psql writer 1 session`, S/P `-`
상태: 완료 (60분 1회, 시작·종료 load1 4.35/3.37, 오염 0건)
날짜: 2026-12-02

- 관련: [#964](https://github.com/Neo1228/ATLAS/issues/964)
- 하네스: `load-tests/outbox-bloat/`
- 관련 결정: [ADR-0046](../02-decisions/adr/ADR-0046-order-payment-transactional-outbox.md), [ADR-0057](../02-decisions/adr/ADR-0057-financial-operation-outbox-and-payout-reconciliation.md), [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [ADR-0102](../02-decisions/adr/ADR-0102-account-notification-outbox-and-audit-stream.md), [ADR-0105](../02-decisions/adr/ADR-0105-audit-table-append-only-guards.md)
- 선행 실험: [EXP-112](EXP-112-queue-wakeup-lock-crossdb-alternatives.md)(fillfactor, vacuum, 부분 인덱스), [EXP-113](EXP-113-account-notification-delivery-and-audit-stream.md)(알림 outbox, 감사 트리거 비용)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 1,000 writes/s |
| VU/thread | VU 미해당: psql writer 1 session |
| duration | 60 min |
| dataset | 200,000 accounts |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | Single 60-min run |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 검증 상태

- 60분 run 1회(1,000 outbox writes/s, 오염 0건): `측정`
- T1 / T3 발동: `측정`(하네스 조건, 운영 판정 아님)
- 7일 저장량: `계산`(측정 bytes/row의 산술 투영, 7일 실행 아님)
- 운영 reschedule/delete 비율: `운영 게이트`(운영 10분 window dead/live 3연속 > 0.2 확인 전 구현 금지)
- 앱 worker / Kafka / 트리거 INSERT 경로: `설계상 제외`(EXP-113 트리거 비용으로 대체)

## 질문

outbox 5종을 하나의 bloat 문제로 묶지 않고, 각 성격의 60분 고유량 비용을 같은 계측으로 비교

| # | 질문 |
|---|---|
| 1 | 알림 outbox claim, reschedule, DELETE churn이 만드는 dead tuple과 부분 인덱스 churn |
| 2 | 지급, 결제복구 outbox의 완료 행 보존이 만드는 live row와 인덱스 선형 증가, 상태 전이 dead tuple |
| 3 | 이벤트, 감사 로그의 INSERT-only 증가와 롤백 INSERT dead tuple, 7일 재생 보존 비용 |
| 4 | 1,000 outbox writes/s의 claim p95, relay lag, pending/reschedule 비율, WAL, CPU |

## 기존 기록과의 관계

| 문서 | 이미 측정한 것 | 이 실험이 더하는 것 |
|---|---|---|
| EXP-112 | 복구 job과 지급 outbox 포함 큐 5개의 fillfactor 75, 테이블별 autovacuum, 부분 인덱스, HOT, WAL/일감 | 같은 튜닝의 반복 없이 성격별 60분 churn, 보존 비용, 알림, 감사, 이벤트 로그 |
| EXP-113 | 알림 outbox 도입 근거(유실, 고갈), 감사 트리거의 쓰기 p99 비용 | outbox 테이블 자체의 dead tuple, 크기, claim 지연 |
| ADR-0067 | 이벤트 로그 7일 재생 보장, xmin 안전 cursor | 7일 보존의 저장 비용 산술 투영, 파티션 후보 판단 |

## 환경과 방법 (실행 전 고정)

- 서버: `postgres:18.6` DB 컨테이너 1개, `--cpus 2 --memory 4g`, 공식 이미지 기본값
- 부하 생성기: 같은 이미지의 pgbench 클라이언트 컨테이너 1개, `--cpus 2 --memory 2g`
  - DB와 다른 cgroup. 생성기가 DB와 같은 2 CPU를 나눠 쓰지 않는 구조
- 스키마: 실제 마이그레이션 `V1..V12`(V10 포함). 벤치 전용 열, 인덱스, 트리거 0건
- 앱 worker: 미기동
  - `bench.sql`의 함수가 `AccountNotificationRepository`, `PaymentRecoveryRepository`, `JdbcPayoutDispatchRepository`, `ReservationEventRepository`의 SQL을 그대로 옮긴 경로
  - 트리거 경로(예약 이벤트, 감사 6개 테이블)는 EXP-113의 비용 측정 결과로 대체. 직접 INSERT로 로그 테이블만 재현
- 계정 200,000행, 판매자 1행, relay cursor 1행 시드
- 측정 칸: 호스트 잠금(`measure-lock.sh`) 아래만. 시작과 종료에 load1, 다른 `atlasexp` 라벨 기록
- 오염 판정: 시작이나 종료의 load1 > 12 또는 `atlasexp=outbox-bloat` 외 라벨 컨테이너. 오염 run은 본표와 분리
- 시간: 60분 1회
  - 워밍업 구간을 따로 빼지 않고 분 단위 시계열 전체 기록
  - 판정은 10분 이후 구간
- 200/5,000/s 행렬: 60분 run 종료 뒤 잠금과 시간이 남을 때만 20분씩 추가
  - 추가 run은 본표와 별도 표에 기재
  - 추가 run 생략 시 이유 기재

### 쓰기 배분 (1,000 outbox writes/s)

| outbox | /s | 거래 구성 | 완료 행 |
|---|---:|---|---|
| `account_notification_outbox` | 200 | enqueue, claim, 70% DELETE / 30% reschedule 5초 | DELETE |
| `payment_recovery_job` | 200 | attempt INSERT, job INSERT, claim, markForApplication, markApplied | 보존 |
| `settlement_payout_dispatch_outbox` | 100 | settlement_payout INSERT, outbox INSERT, claim, transition COMPLETED | 보존 |
| `order_inventory_event` | 400 | INSERT 95% / 롤백 INSERT 5% | 보존 |
| `domain_audit_event` | 100 | INSERT 90% / 롤백 INSERT 10% | 보존 |
| 합계 | 1,000 | | |

- 롤백 INSERT: plpgsql 내부 블록에서 INSERT 뒤 예외 발생, subtransaction만 롤백
  - 행과 인덱스 항목은 dead tuple로 잔존
- claim p95: 별도 저율 클라이언트(알림 10/s, 복구 10/s, 지급 5/s)가 production claim 문장만 실행
  - `pgbench --log`의 트랜잭션 지연을 집계
  - probe도 30초 lease를 잡아 같은 행 경합에 참여
- relay: ADR-0067 cursor 함수가 5초마다 최대 500건을 읽고 전진(용량 2,500/s)
  - lag는 `max(event_seq) - last_event_seq` 근사값

### 지표

- `pg_stat_user_tables`: `n_live_tup`, `n_dead_tup`, `last_autovacuum`, `autovacuum_count`, `n_tup_ins/upd/hot_upd/del`
- 크기: 테이블, 인덱스, 전체 바이트
- WAL: 시작과 끝 LSN 차, `pg_stat_wal.wal_bytes` 차
- CPU: `docker stats` 컨테이너 CPU%, 호스트 load1
- 알림: status별 행 수(PENDING, FAILED), reschedule 비율은 설계 30%. 실제 운영 비율은 운영 게이트(운영 10분 window dead/live 3연속 > 0.2 확인 전 구현 금지)
- 지급, 복구: status와 stage별 행 수
- relay lag, claim p50/p95/p99/max

## 판정 기준 (측정 전 고정)

| # | 지표 | 발동 조건 | 발동 시 |
|---|---|---|---|
| T1 | dead tuple 비율 `n_dead_tup / n_live_tup` | 10분 이후 3개 연속 분 표본에서 0.2 초과 | 테이블별 autovacuum 또는 fillfactor 제안. fillfactor 효과는 EXP-112 값 재사용, 재측정 배제 |
| T2 | claim p95 | 3개 연속 분에서 알림 > 50ms 또는 복구, 지급 > 100ms | claim SQL과 인덱스 검토 제안 |
| T3 | 알림 PENDING 행 수 | 3개 연속 분에서 10,000 초과 | 하네스 조건 발동으로만 기록. 운영 판정 아님. 운영 reschedule/delete 비율 확인 전 claim 용량 제안 금지 |
| T4 | relay lag | 3개 연속 분에서 5,000건 초과 | consumer 용량과 파티션 검토 제안 |
| T5 | 이벤트와 감사 7일 저장량 | 측정 bytes/row 산술 투영이 20GiB 초과 | 파티션 제안. 7일 미만 retention은 ADR-0067 수정 없이 금지 |
| T6 | 복구, 지급 live row | 선형 증가 | 삭제 경로 0건(업무 이력). 조치 미해당, bytes/row와 증가율만 기록 |
| T7 | WAL, CPU | - | 기록만, 판정 미해당 |

- 구현 범위: 이 이슈의 PR은 하네스, 측정, 문서만 포함
  - T1~T5 발동 시 같은 PR에서 스키마를 바꾸지 않고 EXP의 변경 후보로만 기록. 이슈 생성은 메인 담당
  - 미발동 시 현행 유지
- 외삽 금지: 실행 시간이 60분 미만이면 실행 시간과 이유를 기재하고 수치를 60분으로 외삽 금지
  - 7일 저장량만 측정 bytes/row의 산술 투영으로 표기

## 한계 (사전 등록)

- 앱 worker, JVM, Hikari, SMTP 0건. SQL 경로와 DB 비용만 측정
- 감사와 예약 이벤트의 트리거 INSERT 경로 제외(EXP-113이 트리거 비용 측정)
- Kafka 전송과 직렬화 비용 제외. relay는 DB cursor 전진만
- 단일 호스트, 조건당 1회. 비율 차이의 3 run 비겹침 규칙 미적용
- PostgreSQL autovacuum 기본값. EXP-112가 측정한 튜닝 조건은 재실행 배제

## 실행 전 하네스 수정

- 1차 시도 폐기: 지급 outbox가 `settlement_payout_seller_period_active_unique`와 충돌해 일부 클라이언트 중단
  - 같은 `now()` 기간을 쓴 하네스 결함. 지급마다 고유 1초 기간으로 교체
- 2차 시도 폐기: pgbench가 DB와 같은 2 CPU cgroup에서 실행
  - claim p95가 생성기 스케줄링에 오염. 클라이언트 컨테이너를 분리한 뒤 3차를 본표로 사용
- 두 시도는 60분을 채우지 않았고 본표에 미포함

## 결과

### 실행 조건

- 기간: 2026-12-02 11:46:49Z ~ 12:47:32Z, 60분
- 쓰기: 1,000 outbox writes/s. 전 workload 실패 트랜잭션 0건
- 시작 load1 4.35, 종료 load1 3.37
- `atlasexp` 라벨: 자체 DB와 client 2개, 다른 라벨 0건
- DB CPU: 평균 53.8%, 최대 98.0%(2 CPU 한도)
- client CPU: 평균 4.6%, 최대 8.4%. 생성기 포화 아님
- WAL: 8.68GB, 8.68GB/h, outbox write당 약 2.4KB
- relay lag: 최대 355건
- 알림 PENDING: 최대 57,915, 종료 57,893, FAILED 0건

### outbox별 60분 비용

| outbox | 쓰기/s | live | dead(종료) | dead/live 중앙값 | dead/live 최대 | 크기 MiB | INSERT | UPDATE | HOT | DELETE | autovacuum |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `account_notification_outbox` | 200 | 57,893 | 0 | 0.27 | 0.63 | 16.3 | 562,077 | 1,128,747 | 0.0% | 504,184 | 61 |
| `payment_recovery_job` | 200 | 718,854 | 63,714 | 0.10 | 0.24 | 194.6 | 718,854 | 2,156,562 | 32.5% | 0 | 25 |
| `settlement_payout_dispatch_outbox` | 100 | 360,793 | 30,596 | 0.11 | 0.24 | 251.5 | 360,793 | 721,586 | 0.0% | 0 | 25 |
| `order_inventory_event` | 400 | 1,368,350 | 6,790 | 0.00 | 0.01 | 285.6 | 1,439,904 | 0 | 0.0% | 0 | 17 |
| `domain_audit_event` | 100 | 324,117 | 2,742 | 0.01 | 0.02 | 171.6 | 359,895 | 0 | 0.0% | 0 | 16 |

- dead/live 중앙값과 최대는 10분 이후 48개 분 표본
- 알림 종료 dead 0은 마지막 표본 직전 autovacuum 실행 결과. 중앙값과 최대를 함께 판단
- `n_tup_ins`는 롤백 INSERT 미포함(서브트랜잭션 롤백). dead 최대에 롤백 흔적 반영

- dead tuple 비율은 `n_dead_tup / n_live_tup`. 최대는 10분 이후 표본만
- HOT 비율은 `n_tup_hot_upd / n_tup_upd`
- 크기는 테이블과 인덱스 합(`pg_total_relation_size`)

### 10분 간격 시계열

| 분 | notif | recovery | payout | event | audit | relay lag |
|---:|---:|---:|---:|---:|---:|---:|
| 0 | 0 / 0.0% / 0 | 0 / 0.0% / 0 | 0 / 0.0% / 0 | 0 / 0.0% / 0 | 0 / 0.0% / 0 | - |
| 10 | 27,860 / 7.3% / 9 | 125,518 / 2.3% / 34 | 63,374 / 1.7% / 44 | 239,348 / 0.1% / 49 | 56,569 / 1.0% / 30 | 96 |
| 20 | 42,606 / 38.3% / 12 | 251,496 / 6.5% / 68 | 126,826 / 6.0% / 88 | 479,448 / 0.4% / 99 | 112,697 / 0.8% / 60 | 1 |
| 30 | 50,957 / 13.5% / 14 | 378,683 / 14.4% / 103 | 190,380 / 13.5% / 133 | 722,098 / 0.4% / 150 | 171,156 / 0.4% / 90 | 59 |
| 40 | 55,261 / 40.9% / 15 | 504,258 / 4.4% / 137 | 254,426 / 4.1% / 177 | 964,838 / 0.7% / 200 | 228,792 / 1.2% / 121 | 48 |
| 50 | 57,242 / 27.4% / 16 | 634,431 / 6.2% / 171 | 318,573 / 5.6% / 222 | 1,207,262 / 0.8% / 254 | 286,144 / 1.6% / 152 | 318 |
| 57 | 57,893 / 0.0% / 16 | 718,854 / 8.9% / 195 | 360,793 / 8.5% / 251 | 1,368,350 / 0.5% / 286 | 324,117 / 0.8% / 172 | 279 |

- 표기: live 행 수 / dead 비율 / 테이블과 인덱스 합 MiB
- 57분은 종료 직전 마지막 분 표본. 실행 시간은 60분
- 알림 live는 reschedule 누적, dead는 DELETE와 UPDATE churn으로 두 값의 곡선 분리

### claim, relay, 자원

| 항목 | 값 |
|---|---|
| claim p50/p95/p99 (알림) | 0.655 / 3.207 / 17.792 ms |
| claim p50/p95/p99 (복구) | 0.342 / 1.143 / 2.737 ms |
| claim p50/p95/p99 (지급) | 1.511 / 4.025 / 9.293 ms |
| claim 표본 수 (알림/복구/지급) | 36,001 / 35,794 / 17,977 |
| relay lag 최대 / 종료 | 355 / 279 |
| 알림 PENDING 최대 / 종료 | 57,915 / 57,893 |
| WAL | 8.68GB, 8.68GB/h, write당 2.4KB |
| DB CPU 평균 / 최대 | 53.8% / 98.0% |
| client CPU 평균 / 최대 | 4.6% / 8.4% |
| 실패 트랜잭션 | 0건 |

- claim probe는 production claim 문장만 실행. p95는 동시 쓰기 1,000/s 아래 값
- max 169.7ms(알림)와 p99 17.8ms의 큰 차이는 autovacuum, checkpoint 순간 추정, 원인 미확정

### 판정

- T1: 하네스 조건에서 발동. 운영 판정 아님
  - 10분 이후 48개 표본 중 32개가 0.2 초과, 최장 연속 13분, 중앙값 0.27, 최대 0.63
  - 의존: 알림 믹스의 30% reschedule 스트레스 값. 운영 기본 reschedule 비율에서 같은 dead 비율인지는 운영 게이트(운영 비율 확인 전 구현 금지)
  - 기본 autovacuum(autovacuum 61회)이 200/s churn을 0.2 아래로 유지하지 못한 시간대 확인
  - 복구와 지급은 미발동: 중앙값 0.10과 0.11, p95 0.21, 최대 0.24, 최장 연속 1분
  - 이벤트와 감사는 미발동: 최대 0.01과 0.02
  - 첫 10분은 판정 구간 제외. 워밍업 transient 최대는 알림 4.18, 복구 1.21, 지급 1.20
- T2 미발동: claim p95 알림 3.2ms, 복구 1.1ms, 지급 4.0ms. 임계 50/100/100ms 아래
- T3: 하네스 조건에서 발동, 운영 판정 아님
  - 관측: 알림 PENDING이 3분에 10,000을 넘고 55분 연속 초과, 최대 57,915
  - 산술: 하네스가 enqueue 200/s, delete 140/s, reschedule 30%로 설계해 관측 순증은 시간에 따라 감소; +60/s 상수 아님
  - 해석 금지: 이 값은 claim 용량 부족의 운영 근거 아님. 실제 reschedule/delete 비율은 운영 게이트(운영 비율 확인 전 claim 용량 제안 금지)
  - 운영 비율 확인 전 claim 용량·배치 제안 금지
- T4 미발동: relay lag 최대 355건. 임계 5,000건 아래
- T5 발동: 이벤트 46.9GiB + 감사 28.2GiB = 7일 투영 75.0GiB. 임계 20GiB 초과(기존 49.3 + 29.6 = 78.9GiB는 57분 분모로 5.3% 높음)
  - 조건: 1,000 outbox writes/s와 측정 bytes/row의 산술 투영. 운영 쓰기량이 다르면 재계산 대상
- T6 기록: 복구 +718,854행, 지급 +360,793행, 삭제 경로 0건(업무 이력), 조치 미해당
- T7 기록: WAL 8.68GB/h, DB CPU 평균 53.8%. 판정 미해당

### 보존 비용 투영

| 대상 | 완료 처리 | 종료 행 | bytes/row | 7일 행 또는 증가(60분 기준) | 7일 크기(60분 기준) |
|---|---|---:|---:|---:|---:|
| `account_notification_outbox` | DELETE | 57,893 | - | 선형 아님 | 16.3MiB(종료 크기) |
| `payment_recovery_job` | 보존 | 718,854 | 284 | +120,960,000 | 32.0GiB |
| `settlement_payout_dispatch_outbox` | 보존 | 360,793 | 731 | +60,480,000 | 41.2GiB |
| `order_inventory_event` | 보존 | 1,368,350 | 208 | +241,920,000 | 46.9GiB |
| `domain_audit_event` | 보존 | 324,117 | 500 | +60,480,000 | 28.2GiB |

- bytes/row는 종료 테이블+인덱스 크기를 누적 INSERT로 나눈 값(롤백 INSERT 제외)
- 7일 행 = 쓰기/s × 604,800s, 7일 크기 = 7일 행 × bytes/row. 7일 실행 아님
- 기존 33.6 / 43.4 / 49.3 / 29.6GiB는 57분 표본으로 나눈 분당 증가율을 60분에 적용한 값으로 `60/57 = 1.0526`배(약 5.3%) 과대
- 60분 기준 재계산: 복구 `120,960,000 × 284 = 34.30GB = 32.0GiB`, 지급 `60,480,000 × 731 = 44.21GB = 41.2GiB`, 이벤트 `241,920,000 × 208 = 50.32GB = 46.9GiB`, 감사 `60,480,000 × 500 = 30.24GB = 28.2GiB`
- 알림은 DELETE로 562,077 INSERT 뒤에도 16.3MiB. 7일 선형 증가 아님
- 복구와 지급 7일 값은 retention이 아니라 삭제 없는 이력의 증가량
- 이벤트+감사 7일 합계 75.0GiB가 T5 근거. 1,000 writes/s 가정의 산술 투영이며 운영 쓰기량과 다르면 재계산

### 제안 (이 PR에서 미구현)

- 알림 outbox: 테이블별 autovacuum 강화 제안
  - 근거: 하네스 조건의 T1. 30% reschedule 스트레스에서 기본 autovacuum이 dead 비율을 0.2 아래로 유지하지 못한 구간 확인
  - 운영 기본 reschedule 비율에서 같은 현상인지는 운영 게이트(운영 비율 확인 전 구현 후보로만 기록)
  - fillfactor는 후보 제외: claim과 reschedule이 `available_at`(부분 인덱스 키)을 바꿔 HOT 불가. EXP-112의 fillfactor 결과를 재사용
  - 구현 시 별도 변경과 마이그레이션. 이 PR은 측정만
- 이벤트와 감사 로그: `occurred_at` 범위 파티션 제안
  - 근거: T5 발동, 1,000 writes/s 가정의 7일 투영이 20GiB 초과. 운영 쓰기량과 다르면 재계산
  - `order_inventory_event`는 7일 이상 보존 유지(ADR-0067). 파티션 detach도 7일 경계 위에서만
  - 비용: PK와 `UNIQUE (workflow_id, aggregate_version)`가 파티션 키를 포함해야 하는 스키마 변경. 전역 유일성 약화 위험 검토 대상
  - `domain_audit_event` retention 기간은 ADR-0102에 미정. 기간 결정은 별도 ADR
- claim 용량: 후보 제외
  - T3는 하네스 설계상 관측 순증은 시간에 따라 감소; +60/s 상수 아님인 값. 운영 근거 아님
  - 실제 reschedule/delete 비율 확인 전 제안 금지
- 7일 미만 retention: ADR-0067 수정 없이는 금지. 이번 결과로 제안 0건

### 한계

- 단일 호스트 1회 실행, 3 run 비겹침 규칙 미적용, 절대값을 이 환경의 하한이나 상한으로만 사용
- 앱 worker, JVM, Hikari, SMTP, Kafka 전송 제외. SQL과 DB 비용만
- 감사와 예약 이벤트의 트리거 INSERT 경로 제외(EXP-113이 트리거 비용 측정)
- 알림 reschedule 30%는 실패 스트레스 값. 정상 실패율의 대표값 아님
- 감사 payload는 합성 JSON으로 실제 감사 행 크기와 차이 소지
- 7일 저장량은 측정 bytes/row의 산술 투영. 7일 실행 아님
- 롤백 INSERT는 plpgsql subtransaction으로 재현. 앱의 statement 실패 롤백과 세부 경로가 다름

## 후속 결정

- [ADR-0128](../02-decisions/adr/ADR-0128-outbox-autovacuum-and-partition-decision.md): 알림 outbox 테이블별 autovacuum과 이벤트·감사 파티션을 보류
- 근거: 30% reschedule는 스트레스 값이며 운영 비율 0건, T1은 그 조건에서만 발동, fillfactor는 `available_at` 부분 인덱스 갱신으로 HOT 불가
- 재검토: 운영 10분 window dead/live 3연속 > 0.2와 reschedule 비율 확인, 또는 7일 보존을 유지하는 파티션 retention ADR 개정

## 정정

- 정정 전 `44.31GB`는 731 bytes/row × 60,480,000의 반올림 오기; 현재 `44.21GB`
