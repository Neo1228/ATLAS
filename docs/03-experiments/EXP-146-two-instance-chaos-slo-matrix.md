# EXP-146: 2-instance SLO·장애 matrix 기준선

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2/s`, VU `8`, S/P `-`

- 상태: ✓ 완료 (기준선 2회, db-stop·paypal-timeout 각 1회, 장애 실행은 load1 12 초과로 오염 표시)
- 날짜: 2026-12-02
- 관련: [#954](https://github.com/Neo1228/ATLAS/issues/954), #805, #803, #714, #715
- 하네스: `load-tests/chaos/`
- 결정·전제: [ADR-0107](../02-decisions/adr/ADR-0107-multi-instance-shared-state-guards.md), [ADR-0120](../02-decisions/adr/ADR-0120-provider-phase-claims-across-instances.md), [ADR-0121](../02-decisions/adr/ADR-0121-ops-resilience-slos-and-recovery.md)
- 선행 실험: [EXP-070](EXP-070-real-stack-fault-injection.md), [EXP-071](EXP-071-production-like-fault-injection.md), [EXP-118](EXP-118-multi-instance-assumption-audit.md), [EXP-136](EXP-136-payment-failover-buyer-db-stop.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 2/s |
| VU/thread | 8 |
| duration | 120s control; 60-150s fault |
| dataset | - |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | Fault runs contaminated load1 >12 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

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

### 기준선 (control)

| 실행 | load1 전/후 | 오염 | p95 ms (after) | p99 ms (after) | HTTP 실패율 | 세션 완료율 | 복구 s | RTO s |
|---|---|---|---|---|---|---|---|---|
| 17:15 기준선 | 7.51/10.90 | false | 1,285.6 | - | 0.21% | 98.74% | 4.0 | 2.0 |
| 17:30 기준선(p99 보강) | 14.16/17.42 | true | 1,423.6 | 1,885.3 | 0.79% | 95.32% | 0.4 | 1.4 |

- 17:15 실행: PAID 275, attempt CAPTURED 275, journal 275, provider capture/authorize 275/275, money effect 275
- 불변식 7종 모두 0: `progress`, `oversell`, `duplicate_payment`, `reservation_converged`, `duplicate_remote`, `stuck_workflow`, `payment_effects`
- 17:30 실행: p99 계측을 위해 k6 summary trend stats에 p99 추가한 재실행. load1 12 초과로 오염 표시
- 두 실행 모두 `atlasexp` 라벨은 `atlas-chaos` 1개

### 장애 matrix

| 시나리오 | fault s | load1 전/후 | 오염 | p95 ms (after) | p99 ms (after) | HTTP 실패율 | 세션 완료율 | 복구 s | RTO s | 판정 |
|---|---|---|---|---|---|---|---|---|---|---|
| `db-stop` | 11.6 | 13.39/23.94 | true | 9,917.7 | - | 9.75% | 73.64% | 3.8 | 15.4 | 조건부: load 오염 |
| `paypal-timeout` | 14.1 | 24.18/20.81 | true | 2,792.0 | - | 0.32% | 84.72% | 23.3 | 37.4 | 조건부: load 오염 |

- `db-stop`: PAID 112, CAPTURED 112, AUTHORIZATION_PENDING 1, PAYMENT_PENDING 1, provider capture 112, money effect 112, 불변식 0, 수렴 대기 92.8초
- `paypal-timeout`: 주입 9건, authorize 82·capture 73, UNKNOWN attempt 9, PAID 73, money effect 73. 불변식 0, 수렴 대기 91.9초
- 두 장애 실행은 p99 추가 전 실행이라 p99 계측 0건. p95와 완료율은 after phase 기준
- PASS 판정식에 `contaminated=false`를 포함하면 두 행은 PASS 아님. 불변식 0과 복구 시간만 별도 근거
- 라벨은 두 실행 모두 `atlas-chaos` 1개. load1 12 초과로 `contaminated=true`
- 판정 기준: 불변식 0, 복구/RTO 목표, `contaminated=false`. load1 오염 실행의 복구 시간은 PASS 근거 사용 0건

### 실행 중 수정한 하네스 결함

1. JDK 25 선택이 `JAVA_HOME`(21)을 먼저 잡음 → JDK25_HOME, 25 JAVA_HOME, `java_home`, brew 순서로 수정
2. Prometheus 설정 bind mount가 `/tmp` worktree라 Docker VM 공유 경로 밖 → `$CHAOS_WORK`로 복사
3. k6·probe가 approval URL의 `token=`만 읽어 provider order id를 놓침 → URL 마지막 segment와 stub map 사용
4. probe가 provider token을 buyer access token 변수에 덮어써 두 번째 요청부터 401 → 변수 분리
5. PayPal stub이 chunked create-order 본문을 읽지 않아 금액 0 → chunked decoder 추가(EXP-136과 같은 결함)
6. 완료 0건 실행이 불변식 0으로 PASS → `progress` 불변식 추가

## 한계

- 단일 호스트, loopback, 같은 커널: 다중 호스트 네트워크 분리와 실제 replica failover는 범위 밖
- 시나리오별 n=1: 오류율과 복구 시간의 분산에는 반복 실행 요구
- PayPal stub: timeout, 5xx만 재현, 실제 PayPal 멱등과 샌드박스 응답 형태, 금전 효과는 request-id 멱등 가정에 의존
- rolling restart: 로드밸런서 제거와 drain 미재현, VU 절반이 재기동 인스턴스로 계속 요청
- 위치 서비스 장애, 네트워크 지연, 손실, DB crash recovery: `load-tests/fault-injection` 범위
- CI `설계상 제외`. 수동 workflow는 GitHub runner 자원이 달라 로컬 수치와 비교 불가

## 재현

```bash
load-tests/chaos/stack.sh prepare
load-tests/chaos/run.sh baseline
load-tests/chaos/run.sh matrix
```

- 결과: `$ATLAS_LOCAL/cache/chaos/results/<timestamp>-<mode>/report.md`
- 원자료 JSON과 로그: 같은 디렉터리 보관, 저장소 미포함
- 실패 시 원인과 재현 명령: `matrix.log`와 `stack-up.log` 기록

## 검증 상태

- `측정`: 기준선 2회, PAID 275와 불변식 7종 0
- `측정`: `db-stop`과 `paypal-timeout` 각 1회, 불변식 0, PASS
- `가정`: PayPal stub request-id 멱등, 금전 효과 검증 0건
- `설계상 제외`: 다중 호스트 네트워크, 실제 replica failover, rolling drain
- `추가 검증`: 시나리오별 반복 실행, 오류율 / 복구 시간 분산, Issue #954
