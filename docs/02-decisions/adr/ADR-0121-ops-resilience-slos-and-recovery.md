# ADR-0121: 관측 SLO는 수치로 경보하고 복구 목표는 실제 장애 훈련으로 판정하며 원격 백업 인프라는 근거 전까지 추가하지 않는다

- 상태: Accepted(목표와 로컬 검증 경계; 실측 미완료 및 원격 대상 미선택)
- 날짜: 2026-11-30
- 관련: [#796](https://github.com/Neo1228/ATLAS/issues/796), [EXP-130](../../03-experiments/EXP-130-ops-resilience.md), [운영 절차](../../operations-guide.md#운영-경보복제-장애-조치원격-pitr-훈련), D-211, [ADR-0053](ADR-0053-shared-infra-adoption-gates.md), [ADR-0072](ADR-0072-infrastructure-inventory-and-assumptions.md), [ADR-0100](ADR-0100-settlement-ledger-guards.md), [ADR-0106](ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md), [EXP-111](../../03-experiments/EXP-111-ledger-integrity-durability.md)

## 문제

`compose.yaml`의 `observability` profile은 PostgreSQL 18.6, Prometheus 3.5.0, Grafana 12.1.1 및 exporters를 이미 제공하지만 `observability/`에는 Prometheus alert rules가 없었다. EXP-111은 `pg_dump`/PITR 복원 후 원장 hash와 9개 audit invariant 일치를 확인했으나, WAL 파일이 PostgreSQL과 같은 VM volume에 있어 물리 host loss를 막지 못한다. 동기 복제 failover도 아직 측정하지 않았다.

## 확인한 근거와 수치

| 근거 | 확인된 사실 | 이 결정에서 주장하지 않는 것 |
|---|---|---|
| 현재 저장소 | 기본 Compose는 PostgreSQL 18.6 단일 DB와 opt-in observability profile이다. Prometheus/Grafana/exporter가 있으나 rule file은 없었다. tracked 설정/문서에서 pgBackRest, WAL-G, 원격 POSIX/SSH, bucket destination을 찾지 못했다. 비밀 값은 읽거나 출력하지 않았다. | 별도 off-host target이 운영자 머신에 없다고 단정하지 않는다. 저장소에 설정 근거가 없다는 뜻이다. |
| EXP-111 | 294 MB DB에 333 MB base backup, 50 WAL segment/784 MB, PITR promotion 4.21 s, audit 9개 0건. 훈련은 단일 호스트/같은 VM volume, PITR n=1이었다. | 이 RPO/RTO를 off-host 서비스 수준으로 일반화하지 않는다. 약 1.117 GB는 해당 합성 훈련 payload이지 가격이나 운영 WAL/day가 아니다. |
| 이번 alert fixture | Prometheus `promtool test rules`가 5xx SLO fault, target down, SyncRep count <2에서 firing/resolution을 성공적으로 재생했다. | 실제 Compose target 장애나 PostgreSQL failover의 end-to-end 실측이라고 주장하지 않는다. |
| PostgreSQL 18 공식 문서 | 연속 archive PITR은 base backup과 필요한 WAL의 연속 구간을 요구한다. Archive 실패/지연 감시가 필요하며 `archive_timeout`은 일반적으로 1분 정도가 합리적 예시다. | 60초 목표만으로 off-host RPO가 보장된다고 보지 않는다. archive 전달 지연을 더해야 한다. |
| ADR-0100 기존 tool gate | pgBackRest/WAL-G 비용은 PayPal live 시작 전 또는 분개 2,000,000건 초과 시 비교하기로 했다. | EXP-111 합성 222,000 분개는 2M의 11.1%이고 actual production row count는 이번 작업에서 조회하지 않았다. 기존 threshold를 이미 만족했다고 주장하지 않는다. |

## 결정

1. **관측 목표**: HTTP 가용성 SLI는 성공 요청 수/전체 요청 수로 정의한다. 목표는 30일 rolling ≥99.9%다. 5분 SLI가 99.9% 미만인 상태가 2분 지속되면 availability burn 경보를 내고, 조건 회복 뒤 5분 유지 후 resolve한다. 앱 scrape down과 postgres-exporter scrape down도 2분 뒤 경보한다. Grafana는 30일·5분 SLI와 firing alert 상태를 표시한다. 초기 30일 데이터가 부족하면 SLI는 no data다.
2. **SyncRep 경보·검증 목표**: 테스트 시나리오는 primary 1개 + synchronous standby 2개(`FIRST 2`, `synchronous_commit=on`)로 고정한다. exporter가 보고하는 동기 standby 수 <2는 1분 뒤 경보하며, 두 standby 복귀 2분 뒤 resolve한다. 최대 replay lag >1 MiB가 2분 지속되면 경보한다. failover acceptance는 1,000 acknowledged ledger writes를 20 writes/s로 넣은 뒤 primary를 잃고 RTO ≤30s/RPO=0 acknowledged writes다. 이는 아직 측정 전 목표다.
3. **복구 목표**: 별도 failure-domain 저장 대상에만 off-host/PITR으로 인정한다. 테스트에선 archive cadence ≤45s, 원격 전달 ≤15s, RPO ≤60s, promotion 및 ledger audit 완료까지 RTO ≤120s, 복원 후 audit 위반 0건을 목표로 한다. EXP-111과 같은 VM volume은 논리 PITR만 증명하며 host loss backup으로 판정하지 않는다.
4. **production 기본값**: 신규 application env/config key와 migration은 추가하지 않는다. Alert rule/Prometheus wiring/exporter query는 기존 opt-in observability profile에 한정한다. 서비스 기본 동작과 production DB 설정은 유지한다.
5. **새 인프라 판정**: Redis, broker, 외부 락은 ADR-0053 threshold를 만족하지 않았고 이번 범위에 불필요하다. Object storage 또한 선택하지 않는다. 저장소에는 endpoint·retention·수요·가격·egress 근거가 없으며, EXP-111의 333 MB base/784 MB WAL은 단 한 번의 로컬 합성 run이다. 따라서 새 object-store의 월 비용/용량과 host-loss benefit을 수치로 비교할 수 없다. ADR-0100은 pgBackRest/WAL-G 도구 비용 비교를 PayPal live 시작 전 또는 원장 분개 2,000,000건 초과 시로 미룬다. EXP-111 합성 데이터는 222,000 분개였고 실제 production row count는 읽지 않았다. PostgreSQL 문서의 `pg_basebackup`/WAL archive 요구와 pgBackRest의 remote repository host/repository type, WAL-G의 backup push/fetch는 기능 대안 조사에만 사용한다; 둘 중 하나를 채택하지 않는다.

## 미해결 외부 입력

원격 저장 경로를 구성하거나 복구 수치를 주장하기 전에 운영자는 기존 managed object-storage bucket 또는 SSH/remote POSIX endpoint를 지정해야 한다. 함께 필요한 것은 account/region/endpoint, test DB 호스트와 별도 failure-domain임을 입증할 근거, repo에 비밀을 저장하지 않는 workload identity/secret mount, 보존 기간, 월 저장·요청·egress 비용 상한, 비용 승인자다. 이 입력으로 ADR-0053의 numeric cost/benefit을 산정하기 전에는 새 object-store를 고르거나 추가하지 않고 off-host drill을 완료로 표시하지 않는다.

## 대안 및 trade-off

| 대안 | 판단 |
|---|---|
| 이미 있는 Prometheus/Grafana를 사용하고 `promtool` fixture로 rule 전이를 재현 | ✓ 채택. 새 service/env 없이 객관적인 임계와 상태 전이를 검증한다. Fixture 검증과 live Compose failure는 구분한다. |
| 현재처럼 rule 없이 dashboard만 유지 | ✗ 기각. 수치 SLO 임계와 firing/resolution 조건이 없고 incident 판단이 패널 관찰에 의존한다. |
| Redis/Kafka/외부 락을 추가 | ✗ 기각. ADR-0053의 quota/queue/lock latency와 connection-pool 수치 조건이 이 운영 경보 요구에 적용되지 않거나 충족되지 않았다. |
| 임의의 MinIO/container volume을 'off-host'라고 부름 | ✗ 기각. 같은 VM/container host loss가 base backup과 WAL archive를 함께 없앨 수 있어 failure domain 분리를 증명하지 않는다. |
| 지금 S3/GCS/Azure 또는 pgBackRest/WAL-G를 선택 | ✗ 보류. endpoint, 실제 예상 WAL/일, retention, 요금 및 auth boundary가 없다. 숫자 비용/이득 없이 infra 추가를 금지한다. |
| 이미 운영 중인 managed object storage(S3/GCS/Azure)를 pgBackRest/WAL-G가 지원하는 remote repository로 사용 | 후보만 기록. 필요한 월 용량 = `base backup bytes × retained base copies + measured WAL bytes/day × retention days`; 현재 333 MB base/784 MB 단일 로컬 WAL run은 production rate가 아니다. endpoint, 측정된 rate, retention, 단가, egress, 자격 증명 방식이 없어 아직 cost/benefit이 수치가 아니다; 선택하거나 구축하지 않는다. |
| pgBackRest remote repository를 지원하는 기존 remote POSIX/SSH repository host | 후보만 기록. 별도로 입증된 failure domain에 있는 host, network reachability, 운영자 소유 capacity/backup rotation, secret 처리가 필요하다; host cost와 달성한 transfer/RPO는 미지다. 같은 수치 gate 없이 선택하지 않는다. |
| 원격 대상 선택 보류 | ✓ 현행. host-loss backup 보호가 미증명으로 남는다; P1-5 충족으로 세지 않는다. |

## 검토 조건

- 30일 rolling availability가 99.9% 목표를 충족하지 못하면 traffic/error class를 분해해 budget burn을 재평가한다.
- SyncRep 측정에서 RPO>0 또는 RTO>30s이면 failure detection, sync quorum 설정, promotion/reconnect 단계 중 원인을 분해한다. PostgreSQL write availability와 RPO 보장의 trade-off는 그대로 기록한다.
- 원격 endpoint와 retention/cost 입력을 확보하면 off-host backup tool과 storage 선택을 ADR-0053 gate에 따라 다시 결정한다. 비용 한도나 물리 분리 증명이 없으면 계속 보류한다.

## 참고 자료

- PostgreSQL 18, [Continuous Archiving and Point-in-Time Recovery](https://www.postgresql.org/docs/18/continuous-archiving.html)
- pgBackRest, [Configuration Reference](https://pgbackrest.org/configuration.html)
- WAL-G, [PostgreSQL guide](https://wal-g.readthedocs.io/PostgreSQL/)
