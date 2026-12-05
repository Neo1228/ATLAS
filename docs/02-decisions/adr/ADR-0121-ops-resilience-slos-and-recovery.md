# ADR-0121: SLO 경보와 복구 목표, 원격 백업 보류

- 상태: Accepted(목표와 로컬 검증 경계, 실측 `운영 게이트`, 원격 대상 미선택)
- 날짜: 2026-11-30
- 이슈: [#796](https://github.com/Neo1228/ATLAS/issues/796)
- 실험: [EXP-130](../../03-experiments/EXP-130-ops-resilience.md), [EXP-111](../../03-experiments/EXP-111-ledger-integrity-durability.md)
- 운영 절차: [운영 절차](../../operations-guide.md#운영-경보복제-장애-조치원격-pitr-훈련)
- 관련 결정: D-211, [ADR-0053](ADR-0053-shared-infra-adoption-gates.md), [ADR-0072](ADR-0072-infrastructure-inventory-and-assumptions.md)
- 관련 결정: [ADR-0100](ADR-0100-settlement-ledger-guards.md), [ADR-0106](ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md)

## 문제

- 원 제목 요지: 관측 SLO는 수치 경보, 복구 목표는 실제 장애 훈련 판정, 원격 백업 인프라는 근거 확보 전 미추가
- `compose.yaml` `observability` profile: PostgreSQL 18.6, Prometheus 3.5.0, Grafana 12.1.1, exporters 제공
- `observability/`: Prometheus alert rules 0건
- EXP-111: `pg_dump`/PITR 복원 뒤 원장 hash와 audit invariant 9개 일치
- EXP-111 한계: WAL 파일이 PostgreSQL과 같은 VM volume, 물리 host loss 미방어
- 동기 복제 failover: `운영 게이트`(원격 대상·failure domain 필요)

## 확인한 근거와 수치

| 근거 | 확인된 사실 | 이 결정에서 주장하지 않는 것 |
|---|---|---|
| 현재 저장소 | 기본 Compose: PostgreSQL 18.6 단일 DB, observability opt-in | 별도 off-host target 부재 단정 0건 |
| 현재 저장소(계속) | Prometheus, Grafana, exporter 존재, rule file 0건 | 저장소 설정 근거 부재 한정 |
| 현재 저장소(계속) | tracked 설정·문서: pgBackRest, WAL-G, 원격 POSIX/SSH 0건 | 미해당 |
| 현재 저장소(계속) | tracked 설정·문서: bucket destination 0건 | 미해당 |
| 현재 저장소(계속) | 비밀 값: 열람·출력 0건 | 미해당 |
| EXP-111 | 294 MB DB, 333 MB base backup, WAL segment 50개/784 MB | RPO/RTO의 off-host 서비스 수준 일반화 0건 |
| EXP-111(계속) | PITR promotion 4.21 s, audit 9개 위반 0건 | 약 1.117 GB는 합성 훈련 payload |
| EXP-111(계속) | 단일 호스트, 같은 VM volume, PITR n=1 | 1.117 GB는 합성 payload, 가격·운영 WAL/day 무관 |
| 이번 alert fixture | `promtool test rules` 5xx SLO fault, target down 재생 | 실제 Compose target 장애 실측 범위 밖 |
| 이번 alert fixture(계속) | SyncRep count <2의 firing/resolution 재생 성공 | PostgreSQL failover end-to-end 실측 범위 밖 |
| PostgreSQL 18 문서 | 연속 archive PITR: base backup과 필요 WAL 연속 구간 요구 | 60초 목표만으로 off-host RPO 보장 0건 |
| PostgreSQL 18 문서(계속) | archive 실패·지연 감시 대상, `archive_timeout` 예시 1분 | archive 전달 지연 가산 |
| ADR-0100 tool gate | pgBackRest/WAL-G 비용 비교 시점: PayPal live 전 또는 분개 2,000,000건 초과 | 기존 threshold 충족 주장 0건 |
| ADR-0100 tool gate(계속) | EXP-111 합성 222,000 분개 = 2M의 11.1% | production row count 미조회 |

## 결정

1. **관측 목표**
   - HTTP 가용성 SLI: 성공 요청 수/전체 요청 수
   - 목표: 30일 rolling ≥99.9%
   - 5분 SLI 99.9% 미만 2분 지속: availability burn 경보
     - resolve 조건: 회복 뒤 5분 유지
   - 앱 scrape down, postgres-exporter scrape down: 2분 뒤 경보
   - Grafana 표시: 30일, 5분 SLI, firing alert 상태
   - 초기 30일 데이터 부족: SLI no data
2. **SyncRep 경보와 검증 목표**
   - 테스트 시나리오: primary 1개 + synchronous standby 2개(`FIRST 2`, `synchronous_commit=on`)
   - exporter 동기 standby 수 <2: 1분 뒤 경보
     - resolve: 두 standby 복귀 2분 뒤
   - 최대 replay lag >1 MiB 2분 지속: 경보
   - failover acceptance: 1,000 acknowledged ledger writes를 20 writes/s로 입력
     - 절차: primary 상실, RTO ≤30s/RPO=0 acknowledged writes
     - 현황: 측정 전 목표
3. **복구 목표**
   - off-host/PITR 인정 조건: 별도 failure-domain 저장 대상
   - 테스트 목표: archive cadence ≤45s, 원격 전달 ≤15s, RPO ≤60s
   - 테스트 목표: promotion과 ledger audit 완료까지 RTO ≤120s
     - 복원 후 audit 위반: 0건
   - EXP-111 같은 VM volume: 논리 PITR만 증명, host loss backup 판정 0건
4. **production 기본값**
   - 신규 application env/config key와 migration: 0건
   - alert rule, Prometheus wiring, exporter query: 기존 opt-in observability profile 한정
   - 서비스 기본 동작과 production DB 설정: 유지
5. **새 인프라 판정**
   - Redis, broker, 외부 락: ADR-0053 threshold 미충족, 이번 범위 밖
   - object storage: 미선택
   - 저장소 근거 0건: endpoint, retention, 수요
   - 저장소 근거 0건: 가격, egress
   - EXP-111 333 MB base/784 MB WAL: 단일 로컬 합성 run
   - 결과: 새 object-store 월 비용/용량과 host-loss benefit의 수치 비교 불가
   - ADR-0100: pgBackRest/WAL-G 도구 비용 비교를 PayPal live 전 또는 분개 2,000,000건 초과 시로 이연
   - EXP-111 합성 데이터: 222,000 분개, production row count 미열람
   - 기능 대안 조사에만 사용: PostgreSQL `pg_basebackup`/WAL archive 요구
   - 기능 대안 조사에만 사용: pgBackRest remote repository host/repository type
   - 기능 대안 조사에만 사용: WAL-G backup push/fetch
   - 채택: 0건

## 미해결 외부 입력

- 전제: 원격 저장 경로 구성 또는 복구 수치 주장 전 운영자 입력
  - 대상: managed object-storage bucket 또는 SSH/remote POSIX endpoint 지정
- 입력 항목: account/region/endpoint
- 입력 항목: test DB 호스트, 별도 failure-domain 입증 근거
- 입력 항목: 비밀 미저장 workload identity/secret mount
- 입력 항목: 보존 기간
- 입력 항목: 월 저장, 요청, egress 비용 상한
- 입력 항목: 비용 승인자
- 위 입력의 ADR-0053 numeric cost/benefit 산정 전: 새 object-store 선택·추가 0건
- 같은 구간: off-host drill 완료 표시 0건

## 대안 및 trade-off

| 대안 | 판단 |
|---|---|
| 기존 Prometheus/Grafana + `promtool` fixture rule 전이 재현 | ✓ 채택: 새 service/env 0건, 객관 임계와 상태 전이 검증 |
| 기존 Prometheus/Grafana + `promtool` fixture rule 전이 재현(계속) | 채택: Fixture 검증과 live Compose failure 구분 |
| rule 없는 dashboard 유지 | ✗ 기각: 수치 SLO 임계와 firing/resolution 조건 0건 |
| rule 없는 dashboard 유지(계속) | ✗ 기각: incident 판단의 패널 관찰 의존 |
| Redis/Kafka/외부 락 추가 | ✗ 기각: ADR-0053 quota/queue/lock latency와 pool 조건 미적용 또는 미충족 |
| 임의 MinIO/container volume을 'off-host'로 명명 | ✗ 기각: 같은 VM/container host loss가 base backup과 WAL 동시 소거 |
| 임의 MinIO/container volume을 'off-host'로 명명(계속) | 기각: failure domain 분리 증명 0건 |
| 지금 S3/GCS/Azure 또는 pgBackRest/WAL-G 선택 | ✗ 보류: endpoint, 예상 WAL/일, retention, 요금, auth boundary 0건 |
| 지금 S3/GCS/Azure 또는 pgBackRest/WAL-G 선택(계속) | 보류: 숫자 비용/이득 없는 infra 추가 금지 |
| 운영 중 managed object storage의 remote repository 사용 | 후보 기록: 월 용량 = `base backup × retained copies + WAL/day × retention` |
| 운영 중 managed object storage의 remote repository 사용(계속) | 후보 기록: 333 MB base/784 MB 단일 로컬 WAL run은 production rate 미해당 |
| 운영 중 managed object storage의 remote repository 사용(계속) | 후보 기록: endpoint, 측정 rate, retention, 단가 0건 |
| 운영 중 managed object storage의 remote repository 사용(계속) | 후보 기록: egress와 자격 증명 방식 0건 |
| 운영 중 managed object storage의 remote repository 사용(계속) | 후보 기록: cost/benefit 수치 미확정, 선택·구축 0건 |
| 기존 remote POSIX/SSH repository host | 후보 기록: 별도 입증 failure domain host, network reachability |
| 기존 remote POSIX/SSH repository host(계속) | 후보 기록: 운영자 소유 capacity/backup rotation, secret 처리 |
| 기존 remote POSIX/SSH repository host(계속) | 후보 기록: host cost와 달성 transfer/RPO 미지 |
| 기존 remote POSIX/SSH repository host(계속) | 후보 기록: 같은 수치 gate 없는 선택 0건 |
| 원격 대상 선택 보류 | ✓ 현행: host-loss backup 보호 미증명, P1-5 충족 집계 0건 |

## 검토 조건

- 30일 rolling availability 99.9% 미달: traffic/error class 분해, budget burn 재평가
- SyncRep 측정 RPO>0 또는 RTO>30s: 원인 분해
  - 대상: failure detection, sync quorum 설정, promotion/reconnect 단계
  - 기록: PostgreSQL write availability와 RPO 보장 trade-off 유지
- 원격 endpoint와 retention/cost 입력 확보: off-host backup tool과 storage 선택을 ADR-0053 gate로 재결정
  - 비용 한도 또는 물리 분리 증명 부재: 계속 보류

## 검증 상태

- EXP-111 PITR: `측정`(294 MB DB, base backup 333 MB, WAL 50개/784 MB, promotion 4.21 s, audit 9개 위반 0)
- alert fixture: `측정`(`promtool test rules`, 5xx SLO fault, target down, SyncRep firing/resolution)
- 동기 복제 failover: `운영 게이트`(원격 대상, failure domain, 운영자 입력, 운영 전)
- off-host RPO/RTO: `설계상 제외`(같은 VM volume, 단일 호스트 n=1)
- 원격 저장 비용 / bucket: `운영 게이트`(ADR-0053 비용 승인, 입력 전 추가 0건)

## 참고 자료

- PostgreSQL 18, [Continuous Archiving and Point-in-Time Recovery](https://www.postgresql.org/docs/18/continuous-archiving.html)
- pgBackRest, [Configuration Reference](https://pgbackrest.org/configuration.html)
- WAL-G, [PostgreSQL guide](https://wal-g.readthedocs.io/PostgreSQL/)
