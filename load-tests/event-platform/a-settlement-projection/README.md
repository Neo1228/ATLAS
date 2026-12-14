# 시나리오 A: 정산 조회 투영 실험 하네스

이슈 [#1250](https://github.com/Neo1228/ATLAS/issues/1250), 상위 [#1249](https://github.com/Neo1228/ATLAS/issues/1249). 판정과 수치는 [EXP-189](../../../docs/03-experiments/EXP-189-settlement-projection-distributed.md), 결정은 [ADR-0167](../../../docs/02-decisions/adr/ADR-0167-settlement-projection-event-driven.md)

모든 실행은 Docker, 호스트 설치 0건. 스택을 띄우기 전에 `bash .omp/scripts/measure-lock.sh acquire <tag> <분>`과 `guard <tag>`, 끝나면 컨테이너를 내리고 `release`

## 구성

| 경로 | 역할 |
|---|---|
| `compare/` | 질문 3: A0h/A0/A1/A2/A3/A4를 같은 가정 부하로 교대 측정(PostgreSQL 컨테이너 1개, 템플릿 DB 복사) |
| `compose.a.yaml` | 실스택 overlay: 투영 JVM 2대, 투영 PostgreSQL, topic 생성, 원본 앱 relay 설정 |
| `e2e.sh` | 실스택 하네스: 시드·backfill, 부하, 조회, 정합 검증, 장애 주입 |
| `projection-read.js` | k6 조회 부하(50건/s, 판매자 편중) |
| `dashboards/atlas-a-projection.json` | Grafana 대시보드(uid `atlas-a-projection`) |
| `prometheus.a.yml` | 투영 JVM과 kafka-exporter 수집 설정 |

## 비교 하네스(`compare/`)

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@25
OUT=$ATLAS_LOCAL/out/eva/cmp JOURNALS=500000 bash load-tests/event-platform/a-settlement-projection/compare/run.sh up
OUT=$ATLAS_LOCAL/out/eva/cmp bash load-tests/event-platform/a-settlement-projection/compare/run.sh cells
OUT=$ATLAS_LOCAL/out/eva/cmp bash load-tests/event-platform/a-settlement-projection/compare/run.sh summary
bash load-tests/event-platform/a-settlement-projection/compare/run.sh down
```

- 마이그레이션은 앱의 V1~V41을 그대로 적용(암 스키마는 `run.sh`의 `arm_ddl`)
- 원자료(pgbench 트랜잭션 로그)는 `OUT`에만 보관, 저장소 반입 0건

## 실스택 하네스(`e2e.sh`)

```sh
cd $ATLAS_LOCAL/wt/1249-a-run   # Colima는 $HOME 아래 checkout만 bind mount 가능
export TAG=eva COMMIT=<sha> JAVA_HOME=/opt/homebrew/opt/openjdk@25
E=load-tests/event-platform/a-settlement-projection/e2e.sh
bash $E up && bash $E seed && bash $E enable
bash $E load 100 180 steady && bash $E verify steady      # H2, H3
bash $E reads 120 50 reads                                # H1
bash $E dup 2000 && bash $E verify dup                    # F1
bash $E reverse 20 && bash $E verify reverse              # F2
bash $E stop-consumers; bash $E load 100 90 gap; bash $E start-consumers; bash $E verify consumers  # F3
bash $E stop-broker 2; bash $E load 100 120 broker; bash $E start-broker 2; bash $E verify broker   # F4
bash $E load 300 60 burst 16 && bash $E verify burst      # F5(분개 300/s = 항목 1,200/s)
bash $E down
```

- 원본 트리거는 `enable`로만 켬(V41은 꺼진 상태로 생성)
- 항목 backfill: 원본 항목을 `COPY`로 투영 DB에 옮기고 합계 표를 SQL로 계산(이벤트 경로 밖의 일회성 적재)
- 판정 값은 `verify` 출력의 `differing_lines`(판매자별 원본 대 투영 비교)와 `drift_rows`

## 켜는 절차(운영 관점)

1. 투영 JVM과 투영 DB 기동, topic 생성(12 partition, RF 3)
2. 원본 앱에 `atlas.settlement.entry-event-relay.enabled=true`와 bootstrap servers 설정
3. `ALTER TABLE settlement_entry ENABLE TRIGGER settlement_entry_event_capture`
4. 트리거를 켜기 전 항목은 backfill(위 `COPY` 절차)
5. 롤백: 트리거 `DISABLE`, relay 끔, `scripts/db/rollback/V41__undo_settlement_entry_event_outbox.sql`
