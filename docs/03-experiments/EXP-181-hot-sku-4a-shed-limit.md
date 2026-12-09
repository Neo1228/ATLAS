# EXP-181: 4a 503 shedding 한도 가설

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2,000 req/s`, VU `pre 300 / max 3,000`, S/P `S3/P2`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

- 상태: ✓ 완료 — 사전 등록(측정 0건) 후 팔 5개 측정. 기본값 변경 0건, 4a는 `부분` 유지
- 날짜: 2026-12-09
- 관련:
  - [#1225](https://github.com/Neo1228/ATLAS/issues/1225)
  - [EXP-180](EXP-180-hot-sku-4a-hypotheses.md), [EXP-172](EXP-172-critical-burst-limit.md), [EXP-174](EXP-174-critical-wait.md), [EXP-175](EXP-175-critical-limit-thread-budget.md), [EXP-158](EXP-158-prioritized-load-shedding.md)
  - [ADR-0157](../02-decisions/adr/ADR-0157-prioritized-load-shedding.md), [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md)

**결론: 한도 8, 16, 24, 32, 36 어느 것도 503 ≤ 0.1%를 3/3 run에서 만족하지 못함(유효 15 run 중 0건, 최저 0.48%). P1a, P1c, P2는 예측과 다름, P1b는 조건 해당 run 0건으로 판정 불가, P4 guard는 통과. H5(한도 8이 503의 주원인)는 지지하지 못함: 503은 한도보다 실행 시점의 호스트 상태와 admitted 구간의 점유 시간에 더 크게 좌우됨. 판정 규칙에 따라 `critical-limit` 기본값 8 유지, 코드 변경 0건.**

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
- 이탈 전 run(2차의 블록 1, 2와 1차 전부): VM load1 기록 0건(측정 당시 수집 안 함). host load1 시작/끝만 기록
- 이탈 후 run: host와 VM load1 시작/끝을 모두 기록하고 표에 `게이트` 열로 구분
- 팔, 예측, 채택 기준, 판정 규칙, k6 CPU ≥ 95% 폐기 규칙 변경 0건. 대기와 폐기의 load1 기준만 변경
- 한계: VM load1은 VM 안 CPU 경합(앱, k6, DB, cAdvisor)의 값
  - macOS host와 Virtualization.framework가 쓰는 CPU는 VM load1에 반영 0건
  - host 쪽 경합은 host load1(< 12)로만 제한
- 이탈 뒤 추가 블록: 블록 3(5 run)은 이탈 직후 실행. 이탈 뒤 기준(VM)으로 팔당 n=3을 채우기 위해 블록 4, 5를 추가. 같은 seed 1227의 shuffle을 이어서 사용한 순서(측정 전 고정): 블록 4 `E36,B16,A8,D32,C24`, 블록 5 `C24,D32,A8,E36,B16`
- 블록 3, 4의 A8, B16 run 4건이 k6 CPU ≥ 95%(오염 규칙)여서 폐기. 이탈 뒤 기준에서 A8, B16의 유효 run이 1건씩이라 같은 규칙으로 각 2건을 다시 실행. 순서는 `random.Random(1228).shuffle([A8-0,B16-0,A8-1,B16-1])`: `A8-1`, `B16-1`, `B16-0`, `A8-0`(측정 전 고정)
- P4 guard 실행 중 하네스 결함 1건 발견(`compose run`이 한도 환경 변수 없이 application을 기본 한도로 재생성). 해당 run 2건은 폐기하고 `--no-deps`로 고친 뒤 다시 실행. 폐기 run의 수치는 문서화 0건

## 결과

### 실행 요약과 호스트 조건

- 호스트 조건이 세 번 바뀌어 run 표를 셋으로 나눔(섞어 집계 0건)
  - `조건 A`: aiops 31개 상시 실행, 게이트 host load1 < 6. 1차 15 run + 재실행 7 run(표 1)
  - `조건 B1`: aiops 0개, 게이트 host load1 < 6. 2차 블록 1, 2의 10 run(표 2). VM load1 기록 0건
  - `조건 B2`: aiops 0개, 게이트 VM load1 < 4 이고 host load1 < 12(사전 등록 이탈). 블록 3~5, 재실행 포함 20 run(표 3). **판정은 이 표의 유효 run만 사용**
- 판정 단위의 `유효`: 시작과 끝 load1 규칙 통과, k6 CPU 최대 < 95%, k6 요약 존재. 표의 `판정` 열에 폐기 사유 기재
- 팔 5개 전부 유효 run n=3 확보(B2). A8, B16은 블록 3, 4의 4 run이 k6 CPU ≥ 95%로 폐기되어 재실행(`q7-*`) 4건으로 채움
- 재고 불변식: 보고서가 있는 52 run 전부 `capacityConserved=true`, `notOversold=true`, nonterminal 0. Hikari timeout 0이 아닌 run은 2건(`r1-E36-0` 13건, `q1-D32` 1건)이며 둘 다 끝 load1 초과로 폐기된 run
- 폐기 run 수: 표 1에서 전체 22 run 중 유효 n=3 판정에 쓸 수 있는 run은 B16 1, D32 3, E36 1건뿐(대부분 k6 CPU ≥ 95%). 표 2는 10 run 중 load1 규칙 통과 8건이나 k6 CPU까지 보면 팔별 n ≤ 1

#### 표 1. 조건 A (aiops 31개, 게이트 host load1 < 6)

| run | 팔 | host load1 | aiops | 완료/s | dropped | p95 ms | p99 ms | reject p99 ms | 503 건(비율) | good-rate | 앱 CPU 최대 | k6 CPU 최대 | 원 기준 | 판정 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| b1-A8 | A8 | 3.64→11.01 | 31 | 1,909 | 4.54% | 34.2 | 132 | 76.3 | 16,834 (14.03%) | 81.43% | 309 | 98 | 미달 | k6 CPU 98% |
| b2-A8 | A8 | 5.67→13.88 | 31 | 1,709 | 14.42% | 137.4 | 303 | 270.6 | 38,537 (32.11%) | 53.46% | 287 | 104 | 미달 | 끝 host load1 > 12; k6 CPU 104% |
| b3-A8 | A8 | 5.9→6.15 | 31 | 1,974 | 1.21% | 38.4 | 97 | 61.3 | 18,612 (15.51%) | 83.28% | 309 | 98 | 미달 | k6 CPU 98% |
| r1-A8-0 | A8 | 5.77→9.29 | 31 | 1,716 | 14.11% | 170.6 | 387.9 | 287.7 | 32,147 (26.79%) | 59.10% | 283 | 109 | 미달 | k6 CPU 109% |
| r1-A8-1 | A8 | 5.64→15.04 | 31 | 1,121 | 43.82% | 375.2 | 697 | 615.1 | 36,561 (30.47%) | 25.71% | 291 | 132 | 미달 | 끝 host load1 > 12; k6 CPU 132% |
| r1-A8-2 | A8 | 6.47→15.43 | 31 | 1,015 | 49.06% | 482.6 | 979.4 | 1071.6 | 38,530 (32.11%) | 18.83% | 332 | 130 | 미달 | 끝 host load1 > 12; k6 CPU 130% |
| b1-B16 | B16 | 5.89→10.32 | 31 | 1,864 | 6.77% | 115.1 | 223.5 | 188.8 | 26,108 (21.76%) | 71.47% | 307 | 102 | 미달 | k6 CPU 102% |
| b2-B16 | B16 | 5.51→7.92 | 31 | 1,991 | 0.40% | 31.5 | 93.7 | 54.4 | 10,772 (8.98%) | 90.62% | 303 | 78 | 통과 | 유효 |
| b3-B16 | B16 | 5.84→9.33 | 31 | 1,894 | 5.25% | 76.8 | 199.4 | 111.3 | 15,478 (12.90%) | 81.85% | 301 | 110 | 미달 | k6 CPU 110% |
| b1-C24 | C24 | 5.64→7.37 | 31 | 1,943 | 2.80% | 69 | 131.7 | 120 | 8,599 (7.17%) | 90.03% | 298 | 113 | 미달 | k6 CPU 113% |
| b2-C24 | C24 | 5.67→8.63 | 31 | 1,928 | 3.55% | 74.6 | 159.9 | 123.1 | 11,288 (9.41%) | 87.05% | 284 | 96 | 미달 | k6 CPU 96% |
| b3-C24 | C24 | 5.99→7.19 | 31 | 1,903 | 4.79% | 94.4 | 219.7 | 194.8 | 9,744 (8.12%) | 87.09% | 303 | 110 | 미달 | k6 CPU 110% |
| r1-C24-0 | C24 | 5.74→15.68 | 31 | 1,326 | 33.34% | 346.8 | 783.6 | 790.7 | 26,197 (21.77%) | 44.89% | 338 | 123 | 미달 | 끝 host load1 > 12; k6 CPU 123% |
| r1-C24-1 | C24 | 5.54→11.68 | 31 | 1,651 | 16.98% | 163.9 | 392.2 | 352.7 | 14,811 (12.35%) | 70.67% | 307 | 103 | 미달 | k6 CPU 103% |
| b1-D32 | D32 | 5.92→10.97 | 31 | 1,994 | 0.25% | 51.9 | 96.8 | 86.7 | 6,678 (5.57%) | 94.19% | 303 | 80 | 통과 | 유효 |
| b2-D32 | D32 | 5.84→7.31 | 31 | 1,989 | 0.52% | 40.8 | 93 | 80.8 | 4,634 (3.86%) | 95.62% | 298 | 67 | 통과 | 유효 |
| b3-D32 | D32 | 5.59→6.35 | 31 | 1,925 | 3.69% | 107.4 | 224.2 | 194.1 | 10,294 (8.58%) | 87.73% | 304 | 87 | 미달 | 유효 |
| b1-E36 | E36 | 5.65→11.15 | 31 | 1,810 | 9.37% | 205.5 | 513.4 | 482.2 | 12,486 (10.40%) | 80.22% | 305 | 117 | 미달 | k6 CPU 117% |
| b2-E36 | E36 | 5.46→5.84 | 31 | 1,980 | 0.76% | 56.5 | 161.7 | 88.2 | 4,597 (3.83%) | 95.41% | 305 | 82 | 통과 | 유효 |
| b3-E36 | E36 | 5.99→7.12 | 31 | 1,904 | 4.71% | 116.8 | 235.6 | 210.6 | 8,647 (7.21%) | 88.08% | 305 | 106 | 미달 | k6 CPU 106% |
| r1-E36-0 | E36 | 5.76→13.35 | 31 | 761 | 61.56% | 1284.7 | 1882.3 | 1744.6 | 17,344 (14.51%) | 23.93% | 320 | 122 | 미달 | 끝 host load1 > 12; k6 CPU 122% |
| r1-E36-1 | E36 | 5.54→8.38 | 31 | 1,548 | 22.49% | 306.1 | 621.7 | 507.7 | 19,297 (16.08%) | 61.43% | 300 | 102 | 미달 | k6 CPU 102% |

- `r1-B16-1`은 실행 도중 aiops가 정지되어 중단(수치 0건, 폐기)
- 같은 팔의 503 비율 3.8~30%, 한도와의 일관된 관계 0건
- 조건 A의 run은 판정에 사용 0건

#### 표 2. 조건 B1 (aiops 0개, 게이트 host load1 < 6)

| run | 팔 | host load1 | VM load1 | aiops | 완료/s | dropped | p95 ms | p99 ms | reject p99 ms | 503 건(비율) | good-rate | 앱 CPU 최대 | k6 CPU 최대 | 원 기준 | 판정 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| q1-A8 | A8 | 5.77→11.53 | 기록 0건 | 0 | 1,199 | 39.89% | 342.7 | 606.2 | 554.2 | 36,319 (30.22%) | 29.88% | 289 | 114 | 미달 | k6 CPU 114% |
| q2-A8 | A8 | 5.95→9.66 | 기록 0건 | 0 | 1,476 | 26.01% | 286.3 | 484 | 388.9 | 36,394 (30.35%) | 43.64% | 316 | 106 | 미달 | k6 CPU 106% |
| q1-B16 | B16 | 5.72→11.21 | 기록 0건 | 0 | 1,679 | 16.00% | 186.9 | 332.6 | 282.9 | 22,150 (18.46%) | 65.54% | 356 | 103 | 미달 | k6 CPU 103% |
| q2-B16 | B16 | 5.94→7.61 | 기록 0건 | 0 | 1,418 | 28.69% | 353.8 | 701.3 | 724 | 27,337 (22.81%) | 48.51% | 305 | 106 | 미달 | k6 CPU 106% |
| q1-C24 | C24 | 5.93→10.12 | 기록 0건 | 0 | 1,679 | 15.96% | 186.7 | 347.6 | 305.6 | 15,051 (12.54%) | 71.50% | 332 | 102 | 미달 | k6 CPU 102% |
| q2-C24 | C24 | 5.83→13.95 | 기록 0건 | 0 | 1,720 | 13.96% | 195 | 314.9 | 313.8 | 26,180 (21.82%) | 64.23% | 310 | 108 | 미달 | 끝 host load1 > 12; k6 CPU 108% |
| q1-D32 | D32 | 6.06→17.57 | 기록 0건 | 0 | 760 | 61.89% | 760.5 | 1257.9 | 1250.4 | 19,768 (16.46%) | 21.66% | 351 | 130 | 미달 | 끝 host load1 > 12; k6 CPU 130% |
| q2-D32 | D32 | 5.42→6.49 | 기록 0건 | 0 | 1,497 | 24.80% | 305.2 | 831.8 | 512.8 | 18,051 (15.03%) | 60.17% | 403 | 107 | 미달 | k6 CPU 107% |
| q1-E36 | E36 | 5.94→6.34 | 기록 0건 | 0 | 1,713 | 14.14% | 268 | 456.1 | 413.3 | 13,728 (11.44%) | 74.42% | 304 | 105 | 미달 | k6 CPU 105% |
| q2-E36 | E36 | 5.48→9.62 | 기록 0건 | 0 | 1,734 | 13.23% | 310.5 | 494.2 | 464.5 | 17,434 (14.53%) | 72.24% | 331 | 108 | 미달 | k6 CPU 108% |

#### 표 3. 조건 B2 (aiops 0개, 게이트 VM load1 < 4, host load1 < 12) — 판정 표

| run | 팔 | host load1 | VM load1 | aiops | 완료/s | dropped | p95 ms | p99 ms | reject p99 ms | 503 건(비율) | good-rate | 앱 CPU 최대 | k6 CPU 최대 | 원 기준 | 판정 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| q3-A8 | A8 | 8.75→7.14 | 0.04→3.3 | 0 | 1,971 | 1.40% | 36.7 | 101.9 | 69.1 | 15,834 (13.20%) | 85.41% | 300 | 97 | 미달 | k6 CPU 97% |
| q4-A8 | A8 | 6.68→10.45 | 3.87→2.08 | 0 | 1,924 | 3.74% | 61.2 | 117.3 | 95.2 | 13,879 (11.57%) | 84.70% | 298 | 107 | 미달 | k6 CPU 107% |
| q5-A8 | A8 | 4.61→5.17 | 2.7→2.95 | 0 | 1,995 | 0.21% | 7.9 | 51 | 16.7 | 6,754 (5.63%) | 94.16% | 306 | 80 | 통과 | 유효 |
| q7-A8-0 | A8 | 3.03→2.81 | 1.37→1.7 | 0 | 2,000 | 0.00% | 0.7 | 3.6 | 1.4 | 1,129 (0.94%) | 99.06% | 213 | 37 | 통과 | 유효 |
| q7-A8-1 | A8 | 5.36→2.56 | 3.71→1.87 | 0 | 2,000 | 0.00% | 0.7 | 3 | 1.4 | 874 (0.73%) | 99.27% | 216 | 36 | 통과 | 유효 |
| q3-B16 | B16 | 7.14→11.3 | 3.03→1.48 | 0 | 1,942 | 2.85% | 76.5 | 141.2 | 113.7 | 13,093 (10.91%) | 86.23% | 297 | 109 | 미달 | k6 CPU 109% |
| q4-B16 | B16 | 9.17→8.39 | 1.8→5.87 | 0 | 1,847 | 7.55% | 113 | 302.1 | 264.2 | 23,040 (19.20%) | 73.25% | 321 | 103 | 미달 | k6 CPU 103% |
| q5-B16 | B16 | 4.65→5.03 | 1.2→1.25 | 0 | 1,928 | 3.60% | 29.9 | 111.3 | 95.6 | 5,798 (4.83%) | 91.57% | 298 | 61 | 미달 | 유효 |
| q7-B16-0 | B16 | 4.42→3.12 | 1.83→1.49 | 0 | 2,000 | 0.00% | 0.7 | 4 | 1.6 | 607 (0.51%) | 99.49% | 227 | 34 | 통과 | 유효 |
| q7-B16-1 | B16 | 2.52→4.42 | 1.72→1.83 | 0 | 2,000 | 0.00% | 0.7 | 3.8 | 1.5 | 575 (0.48%) | 99.52% | 229 | 35 | 통과 | 유효 |
| q3-C24 | C24 | 7.09→5.86 | 2.09→3.78 | 0 | 1,993 | 0.29% | 40.9 | 97.1 | 73.9 | 6,600 (5.50%) | 94.21% | 315 | 90 | 통과 | 유효 |
| q4-C24 | C24 | 10.32→9.16 | 1.19→3.83 | 0 | 1,938 | 2.88% | 87.9 | 156.5 | 117.3 | 11,409 (9.49%) | 87.62% | 280 | 88 | 미달 | 유효 |
| q5-C24 | C24 | 9.16→7.88 | 3.83→2.43 | 0 | 1,996 | 0.16% | 12.8 | 66.7 | 37.7 | 3,177 (2.65%) | 97.20% | 305 | 87 | 통과 | 유효 |
| q3-D32 | D32 | 11.28→7.53 | 1.38→2.27 | 0 | 1,987 | 0.59% | 42.8 | 99.5 | 88.3 | 5,153 (4.29%) | 95.11% | 295 | 83 | 통과 | 유효 |
| q4-D32 | D32 | 10.45→10.69 | 1.91→1.19 | 0 | 1,874 | 6.25% | 105.1 | 262.4 | 221.4 | 11,813 (9.84%) | 83.91% | 304 | 89 | 미달 | 유효 |
| q5-D32 | D32 | 7.97→4.75 | 2.23→2.85 | 0 | 1,980 | 0.95% | 25.2 | 98.9 | 82 | 3,291 (2.74%) | 96.31% | 304 | 89 | 통과 | 유효 |
| q3-E36 | E36 | 10.48→16.29 | 1.37→2.69 | 0 | 1,595 | 19.47% | 284.2 | 672.6 | 692.9 | 10,106 (8.44%) | 72.08% | 326 | 155 | 미달 | 끝 VM load1 > 8 또는 host > 12; k6 CPU 155% |
| q4-E36 | E36 | 8.75→9.17 | 0.36→1.95 | 0 | 1,950 | 2.38% | 80.9 | 193.2 | 162.6 | 6,240 (5.20%) | 92.42% | 311 | 82 | 미달 | 유효 |
| q5-E36 | E36 | 5.07→4.89 | 2.95→1.3 | 0 | 1,994 | 0.25% | 15 | 80.2 | 60.9 | 3,063 (2.55%) | 97.20% | 308 | 73 | 통과 | 유효 |
| q6-E36 | E36 | 6.86→4.97 | 1.33→2.46 | 0 | 1,977 | 1.10% | 11.5 | 82.8 | 71.8 | 1,293 (1.08%) | 97.82% | 132 | 57 | 미달 | 유효 |

#### 표 4. 조건 B2 유효 run의 팔 요약 (n=3)

| 팔 | n | 503 비율 중앙값(범위) | good-rate 중앙값 | dropped 중앙값(범위) | p99 ms 중앙값 | reject p99 ms 중앙값(범위) | 앱 CPU 최대 범위 | 503 ≤ 0.1% run | 원 기준 통과 run |
|---|---:|---|---:|---|---:|---|---|---:|---:|
| A8 | 3 | 0.94% (0.728~5.628) | 99.06% | 0.00% (0~0.21) | 3.6 | 1.4 (1.4~16.7) | 213.15~305.99 | 0/3 | 3/3 |
| B16 | 3 | 0.51% (0.479~4.832) | 99.49% | 0.00% (0~3.6) | 4 | 1.6 (1.5~95.6) | 226.61~297.84 | 0/3 | 2/3 |
| C24 | 3 | 5.50% (2.647~9.495) | 94.21% | 0.29% (0.16~2.88) | 97.1 | 73.9 (37.7~117.3) | 280.05~315.44 | 0/3 | 2/3 |
| D32 | 3 | 4.29% (2.742~9.844) | 95.11% | 0.95% (0.59~6.25) | 99.5 | 88.3 (82~221.4) | 294.66~303.83 | 0/3 | 2/3 |
| E36 | 3 | 2.55% (1.077~5.2) | 97.20% | 1.10% (0.25~2.38) | 82.8 | 71.8 (60.9~162.6) | 131.98~310.84 | 0/3 | 1/3 |

- 중앙값과 범위 병기, 신뢰구간 주장 0건
- 503 ≤ 0.1%(≤ 120건)를 만족한 run은 15건 중 0건. 가장 낮은 값은 `q7-B16-1`의 575건(0.48%)

### 가설별 판정

| 예측 | 사전 등록 값 | 관측(조건 B2 유효 run) | 판정 |
|---|---|---|---|
| P1a 503 비율 중앙값 비증가, `B16 ≤ 0.6×A8` | A8 ≥ B16 ≥ C24 ≥ D32 ≥ E36 | 중앙값 0.94, 0.51, 5.50, 4.29, 2.55% | **예측과 다름**(C24가 A8보다 큼) |
| P1b E36의 503 ≤ 0.1%(측정 W_a ≤ 20.2ms run), C·D는 3/3 ≤ 0.1% 아님 | E36 ≤ 120건 | E36 유효 3 run 1,293, 3,063, 6,240건. 측정 W_a(k6 admitted 평균)는 41~142ms로 조건(≤ 20.2ms) 밖. C, D는 0/3 | 조건 해당 run 0건이라 **판정 불가(E36)**, C·D 부분은 예측대로 |
| P1c 모델 ±50% 이내 run 비율 | 전체 ≥ 2/3 | 9/15 = 60%(A8 1/3, B16 0/3, C24 3/3, D32 2/3, E36 3/3) | **예측과 다름**(근소 미달). A8, B16은 `q7` 조용한 구간 run에서 모델이 503을 과대 예측 |
| P2 올린 팔의 모든 run이 (i)~(vii) 통과 | 위반 0건 | B16 1/3, C24 2/3, D32 1/3, E36 1/3 run이 위반(reject p99 > 100ms, dropped > 1.5%, Hikari pending > 0 중 하나 이상) | **예측과 다름** |
| P3 한도 16~32는 H5c 비지지, E36은 H5c 지지 후보 | 16~32 위반 < 2/3, E36 ≥ 2/3 | B16 1/3, C24 2/3, D32 1/3, E36 1/3 | C24는 **예측과 다름(H5c 지지 쪽)**, B16, D32는 예측대로, E36은 **예측과 다름** |
| P4 보호 guard | 아래 P4 표 | 아래 | 통과(정보용. 채택 후보 부재) |

- 채택 기준 1(503 ≤ 0.1% 3/3 run)을 만족한 한도 0건 → 판정 규칙의 "어떤 한도도 조건 1 미달" 행
- H5(한도 8이 Little 수요보다 작아 503의 주원인) 판정: **지지 불가**
  - 관측: 필터 안에서 critical 평균 점유 시간 `W`는 한도 8 팔의 유효 run에서 0.34~0.65ms, 평균 동시 점유 `L_obs`는 한 자릿수. 사전 계산의 `a_r` 3.5~6.2와 같은 자릿수
  - 가장 조용한 구간(`q7`, 앱 CPU 최대 213~229)의 A8 503은 874, 1,129건(0.73~0.94%)
  - 같은 구간에서 한도 16인 `q7-B16`은 575, 607건(0.48~0.51%)
  - 두 팔 모두 0.1%(120건) 초과
  - 같은 블록 안 비교(사후 관찰, 판정 아님): 블록 3은 A8 13.20 > B16 10.91 > C24 5.50 > D32 4.29%, 블록 5는 5.63 > 4.83 > 2.65 > 2.74 > 2.55%(D32만 C24보다 0.09%p 높음)로 한도가 클수록 낮은 방향. 블록 4는 A8 11.57 → B16 19.20 → C24 9.50 → D32 9.84 → E36 5.20%로 역전 포함
  - 결론: 한도는 503의 한 요인이나 실행 구간의 호스트 상태(블록 효과)가 팔 효과보다 큼, 한도를 올려도 0.1% 근처 도달 0건
- H5c(한도가 앱을 보호)의 판정: **부분 지지**
  - 한도를 올린 팔의 P2 위반 run은 12건 중 5건, 대조 A8은 3건 중 0건. 위반 5건 중 3건(`q4-C24`, `q4-D32`, `q4-E36`)이 호스트 상태가 나쁜 블록 4에 집중
  - 앱 CPU 최대는 대조(213~306)와 올린 팔(132~315) 모두 3 CPU 상한(300) 근처. CPU는 팔 구분 변수 아님
  - Hikari pending 최대 > 0은 15 run 중 1건(`q3-C24`), 연결 오류 0건. 스레드 고갈 신호(선택 F 팔 조건) 0건이라 F 팔 미실행
- 사전 등록 규칙 위반 0건 보고: 예측 수정 0건, 이탈 2건(host 게이트 → VM 게이트, 블록 추가)은 위 절에 측정 전 기록

### P4 guard: 우선순위 shedding 보호

- 실행: EXP-158 시나리오(`priority-load-shedding.js`, critical `POST /api/webhooks/paypal`, low `GET /api/products?limit=1`), 20s, 한도 합계 40
- 첫 실행 2건은 하네스 결함(`compose run`이 application을 기본 한도로 재생성)으로 폐기. `--no-deps`로 고친 뒤 4건 실행. 시작 host load1 2.9~4.7(VM 안은 별도 측정 0건)

| 구성(critical/high/normal/low/background) | critical VU | critical 요청 | critical shed | low 요청 | low shed(비율) |
|---|---:|---:|---:|---:|---:|
| 32/3/3/1/1 | 4 | 6,817 | 0 | 34,076 | 30,054 (88.2%) |
| 32/3/3/1/1 | 40 | 68,725 | 0 | 34,287 | 28,552 (83.3%) |
| 8/12/12/6/2 | 4 | 6,656 | 0 | 33,069 | 8,996 (27.2%) |
| 8/12/12/6/2 | 16 | 26,869 | 30 (0.11%) | 33,181 | 6,898 (20.8%) |

- 사전 등록 P4 조건: 비포화 critical shed 0, low shed ≥ 1, 포화 변형(critical VU = c\*+8 = 40)에서 low shed 비율 > critical shed 비율, critical ok > 0. 한도 32 구성은 네 조건 모두 충족
- 한계 1: 한도 32에서 VU 40으로도 critical 한도 미도달(critical shed 0, k6 임계값 `critical_shed>0` 위반으로 종료 코드 99)
  - critical 평균 점유 1~3ms, in-flight 최대 4 수준
  - 한도 도달 상황의 보호는 이 run으로 검증 0건
- 한계 2: 구성마다 low 한도 상이(1 대 6), low shed 비율 차이에 critical 한도 효과와 low 한도 재분배 효과 혼재
- 채택 후보 부재, P4는 기본값 변경 판정에 미사용

### 판정과 결정

- 결정: **기본값 변경 0건**(`critical-limit` 기본 8 유지). 코드, `application.yml`, compose 기본값, ADR-0157 변경 0건
  - 근거: 채택 기준 1을 만족한 한도 0건(15 run 중 503 ≤ 0.1% 0건), 판정 규칙의 "어떤 한도도 조건 1 미달" 행
  - 한도 레버만으로 4a의 503을 0.1% 이하로 만드는 효과: 이 호스트에서 확인 0건(P1b의 E36 조건 해당 run 0건이라 반증도 아님)
- 4a 단계 표기: `부분` 유지. 조건 B2 유효 run에서 한도 8의 원 기준 통과 3/3(`q5-A8`, `q7-A8-0`, `q7-A8-1`)이나 503 0.73~5.63%(good-rate 94.2~99.3%)
- 후속: 구간 효과를 통제한 같은 블록 내 반복(블록 수 ≥ 6, 팔당 같은 시간대), critical 점유 시간(W) 감소, 한도 도달 상황의 P4 재측정

### 시각화

- 실제 Grafana 패널(grafana-image-renderer, 1600×720). 팔마다 대표 1 run을 관측 스택(Prometheus, Grafana, cAdvisor, k6 remote write)과 함께 별도 실행. 판정 제외
- 패널: priority별 503/s, critical in-flight 대 limit, good-rate, 앱 CPU, reject p99, admitted p99

- 대표 run 5건(팔별 1회, 조건 B2, 판정 제외). 시간 창은 k6 데이터가 있는 58초(KST, 2026-12-10)

| 팔 | 시간 창 | 완료/s | 503 건 | good-rate | reject p99 ms | critical in-flight 최대 | 503/s 최대 |
|---|---|---:|---:|---:|---:|---:|---:|
| A8 | 00:35:13~00:36:11 | 2,000 | 728 | 99.39% | 1.5 | 6 / 8 | 78 |
| B16 | 00:37:58~00:38:56 | 2,000 | 820 | 99.32% | 1.6 | 3 / 16 | 178 |
| C24 | 00:40:43~00:41:41 | 2,000 | 47 | 99.96% | 2.0 | 3 / 24 | 12 |
| D32 | 00:43:28~00:44:26 | 2,000 | 352 | 99.71% | 1.8 | 23 / 32 | 103 |
| E36 | 00:46:14~00:47:12 | 2,000 | 235 | 99.80% | 2.7 | 7 / 36 | 0 |

- 대표 run의 수치는 판정 제외. 503은 모두 `priority=critical`(다른 priority shed 0건)
- 모든 이미지: 1600×720, grafana-image-renderer, 합성 그래프 0건, 데이터 없는 구간 0건

#### priority별 503/s

![A8 priority별 503/s](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/a8-shed-by-priority.png)

- A8 sha256 `8a107c9d59f0895fe399d3ec1de0db85e7a6572828c896721210a16bd74fc075`

![B16 priority별 503/s](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/b16-shed-by-priority.png)

- B16 sha256 `87071c2dfbaf723b458d84f213ac4512aeedb346c43b658986ed227b162bca0d`

![C24 priority별 503/s](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/c24-shed-by-priority.png)

- C24 sha256 `68851827317d4ccaa4bedcb66a2eb4d9ca786e383933722c2b34a7eb58491c03`

![D32 priority별 503/s](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/d32-shed-by-priority.png)

- D32 sha256 `afe679f55707ffc8a1d2d01ff29daa50857a0f366c9062a72910388c525ba595`

![E36 priority별 503/s](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/e36-shed-by-priority.png)

- E36 sha256 `3fdf6eb56f00dd8ecbc28bed55daccf60ed7c7e33cb2712394f62d5c1d0d3db3`

#### critical in-flight 대 limit

![A8 critical in-flight 대 limit](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/a8-inflight-vs-limit.png)

- A8 sha256 `390d2495488bea4e6cfde24218d9f300fd00c4c9e8e1dc503bc455e256d045aa`

![B16 critical in-flight 대 limit](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/b16-inflight-vs-limit.png)

- B16 sha256 `7ba823cf501689e12936b996c38c5629884e1adcba0e60d996277a7c0bca6227`

![C24 critical in-flight 대 limit](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/c24-inflight-vs-limit.png)

- C24 sha256 `b8013dd32ffd98ec133e8d142674f9364c379f84ceac222bd93e157ca87732b5`

![D32 critical in-flight 대 limit](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/d32-inflight-vs-limit.png)

- D32 sha256 `e000f4f4709f5595d5f325c79bb50df26cbd39ffbc398514890c756830549545`

![E36 critical in-flight 대 limit](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/e36-inflight-vs-limit.png)

- E36 sha256 `e5af927a4ed7e51902024bfae8bc90a15dc21eb89f3082f61476e83dbaf39b14`

#### good-rate(축 85~100%)

![A8 good-rate(축 85~100%)](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/a8-good-rate.png)

- A8 sha256 `85c2cbc30d7e992421a96fd102ebf094270f3197406ee27a4af49594392671c1`

![B16 good-rate(축 85~100%)](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/b16-good-rate.png)

- B16 sha256 `99bb7c553428e2ebf9eb2d67185bcac5369d12b5f568d1763a73a0aebb99a937`

![C24 good-rate(축 85~100%)](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/c24-good-rate.png)

- C24 sha256 `63ab2c7ca59519353b4769e61032b424e9ef0cca679416bc03e2db01166b02fb`

![D32 good-rate(축 85~100%)](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/d32-good-rate.png)

- D32 sha256 `4321b8ae726e26bc195a1943dcec383278a38b21a88fbc154b3ceffd8c854c00`

![E36 good-rate(축 85~100%)](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/e36-good-rate.png)

- E36 sha256 `b170d060c333fd23e8109f66ec961497a1c33cfa86b61a9c8d25bf1231ef4a1e`

#### 나머지 패널(앱 CPU, reject p99, admitted p99)

| 파일 | sha256 |
|---|---|
| [a8-app-cpu.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/a8-app-cpu.png) | `5f534cc0c3b32697244b08fa31725a5b78b3194dc3cd2fc1837e44fbfc76df97` |
| [a8-reject-p99.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/a8-reject-p99.png) | `568db47b535ae3ccbb0929773c3441639d7cffe66ceb307ffb97e332456994d5` |
| [a8-admitted-p99.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/a8-admitted-p99.png) | `741ad702a419554cb9ed0c29915b57c3b4f472ba4715e53fc240bb03ba3e16ac` |
| [b16-app-cpu.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/b16-app-cpu.png) | `9103ab702baeac8ae587968db859b82d1756f1e560df2d5aeddd8dd86f5cb977` |
| [b16-reject-p99.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/b16-reject-p99.png) | `6616eee3a7dacdee525b4f8cf62139ea55a89a6e886fbe2bf038b9718a46375d` |
| [b16-admitted-p99.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/b16-admitted-p99.png) | `27f173af0b76355c0c02583c3fb44ba9b13b8e7d758f8507bdf2976106150819` |
| [c24-app-cpu.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/c24-app-cpu.png) | `04fb553d42b224f4858809476de2c97c047dd082654d931144b2cf5160d65014` |
| [c24-reject-p99.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/c24-reject-p99.png) | `1b78c51fe91440fcfec3360ec0e01b466a06e0d7afd7612ab0d0b98bbeb505bf` |
| [c24-admitted-p99.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/c24-admitted-p99.png) | `8a58ebe48eaa1d86773f00cf2874e54c08cc3639ba6e0c7c26dd65e8c1bcbf10` |
| [d32-app-cpu.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/d32-app-cpu.png) | `27cdd10e039fb8756ce808bae5dc4a1a7337015ee084b1c7d40071f32d59e1b9` |
| [d32-reject-p99.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/d32-reject-p99.png) | `7572f0a87dcbcdb2e51a66ef15481289be7c06322aa180b0fef73f75bb341c4f` |
| [d32-admitted-p99.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/d32-admitted-p99.png) | `d27249c3c208c44c49ea1ffdf34113ccae7c62654503f3ac25d1879b0f43047b` |
| [e36-app-cpu.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/e36-app-cpu.png) | `d193166cf4cf875c1a003fba5fff7d0a7c20ada7a69ab1b972bc9718f7d006bd` |
| [e36-reject-p99.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/e36-reject-p99.png) | `e10080b987aa194c9c5af871c786f2c75ca1136f02f55130114decc8f08f4e94` |
| [e36-admitted-p99.png](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1230/e36-admitted-p99.png) | `5523802e6cfc5a211d5be9ef03578177726a42c719e5fcf6fb93070dffc9eef4` |

- JFR/flamegraph: N/A. 앱 CPU가 팔 구분 변수가 아니고 스레드 고갈 신호 0건이라 H5c 프로파일 갈래의 조건 미성립

### 한계

- 호스트: 단일 노트북. 조건 A는 aiops 31개 상시 실행. 조건 B는 aiops 0개이나 macOS GUI 앱이 host load1을 9~11로 올림. VM 안 load1(0.04~5.9)은 조건 B2부터만 기록
- 팔 간 run이 같은 시간대에 섞이도록 블록 무작위화했으나 재실행(`q6`, `q7`)이 조용한 구간에 몰려 팔 중앙값에 블록 효과 혼입, 팔 효과와 시간대 효과 분리 불가
- k6 CPU ≥ 95% 폐기 규칙으로 유효 run이 줄어 A8, B16은 재실행. generator 포화와 높은 503 구간의 연동 가능성(미검증, 503 응답이 빨라 iteration이 늘어나는 경로)
- 모델 입력 `W_a`로 쓴 k6 admitted 평균 지연은 서버 점유 시간의 상한. 필터 내부 `W`와 큰 차이(예: 41ms 대 1.2ms)
- 단일 인스턴스, open model, k6 도착은 Poisson이 아님
- 원자료는 저장소 밖(`experiment-artifacts.md`). 재현 명령: `GATE=redis RATES=2000 DURATION=60s SKUS=1 GENERATORS=1 K6_CPUS=1 MAX_VUS=3000 POLL=0 LOAD_SHEDDING_CRITICAL_LIMIT=<c> LOAD_SHEDDING_HIGH_LIMIT=<h> ... bash load-tests/run-hot-sku-coordinator.sh`, P4는 `LOAD_ARMS=enabled LOAD_UP_SERVICES=application LOAD_CRITICAL_LIMIT=<c> ... bash load-tests/run-priority-load-shedding.sh`

## 검증 상태

- `측정`: 조건 A 22 run, 조건 B1 10 run, 조건 B2 20 run(유효 15), P4 4 run(폐기 2 별도), GUI 5 run
- `가정`: 0건. 사전 등록 예측은 측정 전 고정, 결과에 따른 수정 0건(이탈 2건은 측정 전 기록)
- `추가 검증`: 같은 시간대 블록 반복, 한도 도달 상황의 P4, critical 점유 시간 감소
