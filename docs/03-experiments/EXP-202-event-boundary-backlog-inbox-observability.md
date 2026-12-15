# EXP-202 이벤트 경계 backlog와 inbox 관측성 검증

- 상태: 검증 완료
- 날짜: 2026-12-15
- 관련: [#1303](https://github.com/Neo1228/ATLAS/issues/1303), [ADR-0181](../02-decisions/adr/ADR-0181-event-boundary-backlog-inbox-observability.md), [D-274](../00-governance/decision-log.md)
- 선행: [EXP-191](EXP-191-notification-consumer-group-inbox.md), [EXP-201](EXP-201-external-io-transaction-boundary.md)

## 목적

- 감사 relay cursor 뒤 backlog 이벤트 수, oldest age, xmin horizon stalled seconds를 실제 app metric으로 확인
- event_inbox CLAIMED, DONE, 만료 lease, oldest age를 실제 app metric으로 확인
- 새 Prometheus alert rule과 Grafana panel이 운영 경계 상태를 표시하는지 검증

## 조건

- evidence stack: `load-tests/evidence/stack.sh`, app commit `d98e2a7ed9`, overlay `load-tests/evidence/compose.event-health.yaml`
- app 환경: `ATLAS_SCHEDULING_ENABLED=false`, `ATLAS_NOTIFICATION_RELAY_ENABLED=true`, `ATLAS_NOTIFICATION_CONSUMER_ENABLED=true`, `ATLAS_NOTIFICATION_BOOTSTRAP_SERVERS=127.0.0.1:1`, `ATLAS_OBSERVABILITY_DATABASE_SIGNALS_ENABLED=false`
- seed 시각: 2026-12-15 22:47:30 KST 부근
- seed: `domain_audit_event` 3행(occurred_at 8분, 5분, 2분 전), `event_inbox` 3행(CLAIMED 5분 전 1행, CLAIMED 현재 1행, DONE 3분 전 완료 1행)
- 관측: `/actuator/prometheus` scrape 후 Grafana 12.1.1 image renderer, 1600x520 light theme

## 결과

### metric 값

| metric | 값 |
|---|---:|
| `atlas_domain_audit_relay_lag_events` | 3 |
| `atlas_domain_audit_relay_oldest_lag_seconds` | 498.056 |
| `atlas_domain_audit_relay_stalled_seconds` | 0 |
| `atlas_event_inbox_claimed` | 2 |
| `atlas_event_inbox_done` | 1 |
| `atlas_event_inbox_expired_leases` | 1 |
| `atlas_event_inbox_oldest_claimed_age_seconds` | 318.055 |
| `atlas_event_inbox_oldest_done_age_seconds` | 198.048 |

- 감사 backlog 3건과 가장 오래된 이벤트 약 8분 경과가 panel에 표시
- inbox CLAIMED 2건 중 5분 경과 1건이 lease 30초를 넘어 expired 1건으로 집계
- seed 시점에 오래 열린 transaction이 없어 stalled seconds 0 유지

### 검증

- `./gradlew :Atlas-application:test --tests 'com.atlas.application.NotificationEventKafkaIntegrationTest'` → BUILD SUCCESSFUL (20s)
- `bash observability/test-alert-rules.sh` → SUCCESS: 33 rules, alert test 2개 포함
- `evidence-check.py` 4장 통과

## GUI 캡처

- panel 13 `Domain audit relay: lag events`: epoch 1797342440~1797342460, `evidence/pr-<PR>/event-health-panel13.png`, sha256 `f38aafe52b93a519f0bbf3ca9283bdfd6333a92121b08003c6895f1191a2993a`
- panel 14 `Domain audit relay: oldest lag and stalled seconds`: epoch 1797342396~1797342499, `evidence/pr-<PR>/event-health-panel14.png`, sha256 `a449a6ae4227307b162328257d28af3561142dbd4720b03c68006a2d167bd3f1`
- panel 15 `Event inbox: claimed, done, expired leases`: epoch 1797342402~1797342505, `evidence/pr-<PR>/event-health-panel15.png`, sha256 `61aa66b741abe008bce05630ef0cb9b59876f1e45e8a91e7731cc21ec8118fc3`
- panel 16 `Event inbox: oldest claimed and done age`: epoch 1797342439~1797342509, `evidence/pr-<PR>/event-health-panel16.png`, sha256 `85e66329e683fcf98c9ef9fca3fc9442a96293268b6097f658136b2b42ee3839`
- 게시 경로: PR 생성 뒤 `evidence/pr-<PR번호>/`에 게시하고 PR 본문에 연결

## 실행 명령

- stack: `EV_COMPOSE_FILES=load-tests/evidence/compose.event-health.yaml load-tests/evidence/stack.sh up ev1303 d98e2a7ed9`
- seed SQL: `stack.sh psql ev1303 -c "INSERT INTO domain_audit_event(...) VALUES (...); INSERT INTO event_inbox(...) VALUES (...);"`
- metric 확인: `curl -fsS http://127.0.0.1:28181/actuator/prometheus | grep -E 'atlas_(domain_audit|event_inbox)'`
- capture: `RENDER_WIDTH=1600 RENDER_HEIGHT=520 RENDER_THEME=light load-tests/evidence/render-panel.sh atlas-incident-local 13 1797342440 1797342460 event-health-panel13.png`
- test: `./gradlew :Atlas-application:test --tests 'com.atlas.application.NotificationEventKafkaIntegrationTest' --console=plain`
- alert test: `bash observability/test-alert-rules.sh`

## 한계

- seed한 backlog 상태로 metric과 화면을 검증했고 Kafka broker 장애와 rebalance 동시 측정 0건
- alert 임계 300초·5분은 ADR-0179 K2 문구와 기존 운영 규칙에 맞춘 가정값이고 운영 관측 기간 보정 0회
- gauge query를 Prometheus scrape 시점에 실행하므로 대규모 감사·inbox 행 수에서 query 비용 추가 측정 대상
