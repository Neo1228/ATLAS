# EXP-230 EDA P1 shadow 대사와 경로별 승격 판정

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — `알림 100건/s + 감사 100건/s` 일부 시나리오, `duplicate 3,000건 replay`, S/P `S0/P0`
- 상태: 검증 완료, 기본 경로 승격 0건(옵트인 유지)
- 날짜: 2026-12-17
- 관련: [#1361](https://github.com/Neo1228/ATLAS/issues/1361), [#1359](https://github.com/Neo1228/ATLAS/issues/1359), [ADR-0206](../02-decisions/adr/ADR-0206-eda-transition-program-and-boundaries.md), [EDA P1 shadow 대사](../02-decisions/eda-p1-shadow-reconciliation.md), [EXP-189](EXP-189-settlement-projection-distributed.md), [EXP-190](EXP-190-catalog-search-read-model.md), [EXP-191](EXP-191-notification-consumer-group-inbox.md), [D-292](../00-governance/decision-log.md), [D-293](../00-governance/decision-log.md)

## 문제 정의

- P1 기존 이벤트 경로의 독립 shadow 회차와 장애 주입 실측이 없어 Kafka 기본 경로 승격 판단이 유보된 상태
- 이번 회차의 질문: 알림, 감사 경로에서 중복 3,000건 replay, 역순 replay, consumer 중지, 재개, rebalance, broker pause, poison, DLQ replay 뒤 shadow mismatch 0과 불변식이 유지되는가
- 경로별 기본 경로 승격 조건의 실제 결과 판정, 승격하지 않는 경로의 남은 제약과 재검토 조건 기록

## 조건

- 실행 위치: `.local/wt/1361-eda-p1-shadow`, 기준 커밋 `f147617f`, 앱 이미지 `atlas-application:ev-f147617f7ad2`
- 스택: `load-tests/event-platform/c-notification-consumer/scenario.sh` 기반 C 스택, 앱 JVM 2대, consumer JVM 3대(+rebalance용 1대), Kafka KRaft 3 broker, PostgreSQL, Mailpit, Prometheus, Grafana
- P1 overlay: `load-tests/event-platform/p1-shadow/compose.p1.yaml`가 `ATLAS_EVENT_DLQ_METRICS_ENABLED=true`, `ATLAS_EVENT_DLQ_METRICS_INTERVAL=PT5S`, EDA health dashboard 마운트를 추가
- 호스트: macOS arm64, Colima VM 10 CPU/13 GiB, 계정 `50,000`개 seed, `measure-lock.sh acquire p1ev 30` 보유, 실행 전 `run-gate.sh pre p1ev` 통과
- 관측: Prometheus 5초 scrape, Grafana image renderer 1500×500 light theme, 캡처 시각 2026-12-17 12:36:22~12:39:27 KST
- 제한: 단일 호스트, 합성 부하, 운영 최대 처리량 SLO 주장 0건, broker, poison run 시작 호스트 load1 각 28.62, 17.66(run-gate는 유휴 CPU, 잠금 기준 CLEAN), 시간 값은 맥락용, 결론은 건수와 불변식

## 실행 결과

| 시나리오 | 주입, 구성 | 결과 | 게이트, throttle |
|---|---|---|---|
| duplicate 3,000 | 알림 1,000건 처리 뒤 같은 record를 3회 재발행 | 메일 1,000, 중복 0, 누락 0, inbox `DONE` 1,000, duplicate outcome `+3,000`, failed 0 | CLEAN, `THROTTLED` ratio 0.054 |
| 역순 replay | 처리 완료 알림 1,000건과 감사 1,000건을 역순 1회 재발행 | 메일 1,000, 중복 0, 누락 0, inbox `DONE` 알림, 감사 각 1,000, 추가 시도 0 | CLEAN, `THROTTLE_OK` ratio 0.004 |
| consumer 중지, 재개 | 알림 100/s + 감사 100/s 20초 중 consumer-2, 3을 8초 중지 후 재개 | 메일 2,000, 중복 0, 누락 0, inbox `DONE` 각 2,000, 추가 시도 0 | CLEAN, `THROTTLE_OK` ratio 0.015 |
| rebalance | 알림 100/s + 감사 100/s 40초 중 consumer-3 정지, consumer-4 기동 | 메일 4,000, 중복 0, 누락 0, failed 0, 마지막 assignment 63.2초 후 | CLEAN, ratio 0.051 |
| broker pause | 알림 100/s + 감사 100/s 40초 중 `kafka-2` 20초 중지 | 메일 4,000, 중복 0, 누락 0, failed 0, drain 0.3초 | CLEAN, `THROTTLE_OK` ratio 0.024 |
| poison, DLQ replay | 정상 3,000건 사이 깨진 payload 2건 + 없는 계정 3건 주입, 계정 생성 뒤 DLQ 3건 replay | DLQ 5건, replay 3건, 메일 3,003(정상 3,000 + replay 3), 계정별 poison 메일 `[1, 1, 1]`, 중복 0, 누락 0, failed 3 | CLEAN, `THROTTLE_OK` ratio 0.003 |

### 관측 지표

- `atlas_event_dlq_records{topic="atlas.notification.events"}=5`, `atlas_event_dlq_oldest_age_seconds{topic="atlas.notification.events"}=72`(snapshot 시점), 나머지 허용 topic DLQ 0
- `atlas_notification_relay_oldest_pending_age_seconds=0`, `atlas_domain_audit_relay_oldest_lag_seconds=0`
- `atlas_notification_consumer_outcomes_total` 합계 26,505
- 알림 consumer 종단 지연 p99: 실패 시나리오 포함 5분 창 11.12초(steady peak 판정 아님, prior clean peak EXP-191 H4 10초 기준 61.6, 60.4초 유지)

## 경로별 shadow 대사와 승격 판정

| 경로 | shadow 대사, 장애 결과 | 판정 | 남은 제약, 재검토 조건 |
|---|---|---|---|
| 알림, 감사 | 이번 회차 duplicate 3,000, 역순 1,000, consumer 중지, 재개, rebalance, broker pause, poison, DLQ replay에서 mismatch 0, 중복 0, 누락 0 | 옵트인 유지, 기본 경로 승격 0건 | EXP-191 clean peak의 전달 p99 10초 기준 초과(61.6, 60.4초), H9 처리량, probe 미통과, burst 120초 초과. 같은 부하에서 H4, H9와 burst를 다시 통과해야 승격 후보 |
| 정산 투영 | EXP-189 F1~F4: duplicate 3,000, 역순 7,900, consumer 90초 중지, broker 120초 중지에서 판매자 불일치 0, drift 0 | 옵트인 유지, 기본 경로 승격 0건 | ADR-0167 기본 경로 전환 검토 조건(WAL 부피, 투영 DB 용량, 원본 조회 p95 50ms 초과 15분 등) 미충족. 옵트인 경로와 rollback은 유지 |
| 상품 검색 | EXP-190 H4, H5: duplicate 500, 역순 12,980, broker 55.6초 중지, indexer 중지에서 저장소 불일치 0 | 옵트인 유지, 기본 경로 승격 0건 | EXP-190 H2 검색 p95 100ms, H1 쓰기 영향 기준 미통과, 기본 경로 승격 금지 유지 |
| 예약 이벤트 | `ReservationEventReadIntegrationTest`(xmin-safe read, quarantine lease token fencing), `ReservationEventKafkaIntegrationTest`(publish 실패 cursor 유지, 재시도 무손실), `ReservationEventConsumerContractIntegrationTest`(commit order, group 독립 cursor), `ReservationEventTriggerIntegrationTest`(상태 변경당 1 event, 연속 version) 통과. Kafka consumer 기본 경로 0건 | 옵트인 유지, 기본 경로 승격 0건 | 운영 consumer와 shadow 관측 회차 미도입. lease 만료, fencing, 중복, 역전 회차를 갖춘 소비자 경로가 생긴 뒤 P1 승격 후보 |

- 모든 경로 기본값 변경 0건, Kafka relay, projection, consumer 기존 opt-in flag와 rollback 경로 유지
- 이번 역순 replay: 처리 완료 record 역순 재전송 시험, 신규 미처리 event 순서 역전 수렴은 EXP-189 F2(7,900건), EXP-190(12,980건) 담당

## GUI 증거

- Grafana `atlas-eda-health` panel 4 `DLQ oldest record age`: 2026-12-17 12:36:22~12:39:27 KST, DLQ notification record 나이가 증가하는 실제 화면
  - ![eda-dlq-oldest-age](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1371/eda-dlq-oldest-age.png)
  - sha256 `2bc393ce423ca04fc14ddd64121c92161ff35837422f22b2d2462918b3ac4a79`
- Grafana `atlas-eda-health` panel 5 `DLQ records`: 같은 시간 범위, notification DLQ 5건이 유지되는 실제 화면
  - ![eda-dlq-records](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1371/eda-dlq-records.png)
  - sha256 `3ba4ef73278f76c0155e22fee06cdb0d90f8cb5aa4134ab25f86a6bf77a828b5`
- 생성 명령:
  - `RENDER_WIDTH=1500 RENDER_HEIGHT=420 RENDER_THEME=light EV_GRAFANA_PORT=23000 bash load-tests/evidence/render-panel.sh atlas-eda-health 4 1797478582000 1797478767000 <out>`
  - 같은 명령에서 panel 5와 시간 범위를 사용해 2장 캡처
- lag p99 패널 capture: `evidence-check.py` 좌우 빈 구간 기준 미통과로 게시 0건, 수치는 위 관측 지표의 Prometheus query 결과

## 재현

```sh
bash .omp/scripts/measure-lock.sh acquire p1ev 30
cd .local/wt/1361-eda-p1-shadow
TAG=p1ev bash load-tests/event-platform/p1-shadow/run.sh up f147617f
TAG=p1ev bash load-tests/event-platform/p1-shadow/run.sh round
# Grafana panel 4, 5 capture
TAG=p1ev bash load-tests/event-platform/p1-shadow/run.sh down
bash .omp/scripts/measure-lock.sh release p1ev
```

- 원자료: `.local/out/p1ev/round/`의 `dup.json`, `p1-reverse.*`, `p1-stop-resume.*`, `rebalance.json`, `broker.json`, `poison.json`, `p1-metrics.txt`, `actuator-p1-metrics.txt`
- 테스트: `./gradlew :Atlas-application:test --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.ModularDataOwnershipTest'` 통과, `observability/test-alert-rules.sh` 통과
- PR: [#1371](https://github.com/Neo1228/ATLAS/pull/1371)

## 한계

- 단일 호스트, 합성 계정, 이벤트, consumer thread 1, 100/100 도착률 조건, 운영 규모, 다중 호스트, 최대 처리량 성능 주장 0건
- rebalance, dup run: `THROTTLED`(ratio 0.054, 0.051) 표시, 컨테이너 CFS quota 효과 시간 값 포함, 건수, 불변식 판정 영향 0건
- broker pause run: 시작 호스트 load1 28.62로 시간 값 오염 가능성, counts 불변식만 판정 사용
- P1 shadow 회차: C 스택 알림, 감사 신규 측정, 정산, 검색, 예약 기존 실험, 통합 시험 결과 재사용, 네 경로 동시 단일 스택 실측 0건
