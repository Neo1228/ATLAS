# outbox-bloat

[EXP-147](../../docs/03-experiments/EXP-147-outbox-bloat-retention-60m.md) 하네스. outbox 5종을 실제 마이그레이션 스키마와 production SQL 경로로 60분 실행, bloat와 보존 비용, claim p95 측정

## 구성

| 파일 | 역할 |
|---|---|
| `run.sh` | 컨테이너 생성, `V1..V12` 적용, 시드, pgbench 5종과 claim probe, relay, 분 단위 지표 |
| `bench.sql` | 계정 시드와 거래 함수. 저장소 repository SQL을 그대로 옮긴 것 |
| `metrics.sql` | `pg_stat_user_tables`, WAL, status별 행 수, relay lag 한 표본 |
| `scripts/*.sql` | pgbench 진입점. `notif_complete/reschedule`, `recovery`, `payout`, `event/audit_insert/rollback`, `probe_*`, `relay_tick` |

- 스키마: `ATLAS-application/src/main/resources/db/migration`의 `V1..V12` 그대로 적용. 벤치 전용 열과 인덱스 0건
- 앱 worker: 미기동
  - `bench.sql`이 `AccountNotificationRepository`, `PaymentRecoveryRepository`, `JdbcPayoutDispatchRepository`, `ReservationEventRepository`의 문장을 복사, 같은 트랜잭션 단위로 실행
  - 감사와 예약 이벤트는 로그 테이블 INSERT 직접 실행. 트리거 경로 비용은 EXP-113 측정값으로 대체

## 실행

```bash
# 60분, 1,000 outbox writes/s (알림 200 / 복구 200 / 지급 100 / 이벤트 400 / 감사 100)
./load-tests/outbox-bloat/run.sh 60

# 20분, 200/s
NOTIF_RATE=40 RECOVERY_RATE=40 PAYOUT_RATE=20 EVENT_RATE=80 AUDIT_RATE=20 \
  ./load-tests/outbox-bloat/run.sh 20

# 20분, 5,000/s
NOTIF_RATE=1000 RECOVERY_RATE=1000 PAYOUT_RATE=500 EVENT_RATE=2000 AUDIT_RATE=500 \
  ./load-tests/outbox-bloat/run.sh 20
```

- `run.sh` 기본 동작: `.omp/scripts/measure-lock.sh acquire outbox-bloat`로 잠금 획득, 종료 시 해제. 하네스 점검은 `SKIP_LOCK=1`
- 원자료: `DATA_DIR`(기본은 실행 환경의 임시 디렉터리)에 잔존, 저장소 미커밋
  - `metrics.log`, workload별 pgbench 출력, probe 로그, `summary.txt`
- `KEEP=1`: 컨테이너 유지. 기본은 종료 시 삭제

## 읽는 법

`metrics.log`는 `|` 구분 한 줄 표본

```text
table|시각|relname|n_live_tup|n_dead_tup|last_autovacuum epoch|-1이면 0건|autovacuum_count|
      table_bytes|index_bytes|total_bytes|n_tup_ins|n_tup_upd|n_tup_hot_upd|n_tup_del
wal|현재 LSN|시작 LSN 차|pg_stat_wal.wal_bytes
db|xact_commit|xact_rollback|blks_read|blks_hit|temp_bytes
notif|status|count
recovery|status|work_stage|count
payout|status|count
relay|lag_events|last_event_seq|updated_at
```

`summary.txt`: workload별 pgbench 요약, WAL 차, claim probe p50/p95/p99/max. claim 지연은 `pgbench --log` 3번째 열(마이크로초) 정렬로 계산

## 조건

- DB: PostgreSQL 18.6, `--cpus 2 --memory 4g`, autovacuum 기본값
- 부하 생성기: 같은 이미지의 pgbench 클라이언트 컨테이너, `--cpus 2 --memory 2g`
  - DB와 다른 cgroup. 생성기가 DB CPU를 나눠 쓰지 않는 구조
- 계정 200,000행. 알림 outbox PK `(account_id, purpose)`에 따라 계정당 목적 2행이 상한
- 알림: 70% DELETE, 30% reschedule 5초. 복구와 지급은 완료 행 미삭제
- 이벤트 5%, 감사 10%: 롤백 INSERT(subtransaction)로 dead tuple 생성
- claim probe: 알림 10/s, 복구 10/s, 지급 5/s로 production claim 문장만 실행. probe도 30초 lease 획득
- relay: 5초마다 최대 500건 소비(2,500/s 용량)

## 한계

- 앱, JVM, Hikari, SMTP, Kafka 전송 제외
- 감사와 예약 이벤트의 트리거 INSERT 경로 제외
- 단일 호스트, 조건당 1회
  - 실행 중 load1과 다른 `atlasexp` 라벨 기록으로 오염 판별
- 7일 저장량은 측정 bytes/row의 산술 투영. 7일 실행 아님
