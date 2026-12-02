# EXP-146: 2-instance SLO·장애 matrix 기준선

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

실행 3회 모두 하네스 결함으로 FAIL. 제품 불변식 위반은 0건이지만 완료율 0이라 통과로 미사용

| 실행 | 시나리오 | k6 세션 | 완료 | 불변식 | 복구 | 판정 |
|---|---|---|---|---|---|---|
| 16:26 | control | 38 | 0 | 전부 0 | 미관측 | FAIL |
| 16:34 | db-stop | 16 | 0 | 전부 0 | 미관측 | FAIL |
| 16:34 | paypal-timeout | 23 | 0 | 전부 0 | 미관측 | FAIL |

- 공통 증상: checkout은 `PAYMENT_PENDING`, attempt는 `AUTHORIZATION_PENDING`, stub authorize/capture 호출 0
- canary probe: cart 요청이 첫 시도부터 401. k6 구매자 요청은 대부분 2xx
- db-stop에서 PostgreSQL stop/start와 audit은 동작. `oversell`, `duplicate_payment`, `reservation_converged`, `duplicate_remote`, `stuck_workflow`, `payment_effects` 모두 0
- load1: 17~51. 모든 실행이 `contaminated=true`
- 원자료: `~/.cache/atlas-chaos/results/20261202-162608-baseline/`, `20261202-163457-matrix/`

### 원인 후보(확정 아님)

1. canary 인증: `matrix.py`가 만든 canary 구매자 토큰이 probe에서 401. 같은 시기의 k6 구매자는 통과하므로 토큰 전달·갱신 경로 차이를 확인해야 함
2. 결제 승인: return 요청이 authorize를 호출하지 않고 attempt가 `AUTHORIZATION_PENDING`에 잔류. provider 호출 0은 token 해석 실패 또는 claim 대기 중 하나이며, 두 가설을 분리하는 로그는 아직 부재

두 원인 모두 하네스 코드 결함이며 제품 결함으로 미판정. 수정 뒤 같은 명령으로 재실행 필요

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
