# ADR-0128: outbox autovacuum과 파티션 보류

- 상태: ✓ 확정(보류) — 운영 비율 미확보, 기본값 유지
- 날짜: 2026-12-04
- 관련: [#970](https://github.com/Neo1228/ATLAS/issues/970), [ADR-0067](ADR-0067-event-log-kafka-relay.md), [ADR-0102](ADR-0102-account-notification-outbox-and-audit-stream.md), [ADR-0105](ADR-0105-audit-table-append-only-guards.md)
- 근거 실험: [EXP-147](../../03-experiments/EXP-147-outbox-bloat-retention-60m.md), [EXP-112](../../03-experiments/EXP-112-queue-wakeup-lock-crossdb-alternatives.md)

## 결정

**알림 outbox 테이블별 autovacuum과 이벤트·감사 파티션을 지금 도입하지 않는다.** 현재는 PostgreSQL 전역 autovacuum 기본값과 기존 비파티션 테이블 유지

- `account_notification_outbox`의 테이블별 autovacuum은 운영 reschedule/delete 비율 확인 뒤 재검토
- fillfactor는 후보 제외. claim과 reschedule이 부분 인덱스 키 `available_at`을 바꿔 HOT update 불가
- 이벤트·감사 로그 파티션은 [ADR-0067](ADR-0067-event-log-kafka-relay.md)의 7일 재생 전제와 [ADR-0102](ADR-0102-account-notification-outbox-and-audit-stream.md)의 retention 정책(결정 전)을 바꾸지 않고 미도입
- 이 결정으로 migration, 테이블 DDL, retention 정책 변경 0건

## 근거

### 운영 비율 0건

EXP-147은 알림 outbox를 200 writes/s, 70% DELETE, 30% reschedule 5초로 60분 측정. 이 30%는 실패를 강제한 스트레스 값이며 운영 기본 비율 아님. 저장소에는 운영 알림 전송 성공률, reschedule 비율, 삭제 비율의 측정값 0건

- T1(dead/live > 0.2)은 48개 표본 중 32개에서 발동, 중앙값 0.27, 최대 0.63
- 같은 창의 autovacuum 61회로도 30% reschedule 구간을 0.2 아래 유지 실패
- 0~30% 사이 어느 비율에서 T1이 발동하는지는 측정 0건
- 따라서 30% 결과를 운영 기본값 근거 사용 금지

운영 대표값 확보 조건은 배포 환경에서 `account_notification_outbox`의 완료, reschedule, 실패 건수와 `n_dead_tup/n_live_tup`를 같은 window로 기록하는 것. 이 ADR은 그 계측을 전제로 한 보류 결정이며, 운영 비율 확인 전 DDL 추가 0건

### autovacuum 후보

| 후보 | 판단 | 이유 |
| --- | --- | --- |
| 알림 outbox `autovacuum_vacuum_scale_factor=0.02` | 보류 | 30% 스트레스에서만 T1 발동, 운영 비율 미확보 |
| fillfactor 75 | 기각 | `available_at` 부분 인덱스 갱신으로 HOT 불가, EXP-112 결과 재사용 |
| 전역 autovacuum 변경 | 기각 | 다른 큐 5종의 A2 실험에서 claim p99 개선 0, 알림 outbox만의 문제로 범위 한정 |

### 파티션 후보

T5는 1,000 outbox writes/s 가정에서 이벤트 49.3GiB, 감사 29.6GiB, 7일 투영 78.9GiB. 이는 산술 투영이며 운영 쓰기량 아님

- 이벤트·감사 테이블의 PK와 파티션 키 불일치로 전역 유일성 약화
- [ADR-0067](ADR-0067-event-log-kafka-relay.md)은 7일 재생 전제, 7일 미만 retention은 ADR 수정 없이 금지
- [ADR-0102](ADR-0102-account-notification-outbox-and-audit-stream.md)의 retention은 결정 전, 파티션 detach·DROP 주기를 정할 근거 0건
- 쓰기량 증가에도 7일 보존과 전역 키를 유지하는 범위에서는 파티션 도입 보류

## 운영 계측

- 알림 outbox 지표: `atlas.account.notification.outbox.dead_tuples`, `live_tuples`, `dead_live_ratio`
- 처리 결과 비율: `atlas.account.notification.outcomes{outcome=...}`(sent, rescheduled, failed 등)
- 위 지표는 DDL·autovacuum 설정 변경 없이 배포 환경의 10분 window 판단에 사용
- gate 정의: 서로 인접한 10분 window 3개(총 30분)의 dead/live 시간평균이 모두 0.2 초과, reschedule 비율은 같은 세 window에서 기록
- 구현: `observability/alerts.yml`의 `notification-outbox-operational-gate` group, `grafana/dashboards/atlas-outbox-gate.json`
- 이 계측만으로 autovacuum·파티션 도입 0건. gate 충족과 reschedule 비율 확인 전 DDL 0건

## 재검토 조건

- 알림 outbox: 인접한 운영 10분 window 3개의 dead/live 시간평균이 모두 0.2를 넘고 reschedule 비율이 함께 확인되면, 알림 테이블만 `scale_factor=0.02`로 측정. 전역 설정과 fillfactor 동시 변경 금지
- gate 표본: `attempts30m >= 30`, `poll_failure=0`, metrics age `< 120s`일 때만 판정. worker 비활성·poll 실패 window는 판정 제외
- 파티션: 운영 쓰기량이 T5 투영에 근접하고, 7일 재생을 유지한 채 detach·DROP 주기를 정하는 ADR-0067과 ADR-0102 개정이 먼저 확정되면 재검토
- 재검토 전 migration과 autovacuum 설정 추가 0건

## 결과

- 이번 결정으로 코드·스키마 변경 0건
- 알림 outbox는 기본 autovacuum으로 유지, 운영 비율 계측과 T1 관측을 후속 조건으로 기록
- 파티션은 7일 보존과 전역 키를 유지하는 한 미도입

## 검증 상태

- 측정: EXP-147 200 writes/s, 70% DELETE, 30% reschedule 5초, 60분, 48 표본
- 계산: T1 발동 32/48, 중앙값 0.27, 최대 0.63; T5 파티션 투영 78.9GiB
- 가정: 30% reschedule는 실패 강제 스트레스 값, 1,000 writes/s 가정
- 설계상 제외: 0~30% 사이 T1 발동 비율, 운영 알림 성공률, reschedule 비율, 삭제 비율
- 운영 게이트: 배포 환경 10분 window dead/live와 reschedule 계측 전 DDL 0건
- 추가 검증: [#970](https://github.com/Neo1228/ATLAS/issues/970), EXP-147
