# EXP-013: Gate 4 20분 로컬 보정

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2.7778 sessions/s`, VU `1`, S/P `-`

**상태:** 완료(보고서 전용). **추적:** [이슈 #81](https://github.com/Neo1228/ATLAS/issues/81)

## 검증 상태

- 세션 p95 / 보존식: `측정`(프로필별 10분 1회, 사전 60초, n=1, Windows 10 + Docker Desktop 29.7.2)
- VU 1개 충분성: `계산`(`preAllocatedVUs = ceil(2.7778 × 0.09756) = 1`, 도착 간격 360ms)
- K=1 대기열 경합: `설계상 제외`(도착률이 세션 p95보다 길어 동시 대기열 미형성)
- provider network latency, unknown result, 2×/4× matrix: `설계상 제외`(workload 미포함, 경합 프로필 추론 불가)
- Daily run / cross-machine 비교: `설계상 제외`(로컬 1회, Windows/Docker 조건 한정)

## 목적과 범위

- 1× 균일 arrival rate 10분 run 2회에서 Buyer flow 오류와 inventory invariant 비교. 비교 대상: 제약 없는 baseline, inventory 10%, K=1 queue saturation
- PayPal integration 이전의 local workflow 실험
- Provider network latency는 미포함
- 현재 payment contract: [D-081](../00-governance/decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md) 참고

## 환경·데이터·workload

- Windows 10 호스트, Docker Desktop Linux 엔진 `29.7.2`
- CPU 4개, 메모리 `4,109,647,872`바이트
- `compose.yaml`의 PostgreSQL `18.6`, 애플리케이션과 생성기는 로컬 Compose 네트워크에서 실행
- 격리 벤치마크가 아닌 공유 자원 진단
- 애플리케이션: `eclipse-temurin:25-jre`에서 빌드한 `atlas-application.jar` (`sha256:ecdc0adb37bde1a281c4d245a3cd535004b1fc8322d560f5b09463b248c81df0`). 호스트 포트는 비공개
- 생성기: 공식 `grafana/k6:2.3.0` (`sha256:2dd4756ec6e14e62778916e1eb850108e4b499304c02df56760fa0bdb0fba8`). 호스트 k6 설치와 애플리케이션 런타임 의존성 추가는 미실시
- 데이터베이스 격리: 일회용 `atlas_gate4`, Flyway V1–V5 적용, Hibernate `ddl-auto=validate` 통과
- 최종 PostgreSQL 데이터베이스 목록에 `atlas_gate4` 부재
- 기존 `atlas` 데이터베이스는 부하 기록에 미사용
- 스크립트: [`load-tests/gate4.js`](../../load-tests/gate4.js)
- 캠페인 생성과 오픈 후 대기열 참가 1회, 결제 시도 1회, 재고 예약 시에만 결제
- 폴링, 재시도, 대기 시간, 인위적 PSP 지연 0건
- 실행 ID: `gate4-pilot-20261103`, `gate4-baseline-20261103`, `gate4-queue-backlog-20261103`
- 도착률: `10,000 sessions / 60m = 2.7778 sessions/s`, 균일 분포
- 두 부하 프로필은 총 20분, 별도 1-VU 사전 검증은 60초
- 각 부하 프로필은 10분 실행(예정 세션 약 1,667개)
- 기준 구성 재고/K=`1,667/1,667`, 대기열 구성 재고/K=`167/1`, 티켓 TTL=`7,200s`
- 별도 1-VU 60초 전체 흐름 사전 실행에서 세션 p95 `97.56ms` 측정
- 고정 `preAllocatedVUs = ceil(2.7778 × 0.09756) = 1`, `maxVUs=1` 설정
- VU/자원 자동 확장 미적용

## 재현 방법

Windows의 Git Bash에서 실행:

```sh
repoRoot="$(pwd -W)"
docker compose up -d --wait postgres
docker compose exec -T postgres createdb -U atlas atlas_gate4
./gradlew :atlas-application:bootJar

MSYS_NO_PATHCONV=1 docker run --rm --name atlas-gate4-app --network atlas_default \
  -e ATLAS_SERVER_ADDRESS=0.0.0.0 \
  -e ATLAS_DB_URL=jdbc:postgresql://postgres:5432/atlas_gate4 \
  -e ATLAS_DB_USER=atlas -e ATLAS_DB_PASSWORD=atlas-local-only \
  -v "$repoRoot/atlas-application/build/libs/atlas-application.jar:/app.jar:ro" \
  eclipse-temurin:25-jre java -jar /app.jar
```

두 번째 터미널에서 고정한 k6 이미지로 사전 검증과 부하 프로필 실행

```sh
mkdir -p atlas-application/build/gate4-results
MSYS_NO_PATHCONV=1 docker run --rm --network atlas_default \
  -v "$repoRoot/load-tests/gate4.js:/gate4.js:ro" \
  -v "$repoRoot/atlas-application/build/gate4-results:/results" \
  -e ATLAS_BASE_URL=http://atlas-gate4-app:8080 \
  -e GATE4_PROFILE=baseline -e GATE4_MODE=pilot \
  -e GATE4_RUN_ID=gate4-pilot-20261103 \
  grafana/k6:2.3.0 run --summary-export=/results/gate4-pilot-20261103.json /gate4.js

MSYS_NO_PATHCONV=1 docker run --rm --network atlas_default \
  -v "$repoRoot/load-tests/gate4.js:/gate4.js:ro" \
  -v "$repoRoot/atlas-application/build/gate4-results:/results" \
  -e ATLAS_BASE_URL=http://atlas-gate4-app:8080 \
  -e GATE4_PROFILE=baseline -e GATE4_MODE=load \
  -e GATE4_RUN_ID=gate4-baseline-20261103 -e PREALLOCATED_VUS=1 \
  grafana/k6:2.3.0 run --summary-export=/results/gate4-baseline-20261103.json /gate4.js

MSYS_NO_PATHCONV=1 docker run --rm --network atlas_default \
  -v "$repoRoot/load-tests/gate4.js:/gate4.js:ro" \
  -v "$repoRoot/atlas-application/build/gate4-results:/results" \
  -e ATLAS_BASE_URL=http://atlas-gate4-app:8080 \
  -e GATE4_PROFILE=queue-backlog -e GATE4_MODE=load \
  -e GATE4_RUN_ID=gate4-queue-backlog-20261103 -e PREALLOCATED_VUS=1 \
  grafana/k6:2.3.0 run --summary-export=/results/gate4-queue-backlog-20261103.json /gate4.js

docker stop atlas-gate4-app
docker compose exec -T postgres dropdb -U atlas atlas_gate4
```

출력 디렉터리는 Gradle `build/` 아래, Git 제외 대상. 요약 보고서만 저장소 포함

## 결과

| 실행 ID / 프로필 | 시작 / 누락 반복 | Ticket | 결제 완료 | 재고 부족 | WAITING / checkout 409 |
|---|---:|---:|---:|---:|---:|
| `gate4-pilot-20261103` (60초, 1 VU) | 1,265 / 0 | 1,265 | 1,265 | 0 | 0 / 0 |
| `gate4-baseline-20261103` (10분) | 1,661 / 6 | 1,661 | 1,661 | 0 | 0 / 0 |
| `gate4-queue-backlog-20261103` (10분) | 1,667 / 0 | 1,667 | 167 | 1,500 | 0 / 0 |

| 실행 ID / 프로필 | HTTP 요청 / 실패 | 세션 p50 / p95 |
|---|---:|---:|
| `gate4-pilot-20261103` | 3,797 / 0 | 36.97 / 97.56 ms |
| `gate4-baseline-20261103` | 4,985 / 0 | 39.69 / 99.61 ms |
| `gate4-queue-backlog-20261103` | 3,503 / 0 | 21 / 57 ms |

기준 구성은 세션 1,667개 예약, k6 `dropped_iterations` 6건(0.36%) 기록. HTTP 요청 실패 0건
시작된 세션 1,661개는 모두 PAID 상태 도달. 대기열 프로필은 HTTP 실패 없이 반복 1,667회 전부 완료
의도적으로 제한한 재고는 소진, 대기열 밀림은 미발생

### 데이터베이스 스냅샷

| 프로필 | 초기 재고 | 사용 가능 | 예약 | 확정 | 보존식 |
|---|---:|---:|---:|---:|---|
| 사전 실행 | 1,667 | 402 | 0 | 1,265 | true |
| 기준 구성 | 1,667 | 6 | 0 | 1,661 | true |
| 대기열 구성 | 167 | 0 | 0 | 167 | true |

- 세 스냅샷 모두 `available + reserved + claimed = initial_capacity` 만족, 최종 상태는 부하 출력과 일치
- 기준 구성: `CHECKOUT_SUBMITTED` 티켓 1,661개, `PAID` 주문, `CAPTURED` 결제
- 대기열 구성: `CHECKOUT_SUBMITTED`/`PAID`/`CAPTURED` 흐름 167개, 재고 부족 `CHECKOUT_FAILED`/`FAILED` 흐름 1,500개
- `WAITING` 티켓과 checkout `409` 0건

### Docker 순간 측정값

| 측정 구간 | 앱 CPU / 메모리 | PostgreSQL CPU / 메모리 | k6 CPU / 메모리 |
|---|---:|---:|---:|
| 사전 실행 | 50.55% / 345.8 MiB | 12.96% / 88.19 MiB | 2.03% / 27.94 MiB |
| 기준 구성 | 10.91% / 335.1 MiB | 3.85% / 86.57 MiB | 2.09% / 32.14 MiB |
| 대기열 구성 | 4.62% / 335.6 MiB | 3.29% / 87.42 MiB | 1.74% / 11.04 MiB |

이 값은 `docker stats --no-stream` 순간 스냅샷, 최대값이나 시계열 측정값 아님

## 근거 보강

- 주장/결정: 1× 균일 도착률 `2.7778 sessions/s`에서 세션 p95 `57–100ms`, `available + reserved + claimed = initial_capacity` 보존식 성립, K=1 동시 대기열 경합은 미시험
- 측정 환경/표본: Windows 10 + Docker Desktop Linux `29.7.2`, CPU 4개/RAM `4,109,647,872`바이트, PostgreSQL `18.6`, k6 `2.3.0`; 프로필별 10분 1회, 사전 60초, 반복 0회(n=1)
- 가정/가설: 세션 도착 간격 `360ms`가 세션 p95 `57–100ms`보다 길어 고정 VU 1개로 충분하다는 가설, test provider 즉시 success 가정
- 공식/재계산: `preAllocatedVUs = ceil(2.7778 × 0.09756) = 1`; 도착 간격 `1 / 2.7778 = 360ms`; 기준 구성 dropped `6 / 1,661 = 0.36%`
- 신뢰도/한계: 실측 1회 / 공유 자원 진단, provider network latency / unknown result / 2×/4× matrix / queue polling delay는 `설계상 제외`(경합 프로필 추론 불가)
- 참조: [capacity-model](../02-decisions/capacity-model.md) §3 Little's Law, [sizing-envelope](../02-decisions/sizing-envelope.md), [external-capacity-review](../02-decisions/external-capacity-review.md)

## 해석과 한계

선택한 1× 속도에서 세션 도착 간격은 약 `360ms`, 측정 세션 p95는 `57–100ms`. 고정 VU 1개 환경에서 세션 대부분이 다음 도착 전에 종료되어 K=1 대기열 프로필의 동시 대기열 경합은 미시험
낮은 도착률에서 재고 소진 상황과 재고 보존 확인. 실제 경합 프로필에는 별도로 정한 더 높은 도착률이나 더 긴 checkout 슬롯 점유 필요. 여기서는 어느 쪽도 추론·추가 미실시

- Baseline의 `dropped_iterations` 6건은 원인 미분리
- test provider adapter가 success를 즉시 반환
- network latency와 provider unknown result는 workload 미포함
- Daily run, 2×/4× matrix, queue polling delay, cross-machine comparison은 `설계상 제외`(1× 단일 조건, 로컬 진단)
- 결과는 Windows/Docker 조건에 한정
