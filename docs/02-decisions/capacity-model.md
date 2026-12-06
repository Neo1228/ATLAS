# ATLAS 용량 산정 모델

- **목적**: 부하/자원/비용 사슬을 명시적 가정 위에서 계산하는 방법 정의
- **원칙**: 모든 수치에 가정과 공식 병기, 측정값과 추정값 구분

## 1. 기호와 단위

| 기호 | 의미 | 단위 |
| --- | --- | --- |
| `DAU` | 일 활성 사용자 | 명 |
| `S` | 사용자 1명당 하루 세션 수 | 세션/명, 일 |
| `R` | 세션 1회당 API 요청 수 | 요청/세션 |
| `P` | 피크 집중 계수 = 피크 1시간 요청량 / 하루 평균 1시간 요청량 | 배 |
| `L` | 평균 요청 지연 | 초 |
| `C` | 동시 처리 중인 요청 수 (in-flight) | 개 |
| `c` | 인스턴스당 vCPU | 개 |
| `U` | 목표 CPU 사용률 | 비율 |
| `TPC` | 코어당 처리량 (throughput per core) | req/s, core |

## 2. 부하 산정

```text
일 요청량        Q_day  = DAU × S × R
평균 RPS         λ_avg  = Q_day / 86,400
피크 RPS         λ_peak = λ_avg × P
```

- `P` = 최대 혼잡 1시간 / 평균 1시간의 배수
- 업무 시간 집중 서비스: 보통 3–5
- 이벤트 오픈 같은 초 단위 집중: 3–5보다 큼
- **이 계수: 측정으로 확정, 여기서는 가정으로 명시**

## 3. 동시성 (Little's Law)

```text
C = λ × L
```

- Little's Law: 시스템 진입 요청 수 = 처리율 × 평균 체류 시간
- EXP-033 측정값 대입:

| 기준 | 계산 | 결과 |
| --- | --- | --- |
| 130.25 RPS × p50 16 ms | 130.25 × 0.016 | 2.08 in-flight |
| 130.25 RPS × p95 37 ms | 130.25 × 0.037 | 4.82 in-flight |
| 130.25 RPS × p99 117.78 ms | 130.25 × 0.11778 | 15.34 in-flight |
| 130.25 RPS × 평균 21.6 ms | 130.25 × 0.0216 | 2.81 in-flight |

- **해석**: 평균 동시성 2.81, 당시 6 VU 예산 내 수용
- 드롭: 26/5,338(0.49%) 발생
- 지속 가능 상한: 평균이 아닌 **꼬리 지연**이 결정
- p99 기준 15.34 in-flight: 6 VU로 감당 불가
- 결론: 동시성 단독 판단 배제
- 필요한 동시성: 평균이 아닌 **SLO 백분위** 기준

```text
C_required = λ_peak × L_p99      (보수적)
C_typical  = λ_peak × L_p50      (하한, 여유 계산용)
```

## 4. 노드/코어 산정

- 코어당 처리량 `TPC`: 실측으로만 확보
- 방법: (사용률, 처리량) 쌍 선형 회귀로 목표 사용률의 TPC 산출
- 참조: Uber capacity recommendation engine과 동일 형태

```text
Cores_total     = λ_peak / (TPC × U)
Instances       = ceil(Cores_total / c)
```

- `U` 1.0 대신 0.5–0.7: **버스트 여유**
- Google SRE Workbook: 이벤트 전달 시스템의 피크 시간 CPU 50% 목표
- 단, 보편 법칙이 아닌 해당 시스템의 선택
- ATLAS: 측정 후 결정할 값

## 5. JDBC 연결 예산

```text
DB_connections_peak = Σ(instance_pool_max) + exporter + 운영 접속
DB_connections_peak ≤ max_connections × safety_factor
```

- Hikari 기본 `maximumPoolSize` 10(`EXP-032` 기록)
- app replica `N`개: 최대 `10N`
- PostgreSQL `max_connections` 60
- exporter/psql/마이그레이션 몫 제외 안전 상한: `(60 - 8) / 10 ≈ 5` replica
- **pool 확대: 처리량 증가 효과 부재**, DB 병목 시 대기 이동
- pool 과소: CPU 여유에도 요청 큐 대기
- 판단 지표: `hikaricp_connections_pending`, `hikaricp_connections_acquire_seconds`, `hikaricp_connections_timeout_total`

## 6. 트랜잭션(TPS) 별도 산정

- 읽기: DB 연결 단기 대여
- 쓰기: 락/WAL/fsync 유발

```text
TPS_avg  = DAU × orders_per_user_per_day / 86,400
TPS_peak = TPS_avg × P
```

- EXP-033 체크아웃: 세션 1회 = 주문 1건 → 44.48 sessions/s = 44.48 주문/s
- 비교: 커밋 지표(commit/s)로 애플리케이션 요청/DB 트랜잭션 비율 확인

## 7. 저장소와 캐시

- 읽기 경로 DB 판단 지표: **버퍼 히트율**

```text
hit_ratio = blks_hit / (blks_hit + blks_read)
```

- 히트율 높음 + CPU 낮음: 캐시 효과 부재
- 히트율 낮음 + `blks_read` 지속: 인덱스, workload shape, `shared_buffers` 우선
- Redis 선도입: 진단 생략

## 8. 시나리오 계산 (가정 명시)

- 가정: `S=2`, `R=40`, `P=5`, `L_p95=37 ms`
- 아래 값: **가정 기반 추정**, 측정 아님

| DAU | 평균 RPS | 피크 RPS | in-flight (p95 기준) | 130 RPS/노드 대비 replica |
| ---: | ---: | ---: | ---: | ---: |
| 10,000 | 9.26 | 46.30 | 1.7 | 0.36 |
| 100,000 | 92.59 | 462.96 | 17.1 | 3.55 |
| 1,000,000 | 925.93 | 4,629.63 | 171.3 | 35.54 |
| 10,000,000 | 9,259.26 | 46,296.30 | 1,713.0 | 355.44 |

- 함의: 130 RPS/노드, 10만 DAU 근처에서 부족, 100만 DAU에서 36대 요구
- 해당 규모: `10 × 36 = 360` 연결, 단일 PostgreSQL `max_connections=60`으로 불가
- 결론: **DAU 한 자릿수 증가 시 아키텍처 전환 필수**

## 9. 업계 사례와의 대응

| 사례 | 이 모델과의 관계 |
| --- | --- |
| Uber, [capacity recommendation engine](https://www.uber.com/blog/capacity-recommendation-engine/) | 사용률–TPC 선형 회귀, 목표 사용률 0.7 예시, `Cores_total = RPS_target / TPC_target` 형태 |
| Uber, [database overload](https://www.uber.com/blog/from-static-rate-limiting-to-intelligent-load-management/) | QPS 제한 한계 인정. **동시성(in-flight)** 주 신호, Little's Law 인용 |
| Google SRE Workbook, [capacity planning](https://sre.google/workbook/data-processing/) | 피크 시간 CPU 50% 목표의 구체적 여유 정책 |
| Facebook, [throughput autoscaling](https://engineering.fb.com/2020/09/14/networking-traffic/throughput-autoscaling/) | 처리량 기반 오토스케일과 작은 단계, watchdog로 급격한 변동 억제 |
| Shopify, [BFCM readiness](https://shopify.engineering/bfcm-readiness-2025) | 피크 이벤트 전 load test, game day 반복과 병목 사전 제거 |

- 공통점: 측정, 병목 특정, 병목만 제거
- 인프라 선증설: 어느 사례에도 부재

## 10. 이 모델의 한계

- `P`, `S`, `R`: 서비스별 상이, ATLAS 실제 트래픽 로그 부재로 **가정**
- `TPC`: 하드웨어/JVM/워크로드 의존, EXP-035에서 단일·분산 노드 TPC 각각 측정
- Little's Law: 안정 상태에서만 성립, 급변 순간 in-flight 계산 초과 구간 발생
- 비용(replica 시간당 비용) 미포함, 실제 의사결정에는 비용 대비 효과 판단

## 11. 용량 주장 기록 형식

모든 RPS/TPS/서버 스펙 주장은 다음 여섯 항목을 같은 절에 둔다.

| 항목 | 내용 |
| --- | --- |
| 시나리오 | `S1` 일상, `S2` 캠페인, `S3` flash, `S4` 원장, `S0` 기능 |
| 프로필 | `P0`–`P5`, [sizing-envelope](sizing-envelope.md) 8.2 |
| 수치 | RPS, TPS, p50/p95/p99, 완료/거절/드롭 |
| 공식 | `C=λ×L`, `Cores=λ÷(TPC×U)`, VU / 연결 / outbox 식 |
| 스펙 | vCPU, 메모리, DB `max_connections`, Hikari, k6 |
| 신뢰도 | 측정, 추정, 목표, 참조 |

- 측정값은 clean 조건과 반복 수를 함께 기록
- 추정값은 입력 가정과 결과를 분리
- 목표값은 운영 검증 0건을 명시
- 문서별 적용 결과는 [capacity-claim-register.md](capacity-claim-register.md)

## 12. worker와 batch 산정

```text
claim_s_per_poll ≈ claim_size × HTTP_avg
poll_s          ≈ poll_interval + claim_s_per_poll
outbox_drain_s  ≈ (ceil(pending ÷ claim_size) - 1) × poll_s + claim_s_per_poll
delivery_p95    ≈ queue_wait_p95 + HTTP_p95
batch_requests  = ceil(workflow_count ÷ batch_size)
batch_rate      = batch_requests ÷ poll_interval
```

- `outbox_drain_s`는 worker가 claim을 순차 HTTP로 처리하고 poll 사이에 `fixedDelay`를 기다린다는 전제의 계산식(`fixedDelay`는 완료 후 대기이므로 합). retry budget `defer`와 재시도 지연은 제외한 하한
- 단순식 `pending ÷ (claim_size ÷ poll_interval)`은 HTTP 처리 시간과 `fixedDelay`를 무시하므로 poll 수 산정에만 사용
- EXP-152/153 claim 20: 1,000 ÷ (20 ÷ 1) = 50 poll ≈ 50초, EXP-153 p95 50.58초(역사값)
- EXP-154 claim 200은 1,000 ÷ (200 ÷ 1) = 5 poll
- clean delivery p95 1.235초는 claim 200·poll 1초에서 관측된 **정상 상태 전달 지연**(queue wait + HTTP)이며 1,000건 전체 drain 시간이 아님
- fault p95 7.717초도 `defer` 1초가 섞인 전달 지연
- 1,000건 drain은 위 `outbox_drain_s`로 계산하며 HTTP 평균 지연 실측 전에는 `계산` 불가
- 감소 원인은 claim size 20→200(`가정`, full jitter와 분리한 A/B 부재)
- batch 1,000, batch size 100, 5초 → 2 req/s. EXP-153 134요청(단일 4 CPU) / 142요청(2대 각 2 CPU) / 148요청(2대 각 4 CPU), 142요청/15 rounds
- worker 처리량이 pending보다 작으면 retry backoff가 합쳐져 p99 급증. `attempts`와 `last_error` 동시 확인

## 13. 시나리오 혼합 금지

- `S1` 일상 DAU에서 나온 463 RPS와 `S2` 캠페인 50 TPS를 같은 표에서 "T2"로 묶음 금지
- `S3` flash sale의 2,000/s는 대부분 gate 409 우세. 2,000/s 주문 쓰기 TPS 미해당
- `S4` 원장의 392k seller/9.7M row는 RPS 미해당, DB 시간·lock 조건
- 새 문서는 `capacity-claim-register.md`의 행 선행, 본문 작성

## 14. 외부 기준과 ATLAS 정책

| 영역 | 외부 기준 | ATLAS 정책 |
| --- | --- | --- |
| 사용률 | 피크 50% 계획, tail 여유 | 계획 50%, 경고 70%, hard 80% |
| 재시도 | full jitter, retry budget, idempotent only | 예약 outbox: full jitter, per-poll `max(1, ceil(claimed × 0.1))`(claim 1~9는 100%), 초과 `defer`. PayPal 큐: half jitter, budget 0 |
| 과부하 | 초기 load shedding, 우선순위 | health/checkout/polling/batch 순, 초과 시 503 + `Retry-After` |
| 장애 용량 | 앱 N+2, 정적 예비 용량 | T2/T3에 N+2·PG failover reserve 명시 |
| tail | hedged request, tail-tolerant | idempotent read만 검토, write hedging 금지 |
| webhook | 2xx deadline, signature, retry | p95 ≤60초, HMAC / timestamp / replay window. 예약 outbox claim 200 p95 1.235초(clean)/7.717초(fault), claim 20 50.58초는 역사값 |

```text
Wq / Ws ≈ ρ / (1 - ρ)
sleep = random(0, min(cap, base × 2^(attempt-1)))   # attempts 1~7, attempt 8 DEAD
retry_budget_poll = max(1, ceil(claimed × 0.1))      # 최소 1, claim 1~9는 100%
retry_budget_ratio = retries ÷ total_requests        # 시간창 비율, 코드는 poll 단위만 강제
```

- 서술 `retry_budget ≤ 0.1`은 시간창 평균 비율이며 코드 강제값이 아님. 구현은 poll마다 `max(1, ceil(claimed × 0.1))`이라 claim 1~9에서 유효 비율 100%, claim 10에서 `ceil(1)=1`로 10%, claim 200에서 20(10%)

- P2 app 302%/400%=75.5%는 대기 배수 약 3.08. 50% 목표면 app CPU 6, 70% 경고면 5
- 외부 기준과 8개 격차의 상세는 [external-capacity-review.md](external-capacity-review.md)
- REF-127~REF-135는 [reference-register](../00-governance/reference-register.md)에 등록

## 검증 상태

- `계산`: 부하, 동시성, 노드/코어, 연결 예산, TPS, 저장소 공식
- `가정`: 시나리오 입력(DAU, 세션, 요청 수, 피크 계수)과 민감도
- `측정`: clean 조건과 반복 수를 함께 기록한 값. EXP-153 claim 20 delivery p95 50.58초(역사값), EXP-154 claim 200 clean p95 1.235초·fault p95 7.717초, batch requests 134/142/148
- `설계상 제외`: 목표값의 운영 검증(이 모델은 계산 범위, 운영 부하 확인은 별도)
