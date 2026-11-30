# EXP-130: 운영 SLO 경보, 동기 복제 장애 조치, 원격 PITR 복구를 수치로 검증한다

- 상태: 사전 등록 완료. Prometheus 규칙 고정 입력 시험은 확인됨. SyncRep 장애 조치의 호스트 시간 측정과 실제 off-host 백업/PITR 측정은 아직 수행하지 않음.
- 날짜: 2026-11-30
- 관련: [#796](https://github.com/Neo1228/ATLAS/issues/796), [ADR-0121](../02-decisions/adr/ADR-0121-ops-resilience-slos-and-recovery.md), [운영 절차](../operations-guide.md#운영-경보복제-장애-조치원격-pitr-훈련), D-211, [ADR-0053](../02-decisions/adr/ADR-0053-shared-infra-adoption-gates.md), [EXP-111](EXP-111-ledger-integrity-durability.md)

## 문제

Compose에는 PostgreSQL 18.6, Prometheus 3.5.0, Grafana 12.1.1, postgres-exporter 0.17.1이 있지만 Prometheus alert rule 파일은 없었다. EXP-111은 단일 호스트에서 PITR와 원장 무결성을 검증했으나, WAL archive가 PostgreSQL과 같은 VM 볼륨에 있어 호스트 유실 보호를 입증하지 못했고 SyncRep 장애 전환도 측정하지 않았다. 이 실험은 운영 지표와 두 가지 복구 경로의 RPO/RTO를 분리해 판정한다.

## 숫자와 판정 기준 사전 등록

측정은 에이전트 간 공유 호스트 잠금이 풀리고 부모가 명시적으로 측정 창을 부여하기 전에는 실행하지 않는다. 정합성·규칙 fixture 검사는 부하 시간 측정이 아니므로 별도로 실행할 수 있다. 모든 복구 원자료는 저장소 밖에 둔다.

| 시나리오 | 입력·주입 | 사전 등록 목표 | 판정 |
|---|---|---|---|
| HTTP availability SLO | 60 요청/분, 10분. 5분 이동 창에서 5xx가 5건/분 이상인 장애를 주입하고 정상 요청으로 복귀 | 30일 가용성 목표 ≥99.9%. 5분 SLI <99.9%가 2분 유지되면 발화, 조건 회복 후 5분 유지 뒤 해제. 스크랩 대상 중단은 2분 뒤 발화 | 실제 장애로 Prometheus `ALERTS` 상태 전이 시각 기록. 현재 확인은 `promtool test rules`의 결정적 시계열 주입뿐이며 Compose에서 실제 target을 중단한 실측은 아님 |
| SyncRep 장애 전환 | PostgreSQL 18.6 주 노드 + 동기 standby 2개, `FIRST 2`와 `synchronous_commit=on`; 고유 ID가 있는 원장 쓰기 1,000건을 20건/초로 승인 확인한 뒤 주 노드 종료 | 양 standby가 동기 상태일 때 승인된 쓰기 RPO=0건, 주 노드 상실부터 승격 후 새 쓰기 성공까지 RTO ≤30초. 동기 standby 수 <2이면 1분 뒤 발화, 수가 복구된 뒤 2분 유지 후 해제 | 승격 후 새 주 노드에 승인된 1,000개 ID와 새 주 노드의 원장를 대조. 승인 ID 누락 0건이어야 함. DB 장애 조치와 수치는 측정 잠금 대기 |
| 원격 백업/PITR | base backup + WAL archive를 **DB와 다른 failure domain**에 저장. 합성 ledger 1,000건을 20건/초로 쓰고, 확인된 PITR 시각 이후 파괴적 변경을 넣음. 계획상 archive switch ≤45초, 원격 저장 완료 지연 ≤15초 | RPO ≤60초(두 지연의 합), 복구 승격 RTO ≤120초, 복원 후 ledger audit 위반 0건. RTO는 복원 시작부터 읽기·쓰기 가능한 승격과 audit 종료까지 별도 기록 | 원격 저장 대상이 확인되고 실제 동일 물리/가상 호스트 장애 도메인 밖임을 입증하기 전까지 미측정·미완료. 같은 VM bind/named volume은 실패 |

이 수치는 실험 목표이며 production SLA 또는 이미 달성한 결과가 아니다. 30일 availability는 HTTP request counter의 30일 rolling 비율이고, 5분 rule은 빠른 burn 감지다. 30일 counter가 아직 없으면 대시보드 SLI는 빈 값으로 둔다(0%로 해석하지 않음).

## 가설과 반증 조건

| # | 가설 | 반증 조건 | 지표 |
|---|---|---|---|
| H1 | 99.9% 30일 availability / 5분 burn 규칙은 5xx 장애에서 2분 안에 발화하고 정상 복귀 뒤 5분 유지한 다음 해제한다 | 한 상태가 예상 시각 범위를 벗어나거나 정상 트래픽에서 발화 | SLI, alert state·시각 |
| H2 | exporter의 동기 standby 수가 2 미만이면 1분 뒤 경보하며, 두 standby 복구 뒤 2분 유지 후 해제한다 | count 0/1 장애가 탐지되지 않거나 복구 뒤 경보가 남음 | 동기 standby count, alert state |
| H3 | 두 standby를 요구하는 synchronous commit은 장애 조치 때 승인 ledger write를 0건 잃고 30초 안에 새 primary에서 쓰기를 재개한다 | 확인한 승인 ID 1개 이상 누락 또는 RTO >30초 | 승인 ID 수, 누락 ID, primary/standby 상태, RTO |
| H4 | DB failure domain과 다른 저장소의 WAL archive는 목표 PITR 시각으로 60초 이내 복구하고 120초 안에 audit 0건으로 서비스 가능 상태가 된다 | target 장애 격리 실패, RPO >60초, RTO >120초, audit 위반 1건 이상 | archive 완료 지연, 복구 target, row/hash, audit, RPO/RTO |
| H5 | 이 저장소가 이미 가진 인프라만으로 H1/H2를 구현할 수 있다 | 설정상 새 broker/cache/object store/환경 키가 필요 | 이미지·서비스·환경 키 변화 |

## 현재 확인된 결과

- `observability/alerts.yml`에서 30일·5분 availability rule, 99.9% 임계, 2분 지속 발화, 5분 유지 해제, application/exporter down 경보 및 SyncRep 대기 수·1 MiB lag 경보를 정의했다.
- Grafana dashboard는 30일/5분 availability와 `ALERTS` 발화 시계열을 표시한다. Prometheus/Grafana 기존 observability profile에만 연결했고 production application 기본값은 바꾸지 않았다.
- `observability/test-alert-rules.sh`의 Prometheus 3.5.0 `promtool test rules` 결과: `SUCCESS`. 주입한 5xx 시계열, 애플리케이션 메트릭 중단, SyncRep standby 수 부족 각각에서 발화와 해제를 검증했다. 이는 결정적 규칙 엔진 고정 입력이며, Compose에서 실제 장애를 주입한 전 구간 발화 증거는 아니다.
- SyncRep primary/standby 장애 조치, 실제 RTO/RPO, off-host 복구, PITR 후 audit는 수행하지 않았다. 공유 측정 잠금 승인이 없고 확인된 별도 failure-domain 저장 대상도 없다.

## ADR-0053 인프라 채택 게이트

기존 Compose에는 PostgreSQL 18.6, Prometheus, Grafana, node-exporter, postgres-exporter가 있다. HTTP·DB 상태 관측은 이를 확장해 수행하고 Redis, Kafka, 분산 락, 신규 production service를 추가하지 않는다. ADR-0053의 Redis 기준(검증된 ECOS quota 80% 또는 429), broker 기준(가장 오래된 due job >60초가 15분 지속되고 DB queue 원인), 외부 lock 기준(2개 이상 replica의 same-owner DB 대기가 latency 예산 초과와 pool 점유 악화를 유발하고 A/B가 둘 다 개선)은 이번 작업에서 측정되지 않았으며 적용하지 않는다.

원격 백업은 보안·내구성 요구상 다른 failure domain이 필요하지만, repo의 추적된 Compose/config/문서에서 기존 remote backup destination, pgBackRest, WAL-G, S3/GCS/Azure 또는 remote POSIX/SSH 설정을 찾지 못했다. 비밀 값은 열거나 출력하지 않았다. EXP-111의 기준 데이터는 DB 294 MB, base backup 333 MB, 50개 WAL segment 784 MB였으나 같은 VM 저장소의 단일 복원 훈련이다. 이 payload 크기는 비용이 아닌 로컬 시험 부피이며 실제 production WAL/일·보존 기간·대상 단가·네트워크 지연을 나타내지 않는다. 그러므로 신규 object store의 numeric cost/benefit은 아직 증명되지 않았고 선택/도입하지 않는다.

추가 선행 gate는 [ADR-0100](../02-decisions/adr/ADR-0100-settlement-ledger-guards.md)다. pgBackRest/WAL-G 도입은 PayPal live 결제 시작 전 또는 원장 분개 2,000,000건 초과 시 비용을 다시 비교하도록 정해져 있다. EXP-111의 합성 복원 데이터는 분개 222,000건(그 gate의 11.1%)이며 실제 운영 분개 수는 이 작업에서 조회하지 않았다. 저장소의 PayPal 흐름은 Sandbox를 전제로 한다. 이 수치만으로 도구 도입 선행 gate를 통과했다고 할 수 없다.

PostgreSQL 18 문서는 base backup과 그 시점 이후의 연속 WAL archive가 함께 있어야 PITR 가능하며, archive 명령 성공을 감시하고 지연이 커지면 데이터 손실 가능성과 `pg_wal` 용량 위험이 생김을 설명한다. [pgBackRest configuration reference](https://pgbackrest.org/configuration.html)는 별도 repository host와 repository type 설정을 제공하고, [WAL-G PostgreSQL guide](https://wal-g.readthedocs.io/PostgreSQL/)는 backup push/fetch와 remote backup 경로를 문서화한다. 이는 도구의 가능한 형태를 비교한 것이며 채택 결정을 뜻하지 않는다.

**차단 해제에 필요한 정확한 입력:** 운영자가 이미 보유한 별도 failure-domain 저장 대상(지원되는 managed bucket 또는 SSH/remote POSIX 호스트), 대상 계정/지역/endpoint 및 해당 호스트와 DB test VM의 실제 분리 근거, 비밀 자체를 저장소에 넣지 않는 workload identity/secret mount 방식, 보존 기간, 월 저장·요청·egress 비용 상한과 승인자. 이 입력과 기존 비용/트래픽 숫자를 받은 뒤 ADR-0053의 수치 benefit/cost를 산정한다. 그전에는 off-host/PITR을 완료로 표기하지 않는다.

## 재현 및 측정 절차

1. `observability/test-alert-rules.sh`는 Prometheus v3.5.0 `promtool`로 규칙 문법과 합성 장애 상태 전이를 검사한다. 이것은 호스트 성능 측정이 아니다.
2. SyncRep run은 lock 획득 직후/종료 직전에 `measure-lock.sh status` 결과를 기록하고, 양 standby 동기 상태 확인 후 1,000건 쓰기, 주 노드 종료, standby promotion, 승인 ID·row hash 대조를 한다. load1 >8 또는 다른 stack 동시 실행이면 시간 수치는 오염으로 표시하고 RTO 집계에서 제외한다.
3. PITR run은 lock 상태와 load1를 기록하고, base backup 및 WAL archive를 실제 별도 failure domain으로 보내고, archival lag·target timestamp·restore start·promotion·audit end를 수집한다. restore 후 `atlas-settlement/src/main/resources/ledger-audit/ledger-audit.sql`의 9개 invariant 모두 0이어야 한다. 저장소 분리 여부를 증명할 수 없으면 시작하지 않는다.
4. raw logs/CSV/JSON/실행 결과는 repo 밖에 보관하고, 보고서에는 집계 표만 남긴다.

## 검증 범위와 실행 결과 (2026-11-30 추가)

- `observability/test-alert-rules.sh`: Prometheus v3.5.0 `promtool check config` + `promtool test rules`. 결과 `SUCCESS`, `7 rules found`. 주입 시계열로 가용성 소진, 애플리케이션 메트릭 수집 중단, SyncRep standby 수의 발화와 해제를 확인했다. 이 검사는 규칙 문법과 합성 상태 전이만 본다.
- `observability/test-exporter-query.sh`: PostgreSQL 18.6 + postgres-exporter v0.17.1 컨테이너에서 실제 `/metrics`를 읽어 `sync_replication_configured=0`, `sync_replication_synchronous_standby_count=0`, `sync_replication_max_replay_lag_bytes=0`을 확인했다. **초기 초안은 `pg_sync_replication_*` 이름을 가정해 경보가 절대 발화하지 않았는데, 이 실행으로 실제 이름이 `sync_replication_*`임을 확인해 규칙과 시험을 고쳤다.** 저장소가 Docker 공유 경로 밖일 때 bind mount가 디렉터리로 만들어지는 문제도 있어 `docker create`→`docker cp`→`docker start`로 바꿨고, exporter 이미지가 비루트로 실행돼 컨테이너의 임시 디렉터리에 써야 했다.
- 단일 노드 기본 스택에서 `synchronous_standby_names`가 비어 있을 때 경보가 상시 발화하지 않도록 `sync_replication_configured == 1` 조건을 추가했다.
- **미실행:** SyncRep 2-standby 승격 RTO/RPO 측정, 원격 PITR 복구 측정. 원격 failure domain 대상이 없어 실행하지 않았다. 필요한 입력은 ADR-0121과 runbook에 적었다.
