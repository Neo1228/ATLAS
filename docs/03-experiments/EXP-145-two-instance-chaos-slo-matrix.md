# EXP-145: 2-instance SLO·장애 matrix 기준선

- 상태: ✗ 기준선 미실행 (호스트 측정 잠금 경합과 load1 12 초과)
- 날짜: 2026-12-02
- 관련: [#954](https://github.com/Neo1228/ATLAS/issues/954), #805, #803, #714, #715
- 하네스: `load-tests/chaos/`
- 결정·전제: [ADR-0107](../02-decisions/adr/ADR-0107-multi-instance-shared-state-guards.md), [ADR-0120](../02-decisions/adr/ADR-0120-provider-phase-claims-across-instances.md), [ADR-0121](../02-decisions/adr/ADR-0121-ops-resilience-slos-and-recovery.md)
- 선행 실험: [EXP-070](EXP-070-real-stack-fault-injection.md), [EXP-071](EXP-071-production-like-fault-injection.md), [EXP-118](EXP-118-multi-instance-assumption-audit.md), [EXP-136](EXP-136-payment-failover-buyer-db-stop.md)

## 질문

- 대상: 앱 2대와 위치 서비스 2대가 PostgreSQL, Redis, PayPal stub을 공유하는 스택
- 질문 1: 장애 주입 뒤에도 초과 판매, 결제 중복, 예약 수렴 유지 여부
- 질문 2: 구매자 체크아웃 p95/p99, 오류율, 완료율, 복구 시간

## 기존 기록과의 관계

| 문서 | 이미 정한 것 | 이 실험이 더하는 것 |
|---|---|---|
| EXP-070 | 컨테이너 pause/stop/kill 뒤 예약 정합성, 앱 1대 | 앱 2대, k6 체크아웃, SLO 지표, 반복 스크립트 |
| EXP-071 | 운영 근접 스택(2대, nginx, 자원 한도)의 장애 | Redis, PayPal stub, rolling restart, 자동 불변식 판정 |
| EXP-118 | 다중 인스턴스 가정 전수 조사와 수정 | 수정 뒤 2대 스택의 장애 행렬 |
| EXP-136 | 구매자 DB 정지 1회의 결제 확정 불변식 | DB, Redis, provider, rolling 장애를 같은 계측으로 비교 |

## 환경

- 호스트: Apple Silicon Mac, Colima Docker VM, Docker 29.5.2
- 부하: k6 v2.4.0, 호스트 프로세스
- JVM: JDK 25, 앱 `-Xmx640m` 2대, 위치 서비스 `-Xmx256m` 2대
- 컨테이너: PostgreSQL 18.6 3개, Redis 7.4, Mailpit, exporter 4개, Prometheus v3.5.0
- 실행 커밋, load1, 오염 여부: `report.md`의 시나리오별 `host` 값과 실행 `meta.txt`
- 측정 잠금: `.omp/scripts/measure-lock.sh acquire chaos-954`

## 방법

```text
host 127.0.0.1
  app-a :18881 (mgmt :18891)     app-b :18882 (mgmt :18892)
  location-a :18690              location-b :18691
  paypal_stub :18799             canary probe
docker
  order-postgres :18732          location-postgres-a/b :18733/18734
  redis :18739                   mailpit :18725/18726
  postgres/redis exporter        prometheus :18790
```

- 체크아웃: 구매자 1명을 VU 1개에 고정. cart clear → SKU 1개 → checkout → `POST /payment` → 승인 return을 다른 인스턴스로 → `GET /checkouts/{id}` poll로 `PAID` 확인
- 부하: constant-arrival-rate 2/s, VU 8, control 120초, 장애 시나리오 60~150초
- 장애 구간: warm-up 뒤 주입, 해제 뒤 canary가 3초 간격으로 체크아웃
- 불변식: `load-tests/chaos/audit.py`, PAID checkout 기준 attempt, journal, workflow, location 예약, SKU 기준 재고 보존과 초과 판매
- 판정: 불변식 전부 0 그리고 장애 해제 뒤 canary 복구 60초 이내
- 위치 사용: 시나리오마다 location A/B 교대. 두 위치 서비스 모두 사용

### 장애 시나리오

| 시나리오 | 주입 | 고정 길이 |
|---|---|---|
| `control` | 미주입 | 10초 표시 구간 |
| `db-stop` | order PostgreSQL stop 뒤 start | 10초 |
| `db-restart` | order PostgreSQL restart | 8초 |
| `redis-stop` | Redis stop 뒤 start | 10초 |
| `redis-restart` | Redis restart | 8초 |
| `paypal-timeout` | stub authorize/capture 12초 지연 | 14초 |
| `paypal-5xx` | stub authorize/capture 500 | 10초 |
| `rolling-restart` | app-a 재기동·health 뒤 app-b 재기동 | 가변 |

## 결과

- 실행 시도 1: `stack.sh prepare`가 `JAVA_HOME`(21)을 선택해 toolchain 해석 실패. JDK 25 선택 순서 수정
- 실행 시도 2: 측정 잠금 획득 뒤 Prometheus 설정 bind mount가 Docker VM 공유 경로 밖(`/tmp` worktree)이라 기동 실패. `$CHAOS_WORK` 복사 방식으로 수정
- 이후: 다른 에이전트의 `exp843-fullcheck`가 15:41까지 잠금 보유, load1 20~38, load1 12 초과로 기준선 미실행
- 정적 검증: `python3 -m py_compile load-tests/chaos/*.py`, `bash -n`, `shellcheck -S warning`, `docker compose config`, `k6 inspect`, k6, probe, 리포트 형식의 fake-server smoke
- 미검증: 실제 스택 health, 체크아웃 흐름, 장애 주입, 불변식 SQL 실행

## 해석

- 이 문서: 하네스 추가와 실행 시도 기록
- 실제 기준선 수치: 앱 2대, 위치 2대 스택 0건, 어떤 SLO와 불변식도 통과로 미주장
- 다음 실행: 호스트 load1 < 12인 창에서 `load-tests/chaos/run.sh baseline`, 이어 `run.sh matrix`

## 한계

- 단일 호스트, loopback, 같은 커널: 다중 호스트 네트워크 분리와 실제 replica failover는 범위 밖
- 시나리오별 n=1: 오류율과 복구 시간의 분산에는 반복 실행 요구
- PayPal stub: timeout, 5xx만 재현, 실제 PayPal 멱등과 샌드박스 응답 형태, 금전 효과는 request-id 멱등 가정에 의존
- rolling restart: 로드밸런서 제거와 drain 미재현, VU 절반이 재기동 인스턴스로 계속 요청
- 위치 서비스 장애, 네트워크 지연, 손실, DB crash recovery: `load-tests/fault-injection` 범위
- CI 미실행. 수동 workflow는 GitHub runner 자원이 달라 로컬 수치와 비교 불가

## 재현

```bash
load-tests/chaos/stack.sh prepare
load-tests/chaos/run.sh baseline
load-tests/chaos/run.sh matrix
```

- 결과: `~/.cache/atlas-chaos/results/<timestamp>-<mode>/report.md`
- 원자료 JSON과 로그: 같은 디렉터리 보관, 저장소 미포함
- 실패 시 원인과 재현 명령: `matrix.log`와 `stack-up.log` 기록
