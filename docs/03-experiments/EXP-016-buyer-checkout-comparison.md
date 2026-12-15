# EXP-016: Buyer checkout 판매자 분할 비교

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2.78 sessions/s`, VU `1`, S/P `-`

> **원자료 보관 정책:** 이 문서의 표는 측정 결과의 정본. k6 summary, EXPLAIN JSON 같은 원자료는 재현 시 로컬 재생성, 저장소 커밋 0(용량·노이즈)

**상태:** benchmark 기록, JWT enforcement 이전 실행

> [!WARNING]
> 현재 Seller API는 JWT 요구; k6 setup의 Bearer token 미전송
> account/Seller onboarding의 현재 인증 계약 정합 뒤 재실행 필요; 기존 결과는 당시 구현 기준 보존

## 목적과 범위

- 비교 대상: 동일 두 Cart line의 한 SellerOrder 합침 경로(A)와 두 SellerOrder 분리 경로(B)
- 수집: HTTP request RPS, 완료 checkout session TPS/latency, JVM·PostgreSQL 지표
- Q-008의 `2.78 sessions/s`는 합성 arrival input, 운영 traffic 수요·capacity 해석 아님

## 환경·데이터·workload

- 앱과 k6 모두 선택적 Compose 프로파일로 실행, 선행 앱 JAR 생성과 서비스 시작

```sh
./gradlew :atlas-application:bootJar
docker compose --profile observability up --build -d application postgres-exporter prometheus grafana
```

- App image build context: `atlas-application/Dockerfile`과 `atlas-application/build/libs/atlas-application.jar` 두 파일
- API와 management port는 host publish 0
- Compose 내부 k6, Prometheus가 `application:8080/8081` 접근
- PostgreSQL `5432`, exporter `9187`, Prometheus `9090`, Grafana `3000`은 host loopback publish만
- Host `bootRun`의 API·management listener 기본 `127.0.0.1` bind
- k6: published port 없이 Compose network에서 `http://application:8080` 직접 요청
- k6 `setup()`: timed scenario 전 같은 API로 synthetic Seller/Product/SKU 생성
- Host `bootRun` listener `127.0.0.1` bind로 Prometheus container scrape 경로 사용 불가
- Compose 앱 container 내부만 `0.0.0.0` override
- k6 Compose service는 `loadtest` 프로파일 전용, `observability` metrics stack 기본 `up` 미시작
- 일회성 실행: `--profile observability --profile loadtest run --rm k6 ...` 두 프로파일 선택
- Prometheus: TSDB volume/retention override 0; container 제거 시 time series 삭제
- 필요 query 결과는 coordinator 별도 export
- Grafana: persistent volume 0, dashboard provisioning 복원
- k6 structured summary: `docs/03-experiments/results/exp-016:/results` bind mount의 `SUMMARY_FILE=/results/<run-id>.json`; 테스트 summary이며 raw Prometheus TSDB 아님
- Dashboard 수집: HTTP 처리율/p95; JVM heap/process CPU
- Dashboard 수집: PostgreSQL active connections, commit, deadlock
- 해당 지표만으로 DB wait 원인 확정 불가
- 이번 run: tracing/OTel/custom instrumentation 0
- Metrics 원인 분리 불가 시에만 Tempo/Alloy tracing 후속 검토
- HTTP p95 dashboard panel용 bucket series: `application-observability.yml`에서만 `management.metrics.distribution.percentiles-histogram.http.server.requests=true` 활성화
- 해당 histogram은 관측용이며 SLO·latency threshold 정의 0
- Prometheus scrape interval 5초; 120초 pilot의 24회 scrape로 짧은 신호 변화 관찰
- Collector overhead: pilot 자원 사용량 포함, 별도 분리 측정 0; 실제 부하 120초 pilot 제한

## 재현 방법

`load-tests/buyer-checkout.js` 환경 계약:

| 변수 | 필수/기본 | 의미 |
|---|---|---|
| `BASE_URL` | required; command passes `http://application:8080` | Compose-internal app origin |
| `PROFILE` | required | `one-seller` or `two-seller` |
| `RUN_ID` | required, `[A-Za-z0-9_-]{1,32}` | Unique synthetic-data and buyer/key prefix per run |
| `UNIT_PRICE_WON` | required positive integer; commands use synthetic `100` | Equal seeded unit price; not production pricing |
| `DURATION` | default `120s`; command passes explicitly | Calibration or pilot duration |
| `SESSION_RATE_NUMERATOR` | default `278`; command passes explicitly | Constant-arrival-rate numerator |
| `SESSION_RATE_TIME_UNIT` | default `100s`; command passes explicitly | Default input is `278/100s = 2.78` synthetic sessions/s |
| `FIXED_VUS` | required positive integer; no default | Fixed concurrency for preallocated and max VUs |
| `SUMMARY_FILE` | required by examples | `/results/<run-id>.json` on writable results mount |

- 모든 script 입력은 `k6 run` 뒤, script path 앞의 CLI `-e KEY=value` 전달
- Compose service environment 값만으로 k6 `__ENV` 미충족

### 1-VU calibration 및 고정 concurrency

- Profile별 60초, 1-VU calibration 선행; `summaryTrendStats`는 `med`, `p(95)`, `p(99)` 기록; `med`는 p50
- Script JSON `checkoutSessionLatencyMs.p50`, `.p95`, `.p99` 각각 기록, VU 산정은 `.p95`
- 고정 VU 공식: `ceil(2.78 sessions/s × observed p95 session duration in seconds)`; p95 0.8초면 `ceil(2.78 × 0.8) = 3 VUs`
- 0.8초는 산식 예시, 측정값 아님; p95 표본 0이면 임의 VU 없이 setup/checkout 조사 또는 calibration 재실행
- 실측 calibration p95: one-seller `61.2ms`, two-seller `39ms`; 산식상 두 profile fixed VU `1`; 원본 `one-seller`, `two-seller`

```sh
mkdir -p docs/03-experiments/results/exp-016
docker compose --profile observability --profile loadtest run --rm k6 run \
  -e BASE_URL=http://application:8080 \
  -e PROFILE=one-seller -e RUN_ID=exp016-cal-a \
  -e UNIT_PRICE_WON=100 -e DURATION=60s \
  -e SESSION_RATE_NUMERATOR=278 -e SESSION_RATE_TIME_UNIT=100s \
  -e FIXED_VUS=1 -e SUMMARY_FILE=/results/exp016-cal-a.json \
  /scripts/buyer-checkout.js

docker compose --profile observability --profile loadtest run --rm k6 run \
  -e BASE_URL=http://application:8080 \
  -e PROFILE=two-seller -e RUN_ID=exp016-cal-b \
  -e UNIT_PRICE_WON=100 -e DURATION=60s \
  -e SESSION_RATE_NUMERATOR=278 -e SESSION_RATE_TIME_UNIT=100s \
  -e FIXED_VUS=1 -e SUMMARY_FILE=/results/exp016-cal-b.json \
  /scripts/buyer-checkout.js
```

- Calibration 중 1 VU의 2.78 sessions/s 도착 전량 수행 실패 가능; session p95는 완료 세션 표본 계산, `droppedIterations` 함께 기록
- calibration p95 표본 부족 시 해당 profile의 비교 가능 고정 VU 도출 실패 한계 기록
- 각 calibration 결과의 양의 정수를 shell 환경 변수 `FIXED_VUS_A`, `FIXED_VUS_B`에 설정
- `maxVUs`는 `FIXED_VUS`와 항상 동일, autoscaling 0; Pilot 전 API 요청 준비 확인

```sh
docker compose --profile observability --profile loadtest run --rm k6 run \
  -e BASE_URL=http://application:8080 \
  -e PROFILE=one-seller -e RUN_ID=exp016-cal-a \
  -e UNIT_PRICE_WON=100 -e DURATION=60s \
  -e SESSION_RATE_NUMERATOR=278 -e SESSION_RATE_TIME_UNIT=100s \
  -e FIXED_VUS=1 -e SUMMARY_FILE=/results/exp016-cal-a.json \
  /scripts/buyer-checkout.js
```

- 세션 오류·dropped iterations는 summary 기록
- fixed pool의 target arrival rate 유지 실패는 비교 제한 보고, 처리 용량 결과 해석 아님
- variability/sample/telemetry 부족 시에만 새 RUN_ID로 각 profile 3회 × 120초 확장, 사유 기록

### Seed·workload·reset

- k6 `setup()`: timed workload 전 Seller/Product/SKU API 생성; Setup 오류는 run 시작 전 중단
- Script: JWT enforcement 이전 작성, 현재 보호 Seller API에 token 미전송
- 재사용 전 현재 auth contract 정합 account onboarding 갱신 요건
- Profile A: Seller 1명, SKU 2개; B: Seller 2명, 각 SKU 1개
- Product/SKU ID: RUN_ID/profile/line 조합; Seller/Product UUID: API 발급
- Setup 요청: `phase=setup` tag로 측정 counter 제외
- 두 SKU 가격: 동일 `UNIT_PRICE_WON`; 세션당 각 SKU quantity 1
- SKU별 `initialStock`: arrival rate·duration 계산, 추가 headroom 0; `ceil((SESSION_RATE_NUMERATOR / SESSION_RATE_TIME_UNIT 초) × DURATION 초)`
- 기본 120초 pilot: `ceil((278 / 100) × 120) = 334`개/SKU; 60초 calibration: 167개/SKU
- 각 session: SKU별 1개 소비; Checkout 총액 `2 × UNIT_PRICE_WON`
- Timed workload: 4 HTTP request — Cart line 추가 2회, `POST /api/buyers/{buyerRef}/cart/checkout`, 응답 checkoutId의 `POST /api/checkouts/{checkoutId}/payment`
- 각 iteration: 고유 buyerRef/idempotency key; A child order 1개, B 2개 생성 확인
- 완료 계산: 당시 deterministic payment test adapter의 `paymentState=CAPTURED`만
- Seeded rows: DB 지속, API 삭제 endpoint 0
- controlled run 사이: 해당 EXP-016 Compose project만 제거
- `--volumes`로 PostgreSQL state 초기화, migrations 재적용
- 매 run: 새 RUN_ID와 동일 fresh schema/seed policy

### 초기 sweep 폐기 근거

- 초기 exploratory sweep: 같은 DB 초기화 없이 연속 실행, transaction row 누적
- Seller별 결과 차이와 table-growth 효과 분리 불가 → 비교 결과 제외
- 초기 k6 summary: `results/exp-016/exploratory/` 보관
- 최종 표: profile/run별 fresh DB 적용 결과만

## 결과

- HTTP RPS: timed request 직후 k6 `measured_http_requests` counter rate, setup 호출 제외
- 정상 세션당 4 요청, 조기 오류 시 요청 수 감소 소지
- 완료 세션 TPS: cart 설정, checkout, payment capture/검증 전부 성공한 `completed_checkout_sessions` rate; 요청 RPS와 별개
- 지연: 완료 `checkout_session_duration` p50/p95/p99(ms)
- 오류/드롭: `checkout_session_errors`, `droppedIterations` count
- 표본: 시작 `checkout_session_samples`, 완료 `completed_checkout_sessions` sample count; Seed IDs/stock, pilot JSON stdout 보존

### Controlled 결과: fresh DB

- 세 run마다 profile별 DB 초기화
- 각 run: 120초, `2.78 sessions/s`, fixed `1 VU`, line 2개
- 동일 KRW total, SKU당 initial stock 334
- Stock: `ceil(2.78 × 120)` 산정

| Profile | Sessions | HTTP RPS median [min–max] | Checkout TPS median [min–max] | 오류/dropped |
|---|---:|---:|---:|---:|
| one-seller | 3 runs / 1,002 | 11.113 [11.113–11.118] | 2.778 [2.778–2.779] | 0 / 0 |
| two-seller | 3 runs / 1,002 | 11.115 [11.114–11.118] | 2.779 [2.778–2.780] | 0 / 0 |

| Profile | 세션 p50 median [range] ms | 세션 p95 median [range] ms | 세션 p99 median [range] ms |
|---|---:|---:|---:|
| one-seller | 30.5 [28–31] | 47 [46–48] | 59.67 [59.35–68.72] |
| two-seller | 30 [30–32] | 50 [48–54.7] | 59.68 [59.01–68.68] |

- two-seller p95 중앙값 +3ms(약 6.4%), run range 겹침
- p99 중앙값 사실상 동일; p99는 334 samples/run 수준 descriptive value
- Seller split의 안정적 latency 증가 입증 0
- arrival rate는 test input 고정, 처리 용량 의미 0
- k6 controlled run JSON: `A1`/`A2`/`A3`, `B1`/`B2`/`B3`

### 상태 무결성 smoke

- 성능 비교와 분리한 5초 검증; profile별 fresh DB에서 14 sessions 실행, error/dropped `0`
- smoke latency는 A/B 비교 미사용
- one-seller: 14 checkout / 14 PurchaseOrder / 28 OrderItem
- one-seller: Inventory pool `2/2` 보존, capacity `28 = 28`, 전량 claimed
- one-seller: Payment capture `14/14`; journal balance, gross allocation `14/14`
- two-seller: 14 checkout / 28 PurchaseOrder / 28 OrderItem
- two-seller: Inventory pool `2/2` 보존, capacity `28 = 28`, 전량 claimed
- two-seller: Payment capture `14/14`; journal balance, gross allocation `14/14`
- 중복·cardinality: 두 profile 모두 expected order-count mismatch
- 중복: duplicate checkout/payment attempt/journal `0`
- Checkout당 journal `1건`
- Read-only query: `check-integrity.sql`
- 실행: `docker compose cp docs/03-experiments/results/exp-016/check-integrity.sql postgres:$TMPDIR/check-integrity.sql` 후 `docker compose exec -T postgres psql -U atlas -d atlas -v run_id=<RUN_ID> -v profile=<PROFILE> -f $TMPDIR/check-integrity.sql`
- 증거: `A k6`, `A DB 상태`, `B k6`, `B DB 상태`

### Prometheus snapshot

| Metric | one-seller | two-seller | 해석 |
|---|---:|---:|---|
| Checkout HTTP route p95 | 11.01ms | 17.55ms | 10m lookback; route 진단용, K6 session p95 primary |
| Payment HTTP route p95 | 11.55ms | 18.03ms | 같은 query window |
| Hikari active connection max | 1 | 1 | 같은 local run profile |
| PostgreSQL deadlock count | 0 | 0 | fresh DB profile |

- Process CPU/JVM heap maxima도 `one-seller`/`two-seller`에 기록
- lookback은 app startup, pilot, idle 포함으로 A/B resource 승패 비교 미사용
- Host: 11 logical CPU/18GiB; Docker VM 4 CPU/약 9.7GiB
- Compose CPU/memory quota 0

### 판단과 한계

- fresh DB에서 profile별 3회 실행, 회당 120초, 334 session; 전 run error/dropped iteration `0`
- two-seller p95 median +3ms, ranges 겹침(`46–48ms` vs `48–54.7ms`)
- p99 median 사실상 동일(`59.67ms` vs `59.68ms`), 334 samples/run 참고값
- RPS/TPS: 도착률 입력 추종 측정, load ceiling 탐색 0
- 처리 용량, 사용자 수, SLO, 안정적 성능 우열 주장 0
- DB reset 없는 첫 sweep: transaction row 누적 영향 혼입, exploratory 보관, controlled 표 제외
- 추가 성능 변경 전 새 병목 가설·workload 근거 선행

## 해석과 한계

- 참고: Meituan trade-system [REF-116](../00-governance/reference-register.md), Shopify inventory reservation [REF-070](../00-governance/reference-register.md)
- 각각 transaction boundary와 read/DB contention 지표 참고
- 사례의 환경, 수치, 구현 복사 0
- Controlled run: fresh PostgreSQL schema, synthetic data
- deterministic test payment adapter 사용
- 결과: 단일 JVM/DB의 짧은 workload 한정; PayPal network latency·long-run stability 근거 해석 0
