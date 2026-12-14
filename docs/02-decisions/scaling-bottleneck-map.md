# ATLAS 확장 병목 지도

**추적 이슈:** [#360](https://github.com/Neo1228/ATLAS/issues/360)

**상태:** 실측 기반, 로컬 3–5 replica 환경

## 이 문서의 목적

개별 실험의 "이 설정을 바꾸니 좋아졌다" 기록과 달리, 이 문서는 **부하 증가 시 계층별 붕괴 순서**의 지도

목적 두 가지

1. **다음 병목 예측.** 현재 고친 계층이 아닌 그 다음의 사전 파악
2. **인프라 도입 시점 결정.** 측정이 지목하지 않은 계층은 미변경

## 먼저 읽을 것: 측정 전 앱 워밍업

이 문서 초기 수치 일부는 **콜드 스타트 오염**. JVM은 요청량만큼 코드를 컴파일하고 replica 재시작 시 그 상태가 초기화. 재시작 직후 첫 측정은 설정 차이보다 **컴파일 진행도**를 더 크게 반영

동일 설정(pool 5) 640 VU 연속 6회 결과. 각 회차 45초

| 회차 | 완료 it/s | avg | p95 |
| ---: | ---: | ---: | ---: |
| 1 | 40.0 | 9,025 ms | 16,517 ms |
| 2 | 62.4 | 3,676 ms | 8,668 ms |
| 3 | 83.9 | 2,893 ms | 7,045 ms |
| 4 | 100.2 | 1,947 ms | 5,395 ms |
| 5 | 109.6 | 1,813 ms | 4,760 ms |
| 6 | 127.3 | 1,770 ms | 4,235 ms |

**측정 대상 불변에도 처리량 3.2배 증가.** 6회차(127.3)는 이 문서 기준선(127.9)과 0.5% 차이 — 기준선 정확, 그 사이 비교 측정은 무효

**규칙:** replica 재시작 실험은 **최소 5회 연속 측정 수렴 후** 비교. 수렴 판정 기준은 같은 설정 연속 회차 차이 10% 이내

## 측정된 확장 곡선

3–5 replica, PostgreSQL 2 vCPU, PgBouncer, 2M 상품 기준

> 아래 곡선은 **replica당 Hikari pool = 5** 측정. pool 크기 변경 결과는 [2단계](#2단계-연결-예산의-즉시-붕괴) 절에 별도 정리

| Offered it/s | HTTP RPS | 완료 | 드롭 | avg | p95 | 지배 병목 |
| ---: | ---: | ---: | ---: | ---: | ---: | --- |
| 40 | 240 | 4,801 | 0% | — | 6.5 ms | 미해당 |
| 80 | 480 | 9,601 | 0% | — | 7.3 ms | 미해당 |
| 160 | 480–960 | 24,001 | **0%** | 2 ms | 4 ms | 미해당 |
| 320 | 960 | 38,400 | **0%** | 2 ms | 5 ms | 미해당 (여유) |
| 640 | 1,920 | 24,076 | **68.7%** | 1,356 ms | 3,428 ms | **PostgreSQL + 앱 CPU** |

**검증된 안전 구간 320 it/s(960 RPS)**, 640 it/s에서 붕괴

## 병목의 순서

부하 증가에 따른 계층 순차 노출. 각 단계는 **측정 확인 후에만** 다음 단계로 이행

```text
1. 잘못된 구성        pooler를 안 거치는 replica  → 측정 자체가 틀림
2. 커넥션 예산 초과    pool 20 × 3 = max_connections 60 → 즉시 붕괴
3. 로드밸런서 연결     worker_connections 4096 vs 6.5천 연결 → p95 12.8s
4. PostgreSQL CPU     640 it/s에서 130–159% → 현재 벽
5. (측정) 앱 CPU    5대 모두 75–82%, 여유 있음
```

### 1단계: 잘못된 구성의 측정 오염

`compose.capacity-distributed.yaml`이 replica에 `ATLAS_DB_URL: jdbc:postgresql://postgres:5432/atlas`를 하드코딩해 뒤에 붙인 pooler 오버레이를 덮어쓴 상태. 이 상태의 "pooler 측정"은 pooler를 한 번도 거치지 않은 값

**교훈:** 인프라 추가에도 성능이 그대로라면 **실제 사용 여부** 우선 확인. 설정 파일 우선순위는 성능보다 먼저 검증할 대상

### 2단계: 연결 예산의 즉시 붕괴

| replica당 pool | 총 연결 | 드롭 | 달성 |
| ---: | ---: | ---: | ---: |
| 5 | 15 | 4.9% | 152 it/s |
| 20 | **60** | **73.1%** | 43 it/s |

`max_connections=60`에 3×20=60이 맞닿자 `FATAL: sorry, too many clients already` 261회 발생. **연결 예산은 선형이 아니라 절벽.**

#### pool 크기 최적점은 총합 상한이 결정

앞선 측정의 "pool을 늘려도 효과가 없다" 정리는 **재시작 직후 각 1회씩** 측정값. 같은 조건의 수렴 반복 시 결론 변경

5 replica, 640 VU, PgBouncer 경유, 워밍업 수렴 후:

| replica당 pool | 총 클라이언트 | 완료 it/s | p95 | PostgreSQL CPU | 실패 |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 5 | 25 | 127.3 | 4,235 ms | 140–159% | 0% |
| **10** | **50** | **205.1** | **1,017 ms** | 147–175% | **0%** |
| 25 | 125 | 39.8 | 17,403 ms | — | 0% |

**pool 5에서 10으로 처리량 61% 증가, p95 4.2초에서 1.0초로 감소.** 그러나 25 상향 시 재붕괴. 원인은 pgbouncer 설정

```text
max_db_connections = 52     # 서버 연결 총합 상한
max_client_conn    = 400    # 클라이언트 연결 상한

pool 5  -> 25 clients  (52의 48%, 여유)
pool 10 -> 50 clients  (52의 96%, 최적)
pool 25 -> 125 clients (52의 240%, 48초까지 대기)
```

pool 25에서 `show pools`는 `cl_active=125, cl_waiting=0, maxwait=48`. 클라이언트 125개가 서버 연결 52개를 나눠 쓰며 **48초까지 대기**

`cl_waiting=0`인데 지연이 큰 이유 — pgbouncer가 클라이언트 연결을 **이미 받아들인 뒤** 쿼리 실행 시점에 서버 연결 대기. 즉 클라이언트 queue에 미표시

**교훈:** pool 크기는 앱 설정이 아니라 **총합 예산**. `replica 수 × replica당 pool ≤ pooler 서버 연결 상한` 우선 확인, 상한 초과 시 "더 많은 연결"이 "더 긴 대기"로 전환

### 3단계: 앱보다 먼저 죽는 로드밸런서

640 it/s에서 Tomcat executor `active 0, queued 3–4` — 앱은 요청을 **받지도 못한** 상태. LB는 `ESTABLISHED 3,511 + TIME_WAIT 3,012`를 감당하려 했고 `worker_connections 4096` 초과

`worker_connections 16384` + `keepalive_requests 10000` 수정 후:

| 항목 | 변경 전 | 변경 후 |
| --- | ---: | ---: |
| p95 | 12,841 ms | **3,428 ms** |
| 드롭 | 67.6% | 68.7% |

**지연 3.7배 개선, 드롭 그대로.** LB는 원인의 일부, 진짜 벽은 그 뒤

**교훈:** "앱이 느리다" 관측이 항상 앱 문제는 아님. 유휴 상태 앱(`active 0`)은 **요청 미도착** 신호

### 4단계: 현재 벽은 PostgreSQL

LB 수정 후 5 replica 640 it/s 측정

| 시각 | 앱 CPU (5대) | PostgreSQL | Tomcat queued |
| ---: | --- | ---: | ---: |
| 17초 | 76–82% | **130%** | 343 |
| 34초 | 71–89% | **141%** | 211 |
| 51초 | 46–86% | **140%** | 441 |
| 68초 | 76–78% | **159%** | 332 |

앱 5대 75–82% **균등 분산**, 1단계 keepalive 편중 해소. PostgreSQL 130–159%로 **2코어 초과 시도 상태**. Tomcat queued 200–440은 앱의 DB 응답 대기 적체

**확장 방향 전환점.** 앱 replica 증설에도 DB 부하만 비례 증가

## 지금 시점의 판단

pool 10, 640 VU 워밍업 수렴 상태 관측

| 계층 | 상태 | 다음 조치 |
| --- | --- | --- |
| 로드밸런서 | 16,384 연결, 편중 해소 | 유지 |
| 앱 (5 replica) | 75–93%, 여유 | **증설 효과 0** (DB가 벽) |
| PgBouncer | clients 50 / 상한 52, waiting 0 | **pool 10이 상한 안의 최적점** |
| **PostgreSQL** | **147–175%, 2 vCPU** | **다음 투자 지점** |

pool 5 → 10은 **앱 설정 한 줄**로 61% 획득. 앱·인프라 증설 없이 얻은 개선이므로 이 항목 우선 적용 후 나머지 증설 효과의 올바른 측정 전제

pool 10 상향 후에도 PostgreSQL 147–175% — DB 연산이 다음 벽이라는 결론 유지. 다만 "증설해도 효과 없음"의 근거는 **pool 10 재측정** 필요. pool 5 상태의 DB CPU 관측은 앱 대기 때문에 실제 실행량보다 낮게 보인 값

## PostgreSQL이 벽일 때 선택지

측정이 DB를 지목 — 인프라 검토 정당화. 단 순서가 전제

| 선택지 | 조건 | 예상 효과 | 검증 방법 |
| --- | --- | --- | --- |
| **쿼리, 인덱스 개선** | 요청당 6.02 쿼리 | DB 시간 자체 감소 | 같은 부하에서 DB CPU |
| **DB 코어 확장** | 2 vCPU 포화 | 상한 상승 | 4 vCPU에서 640 재측정 |
| **read replica** | 읽기 비중 확인 필요 | 읽기 부하 분산 | replica lag + p95 |
| **캐시** | 반복 읽기 확인 필요 | DB 읽기 제거 | hit ratio + DB CPU |

**우선순위 쿼리/인덱스, DB 코어, replica/캐시 순.** 앞의 둘은 측정 근거 기존(요청당 6.02 쿼리와 2 vCPU 130–159%). 뒤의 둘은 **읽기/쓰기 비중과 반복 패턴** 선측정으로 확보

## 아직 측정하지 않은 것

정직한 기록

| 항목 | 이유 |
| --- | --- |
| 읽기 대 쓰기 비중 | `pg_stat_statements`로 쿼리 수는 쟀지만 부하 유형 분리는 안 함 |
| DB 코어 4 vCPU에서의 확장 | 설계상 제외 — 이 실험은 2 vCPU 범위, 4 vCPU는 선형 확장 가정만 존재 |
| read replica lag | replica 미기동 |
| 캐시 hit ratio | 캐시 미도입 |
| 640 초과 구간 | 붕괴 지점이라 측정 불가 |

## 관측 공백

측정 중 발견한 모니터링 문제

- Prometheus scrape target 고정(`app-a/b/c`)으로 **app-d/e 수집 누락**, replica 증설에도 지표 미노출
- nginx 에러 로그 미기록으로 연결 고갈 로그 확인 불가(이번에 `error_log` 추가)
- PgBouncer 지표는 exporter를 붙인 뒤에야 확보(`admin_users` 미지정으로 첫 시도 실패)

**replica 증설 시점의 관측 동시 확장** 필요 — 확장 검증 조건. 미확장 시 "늘렸는데 왜 안 빨라지지" 진단 불가

## 재현

```bash
# 5 replica, pooler 경유, LB 16384
ATLAS_POOL_SIZE=5 \
ATLAS_DB_URL="jdbc:postgresql://pgbouncer:5432/atlas" \
ATLAS_POOLER_SIZE=48 ATLAS_POOLER_MAX_DB=52 \
docker compose -f compose.yaml \
  -f 로컬 산출물/compose.capacity-node.yaml \
  -f 로컬 산출물/compose.capacity-distributed.yaml \
  -f 로컬 산출물/compose.capacity-pooler.yaml \
  --profile observability --profile loadtest up -d
```

## 이 문서의 한계

- 단일 호스트(Docker VM 8 CPU / 13.5 GiB) 측정. 앱, DB, LB, k6의 같은 커널 공유 — 절대 수치는 프로덕션과 상이
- 2M 상품 합성 데이터, 실제 접근 분포(핫키, 캐시 적중)와 차이
- `docker stats` 5초 샘플 — 순간 최대 아님
- 640 it/s 드롭 68.7%는 **여러 계층 동시 포화** 결과, 단일 원인 귀속 불가
- 데이터셋 크기의 측정 중 증가
  - 각 부하 실행이 실제 주문·결제를 생성 — `purchase_order`는 하루 4,520 → 10,934 행으로 증가
  - 서로 다른 시각의 처리량 비교 시 이 증가를 교란 변수로 포함

## 측정 환경 기록 (도입)

이 문서의 여러 수치가 **호스트 과부하 상태 측정값**. 그 상태를 기록하지 않아 나중에 "이 값이 유효했는가" 판정 불가. 실제로 세션 후반 `load average 15.9 / 11코어` 상태 측정값을 정상값과 비교해 회귀라고 오판한 사례

그래서 관측 스택에 **호스트 지표 수집**과 **시계열 영속화** 추가

```yaml
prometheus:
  command: [--storage.tsdb.retention.time=30d]
  volumes: [atlas-prometheus-data:/prometheus]

node-exporter:
  # /proc, /sys 를 읽어 load average·CPU·메모리를 노출한다.
```

### 측정 전 확인 절차

1. `node_load1`이 코어 수(11)보다 작은지 확인

   ```promql
   node_load1
   ```

2. 직전 실험과 같은 조건인지 확인(같은 VU, 같은 replica 수, 같은 pool)
3. 측정 후 `node_load1` 재확인 — 실험 중 과부하 여부 확인

### 이 결정의 근거

"측정 없이 성능을 주장하지 않는다"는 규칙([ADR-0045](adr/ADR-0045-connection-cost-measurement.md)) 준수를 위해 **측정 환경 자체도 측정 대상**. 휘발성 콘솔 출력 의존 시 규칙 준수 불가

## 근거 보강

- 주장: 3–5 replica / PostgreSQL 2 vCPU에서 검증된 안전 구간 320 it/s(960 RPS), 640 it/s에서 드롭 68.7%로 붕괴, 병목 순서는 로드밸런서 → PostgreSQL
- 측정 환경: 단일 호스트 Docker VM 8 CPU/13.5 GiB에 앱 / DB / LB / k6 같은 커널 공유, 2M 상품 합성 데이터, `docker stats` 5초 샘플, replica 재시작 실험은 45초 × 6회 수렴 후 비교
- 가정/가설: 2M 상품의 실제 접근 분포 가정 부재, hot key / 캐시 적중 분포 미반영, pool 10 최적점은 `max_db_connections=52` 전제 한정
- 공식/재계산: 연결 예산 `replica 수 × pool ≤ pooler 서버 상한` — 5 × 10 = 50 ≤ 52(96%), 5 × 25 = 125 > 52에서 `maxwait=48`초, 3 × 20 = 60 = `max_connections` 60에서 즉시 붕괴, pool 5 → 10 처리량 205.1 ÷ 127.3 = 1.61배(+61%), p95 4,235 ÷ 1,017 = 4.16배
- 신뢰도: 측정, 단일 호스트 절대 수치의 운영 전이 불가, 세션 후반 `load average 15.9/11코어` 오염 창과 `purchase_order` 4,520 → 10,934행 증가가 교란 변수, 640 초과 구간은 붕괴 지점이라 설계상 제외, 4 vCPU 확장은 가정, 읽기/쓰기 비중은 설계상 제외
- 링크: [capacity-model.md](capacity-model.md) §3 / §5, [sizing-envelope.md](sizing-envelope.md) §3.2 / §3.4, [external-capacity-review.md](external-capacity-review.md) §4.1, [capacity-claim-register.md](capacity-claim-register.md), [ADR-0045](adr/ADR-0045-connection-cost-measurement.md)

## 검증 상태

- 측정: 3–5 replica / PostgreSQL 2 vCPU 안전 구간 320 it/s, 640 it/s 드롭 68.7%, pool 5→10 처리량 1.61배
- 계산: 연결 예산 `replica 수 × pool ≤ pooler 상한`, p95 4.16배, 단일 호스트 절대 수치
- 가정: 2M 상품 접근 분포와 hot key / 캐시 적중 미반영, 4 vCPU 확장은 선형 가정
- 설계상 제외: 640 초과 구간은 붕괴 지점이라 측정 불가, 읽기/쓰기 비중은 이 실험 범위 밖
