# EXP-181: 4a 503 shedding 한도 가설

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2,000 req/s`, VU `pre 300 / max 3,000`, S/P `S3/P2`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

- 상태: ✓ 사전 등록 — 측정 0건. 가설, 수치 예측, 팔, 기준, 판정 규칙을 측정 전에 고정
- 날짜: 2026-12-09
- 관련:
  - [#1225](https://github.com/Neo1228/ATLAS/issues/1225)
  - [EXP-180](EXP-180-hot-sku-4a-hypotheses.md), [EXP-172](EXP-172-critical-burst-limit.md), [EXP-174](EXP-174-critical-wait.md), [EXP-175](EXP-175-critical-limit-thread-budget.md), [EXP-158](EXP-158-prioritized-load-shedding.md)
  - [ADR-0157](../02-decisions/adr/ADR-0157-prioritized-load-shedding.md), [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md)

**결론: 측정 전 사전 등록이다. 판정은 아래 `결과` 절에서 예측 P1~P4와 숫자로 대조한다. 예측은 결과를 본 뒤 수정하지 않고, 어긋난 예측은 "예측과 다름"으로 기록한다.**

## 문제

- [EXP-180](EXP-180-hot-sku-4a-hypotheses.md)의 사전 등록 밖 관찰: 유효 11 run 전부에서 503 load shedding이 2,029~15,751건(약 120k 중 1.7~13.1%)
- k6는 503을 "완료"로 세므로 `완료 ≥ 1,900/s`와 dropped 기준이 이 실패를 가림. 구매자 관점의 실패율은 dropped가 아니라 503 비율
- 4a의 모든 요청은 `POST /api/internal/order-inventory/reservations`이고 이 경로는 `RoutePriorityPolicy`에서 CRITICAL
- CRITICAL 클래스 한도 `atlas.load-shedding.critical-limit`(기본 8)은 300/s 조건의 EXP-172/174/175에서만 조정됐고 2,000/s 조건의 값은 문서 0건
  - EXP-172: 300/s, critical 12, host load 5.59~8.42에서 503이 59~4,230으로 흔들려 기본값 교체 근거 0건
  - EXP-174: critical wait 20ms는 503을 오히려 늘림(기각 후보)
  - EXP-175: Tomcat 48 + critical 12도 host load 교락(5.91~11.82)

### 사전 등록 시점에 알고 있던 것

- EXP-180의 팔별 503 건수(B 품절 팔 2,029~6,982, A 대조 팔 5,705~10,974, 둘 다 한도 8)와 k6 클래스별 지연 분위수
- 코드 사실(`atlas-application`, 이 PR 변경 전)
  - `LoadSheddingFilter`는 Spring Security 이후 Tomcat 요청 스레드 안에서 `AdaptiveConcurrencyLimiter.tryAcquire`로 permit을 얻고, 실패하면 대기열 없이 즉시 503. `critical-wait` 기본 `PT0S`
  - `LoadSheddingConfiguration.LoadSheddingLimitCheck`: 5개 한도의 합계(기본 8+12+12+6+2=40)가 `server.tomcat.threads.max`(기본 40)를 넘으면 기동 실패([ADR-0157](../02-decisions/adr/ADR-0157-prioritized-load-shedding.md) "limit 합계 = Tomcat threads", "DB 동시성 Hikari pool 10 이하")
  - 지연 EWMA가 `latency-target`(500ms)을 넘으면 limit가 줄고 70% 아래에서 회복
- 이 호스트 이전 측정(필터 내부 평균 점유 시간 W), 최대 in-flight 값, 한도별 503 건수의 2,000/s 조건 값은 0건
- 이 실험의 측정 run과 하네스 smoke는 0건

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S3/P2: 단일 SKU 폭주, 거절 99% 이상 |
| rate | 2,000 req/s step(EXP-180 A 대조 팔과 같음), 요청 전부 CRITICAL |
| VU/thread | k6 pre-allocated 300 / max 3,000, generator 1대 1 CPU, 앱 Tomcat 40 threads(accept-count 100), Hikari 10 |
| duration | 60s, 팔당 n=3 |
| dataset | SKU 1개, 재고 1,000, location 1개, seller 1, Redis admission gate |
| 공식 | `L=λW`(Little), `B(c,a)`(Erlang B, `a=λW`), `shed_adm=λ·S·W_a/c−S`(아래), `good_rate=good/(good+bad+dropped)` |
| 판정 | 아래 "기준"과 "판정 규칙" 참조 |
| 한계 | 단일 호스트에 aiops 컨테이너 31개 상시 실행(사전 등록 시점 측정), 팔당 n=3, open model만, k6 도착은 Poisson이 아님 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 가설과 예측

### H5: 한도 8의 Little 수요 미달

- 주장(부모 작성): CRITICAL 한도 8이 이 workload가 요구하는 동시성 `L=λ·W`보다 작아 필터가 초과분을 503으로 거절. 4a의 실제 실패율은 dropped가 아니라 503 비율이고, 원인은 하드웨어 한계가 아니라 설정과 부하 모델의 불일치
- 반대 가설 H5c: 한도 8은 앱을 보호하는 의도된 값. 한도 상향 시 앱 CPU가 3 CPU 한도에 도달, p99와 dropped 악화, Hikari pending 또는 스레드 고갈 발생
  - 그 경우 올바른 레버는 한도 상향이 아니라 W(거절 경로 비용) 감소나 경로별 한도

### 측정 없는 계산 (EXP-180 숫자만 사용)

```text
L = λ·W                         Little. λ=2,000/s
B(c,a) = (a^c/c!) / Σ_{k=0..c} a^k/k!     Erlang B. 대기열 없는 loss system, a=λ·W erlang
shed_adm(c) = λ·S·W_a/c − S     재고 소진 전 구간: permit c개를 admitted가 W_a씩 점유하면
                                admitted 처리율 상한 c/W_a → 소진 시간 T_s=S·W_a/c, 도착 λ·T_s, 그중 S만 통과
상한 제약  c + (나머지 4개 클래스 한도, 각 ≥ 1) = Tomcat threads 40 → c ≤ 36
```

- 단계 1: 필터는 대기열 없는 즉시 거절이라 CRITICAL 클래스는 `c`개 서버의 loss system(M/G/c/c)
  - [Erlang B 설명](https://en.wikipedia.org/wiki/Erlang_(unit)#Erlang_B_formula)에서 직접 확인한 가정: 도착 Poisson, 대기열 0, 보유 시간 분포 무관(평균 유한)
  - k6 constant-arrival-rate는 Poisson이 아니므로 모델은 근사. 결과 문서 한계 절에 기록
- 단계 2: 정상 상태 거절 경로(재고 소진 뒤): EXP-180 B 팔(품절, 순수 reject) 503 비율 1.69%, 2.68%, 5.82%를 `B(8,a)`에 역산하면 `a_r = 3.49, 3.88, 4.74` → `W_r = a_r/λ = 1.75, 1.94, 2.37ms`. EXP-180 11 run 전체의 역산 범위는 `a = 3.49~6.17`(W = 1.75~3.08ms)
- 단계 3: 같은 `a_r`로 `B(16,·) = 0.00007~0.044%`, `B(24,·) < 1e-6`, `B(32,·) < 1e-6`. 정상 상태 reject 경로만 보면 한도 16으로 충분
- 단계 4: 재고 소진 전 구간(admitted 구간): A 팔 503 중앙값 7,323 − B 팔 중앙값 3,214 = 4,109건이 admitted 구간 몫이라는 가정에서 `W_a = (4,109+1,000)·8/(2,000·1,000) = 20.4ms`
  - 범위: A 최소−B 최대는 음수라 하한 `W_a = 4ms`(503 중 admitted 몫 0), A 최대−B 최소 = 8,945건 → 39.8ms
  - 등록값 `W_a = 20ms`, 민감도 열은 10ms와 40ms
- 단계 5: 위 모델의 한도별 admitted 구간 503 건수(`shed_adm`, 건)

| c | W_a 10ms | W_a 20ms (등록) | W_a 40ms |
|---:|---:|---:|---:|
| 8 | 1,500 | 4,000 | 9,000 |
| 16 | 250 | 1,500 | 4,000 |
| 24 | 0 | 667 | 2,333 |
| 32 | 0 | 250 | 1,500 |
| 36 | 0 | 111 | 1,222 |

- 단계 6: `shed_adm ≤ 0.1%×120,000 = 120건`이 되려면 `W_a ≤ (S+120)·c/(λ·S) = 0.00056·c` → c=16: 8.96ms, c=24: 13.4ms, c=32: 17.9ms, c=36: 20.2ms
- 단계 7: Little 유래 한도 `L* = min(ceil(1.5·L_peak), 36)`
  - `L_peak = max(정상 상태 a_r + 3√a_r, 소진 전 λ·W_a)`
  - 정상 상태: `a_r` 최대 6.17 → 13.6, 소진 전: `2,000·0.020 = 40`
  - `L_peak = 40` → `1.5·40 = 60`이지만 Tomcat 40 threads와 한도 합계 제약으로 상한 36. **L\* = 36**
  - 모델이 맞다면 한도를 올려도 admitted 구간 503이 0이 되는 한도는 `λ·W_a = 40` 이상이며, 이 설정(threads 40)에서는 도달 불가. 한도 36은 그 직전의 최대치
- 단계 8: 모델의 약점(등록): 모델은 permit이 admitted로 포화된다고 가정해 c=8에서 A 팔 503을 과대 예측(관측 A 중앙값 7,323 대비 모델 약 4,000 + 정상 상태 몫). 점 예측이 아니라 **한도에 따른 감소 형태와 임계 교차**만 검증 대상

### 예측 (측정 전 수치 고정)

| 번호 | 예측 | 반증 조건 |
|---|---|---|
| P1a | 팔 중앙값 503 비율이 한도에 대해 비증가: `A8 ≥ B16 ≥ C24 ≥ D32 ≥ E36`(같은 값은 0.00%일 때만 허용)이고 `B16 ≤ 0.6 × A8` | 한 구간이라도 증가하거나 `B16 > 0.6×A8` |
| P1b | Little 한도 L\*=36 팔(E)은 503 비율 ≤ 0.1%(≤120건)를 **측정 W_a ≤ 20.2ms인 run에서** 만족. B, C, D 팔은 등록 W_a=20ms에서 ≤0.1% 아님(예측 건수 1,500/667/250) | E가 W_a ≤ 20.2ms인 run에서 > 0.1%. 또는 C, D가 3/3 ≤ 0.1%(모델 부정) |
| P1c | 측정 모델 검증: 팔별 `shed_adm`을 run의 실제 admitted 평균 지연(k6 `admitted.avg`)으로 계산한 값이 관측 503 − 정상 상태 몫(`B(c,a_r)·119k`)의 ±50% 이내인 run이 팔 전체의 ≥ 2/3 | 미달이면 "모델이 현상을 설명하지 못함"으로 기록 |
| P2 | 올린 팔(B~E)의 모든 run에서 (i) reject p99 ≤ 100ms, (ii) p95 ≤ 300ms, (iii) 혼합 p99 ≤ 1s, (iv) dropped ≤ 1.5%(EXP-180 대조 범위 상단 1.44% 올림), (v) 앱 CPU 최대 ≤ 330/300(cgroup 3 CPU의 5초 `docker stats` 표본 노이즈 반영, EXP-180 대조 최대 321), (vi) Hikari pending 최대 = 0, (vii) 연결 오류(status 0) = 0 | 한 run이라도 위반하면 해당 팔 P2 실패 |
| P3 (H5c) | 한도 16, 24, 32 팔은 H5c 비지지: 세 run 중 2회 이상 (reject p99 > 100ms 또는 dropped > 1.5% 또는 Hikari pending 최대 > 0 또는 status 0 > 0)이 **아님**. 한도 36(E)만 H5c 지지 후보: 같은 위반이 2/3 이상(나머지 한도 1×4로 줄여 다른 클래스를 사실상 차단, 스레드 40개 전부 critical 점유) | 16~32 중 위반 2/3 이상이면 "예측과 다름", H5c 지지. E가 위반 2/3 미만이면 "예측과 다름" |
| P4 | 채택 후보 한도 `c*`에서 EXP-158 혼합 우선순위 시나리오(LOW 한도 2, critical 4 VU, low 20 VU)를 재실행해 critical shed 0, low shed ≥ 1 유지. 포화 변형(critical VU = `c*`+8)에서 `low shed 비율 > critical shed 비율`이고 critical ok > 0 | 한 조건이라도 위반 시 기본값 변경 금지 |

- P1b의 L\*=36 정의에 쓰인 모든 입력(`a_r` 범위, `W_a` 20ms, 상한 36)은 위 계산에서 나옴. 측정값으로 `W_a`를 바꿔 예측을 고치지 않고, 측정 `W_a`는 P1b의 조건 판정과 P1c에만 사용
- P3의 "한도 16~32는 H5c 비지지"는 reject 경로가 Redis gate만 쓰고 DB를 쓰지 않으며(admitted 1,000건만 DB) Tomcat 40 threads가 이미 상한이라는 근거(추론, 측정 대상: `tomcat.threads.busy`, `hikaricp.connections.pending`)

## 공식과 용어

- good: 응답 200, 201, 202, 409(재고 소진 거절은 정상 업무 결과)
- bad: 503, 그 외 5xx, 연결 오류(status 0)
- dropped: k6가 시작하지 못한 iteration(`dropped_iterations`)
- `good_rate = good / (good + bad + dropped)`. 원 기준 EXP-156 4개(완료 ≥ 1,900/s, dropped ≤ 1%, p95 ≤ 300ms, p99 ≤ 1s)와 재고 불변식은 **완화 없이** 함께 보고
- 측정 `W_a`: k6 `admitted.avg`(클라이언트 관측 지연, 서버 점유 시간의 상한). 필터 내부 점유 시간은 아래 `L_obs`, `W`로 따로 보고
- 503 분해: 앱 지표 `atlas_http_load_shedding_requests_total{result="shed",priority=…}`의 run 전후 차이(필터 판정 건수), 필터 점유 시간 `atlas_http_load_shedding_duration_seconds_{sum,count}`의 run 전후 차이에서 `L_obs = Δsum/Δt`, `W = Δsum/Δcount` 계산

## 팔

- 공통 구성(EXP-180 A 대조 팔과 같음): `GATE=redis RATES=2000 DURATION=60s SKUS=1 GENERATORS=1 K6_CPUS=1 MAX_VUS=3000 POLL=0`, 앱 1대 3 CPU/2g, Tomcat 40 threads, accept-count 100, Hikari 10, 같은 jar와 이미지
- 한도 합계는 항상 40(= Tomcat threads)으로 유지해 기동 검사와 ADR-0157 불변식 준수
  - critical 증가분만큼 나머지 클래스 한도 감소
  - 4a workload는 critical 이외 트래픽 0건이라 재분배가 측정을 바꾸지 않는 것으로 가정, 재분배의 비용은 P4가 따로 확인

| 팔 | critical | high | normal | low | background | 합계 | 질문 |
|---|---:|---:|---:|---:|---:|---:|---|
| A8 대조 | 8 | 12 | 12 | 6 | 2 | 40 | 기준(EXP-180 A) |
| B16 | 16 | 10 | 8 | 4 | 2 | 40 | P1a, P1c |
| C24 | 24 | 6 | 6 | 2 | 2 | 40 | P1a, P1c |
| D32 | 32 | 3 | 3 | 1 | 1 | 40 | P1a, P1c |
| E36 상한 | 36 | 1 | 1 | 1 | 1 | 40 | P1b(L\*), P3 |
| F 선택 | E의 최선 한도 + Tomcat 80 | 기본 | 기본 | 기본 | 기본 | c+32 ≤ 80 | H5c가 스레드 고갈을 보일 때만 |

- 순서: 팔 5개 × 블록 3개, 블록 안 순서는 `random.Random(1225)`로 `[A8,B16,C24,D32,E36]`을 블록마다 이어서 `shuffle`한 결과(사전 고정)

| 블록 | 순서 |
|---|---|
| 1 | A8 → B16 → E36 → C24 → D32 |
| 2 | B16 → E36 → D32 → A8 → C24 |
| 3 | D32 → E36 → A8 → C24 → B16 |

- 환경 전달: `LOAD_SHEDDING_{CRITICAL,HIGH,NORMAL,LOW,BACKGROUND}_LIMIT`(compose 기존 변수). 기동 로그가 5개 한도와 합계를 출력하는지 run마다 확인
- GUI 캡처 run: 팔마다 대표 1회를 관측 스택(Prometheus, Grafana, cAdvisor, k6 remote write)과 함께 별도 실행. 판정에는 쓰지 않고 숫자 일치 여부만 기록

## 기준

### 채택 기준 (측정 전 고정, 결과 확인 뒤 변경 0건)

채택 후보 한도 `c*`는 아래를 **전부** 만족하는 가장 작은 한도

| 번호 | 조건 |
|---|---|
| 1 | 503 비율 ≤ 0.1%(≤ 120건 / 120,000)가 3/3 run |
| 2 | 원 기준 4개(완료 ≥ 1,900/s, dropped ≤ 1%, p95 ≤ 300ms, p99 ≤ 1s)와 재고 불변식 통과 run 수가 같은 실험의 A8 팔 이상이고, 모든 run에서 p95, p99, 완료, 불변식은 통과 |
| 3 | reject p99 ≤ 100ms가 3/3 run |
| 4 | P4 혼합 우선순위 guard 통과 |
| 5 | P2의 (v) 앱 CPU, (vi) Hikari pending, (vii) 연결 오류가 3/3 run에서 위반 0건 |

- 오염 규칙: 시작 load1 ≥ 6, 끝 load1 > 12, 다른 `atlasexp` 스택 존재, k6 요약 파일 부재, k6 CPU 최대 ≥ 95%(generator 포화)면 폐기하고 다시 실행(폐기 사실을 결과에 기록)
- 표기: 중앙값과 범위 병기, 신뢰구간 주장 0건

## 판정 규칙 (측정 전 고정)

| 조건 | 결론과 다음 행동 |
|---|---|
| 채택 기준 1~5 전부 만족하는 `c*` 존재 | 기본값을 좁게 변경: `application.yml`, `LoadSheddingProperties @DefaultValue`, compose 기본값, 운영 가이드, ADR-0157 표. 합계 40 불변식을 지키도록 나머지 클래스 한도도 함께 바꾸고 `LoadSheddingPropertiesTest`/`LoadSheddingConfigurationTest`를 새 의미에 맞춰 수정. 새 클래스 0건 |
| 1(503 ≤ 0.1%)은 만족하나 P4 또는 P2 실패 | 한도 상향은 보호를 해침. 기본값 변경 0건. "한도 8은 보호"로 기록하고 W 감소나 경로별 한도를 후속으로 남김 |
| 어떤 한도도 조건 1 미달 | 한도 레버만으로 503 ≤ 0.1% 불가(P1b 반증). 기본값 변경 0건. 측정 W_a와 Little 요구 동시성을 병기하고 후속(W_a 감소, Tomcat threads와 한도의 동시 상향, 비동기 수락)을 기록 |
| H5c 지지(P3) + 스레드 고갈 신호 | 선택 F 팔(Tomcat 80)을 같은 방식으로 n=3 측정 |

- 4a 단계 표기: 원 기준 전부 + 503 ≤ 0.1%를 n=3 **전부** 통과해야 `검증 완료`. 아니면 `부분`을 유지하고 good-rate를 병기
- 숫자의 정본은 결과 표. 예측과 다른 결과는 예측 수정 0건, "예측과 다름"으로 기록

## 측정 방법과 위생

- 하네스: `load-tests/run-hot-sku-coordinator.sh`, `load-tests/hot-sku-coordinator.js`, `load-tests/hot-sku-coordinator-report.py` 재사용(EXP-180). 추가는 report의 good-rate, priority별 503, 필터 점유 시간 Little 값, 한도 환경 변수 기록(커밋 2)
- 호스트: Colima VM 10 vCPU/13GiB. 같은 VM에 `aiops-*` 컨테이너가 상시 실행(사전 등록 시점 `docker ps` 컨테이너 32개 중 31개가 `aiops`, host load1 7.03), run마다 개수와 load1 시작/끝을 기록하고 한계로 명시
- run마다 `measure-lock.sh`를 보유하고 시작 전 load1 `< 6`이 될 때까지 대기
- 불변식은 정착 뒤 runner가 DB에서 한 번 판정
- P4는 `load-tests/run-priority-load-shedding.sh`(EXP-158)의 시나리오 `priority-load-shedding.js`를 같은 호스트 위생 규칙으로 실행. 산출물은 저장소 밖
- 원자료는 저장소 밖 보관, 커밋 0건(`experiment-artifacts.md`)

## 관측 계획과 GUI 증거

- 패널(Grafana, grafana-image-renderer, 1600×720, run 시간 창에 맞춘 절대 epoch ms, 빈 구간 없음, 지표 하나당 패널 하나)
  - priority별 503/s(shed): `rate(atlas_http_load_shedding_requests_total{result="shed"}[3s])` by priority
  - in-flight 대 limit(critical): `atlas_http_load_shedding_in_flight{priority="critical"}`, `atlas_http_load_shedding_limit{priority="critical"}`
  - good-rate(k6 지표)
  - 앱 CPU(cAdvisor), reject p99, admitted p99
- H5c(CPU/스레드 상한)가 나타나면 JFR + async-profiler flamegraph를 Docker Pyroscope UI로 추가
- 이미지는 `evidence` 브랜치 `pr-<N>/`에 게시하고 raw URL, sha256, 시간 창을 문서에 기록

## 범위 밖 결정

| 항목 | 이유 | 재검토 조건 |
|---|---|---|
| 경로별(route) 한도 구현 | 새 클래스·설정 표면 증가. 먼저 한도 상향이 503을 줄이는지 측정 | 한도 상향이 P2/P4를 위반하고 W 감소도 불가일 때 |
| critical wait 재측정 | EXP-174가 wait 20ms는 503을 늘린다고 기록 | 코드 경로 변경 시 |
| 다중 인스턴스 | 인스턴스별 한도 합계 확인은 별도 | 2대 이상 4a 측정 시 |
| Tomcat threads 상향 상시 팔 | H5c 신호가 있을 때만 F 팔 | P3가 스레드 고갈을 지시할 때 |

## 참고 자료

- 열어 본 출처만 사용
- [Erlang B 공식과 가정(Wikipedia, 열어 확인)](https://en.wikipedia.org/wiki/Erlang_(unit)#Erlang_B_formula)
- [Little's law](https://en.wikipedia.org/wiki/Little%27s_law): EXP-180이 인용한 출처, 이 작업에서 재확인 0건
- 저장소 내 근거: `LoadSheddingFilter`, `AdaptiveConcurrencyLimiter`, `LoadSheddingConfiguration`, `RoutePriorityPolicy`, ADR-0157

## 조건 변경 기록 (측정 중, 2차 측정 결과 확인 전)

- 시점: 1차 측정(15 run + 재실행 일부)을 모은 뒤, 2차 측정 첫 run 시작 전
- 1차 조건(`조건 A`): aiops 컨테이너 31개 상시 실행, 시작 load1 5.5~6.5
- 부모 에이전트가 사용자 승인으로 aiops 컨테이너를 전부 정지(`aiops` 0개). 이후 run은 `조건 B`(조용한 호스트)
- 1차 측정에서 이미 관찰한 것(예측 수정 0건): 한도별 503 비율 중앙값이 모두 3.8% 이상이라 P1b와 채택 기준 1은 조건 A에서 충족 run 0건. 이 사실을 안 상태에서 2차를 설계한 것이므로 2차는 독립 확증이 아니라 "외부 부하 제거 시 결론이 달라지는가"의 점검
- 2차 측정 규칙: 팔, 기준, 판정 규칙, 오염 규칙 변경 0건. 아래만 추가
  - 조건 A와 B의 run은 섞어 집계하지 않고 표를 분리
  - 순서 seed 1227(`random.Random(1227)`로 블록마다 `[A8,B16,C24,D32,E36]`을 shuffle): 블록 1 `B16,C24,D32,A8,E36`, 블록 2 `A8,D32,B16,E36,C24`, 블록 3 `A8,B16,E36,D32,C24`
  - 채택 기준 1~5는 **조건 B의 n=3**으로 판정. 조건 A는 같은 한도가 외부 부하에서도 A8보다 나쁘지 않은지 보는 보조 정보(채택 조건 아님)
  - 오염 규칙(시작 load1 ≥ 6, 끝 load1 > 12, 다른 `atlasexp` 스택, k6 CPU 최대 ≥ 95%, 요약 부재)으로 폐기된 run은 같은 팔을 다시 실행. 재실행은 한 번에 팔당 부족분만
- 조건 A 중 재실행 중단 1건: `r1-B16-1`은 run 도중 aiops가 정지되어 조건이 섞이므로 폐기

## 사전 등록 이탈: 대기·폐기 기준의 load1 (2차 측정 블록 3 시작 전)

| 항목 | 사전 등록 | 이탈 후 |
|---|---|---|
| 시작 대기 | host load1 < 6 | VM load1 < 4 이고 host load1 < 12 |
| 폐기(끝 load1) | host load1 > 12 | VM load1 > 8 또는 host load1 > 12 |
| 폐기(시작 load1) | host load1 ≥ 6 | VM load1 ≥ 4 또는 host load1 ≥ 12 |

- 사유: aiops 컨테이너 정지(0개) 뒤에도 macOS host load1이 9~10으로 유지. 원인은 사용자 GUI 앱(Aside Helper, tty7-app 등)이고 측정 대상은 Colima VM 안의 스택. 같은 시점 `colima ssh -- cat /proc/loadavg`는 1분 평균 0.05
- 이탈 시점: 2차 측정 10 run 완료 뒤(블록 1, 2) 블록 3의 첫 run 시작 전. 그 run은 아직 시작하지 않은 상태에서 구동기를 교체
- 이탈 전 run(2차의 블록 1, 2와 1차 전부): VM load1 기록 0건(측정 당시 수집 안 함). host load1 시작/끝만 있음
- 이탈 후 run: host와 VM load1 시작/끝을 모두 기록하고 표에 `게이트` 열로 구분
- 팔, 예측, 채택 기준, 판정 규칙, k6 CPU ≥ 95% 폐기 규칙 변경 0건. 대기와 폐기의 load1 기준만 변경
- 한계: VM load1은 VM 안 CPU 경합(앱·k6·DB·cAdvisor)을 측정하지만 macOS host와 Virtualization.framework가 쓰는 CPU는 VM load1에 나타나지 않는다. host 쪽 경합은 host load1(< 12)로만 제한
- 이탈 뒤 추가 블록: 블록 3(5 run)은 이탈 직후 실행. 이탈 뒤 기준(VM)으로 팔당 n=3을 채우기 위해 블록 4, 5를 추가. 같은 seed 1227의 shuffle을 이어서 사용한 순서(측정 전 고정): 블록 4 `E36,B16,A8,D32,C24`, 블록 5 `C24,D32,A8,E36,B16`
- 블록 3, 4의 A8, B16 run 4건이 k6 CPU ≥ 95%(오염 규칙)여서 폐기. 이탈 뒤 기준에서 A8, B16의 유효 run이 1건씩이라 같은 규칙으로 각 2건을 다시 실행. 순서는 `random.Random(1228).shuffle([A8-0,B16-0,A8-1,B16-1])`: `A8-1`, `B16-1`, `B16-0`, `A8-0`(측정 전 고정)
- P4 guard 실행 중 하네스 결함 1건 발견(`compose run`이 한도 환경 변수 없이 application을 기본 한도로 재생성). 해당 run 2건은 폐기하고 `--no-deps`로 고친 뒤 다시 실행. 폐기 run의 수치는 문서화 0건
