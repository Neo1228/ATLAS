# EXP-041: 결제 임계 경로의 외부 환율 의존 비용

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `P2/S2`

**추적 이슈:** [#420](https://github.com/Neo1228/ATLAS/issues/420)

**상태:** 실측 완료, 로컬, PostgreSQL 18.6 컨테이너 + MockWebServer stub

## 왜 이 실험을 했는가

"핫 로우 경쟁이 병목일 것"이라는 가설 선행. `inventory_pool` 단일 행 동시 요청 집중으로 PostgreSQL row lock 직렬화 예상

**측정 결과 가설 기각.** 단일 행 `UPDATE`는 8 client에서 63,537 tps까지 상승(로컬 overlay fs, `synchronous_commit=on`)
32 client에서는 194,219 tps. 핫 로우는 이 시스템의 병목 아님 — 이 부정적 결과를 먼저 기록

그래서 한 층 위의 **요청 경로 외부 의존** 확인. 결제는 AUTHORIZATION 시작 시 외부 환율 API(BOK ECOS) 동기 호출, 캐시 부재

## 가설

> 결제 응답시간은 내부 DB 처리보다 **외부 환율 API 지연**이 지배. 캐시 부재로 결제 N건은 외부 호출 N회 생성

## 방법

- `FxRateCallCostIntegrationTest`: 결제 3건 실행과 테스트 stub 요청 수, 같은 금액 5회 변환 계수
- `FxRateLatencyProbeTest`: 실제 코드 경로(`FxConversionService.convertKrwToUsdCents`) 10회 호출, wall-clock 표본 기록
- stub 지연은 `FX_STUB_LATENCY_MS` 환경변수로 주입 — 테스트 JVM의 `-D` 미상속으로 환경변수 사용
- 매 측정은 `--rerun-tasks`로 새 JVM 실행(캐시 결과 미재사용)
- stub 지연 주입의 실제 관측 여부 선확인: 주입 0/80/450ms → 관측 1/85/457ms

## 결과 1: 구조 — 결제 1건 = 외부 호출 1회

| 시나리오 | 외부 환율 호출 |
|---|---:|
| 결제 3건 | ≥ 3 |
| 같은 금액 5회 변환 | **5** |

캐시 부재로 동일 금액·동일 시점에도 매번 네트워크 전송

## 결과 2: 지연 — 외부 지연의 1:1 결제 가산

캐시 도입 **전**, 실제 코드 경로 10회 표본의 p50:

| 주입한 외부 지연 | p50 | 기준선 대비 |
|---|---:|---:|
| 0 ms | 2.11 ms | — |
| 80 ms | **91.90 ms** | +89.79 ms |
| 450 ms | **461.43 ms** | +459.32 ms |

내부 DB 처리 2ms 수준에 외부 지연 그대로 가산. 이 경로는 외부 의존 지배

## 결과 3: 캐시 도입 후 (같은 조건, 같은 명령)

| 주입한 외부 지연 | 캐시 전 p50 | 캐시 후 p50 | 캐시 후 max |
|---|---:|---:|---:|
| 0 ms | 2.11 ms | **0.00 ms** | 39.39 ms |
| 80 ms | 91.90 ms | **0.00 ms** | 121.46 ms |
| 450 ms | 461.43 ms | **0.00 ms** | 498.89 ms |

10회 중 9회는 캐시 적중으로 즉시 반환하고 max는 첫 호출의 실제 외부 지연. 즉 **결제 1건당이 아니라 TTL(60초)당 1회**로 외부 호출 감소

## 해석

- 외부 의존 제거 불가 — 환율은 외부 사실. 축소 가능한 것은 **호출 빈도**
- BOK ECOS 731Y001은 **일 단위 고시** — 60초 TTL이 고시 주기보다 훨씬 짧아 캐시의 오래된 환율 사용 위험 작은 편
- 금전 정합성은 캐시 비의존
  - 결제 금액은 `PaymentAttempt`에 불변 스냅샷 고정, 이후 비교는 저장 값과만
  - 캐시는 "어떤 고시값을 스냅샷으로 고를지"에만 영향

## 용량 가정

- 프로필: `P2` / `S2` 등록; 실제 조건은 로컬 단일 호스트, PostgreSQL 18.6 컨테이너 + MockWebServer stub, 실제 코드 경로 10회 표본, 주입 지연 0/80/450 ms
- 실측: p50 2.11 → 91.90 → 461.43 ms, 캐시 후 p50 0.00 ms / max 39.39/121.46/498.89 ms, 10회 중 9회 적중
- 산정: `결제 p50 = 내부 2.11 ms + 외부 주입 지연`(80 ms → 91.90 ms, 450 ms → 461.43 ms); `S2` 50 TPS 캐시 전 외부 호출 50/s, TTL 60초 후 `replica ÷ TTL = 1 ÷ 60 ≈ 0.017/s` → 약 3,000배 감소
- 신뢰도: 측정(지연 민감도, 표본 10회); 누락 가정: 실제 BOK ECOS 지연 / quota / 429, replica 간 TTL 불일치, 지속 결제율
- 상세: [capacity-claim-register](../02-decisions/capacity-claim-register.md#5-문서별-등록)

## 한계

- 로컬 단일 호스트 측정. 실제 BOK ECOS 지연은 네트워크·해외 구간에 따라 상이 — 이 실험은 **주입 지연 민감도** 제시이며 운영 p50 주장 아님
- 외부 API rate limit, 429 동작 `운영 게이트` — 호출 빈도의 1/TTL 감소로 위험도 감소하나 실제 quota는 별도 확인 대상
- 캐시는 프로세스 로컬 — replica 간 값이 최대 TTL만큼 상이 가능성
  - 금전 정합성은 스냅샷 불변성으로 유지
  - 이 불일치의 운영 문제 여부는 별도 관측 대상
- 60초 TTL, 10분 max-stale은 **측정이 아니라 판단** — 고시 주기(일 단위)와 결제 실패 허용 시간 근거, 운영 분포 확인 후 조정 대상

## 검증 상태

- 지연 가산: `측정`(주입 0/80/450 ms, 10회, p50 2.11→91.90→461.43 ms)
- 캐시 효과: `측정`(p50 0.00 ms, 10회 중 9회 적중)
- replica 간 배수: `측정`(추가 실측 완료)
- 실제 BOK ECOS 지연, quota, 429: `운영 게이트`(외부 의존, 별도 확인)
- 60초 TTL, 10분 max-stale: `가정`(고시 주기, 결제 실패 허용 시간 근거)
- 다중 인스턴스 공유 캐시: `설계상 제외`(단일 프로세스 비용만)

## 결정에 미친 영향

- 1차로 TTL 캐시 + 단일 비행 도입. 단일 비행은 측정으로 필요성 확인 — 캐시만 있으면 만료 직후 동시 요청 N회 외부 전송
- 2차(stale-while-error)도 함께 도입. 외부 장애 시 결제 전면 중단보다 몇 분 된 고시값 사용이 낫다는 판단, `max-stale` 초과 시 결제 차단
- 다중 인스턴스 공유 캐시(Redis)는 **보류**
  - 지금은 replica 수와 외부 호출량 선측정 우선
  - 이 실험은 단일 프로세스 비용만 다룸

## 추가: 외부 호출 관측의 기존 존재 (측정 후 발견)

공유 캐시 도입 판단에 replica 별 외부 호출률 필요. 처음에는 도메인 카운터 또는 로그 파이프라인 방안 검토, **실측 결과 둘 다 불필요**

### 확인 방법

환율 API 1회 호출 후 `MeterRegistry` 덤프

```text
http.client.requests{client.name=localhost, error=none, exception=none,
  method=GET, outcome=SUCCESS, status=200,
  uri=/api/StatisticSearch/{key}/json/kr/1/10/731Y001/D/{from}/{to}/0000001/}
```

### 이유

- `micrometer-observation`이 이미 runtime classpath에 존재(Spring Boot 의존성)
- `BokEcosExchangeRateProvider` 주입 `RestClient.Builder`는 Spring Boot 제공
- Boot는 micrometer-observation 존재 시 `RestClient`에 자동 계측 부착

따라서 외부 호출 수, 지연, 상태가 이미 `http.client.requests`로 노출. 새 카운터·로그 수집기 불필요

### 이번에 바꾼 것

`application-observability.yml` 한 항목. 호출 **수**는 기본 카운터로 노출, **지연 분포**는 histogram 필요 — PromQL 계산

```yaml
management.metrics.distribution.percentiles-histogram:
  http.client.requests: true
```

### replica 별 호출률 확인 방법

```promql
sum by (instance) (rate(http_client_requests_seconds_count{uri=~".*StatisticSearch.*"}[5m]))
```

이 값을 BOK ECOS quota와 비교해 공유 캐시 도입 임계 결정

### 교훈

"가장 작은 변경" 탐색 시 새 계측 설계 전에 **기존 계측 우선 확인** 필요. 이 실험에서 순서 미준수로 세 번의 구현 시도 낭비

## 추가: replica 간 배수 실측 (완료)

replica 수에 따른 외부 호출 배수 **실측**. 이전 시도는 환경 제약으로 중단, 원인 해결로 완료

### 이전 시도가 막힌 이유와 해결

`PayPalProperties.validateBaseUrl`은 PayPal base URL 호스트를 `localhost`/`127.0.0.1`/`::1`/sandbox로만 허용. 컨테이너 런타임(Colima VM)은 `--network host`에서도 네트워크 네임스페이스 분리 — 컨테이너의 `127.0.0.1`이 호스트 stub 미지시

**해결: 컨테이너 미사용, 호스트 직접 실행.** JDK 21로 `bootJar` 결과물 실행
PayPal stub, ECOS stub, Mailpit, k6를 모두 호스트에서 구동. 모든 프로세스가 같은 네임스페이스에서 `127.0.0.1` 공유

```text
JDK 21 (host) + atlas-application.jar  :18090 (replica1), :18092 (replica2)
PostgreSQL 18.6 (docker, port 15432)    : 공유 DB
paypal-stub.py (host)                   :18100
ECOS stub (host)                        :18099
Mailpit (docker)                        :11025/18025
k6 (host, brew install k6)              : 부하 생성
```

### 측정 결과

실제 HTTP 경로로 signup / seller onboarding / product/SKU / cart / checkout / payment 실행
각 인스턴스의 `http.client.requests{uri="...StatisticSearch..."}` 판독. 모든 실행에서 `checkoutSessionErrors=0`, `paypalSandboxOrderSubmissions=1`

#### 측정 1: 단일 인스턴스, 캐시 재사용

| 구간 | 결제 건수 | FX 호출 증가 |
|---|---:|---:|
| 최초 결제 | 1 | **1** |
| TTL(60초) 내 연속 3건 | 3 | **0** |
| TTL 만료 후 1건 | 1 | **1** |

캐시와 TTL 만료의 설계대로 동작. 60초 안 3건은 외부 호출 0

#### 측정 2: replica 2대, 같은 TTL window

두 인스턴스 캐시 모두 만료 후 각 인스턴스로 결제 1건씩 전송

| 인스턴스 | FX 증가 |
|---|---:|
| replica1 (:18090) | **+1** |
| replica2 (:18092) | **+1** |
| 합계 (결제 2건) | **2** |

**로컬 캐시는 replica 수에 비례**한다는 계산 모델을 관측으로 확인. replica1이 방금 채운 캐시를 replica2는 조회 불가

### 해석과 판단

- 단일 replica에서는 캐시가 외부 호출을 TTL 당 1회로 축소(측정 1)
- replica 증가 시 각자 TTL 당 1회씩 호출(측정 2) — 계산대로
- **절대값은 여전히 작음** — 이 측정은 결제율이 낮은 조건, 호출률은 `replica 수 / TTL` 수준
  - 외부 quota 위협 수준 여부는 **운영 결제율과 quota를 함께 봐야** 판단 가능성
- 따라서 공유 캐시 도입은 **여전히 보류** — 사유는 측정 부재가 아니라 측정된 배수 대비 운영 quota 판단의 잔여

### replica 측정의 한계

- 호스트 단일 머신 측정. replica 간 네트워크 지연, DB 경쟁 미포함
- 결제율이 낮은 조건(vus=1) — 높은 결제율의 배수 유지 여부는 별도 측정 대상
- 운영 PayPal/ECOS 대신 stub 사용 — 지연은 `PAYPAL_STUB_LATENCY_MS`, ECOS stub으로 조절 가능하나 이번 측정은 기본값(ECOS 80ms)
