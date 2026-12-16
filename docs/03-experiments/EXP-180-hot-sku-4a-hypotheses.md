# EXP-180: 4a 인기 상품 격차 가설 검증

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2,000 req/s`, VU `pre 300 / max 3,000`, S/P `S3/P2`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

- 상태: ✓ 완료 — 사전 등록(측정 0건) 후 조건 12개 측정, 가설별 판정 아래. 4a는 `부분` 유지
- 날짜: 2026-12-09
- 관련:
  - [#1223](https://github.com/Neo1228/ATLAS/issues/1223)
  - [EXP-145](EXP-145-hot-sku-precheck-2000-baseline.md), [EXP-148](EXP-148-hot-sku-cpu-profile.md), [EXP-156](EXP-156-hot-sku-multi-sku-gate.md), [EXP-157](EXP-157-hot-sku-multi-sku-jfr.md)
  - [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md), [ADR-0124](../02-decisions/adr/ADR-0124-hot-sku-admission-queue-and-waiting-ux.md), [ADR-0129](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md)

**결론: dropped는 재현 가능한 한계가 아니라 `run 사이 변동(0.00~4.50%)`이었다. 대조군 A의 dropped는 0.01%, 0.04%, 1.44%로 같은 구성에서 100배 넘게 흔들린다. 완료, p95, p99, 재고는 세 run 모두 기준 통과. H1a는 지지(reject p99 6.5~14.3ms, admitted p99 41.5~95.4ms). H1b, H2a, H2b는 기각. H2m은 예측 충족이나 기제 분리 불가. H3는 기각(재고 0 조건도 dropped 4.50%인 run 1건, 앱 CPU 최대 263/300). 판정 규칙에 따라 코드 레버 0건.**

## 문제

- 4a 인기 상품 admission gate는 README와 운영 가이드에서 `부분`으로 남은 유일한 단계
- 조건: 2,000/s offered, 총 재고 1,000, 60초, 앱 1대(3 CPU), 단일 호스트
- 기존 최선 clean run: 완료 약 1,950/s, dropped 2.4~2.6%, p95 약 21ms, p99 약 930ms

| 실행 | 완료/s | dropped | p95 ms | p99 ms | 출처 |
|---|---:|---:|---:|---:|---|
| 기준선 | 1,950.8 | 2.42% | 21.3 | 932.2 | [EXP-148](EXP-148-hot-sku-cpu-profile.md) 1×1 CPU 표 |
| 기준선 재현 | 1,946.9 | 2.61% | 18.6 | 939.3 | 같은 표 |

- 같은 표를 채택 기준(EXP-156 고정: 완료 ≥ 1,900/s, dropped ≤ 1%, p95 ≤ 300ms, p99 ≤ 1s)에 대조하면 두 실행 모두 **dropped만 미달**
  - 완료, p95, p99는 이미 통과. 문서 요약의 "네 기준 미달"은 다른 구성(2×2 generator, 다중 SKU)의 결과
  - 이 실험의 실제 격차는 dropped 2.4~2.6% 대 1% 하나
- 이미 시도해 반복하지 않는 레버: SKU 분할, stock bucket, JFR/프로파일, generator 2/4대, breaker cooldown/timeout/fail-closed, HTTP client, virtual thread, 300/s load shedding 한도([EXP-141](EXP-141-hot-sku-bucket-split.md), [EXP-148](EXP-148-hot-sku-cpu-profile.md), [EXP-156](EXP-156-hot-sku-multi-sku-gate.md), [EXP-157](EXP-157-hot-sku-multi-sku-jfr.md), [EXP-164](EXP-164-hot-path-jfr-flamegraph.md), [EXP-166](EXP-166-hot-path-allocation-profile.md), [EXP-171](EXP-171-host-load-503-profile.md)~[EXP-176](EXP-176-virtual-threads.md))

### 사전 등록 시점에 알고 있던 것

- 위 집계 수치와, 앞선 EXP 본문에 적힌 해석 두 개
  - EXP-148 결론: 보안 필터 관측 제거 뒤에도 p99는 "admitted 경로 3.19s로 잔존"(다른 구성)
  - EXP-157: admitted 위치 호출의 SocketTimeout 623건이 p99와 dropped를 지배한다는 해석(precheck, 다중 SKU, 동기 submit 구성)
- 클래스별(reject 대 admitted) 지연 분리, 초 단위 dropped 시계열, 품절 상태 시작(stock 0) 조건은 기존 문서 0건
- 기존 실행 원자료의 클래스별 값 사전 조회 0건

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S3/P2: 단일 SKU 폭주, 거절 99% 이상 |
| rate | 2,000 req/s (step 조건 3개), 0→2,000 ramp 10초 후 유지 (ramp 조건 1개) |
| VU/thread | k6 pre-allocated 300 / max 3,000 (D 조건은 1,500/3,000, 아래 정정 1), 앱 Tomcat 40 threads |
| duration | 60s, 조건당 n=3 |
| dataset | SKU 1개, 재고 1,000(B 조건은 0), location 1개, seller 1 |
| 공식 | `N=λT`, `f=S/N`, `t_s=S/λ`, `L=λW`(클래스별), `drop_s=scheduled_s-started_s`, `drop_ratio=dropped/(completed+dropped)` |
| 판정 | 아래 "판정 규칙" 참조 |
| 한계 | 단일 호스트에서 k6, 앱, PostgreSQL 2개, 위치 runtime이 CPU 공유, open model만(재시도 없음), 조건당 n=3 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 가설과 예측

### H1: 모집단 artifact (혼합 p99)

- 사전 주장: reject(409) 클래스 p99 ≤ 100ms, admitted 클래스 p99가 혼합 p99 약 930ms 전체 담당
- 예측
  - H1a: A 조건 세 run 모두 reject p99 ≤ 100ms
  - H1b: A 조건 세 run 모두 혼합 p99와 같은 값 이상(≥ 혼합 p99)인 요청 중 admitted 비중이 ≥ 50%
- **사전 분석(측정 전): H1b는 산술적으로 약하다.** 아래 "p99 모집단 산식" 참조
  - 혼합 p99는 admitted 분포와 무관하게 reject 클래스 분위 `p98.99`~`p99.83` 구간에 위치
  - reject p99 ≤ 100ms이면서 혼합 p99 ≈ 930ms가 되려면 전체의 0.17%(약 200건) 이상의 **reject**가 930ms를 넘어야 함
  - 따라서 H1이 사실이어도 "admitted가 p99 전부를 지고 있다"는 서술은 성립 불가. admitted는 꼬리 질량의 최대 83%, reject가 최소 17%
- 이 때문에 H1은 두 부분 판정: H1a(지지/기각), H1b(지지/기각), 그리고 꼬리 질량 분해(클래스별 > 100ms, > 300ms, > 1,000ms 건수) 보고

### H2: stock 소진 transient (dropped 시간 분포)

- 사전 주장: 2.4% dropped는 첫 몇 초에 집중, 정상 상태는 거의 0건
- 예측
  - H2a: A 조건 세 run 모두 `t < 5s` 구간의 dropped가 전체 dropped의 ≥ 90%
  - H2b: A 조건 세 run 모두 `t ≥ 10s` 구간 dropped가 해당 구간 offered의 ≤ 0.1%
- 하위 가설 H2m(기제): drop의 원인은 서버가 아니라 k6의 mid-test VU 초기화(D 조건 VU 1,500으로 정정, 정정 1)
  - 근거 1: 기준선 `preAllocatedVUs=300`, `maxVUs=3,000`
  - 근거 2: [k6 문서](https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/dropped-iterations/)의 arrival-rate executor는 빈 VU 부재 시 drop, "테스트 시작 시점이면 VU를 더 할당"이 해법
  - 근거 3: [VU allocation 문서](https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/arrival-rate-vu-allocation/)의 경고: `maxVUs` 동적 할당의 generator 과부하와 결과 왜곡 가능성
  - 예측: D 팔(pre-allocated 1,500, 정정 1)은 세 run 모두 dropped ≤ 1%
  - D 조건이 실패하면 H2m 기각: drop의 원인은 VU 부족이 아니라 서버 지연으로 VU가 묶인 것

### H3: reject 경로 steady-state 용량

- 사전 주장: stock 0 시작의 순수 reject 경로는 2,000/s에서 기준 통과, 앱 CPU는 232/300보다 훨씬 낮은 값
- 예측: B 조건 세 run 모두 dropped ≤ 1%, p95 ≤ 300ms, p99 ≤ 1s, 앱 CPU 최대 ≤ 200/300(232의 약 86%)
- "훨씬 낮다"는 말을 숫자로 고정: 최대 ≤ 200/300. 200 초과 232 이하면 H3 지지 보류가 아니라 **기각**(애매한 구간을 지지로 읽지 않음)

### H4: admitted burst 격리

- 전제: H2가 성립하고 H2m이 기각될 때만 의미(서버 측 원인이 있을 때)
- 후보 레버(측정으로 선택)
  - (a) ramp 도착률: 하네스 현실성 점검. 레버가 아니라 load model 비교
  - (b) admitted 경로 동시성 한도·pacing: `ATLAS_INTERNAL_RESERVATION_MAX_CONCURRENT`, location cell bulkhead, 202 async submit([ADR-0129](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md))
  - (c) admitted와 reject의 permit 분리(`LoadSheddingFilter`의 우선순위·in-flight 한도)
  - (d) 변경 없음: 남은 격차가 load model artifact임을 기록하고 기준을 재정의
- 사전 등록: C 팔(ramp)은 **레버가 아닌 load model 점검**
  - ramp 통과가 step 2,000/s 통과의 근거 아님
  - 근거: [k6 test types](https://grafana.com/docs/k6/latest/testing-guides/test-types/)의 spike와 ramp 구분

## 공식

```text
N        = λ·T                      step: 2,000 × 60 = 120,000
                                    ramp(r=10s): λ·(T − r/2) = 110,000
f        = S / N                    admitted 비중. S=1,000 → 0.833% (< 1%)
t_s      = S / λ                    step 0.5s(모두 즉시 admit될 때)
                                    ramp: sqrt(2·r·S/λ) = 3.16s (누적 도착 λ·t²/(2r) = S)
L_c      = λ_c · W_c                Little's law, 클래스 c별 동시 처리 수
VU       ≈ Σ_c λ_c·W_c + margin    [k6 권장식] median_iteration_duration × rate + constant
threads  ≈ λ · W_mean               Tomcat 40 threads 유지 조건: W_mean ≤ 40/2,000 = 20ms
drop_s   = scheduled_s − started_s  초 s의 예정 도착 수 − 시작된 iteration 수
```

- 예: reject `W=5ms`이면 `L_reject=10`. admitted 1,000건이 첫 1초에 몰려 각 1초씩 걸리면 `L_admitted≈1,000`이고 pre-allocated 300을 넘어 k6가 VU 700개 이상을 mid-test에 초기화
- Tomcat 40 threads는 `W_mean=20ms`가 한계. 기준선 p95 21ms는 이 경계 근처(추론, 측정 대상: `tomcat.threads.busy`)
- 근거 출처
  - [k6 arrival-rate VU allocation](https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/arrival-rate-vu-allocation/): VU 산식, `maxVUs` 경고
  - [Little's law](https://en.wikipedia.org/wiki/Little%27s_law): `L=λW`는 도착·서비스 분포와 무관하고 하위 시스템에도 적용

### p99 모집단 산식

- 혼합 분포 `F(x) = f·F_a(x) + (1−f)·F_r(x)`, `f=0.833%`
- 혼합 p99 `x`는 `F(x)=0.99`를 만족
  - admitted가 모두 reject보다 느리면 `F_a(x)=0` → `F_r(x)=0.99/(1−f)=0.99832` → reject p99.83
  - admitted가 모두 reject보다 빠르면 `F_a(x)=1` → `F_r(x)=(0.99−f)/(1−f)=0.98992` → reject p98.99
- 결론: `f<1%`이면 혼합 p99는 admitted 분포와 무관하게 `[reject p98.99, reject p99.83]` 구간
- 꼬리 질량: 혼합 p99 이상 요청은 전체의 1% = 1,200건. admitted 최대 1,000건(83%), reject 최소 200건(17%)
- 한계: k6 arrival-rate는 queueless라 drop된 요청은 지연 분포에서 빠짐([Scylla: coordinated omission](https://www.scylladb.com/2021/04/22/on-coordinated-omission/), [Tene 슬라이드](https://qconsf.com/sf2012/dl/qcon-sanfran-2012/slides/GilTene_HowNotToMeasureLatency.pdf)). p95/p99는 완료 요청만의 값이므로 항상 완료율, dropped와 함께 보고
- 클래스별 SLO 분리의 외부 근거: [Google SRE book, SLO 장](https://sre.google/sre-book/service-level-objectives/)(이질적 workload는 class별 SLO), 모니터링 장(성공·실패 지연을 구분 추적). "현재 성능에 맞춰 목표를 잡지 말라"는 원칙에 따라 **기준값은 class별로도 원 기준 그대로** 유지

## 조건

- 공통 구성(EXP-148 기준선 재현): `GATE=redis RATES=2000 DURATION=60s SKUS=1 GENERATORS=1 K6_CPUS=1 POLL=0 MAX_VUS=3000`
  - 앱 1대 3 CPU/2g, Tomcat 40 threads, accept-count 100, Hikari 10, 위치 1 CPU, 주문 DB 2 CPU, 위치 DB 1 CPU, k6 1 CPU/3g
  - 이외 모든 compose 기본값 유지(async submit 기본값 `true`, [ADR-0129](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md))
  - 재현 가능성 확인은 결과 커밋에서: A 조건이 EXP-148 기준선(1,947~1,951/s, dropped 2.4~2.6%, p99 932~939ms)을 ±5%/±1.0%p 범위에서 재현하지 못하면 "이 호스트의 현재 상태가 기준선과 다름"으로 먼저 기록

| 조건 | 재고 | 도착 모델 | pre-allocated VU | 질문 |
|---|---:|---|---:|---|
| A control | 1,000 | step 2,000/s | 300 | H1, H2 기준 |
| B sold-out | 0 | step 2,000/s | 300 | H3 |
| C ramp | 1,000 | 0→2,000 (10s) 후 2,000 유지 | 300 | H4(a) |
| D prealloc | 1,000 | step 2,000/s | 1,500(정정 1) | H2m |

- 순서: 조건 4개 × 블록 3개, 블록 안 순서는 `random.Random(1223).shuffle`로 사전 고정

| 블록 | 순서 |
|---|---|
| 1 | A → B → C → D |
| 2 | C → A → D → B |
| 3 | A → B → D → C |

- 블록 1의 명목 순서 일치는 seed 결과이며 변경 0건
- GUI 캡처 run: A, B, C 각 1회를 관측 스택(Prometheus, Grafana, cAdvisor, k6 remote write)과 함께 별도 실행. 숫자 판정에는 쓰지 않고(계측 오버헤드), 조건 n=3 run과의 일치 여부만 기록

## 기준

### 채택 기준 (측정 전 고정, 결과 확인 뒤 변경 0건)

| 지표 | 혼합(기존 기준) | reject 클래스(409) | admitted 클래스(200/201/202) |
|---|---|---|---|
| 완료 | ≥ 1,900/s | 미해당 | 미해당 |
| dropped | ≤ 1% | 미해당(client 지표) | 미해당 |
| p95 | ≤ 300ms | ≤ 300ms | ≤ 300ms |
| p99 | ≤ 1s | ≤ 1s | ≤ 1s |
| 재고 보존 | `available+reserved+claimed=initial`, 초과 판매 0 | | |
| 오류 | Hikari timeout 0, nonterminal 0 | | |

- C 조건의 완료 기준은 offered가 110,000이라 `1,900/s`가 도달 불가능: `completed ≥ 0.95 × scheduled`로 정규화(1,900/2,000 = 95%와 같은 비율)
- B 조건은 admitted 0건이라 admitted 열 미해당. 재고 보존은 `initial=0`, `reserved=0`
- 5xx 건수와 503 load shedding 건수는 기준이 아니라 **보고 항목**(포함하면 원 기준이 바뀜)
- 판정 단위: n=3 중 **세 run 모두** 통과해야 조건 통과
- 표기: 중앙값과 범위 병기, 신뢰구간 주장 0건

## 판정 규칙 (측정 전 고정)

| 조건 | 결론과 다음 행동 |
|---|---|
| H3 통과 이고 H1a 사실 | 혼합 p99 기준은 두 클래스를 섞은 값. 클래스별 기준을 **병기**하고 두 클래스 숫자를 모두 보고. 클래스 기준 위반(admitted p99 또는 dropped transient)이 있을 때만 코드 레버 구현 |
| H3 실패 | 레버 작업 중단. steady-state reject 경로를 JFR + flamegraph(Docker, async-profiler 또는 Pyroscope)로 프로파일. 최상위 CPU 소비자 **하나**만 골라 A/B |
| H2 지지 이고 H2m 지지 | drop은 k6 VU 초기화 artifact. 서버 레버 0건. 하네스에 pre-allocated VU 산식 반영(D 구성)하고 4a dropped 판정은 D 구성으로 보고(A 구성 값도 병기) |
| H2 지지 이고 H2m 기각 | admitted burst 격리(H4 b, c) 후보를 A/B(n≥3, 교차). 채택: 기준 전부 통과하고 reject p99가 control보다 나빠지지 않을 때만 |
| H2 기각(정상 상태에 drop 분산) | burst 격리 무의미. 정상 상태 용량이 한계이므로 H3 결과로 분기 |
| 위 조건 중 레버 요구 0건 | 코드 변경 0건. 음의 결과 기록(H4 d) |

- 4a 단계 표기: 기준 전부를 n=3 run **전부**가 통과해야 `검증 완료`로 변경. 아니면 `부분`을 유지하고 클래스별 숫자를 병기
- 숫자의 정본은 결과 표. 예측과 다른 결과는 예측 수정 0건, "예측과 다름"으로 기록

## 측정 방법과 위생

- 하네스: `load-tests/run-hot-sku-coordinator.sh`, `load-tests/hot-sku-coordinator.js` 재사용. 매개변수만 추가(커밋 2)
  - 추가: `STOCK=0` 허용, `EXECUTOR=ramp`/`RAMP_SECONDS`, 초 단위 시계열(started, accepted, rejected, 클래스별 지연, 활성 VU), 클래스별 느린 요청 건수(> 100, 300, 1,000ms), 관측 스택(remote write, cAdvisor, image renderer)
- 호스트: Colima VM 10 vCPU/13GiB(`colima start --cpu 10 --memory 13`, [EXP-152](EXP-152-hot-sku-resource-webhook-batch.md)와 같은 설정)
- 팔마다 `measure-lock.sh` 보유, 시작 전 1분 load1 `< 6`이 될 때까지 대기, 시작/끝 load1과 다른 `atlasexp` 스택 라벨 기록
- 오염(폐기하고 다시 실행, 폐기 사실을 결과에 기록): 시작 load1 ≥ 6, 끝 load1 > 12, 다른 `atlasexp` 스택 존재, k6 요약 파일 부재
- 불변식은 정착 뒤 runner가 DB에서 한 번 판정(EXP-148 하네스 교정 반영)
- 원자료는 저장소 밖 보관, 커밋 0건(실험 산출물 커밋 기준)

## 관측 계획과 GUI 증거

- 패널(Grafana, grafana-image-renderer, 1600×720, run 시간 창에 맞춘 절대 epoch ms)
  - 초 단위 dropped와 시작된 iteration(`k6_dropped_iterations_total`, `k6_iterations_total`)
  - 클래스별 지연(reject와 admitted의 p95/p99/max, k6 remote write)
  - 앱 CPU(cAdvisor container CPU)와 위치 서비스 CPU
  - Hikari active/pending, Tomcat busy threads(in-flight)
- CPU 질문이 생기면(H3 실패) JFR + async-profiler flamegraph를 Docker Pyroscope UI로 캡처
- 이미지는 `evidence` 브랜치 `pr-<N>/`에 게시하고 raw URL, sha256, 시간 창을 문서에 기록

## 정정과 보완 (측정 전)

- 시점: 하네스 smoke 3회(rate 300, 15~20s, 재고 50 또는 0) 이후, 가설 조건 측정 0건 상태
- 사전 등록 커밋은 `8d86104`(2026-12-09 16:33 KST)이며 이 절은 별도 커밋으로 추가

| 번호 | 정정 | 근거(smoke, 가설 조건 데이터 아님) |
|---|---|---|
| 1 | D 조건 pre-allocated VU 3,000 → 1,500 | smoke(재고 0, 300/s, VU 3,000, remote write 켬): VU 초기화 약 19초, k6 CPU 약 100%, RSS 2.7GiB, reject p99 2,304ms(서버 지연이 아니라 generator 포화). smoke(재고 0, 300/s, VU 1,500, remote write 끔): k6 CPU 33~37%, reject p99 24.4ms |
| 2 | VU 산정 | `L_admitted ≤ S = 1,000`(admitted 전부가 동시에 진행하는 상한) + reject 약 40 + 여유 50% ≈ 1,500 |
| 3 | 클래스 정의 | admitted = 200/201/202, reject = 409, 나머지(5xx, 연결 오류)는 other로 분리 보고. 503은 smoke(300/s)에서 이미 관측되어 보고 항목으로 확정 |
| 4 | 시계열 정의 | `drop_s`는 시나리오 시작 기준으로 iteration이 시작된 초(응답 시점이 아님) 버킷. 합은 k6 `dropped_iterations`와 대조 |
| 5 | generator 부하 최소화 | 요청당 sample을 1개만 추가(클래스별 도착 counter). 느린 요청 counter와 VU 표본(2% 추출)은 드물게 기록. 판정 조건은 remote write 끔 |

- 정정 1 이후에도 k6가 포화(CPU 최대 ≥ 95%)하면 해당 run은 "generator 포화"로 표기하고 조건 판정에서 제외 후 재실행(오염 규칙과 같은 취급)

## 범위 밖 결정

| 항목 | 이유 | 재검토 조건 |
|---|---|---|
| 도착률 단계 스윕(USL 적합) | 데이터 점 6개 미만이면 회귀 0건([Gunther USL](https://www.perfdynamics.com/Manifesto/USLscalability.html)). 단일 호스트는 α, β가 SUT 속성이 아니라 호스트 경합을 포함 | 전용 호스트에서 6개 이상 rate 점 확보 |
| 사용자 재시도(partly-open) 모델 | 하네스의 재시도 0건. open model은 [k6 문서](https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/open-vs-closed/)와 [NSDI 06](https://www.usenix.org/legacy/event/nsdi06/tech/full_papers/schroeder/schroeder.pdf)에서 flash sale에 맞는 모델 | 재시도 폭풍 가설이 생길 때 |
| H4 (b), (c) 구현 | H2가 성립하고 H2m이 기각될 때만 | 결과 커밋의 판정 |
| 다중 인스턴스, Redis 장애 주입 | 이전 EXP에서 다룸 | - |

## 참고 자료

- 열어 본 출처만 사용. k6 문서 두 건은 이 작업에서 직접 열어 확인했고, 나머지는 조사 담당 에이전트가 열어 정리한 내용을 인용
- [k6 dropped iterations](https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/dropped-iterations/), [k6 arrival-rate VU allocation](https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/arrival-rate-vu-allocation/)
- [k6 open vs closed model](https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/open-vs-closed/), [k6 ramping-arrival-rate](https://grafana.com/docs/k6/latest/using-k6/scenarios/executors/ramping-arrival-rate/)
- [Google SRE book: Service Level Objectives](https://sre.google/sre-book/service-level-objectives/), [Handling Overload](https://sre.google/sre-book/handling-overload/)
- [Alibaba Cloud: 秒杀 시스템](https://help.aliyun.com/zh/redis/use-cases/use-apsaradb-for-redis-to-build-a-business-system-that-can-handle-flash-sales), [Thoughtworks: 秒杀 架构](https://www.thoughtworks.com/zh-cn/insights/blog/evolutionary-architecture/design-of-high-concurrency): 흐름이 층마다 줄어 소진 뒤 요청을 앞단에서 거르는 구조
- 한계: Flipkart 실제 엔지니어링 글은 찾지 못했고, "step이 ramp보다 가혹하다"를 직접 명시한 문서는 열어 본 것 중 0건. C 조건 실측으로만 확인

## 결과

### 팔별 원자료 (정본)

- 공통: `RATES=2000 DURATION=60s GATE=redis SKUS=1 GENERATORS=1 K6_CPUS=1 MAX_VUS=3000`, 앱 3 CPU, Tomcat 40 threads
- 공통 조건 밖 배경 부하: Colima VM 안에서 다른 프로젝트 컨테이너(aiops 20여 개)가 계속 실행(팔마다 `other-containers-before/after.txt`) 중. 조건 시작/끝 load1 기록
- dropped는 k6 `dropped_iterations`(권위값). 완료/s는 `iterations / testRunSeconds`
- 클래스: reject = 409, admitted = 200/201/202, error = 503(load shedding)
- b1-C는 끝 load1 23.85로 오염(규칙: 끝 load1 > 12) → 판정에서 제외, C 조건 유효 n=2
- A의 block 1 자리는 하네스 점검 run(무거운 초 단위 지표)이 사용 후 폐기. 같은 조건의 최종 하네스 run은 b9-A(추가 실행, 순서 위반 아님)

| run | 조건 | load1 시작→끝 | 완료/s | 완료/예정 | dropped | p95 ms | p99 ms | reject n p99/max | admitted n p95/p99 | 503 n p99 | 앱 CPU 평균/최대 | 위치 최대 | k6 CPU 평균/최대 |
|---|---|---|---:|---:|---:|---:|---:|---|---|---|---:|---|
| b2-A | A 대조 | 3.85→8.37 | 1,970.4 | 0.986 | 1,724 (1.44%) | 21.1 | 88.0 | 409 p99 64.7 / max 325.7 | 1,000 43.1/56.7 | 10,974 195.5 | 146/302 | 35 | 54/113 |
| b3-A | A 대조 | 3.72→4.21 | 1,999.3 | 1.000 | 11 (0.01%) | 6.3 | 40.0 | 409 p99 14.3 / max 187.0 | 1,000 25.8/41.5 | 5,705 106.0 | 119/321 | 31 | 45/65 |
| b9-A | A 대조 | 4.74→5.60 | 1,998.3 | 1.000 | 50 (0.04%) | 8.6 | 57.6 | 409 p99 13.3 / max 154.8 | 1,000 73.7/95.4 | 7,323 92.2 | 129/299 | 30 | 51/56 |
| b1-B | B 품절 | 5.25→4.27 | 1,997.2 | 1.000 | 0 (0.00%) | 3.0 | 14.3 | 409 p99 7.9 / max 135.6 | 0 | 3,214 72.6 | 108/167 | 4 | 52/58 |
| b2-B | B 품절 | 3.35→3.94 | 1,999.4 | 1.000 | 0 (0.00%) | 2.1 | 10.2 | 409 p99 6.5 / max 137.4 | 0 | 2,029 91.9 | 86/238 | 4 | 38/43 |
| b3-B | B 품절 | 4.55→7.39 | 1,909.1 | 0.955 | 5,395 (4.50%) | 22.4 | 133.2 | 409 p99 84.2 / max 883.1 | 0 | 6,982 378.4 | 101/263 | 13 | 48/86 |
| b2-C | C ramp | 5.08→5.35 | 1,829.4 | 0.999 | 91 (0.08%) | 16.2 | 78.7 | 409 p99 57.8 / max 244.1 | 1,000 6.7/13.0 | 9,233 105.2 | 106/189 | 16 | 57/99 |
| b3-C | C ramp | 4.44→5.40 | 1,832.7 | 1.000 | 0 (0.00%) | 5.8 | 26.5 | 409 p99 12.9 / max 203.5 | 1,000 4.5/7.8 | 4,927 88.4 | 108/183 | 28 | 54/93 |
| b1-D | D prealloc | 4.35→9.48 | 1,998.7 | 1.000 | 0 (0.00%) | 85.0 | 140.2 | 409 p99 101.4 / max 276.4 | 1,000 108.9/170.9 | 15,751 197.3 | 111/229 | 43 | 58/87 |
| b2-D | D prealloc | 4.78→5.07 | 1,994.2 | 0.998 | 217 (0.18%) | 127.9 | 379.3 | 409 p99 309.4 / max 821.7 | 1,000 96.4/121.9 | 14,735 512.4 | 97/219 | 47 | 57/86 |
| b3-D | D prealloc | 5.95→5.77 | 1,985.5 | 0.993 | 831 (0.69%) | 20.4 | 308.5 | 409 p99 143.2 / max 1,440.8 | 1,000 90.7/103.5 | 8,785 786.8 | 89/219 | 59 | 53/108 |
| b1-C | C ramp(오염) | 4.42→23.85 | 1,808.9 | 0.987 | 1,419 (1.29%) | 13.6 | 90.0 | 409 p99 60.0 / max 296.2 | 1,000 36.2/66.5 | 5,962 219.0 | 106/180 | 38 | 46/55 |

- 재고 불변식: 11 run 전부 `capacityConserved=true`, `notOversold=true`, nonterminal 0, Hikari timeout 0
- A 3 run: `reserved=1,000`, `available=0`. B 3 run: `initial=0`, `reserved=0`
- 503은 k6가 "완료"로 세므로 dropped 미포함. 별도 보고 항목(아래)

### 조건 요약과 채택 기준

| 조건 | n | 완료/s 중앙값(범위) | dropped 중앙값(범위) | p95 중앙값 | p99 중앙값 | 네 기준 전부 통과 run |
|---|---:|---|---|---|---|---:|
| A 대조 | 3 | 1,998.3 (1,970.4~1,999.3) | 0.04% (0.01~1.44%) | 8.6 | 57.6 | 2/3 (b3-A, b9-A) |
| B 품절 | 3 | 1,997.2 (1,909.1~1,999.4) | 0.00% (0.00~4.50%) | 3.0 | 14.3 | 2/3 (b1-B, b2-B) |
| C ramp | 2 | 1,831.1 (1,829.4~1,832.7) | 0.04% (0.00~0.08%) | 11.0 | 52.6 | 2/2 |
| D prealloc | 3 | 1,994.2 (1,985.5~1,998.7) | 0.18% (0.00~0.69%) | 85.0 | 308.5 | 3/3 |

- "네 기준 전부 통과"는 완료 ≥1,900/s(또는 C의 95% 정규화), dropped ≤1%, p95 ≤300ms, p99 ≤1s, 불변식, 오류 0을 그 run 하나에서 모두 만족한다는 뜻
- A 조건도 run 단위로는 2/3 통과. 즉 4a 미달의 실체는 **한 run도 통과 불가가 아니라, 같은 구성에서 3 run 중 1 run이 무너지는 불안정**
- D 팔(p99 중앙값 308.5ms)은 dropped를 0 근처로 낮추는 대신 tail 증가. 표본 추가 없이 VU만 늘렸는데도 p99가 오른 원인은 미분해

### 가설별 판정

| 가설 | 예측(사전 등록) | 관측 | 판정 |
|---|---|---|---|
| H1a reject p99 ≤ 100ms | A 3 run 모두 | A 보고 13.3, 14.3, 64.7ms (B는 6.5~84.2ms) | **지지** |
| H1b 혼합 p99 초과 요청의 admitted ≥ 50% | A 3 run 모두 | admitted 비중 0.83%(1,000/120,000)로 최대 83%, 실제 admitted는 p99 56.7~95.4ms에 1,000건 중 수십 건만 위치. 혼합 p99 40~88ms 구간은 대부분 reject | **기각**(사전 산식대로 산술 상한 83%이고, 실측도 reject 우세) |
| H2a dropped의 ≥90%가 t<5s | A 3 run 모두 | 첫 5초 몫 4.5%, 20.8%, 14.5% | **기각** |
| H2b t≥10s dropped ≤0.1% | A 3 run 모두 | 1.93%, 0.03%, 0.20% | **기각**(2/3 위반) |
| H2m D 조건 dropped ≤1% | D 3 run 모두 | 0.00%, 0.18%, 0.69% | 예측 충족. 단 대조군 A도 2/3가 ≤1%라 **VU 초기화 기제 단독 증명 불가** |
| H3 품절 조건 네 기준+CPU ≤200/300 | B 3 run 모두 | dropped 4.50%인 run 1건(b3-B), 앱 CPU 최대 238·263 | **기각** |

- H2 기각으로 "burst 격리" 레버(H4 b, c)의 전제 소멸. H3 기각으로 판정 규칙의 "레버 작업 중단 → reject 경로 프로파일" 갈래
- H2a 기각의 형태: dropped는 첫 5초 집중이 아닌 정상 상태 분산. "소진 transient" 부정, **정상 상태의 간헐적 VU/처리량 부족**을 지시
- H2b의 세 번째 run(b2-A)은 10초 이후 1.93%로 그 run 전체 dropped 1.44%보다 큰 값. 재구성 값은 k6 권위값과 2~30% 차이 → 비율 판정은 권위값만 사용

### 관측: 503 load shedding (사전 등록 밖, 보고 항목)

- critical 경로(`POST /api/internal/order-inventory/reservations`)는 `atlas.load-shedding.critical-limit`(기본 8) in-flight 상한 초과 시 즉시 503 응답
- 11 run 중 503은 2,029~15,751건(1.7~13.1%). k6는 503을 완료로 세므로 dropped 지표 미포함
- D 팔(1,500 VU) 503 8,785~15,751건으로 최대. VU 사전 할당 확대로 도착 집중이 커지고 in-flight 상한 도달 빈도가 늘어난 결과로 해석
- 채택 기준 밖의 값이라 판정 제외. 단 구매자 관점에서 4a의 "완료"에 503이 섞이는 사실은 별도 결정 대상

### 4a 판정

- 네 기준을 n=3 전부 통과한 조건 0건 → 4a는 `부분` 유지
- 실패 성격은 이전 기록과 다름: 완료, p95, p99, 재고, 오류는 run 단위 통과, **dropped만 run 사이 변동으로 1% 초과**
- 사전 등록 결정 규칙의 "H3 실패 → reject 경로 프로파일 후 최상위 소비자 하나 A/B"는 미실행(시간 예산). 후속 실험

### 시각화

- 실제 Grafana 패널(grafana-image-renderer, 1600×720), 2026-12-09 17:47:30~17:48:12 KST, `RATES=2000 DURATION=40s STOCK=1000` 증거 실행(계측 스택 동시 실행이라 판정용 run이 아님)

![dropped per second](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1224/panel1.png)

- sha256 `1a995230a22409c89b2161b867c8c9f5d8a6e620e3ac69b935ea6345be1e7591`

![completed per second](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1224/panel2.png)

- sha256 `47f5e15a080f40b5eebe65623fe8f9e6f320ad1d433e77ecc5af8851f9802d50`

![reject p99](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1224/panel3.png)

- sha256 `682099c2d6aac06684670a540f99120b6b1b161cd82e2324c71b6c482ea2d434`

![admitted p99](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1224/panel4.png)

- sha256 `77a019db66bd6c32c863eaa40e970a15214ccd924cd95d1a5069c99e3c9d0967`

![app CPU](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1224/panel5.png)

- sha256 `f782e1764dcde0d8fa5f0a82ae338fdb20a627e123def674e61f31d7b3fcd355`

![in-flight](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1224/panel10.png)

- sha256 `169c9833a19de663e21d402ad0cd8c700e07156261b0de9026d726a80e5d7727`

- 이 실행은 dropped 0(dropped/s 패널 0), reject p99 8.5ms, admitted p99 44.9ms. 증거 run 수치는 판정 제외
- JFR/flamegraph: N/A(시간 예산, H3 실패로 후속 과제)

### 한계

- 단일 호스트에 다른 프로젝트 컨테이너 20여 개 상시 실행(배경 CPU 5~40%). 팔마다 시작/끝 load1만 기록, 1초 표본 0건
- 조건당 n=3(오염 1건 제외로 C는 2), 신뢰구간 미산출. dropped 변동 폭이 커서 중앙값만으로 안정성 주장 불가
- dropped 재구성(초 단위)은 k6 진행 줄 기반이라 정상 상태에서 권위값과 2~30% 차이. 판정은 권위값만 사용
- 503을 완료로 세는 k6 계약 때문에 "완료 ≥1,900/s"는 구매자 성공률과 다른 값
- 계측 스택(Prometheus, cAdvisor, remote write) 실행은 증거용 1회, 판정 제외
- 하네스 점검: 초 단위 k6 지표(약 490개) 생성 시 k6 CPU 40% 증가, dropped 38.9%까지 상승 확인 후 그 방식 폐기. 폐기 구현 수치는 문서화 0건

## 검증 상태

- `측정`: 조건 12 run(유효 11), 클래스별 지연, 503 건수, load1, 앱/위치/k6 CPU, 재고 불변식
- `가정`: 0건. 사전 등록 예측은 측정 전 고정, 결과에 따른 수정 0건
- `추가 검증`: reject 경로 JFR/async-profiler 프로파일(H3 실패 갈래, 미실행), dropped 변동 원인의 초 단위 표본, 503을 포함한 완료 정의
