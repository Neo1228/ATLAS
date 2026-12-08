# EXP-130: 운영 SLO와 복구 경로 검증

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `60 req/min; 20 writes/s`, VU `VU 미해당: ops target`, S/P `-`

- 상태: 사전 등록 완료, Prometheus 규칙 고정 입력 시험 확인
  - 미수행: SyncRep 장애 조치 호스트 시간 측정, 실제 off-host 백업/PITR 측정
- 날짜: 2026-11-30
- 관련:
  - [#796](https://github.com/Neo1228/ATLAS/issues/796)
  - [ADR-0121](../02-decisions/adr/ADR-0121-ops-resilience-slos-and-recovery.md)
  - [운영 절차](../operations-guide.md#운영-경보복제-장애-조치원격-pitr-훈련)
  - [ADR-0053](../02-decisions/adr/ADR-0053-shared-infra-adoption-gates.md)
  - [EXP-111](EXP-111-ledger-integrity-durability.md), D-211

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 60 req/min; 20 writes/s |
| VU/thread | VU 미해당: ops target |
| duration | 10 min |
| dataset | ledger 1,000 rows |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | Targets only; not production SLA |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 검증 상태

- `측정`: `promtool test rules` 7 rules `SUCCESS`, postgres-exporter `/metrics` 3개 지표 실측, alert rule 7개
- `가정`: 30일 availability는 request counter rolling 비율 전제, counter 부재 시 대시보드 빈 값
- `운영 게이트`: SyncRep 승격 RTO/RPO, 원격 PITR; 별도 failure domain 대상과 측정 잠금 승인이 차단 조건, 수용 기준은 RPO=0 / RTO ≤30초 / RPO ≤60초 / RTO ≤120초
- `추가 검증`: Compose 실제 target 중단 발화 시험, issue #796
- `설계상 제외`: production SLA, ADR-0053 Redis와 broker와 외부 lock 채택 기준

**결론: 규칙 고정 입력 시험 `SUCCESS`, 7 rules; SyncRep 승격 RTO/RPO와 원격 PITR는 `운영 게이트`(별도 failure domain 대상 / 측정 잠금 필요), 차단 입력은 ADR-0121, runbook에 기록.**

## 문제

- Compose 구성: PostgreSQL 18.6, Prometheus 3.5.0, Grafana 12.1.1, postgres-exporter 0.17.1
- 그러나 Prometheus alert rule 파일은 0건
- EXP-111은 단일 호스트에서 PITR와 원장 무결성을 검증
- 그러나 WAL archive가 PostgreSQL과 같은 VM 볼륨이라 호스트 유실 보호를 입증하지 못했고 SyncRep 장애 전환도 `운영 게이트`(동기 standby 2대와 승인된 측정 창 필요)
- 이 실험: 운영 지표와 두 가지 복구 경로의 RPO/RTO를 분리해 판정

## 측정 조건

측정은 에이전트 간 공유 호스트 잠금이 풀리고 부모가 명시적으로 측정 window을 부여하기 전에는 `운영 게이트`(잠금 승인이 차단 조건). 정합성, 규칙 fixture 검사는 부하 시간 측정이 아니므로 별도 실행 가능. 모든 복구 원자료는 저장소 밖에 보관

| 시나리오 | 입력, 주입 | 사전 등록 목표 | 판정 |
|---|---|---|---|
| HTTP availability SLO | 60 요청/분, 10분. 5xx 5건/분 장애 주입, 정상 요청 복귀 | 30일 ≥99.9%, 2분 발화, 5분 해제 | 실패 시 `ALERTS` 전이 시각 기록 |
| SyncRep 장애 전환 | PostgreSQL 18.6 + 동기 standby 2, 원장 쓰기 1,000건 20건/초 | RPO=0, RTO ≤30초, standby <2면 1분 뒤 발화 | 승인 ID 1,000개 대조, 누락 0건 필수 |
| 원격 백업/PITR | base backup + WAL archive를 **DB와 다른 failure domain**에 저장 | RPO ≤60초, RTO ≤120초, audit 위반 0건 | 장애 도메인 밖 입증은 `운영 게이트` |

- HTTP SLO 상세: 5분 SLI <99.9%가 2분 유지되면 발화, 조건 회복 후 5분 유지 뒤 해제. 스크랩 대상 중단은 2분 뒤 발화
- HTTP SLO 판정: 현재 확인은 `promtool test rules`의 결정적 시계열 주입뿐이며 Compose에서 실제 target을 중단한 실측은 `추가 검증`(issue #796)
- SyncRep 상세: `FIRST 2`와 `synchronous_commit=on`, 고유 ID가 있는 원장 쓰기를 승인 확인한 뒤 주 노드 종료, 수 복구 뒤 2분 유지 후 해제
- SyncRep 판정: DB 장애 조치와 수치는 측정 잠금 대기
- PITR 상세: 합성 ledger 1,000건을 20건/초로 쓰고, 확인된 PITR 시각 이후 파괴적 변경을 주입. 계획상 archive switch ≤45초, 원격 저장 완료 지연 ≤15초
- PITR 판정: RTO는 복원 시작부터 읽기, 쓰기 가능한 승격과 audit 종료까지 별도 기록, 같은 VM bind/named volume은 실패

- 이 수치는 실험 목표이며 production SLA나 달성 결과가 아닌 값
- 30일 availability는 HTTP request counter의 30일 rolling 비율이고, 5분 rule은 빠른 burn 감지
- 30일 counter가 아직 없으면 대시보드 SLI는 빈 값(0%로 해석하지 않음)

## 결과

### 가설과 반증 조건

| # | 가설 | 반증 조건 | 지표 |
|---|---|---|---|
| H1 | 5xx 장애에서 2분 내 발화, 복귀 뒤 5분 유지 후 해제 | 한 상태가 예상 시각 범위를 벗어나거나 정상 트래픽에서 발화 | SLI, alert state, 시각 |
| H2 | 동기 standby 2 미만이면 1분 뒤 경보, 복구 뒤 2분 유지 후 해제 | count 0/1 장애가 탐지되지 않거나 복구 뒤 경보가 잔존 | 동기 standby count, alert state |
| H3 | 동기 commit은 승인 write 0건 손실, 30초 내 새 primary 재개 | 확인한 승인 ID 1개 이상 누락 또는 RTO >30초 | 승인 ID 수, 누락 ID, primary/standby 상태, RTO |
| H4 | WAL archive는 PITR 시각 60초 내 복구, 120초 내 audit 0건 | target 장애 격리 실패, RPO >60초, RTO >120초, audit 위반 1건 이상 | archive 완료 지연, 복구 target, row/hash, audit, RPO/RTO |
| H5 | 이 저장소가 이미 가진 인프라만으로 H1/H2 구현 가능 | 설정상 새 broker/cache/object store/환경 키 필요 | 이미지, 서비스, 환경 키 변화 |

### 확인된 결과

- `observability/alerts.yml` 정의:
  - 30일 / 5분 availability rule / 99.9% 임계 / 2분 지속 발화 / 5분 유지 해제
  - application/exporter down 경보
  - SyncRep 대기 수, 1 MiB lag 경보
- Grafana dashboard: 30일/5분 availability와 `ALERTS` 발화 시계열 표시. Prometheus/Grafana 기존 observability profile에만 연결, production application 기본값은 불변
- `observability/test-alert-rules.sh`: Prometheus 3.5.0 `promtool test rules` 결과 `SUCCESS`
  - 주입한 5xx 시계열, 애플리케이션 메트릭 중단, SyncRep standby 수 부족 각각에서 발화와 해제 검증
  - 이는 결정적 규칙 엔진 고정 입력이며, Compose에서 실제 장애를 주입한 전 구간 발화 증거가 아닌 입력
- `observability/test-exporter-query.sh`: PostgreSQL 18.6 + postgres-exporter v0.17.1 컨테이너에서 실제 `/metrics`를 읽어 `sync_replication_configured=0`, `sync_replication_synchronous_standby_count=0`, `sync_replication_max_replay_lag_bytes=0` 확인
  - 초기 초안은 `pg_sync_replication_*` 이름을 가정해 경보가 절대 발화하지 않았는데, 이 실행으로 실제 이름이 `sync_replication_*`임을 확인해 규칙과 시험을 수정
  - 문제: 저장소가 Docker 공유 경로 밖일 때 bind mount가 디렉터리로 생성 → `docker create`, `docker cp`, `docker start` 순차 실행으로 전환
  - exporter 이미지가 비루트로 실행돼 컨테이너의 임시 디렉터리에 써야 했던 제약
- 단일 노드 기본 스택에서 `synchronous_standby_names`가 비어 있을 때 경보가 상시 발화하지 않도록 `sync_replication_configured == 1` 조건 추가
- `observability/test-alert-rules.sh` 실행 결과: `SUCCESS`, `7 rules found`
  - 주입 시계열로 가용성 소진, 애플리케이션 메트릭 수집 중단, SyncRep standby 수의 발화와 해제 확인
  - 검사 범위: 규칙 문법과 합성 상태 전이만
- **`운영 게이트`:**
  - SyncRep 2-standby 승격 RTO/RPO 측정, 원격 PITR 복구 측정. 수용 기준은 H3/H4 목표, 차단 대상은 복구 완료 표기
  - 원격 failure domain 대상이 없어 실행 0건. 필요한 입력은 ADR-0121과 runbook에 기록
  - SyncRep primary/standby 장애 조치, 실제 RTO/RPO, off-host 복구, PITR 후 audit는 실행 0건. 공유 측정 잠금 승인이 없고 확인된 별도 failure-domain 저장 대상도 0건

## 판단

**H1과 H2는 고정 입력 수준에서 지지, H3와 H4는 `운영 게이트`로 판정 불가, H5는 기존 Compose 확장만으로 지지.**

- H1, H2: 실제 target 중단 전 구간 발화는 `추가 검증`(issue #796) → 완전 판정 유보
- H3, H4: 목표 수치(RPO=0 / RTO ≤30초 / RPO ≤60초 / RTO ≤120초)만 사전 등록 상태

## 한계

- 발화, 해제 검증은 `promtool` 결정적 시계열 주입이며 실제 Compose 장애 주입이 아닌 고정 입력
- SyncRep 승격과 원격 PITR은 `운영 게이트`. RPO/RTO 수치는 사전 등록 목표일 뿐 실측값이 아닌 값
- 원격 저장 대상, 비밀 주입 방식, 비용 상한 입력 전에는 off-host 복구 완료 표기 불가
- EXP-111의 payload 수치는 로컬 시험 부피이며 production 비용, 지연의 근거와 무관

## 재현 및 측정 절차

1. `observability/test-alert-rules.sh`는 Prometheus v3.5.0 `promtool`로 규칙 문법과 합성 장애 상태 전이만 검사하며, 호스트 성능 측정 범위 밖
2. SyncRep run 절차:
   - lock 획득 직후/종료 직전에 `measure-lock.sh status` 결과를 기록
   - 양 standby 동기 상태 확인 후 1,000건 쓰기 → 주 노드 종료 / standby promotion / 승인 ID / row hash 대조
   - load1 >8 또는 다른 stack 동시 실행이면 시간 수치는 오염으로 표시하고 RTO 집계에서 제외
3. PITR run 절차:
   - lock 상태와 load1를 기록
   - base backup 및 WAL archive를 실제 별도 failure domain으로 전송
   - archival lag / target timestamp / restore start / promotion / audit end를 수집
   - restore 후 `atlas-settlement/src/main/resources/ledger-audit/ledger-audit.sql`의 9개 invariant 모두 0 필수
   - 저장소 분리 여부를 증명 불가 시 미시작
4. raw logs/CSV/JSON/실행 결과는 repo 밖에 보관하고, 보고서에는 집계 표만 기록

## ADR-0053 인프라 채택 게이트

- Compose 구성: PostgreSQL 18.6 / Prometheus / Grafana / node-exporter / postgres-exporter
- HTTP / DB 상태 관측은 이를 확장해 수행하고 Redis / Kafka / 분산 락 / 신규 production service는 미추가
- ADR-0053 기준별 상태: 이번 작업에서 `설계상 제외`(Redis quota와 broker와 외부 lock 병목 시나리오 미적용)
  - Redis 기준: 검증된 ECOS quota 80% 또는 429
  - broker 기준: 가장 오래된 due job >60초가 15분 지속되고 DB queue 원인
  - 외부 lock 기준: 2개 이상 replica의 same-owner DB 대기가 latency 예산 초과와 pool 점유 악화를 유발하고 A/B가 둘 다 개선
- 원격 백업은 보안과 내구성 요구상 다른 failure domain이 전제
  - repo의 추적된 Compose/config/문서에서 기존 remote backup destination 미발견
  - pgBackRest / WAL-G / S3/GCS/Azure / remote POSIX/SSH 설정도 미발견. 비밀 값은 열람과 출력 0건
- EXP-111의 기준 데이터: DB 294 MB, base backup 333 MB, WAL segment 50개 784 MB. 같은 VM 저장소의 단일 복원 훈련
  - 이 payload 크기는 비용이 아닌 로컬 시험 부피 → 실제 production WAL/일, 보존 기간, 대상 단가, 네트워크 지연과 무관
  - 따라서 신규 object store의 numeric cost/benefit은 아직 미증명이고 선택, 도입 0건
- 추가 선행 gate는 [ADR-0100](../02-decisions/adr/ADR-0100-settlement-ledger-guards.md). pgBackRest/WAL-G 도입은 PayPal live 결제 시작 전 또는 원장 분개 2,000,000건 초과 시 비용을 다시 비교하도록 정해진 상태
- EXP-111의 합성 복원 데이터는 분개 222,000건(그 gate의 11.1%), 실제 운영 분개 수는 이 작업에서 미조회
- 저장소의 PayPal 흐름은 Sandbox 전제
- 이 수치만으로 도구 도입 선행 gate 통과 판정 불가
- PostgreSQL 18 문서: base backup과 그 시점 이후의 연속 WAL archive가 함께 있어야 PITR 가능. archive 명령 성공을 감시하고 지연이 커지면 데이터 손실 가능성과 `pg_wal` 용량 위험 발생
  - [pgBackRest configuration reference](https://pgbackrest.org/configuration.html): 별도 repository host와 repository type 설정 제공
  - [WAL-G PostgreSQL guide](https://wal-g.readthedocs.io/PostgreSQL/): backup push/fetch와 remote backup 경로 문서화
  - 이는 도구의 가능한 형태 비교이며 채택 결정과 무관
- **차단 해제에 필요한 정확한 입력:**
  - 운영자가 이미 보유한 별도 failure-domain 저장 대상(지원되는 managed bucket 또는 SSH/remote POSIX 호스트)
  - 대상 계정/지역/endpoint 및 해당 호스트와 DB test VM의 실제 분리 근거
  - 비밀 자체를 저장소에 넣지 않는 workload identity/secret mount 방식
  - 보존 기간
  - 월 저장, 요청, egress 비용 상한과 승인자
  - 이 입력과 기존 비용/트래픽 숫자를 받은 뒤 ADR-0053의 수치 benefit/cost를 산정. 그전에는 off-host/PITR 완료 표기 불가
