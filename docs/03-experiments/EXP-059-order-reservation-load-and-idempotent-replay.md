# EXP-059: 주문 재고 coordinator 과부하·replay

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `50/250/1,000 per s`, VU `max 20/1,000/4,000/10,000`, S/P `P2/S3`

- 상태: 탐색 실험, 고부하 profile 6종, 응답 유실 replay, two-process recovery smoke 각 1회 실행
- 상태 범위: 운영 SLO·용량 보증 배제
- 날짜: 2026-11-22, 고부하 profile = k6 summary 파일 시각(로컬 21:26–21:59) 기준
- 날짜 근거(응답 유실 replay·two-process smoke): 원본 결과 파일 미보존, [decision-log](../00-governance/decision-log.md) D-127 날짜
- 관련 ADR: [ADR-0064](../02-decisions/adr/ADR-0064-order-inventory-just-in-time-lease-claims.md), [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md)
- 관련 실험: [EXP-053](EXP-053-inventory-location-failure-load.md), [EXP-056](EXP-056-order-inventory-recovery-capacity.md), [EXP-058](EXP-058-order-reservation-submit-capacity.md)

## 목적과 범위

- 목적: k6 scenario·runner 기반 실제 coordinator HTTP API 측정
- 측정 대상: offered load, 응답 지연, dropped iteration, DB 수렴
- 검증 대상: coordinator의 성공 응답 생성 후 client 미전달 상황에서 같은 body, `Idempotency-Key` 재전송의 단일 durable workflow 수렴
- 범위: `POST /api/internal/order-inventory/reservations` synthetic workload
  - 제외: Buyer browse/cart/checkout 전체, PayPal Sandbox 결제, 사용자 session, production SLO
  - [NFR-002](../01-requirements/requirements-index.md)의 10,000 Buyer sessions/60분, 2×/4× profile 미충족

## 환경과 방법

- 환경
  - 호스트: macOS arm64, 11 logical CPU/18 GiB
  - Docker VM: 8 CPU/약 12.6 GiB
  - 배치: Application = 호스트 JVM
  - 배치: PostgreSQL·inventory-location = Docker Compose 격리 새 project/volume
  - 이전 `Atlas-inventory` stack, DB volume: 재사용·수정 배제
- 고부하 profile k6 container: 4 CPU/6 GiB 제한
- Application, PostgreSQL, inventory-location container: 고정 CPU/memory quota 미설정
- 결과 해석: 같은 host/VM 자원 공유, 용량 한계·다른 머신 비교 불가
- Scenario: unique `RUN_ID`, seller-scoped stock, workflow당 3 SKU line, location 1개 또는 2개
- 2-location profile: workflow당 두 location API reservation call
- 확인 항목: Stock conservation, coordinator DB workflow terminal state (runner)
- 실행 도구: [`distributed-coordinator.js`](../../load-tests/distributed-coordinator.js), [`run-distributed-coordinator.sh`](../../load-tests/run-distributed-coordinator.sh)(k6 image 2.3.0 고정)
- 입력 환경 변수: `RATE`/`DURATION`/`LOCATIONS`/`MAX_VUS`/`TRANSPORT_RETRIES`
- 반복: 결과 표의 각 행 = 1회 실행(n = 1)
- 표 미기재 실행: Git 제외 로컬 디렉터리 보관, 선택 기준 미기록
- 50 order/s: 1회, iterations 251, dropped 0
- 250 order/s: 1회, iterations 7,296, dropped 204
- 10,000 VU 계열: 3회, iterations `19,105`/`18,656`/`18,784`, dropped `10,797`/`11,346`/`11,117`
- 지표 정의
  - 설정 arrival: k6 constant-arrival-rate 목표
  - `iterations.rate`: k6 summary 전체 실행·drain 구간 평균, 설정 arrival rate와 상이
  - Dropped: 가용 VU 부재로 k6 미시작 `dropped_iterations`
  - HTTP p95/p99: k6 `http_req_duration`(ms)
  - 최종 DB workflow: runner가 coordinator DB에서 센 workflow row 수·상태
  - 해석: 설정 arrival rate, `iterations`, `dropped_iterations` 동시 해석

## 결과 — 실제 service workload

| 설정 arrival / duration / location | VU 상한, k6 자원 | Iterations / k6 summary rate | Dropped | HTTP p95 / p99 | 최종 DB workflow |
|---|---|---:|---:|---:|---:|
| 50/s × 5초 / 2 | 20 VU | 251 / 44.89/s | 0 | 209.77 / 374.34 ms | 251 `RESERVED`, nonterminal 0 |
| 250/s × 30초 / 2 | 1,000 VU | 7,329 / 243.84/s | 172 | 1,026.77 / 1,535.06 ms | 7,329 `RESERVED`, nonterminal 0 |
| 1,000/s × 30초 / 1 | 4,000 VU | 15,195 / 381.52/s | 14,806 | 10,124.31 / 10,378.86 ms | 15,195 `RESERVED`, nonterminal 0 |
| 1,000/s × 30초 / 2 | 4,000 VU | 13,365 / 326.10/s | 16,637 | 11,974.19 / 12,243.99 ms | 13,365 `RESERVED`, nonterminal 0 |
| 1,000/s × 30초 / 1 | 10,000 VU, k6 4 CPU/6 GiB | 22,003 / 363.95/s | 7,899 | 26,803.69 / 27,122.84 ms | 14,681 `RESERVED`, nonterminal 0 |
| 1,000/s × 30초 / 2 | 10,000 VU, k6 4 CPU/6 GiB | 17,111 / 275.47/s | 12,257 | 33,446.55 / 33,700.99 ms | 13,464 `RESERVED`, nonterminal 0 |

- 표의 iterations, dropped, p95/p99: Git 제외 로컬 디렉터리 k6 summary와 대조
- 마지막 열 DB workflow 수: runner 출력에서 옮김, 원본 runner 로그 미보존으로 작성 중 재대조 불가

- 4,000-VU profile: 시작 요청 `http_req_failed=0`, target arrival 유지 실패로 dropped iteration 발생
- Persist된 workflow: 모두 terminal `RESERVED`
- 10,000-VU two-location profile: status counter `201=11,948`, `202=873`, `0=4,280`
- Workflow row 13,464개 대 응답 `201/202` 12,821개, 643개 차이
- 원인: request-key별 응답·DB commit 상관관계 미수집으로 차이별 특정 실패 원인 단정 불가
- 해석: status 0·row 차이 = 결과 불명확 transport window
- `http_req_waiting` p95/p99: 33,445.95/33,699.69 ms, `http_req_connecting` p95: 7.47 ms
- Tail 위치: 주로 응답 대기 구간
- DB pool·애플리케이션 자원 고갈 원인 확정 증거: 미확보
- 이 run의 성격: resource-isolation 진단 배제
- High-load runner: dropped iteration·iteration/DB row 불일치 시 실패 상태 반환
- 최종 row `RESERVED`: 목표 부하 처리 근거 배제

## 응답 유실 replay 통제 실험

- 입력: fresh isolated stack, 20 workflow/s × 5초(설정 100건), 2 locations, `TRANSPORT_RETRIES=1`
- 반복: 1회(n = 1)
- Proxy 동작: 각 고유 key 첫 POST의 실제 coordinator 전달, upstream response body 읽은 뒤 client 응답만 폐기
- k6 재전송 조건: 같은 request body·idempotency key
- 결과(proxy 집계)
  - upstream response 폐기 101건, same-key replay 101건
  - k6 실제 iteration 101건(설정 100건 + constant-arrival boundary 1건)
  - k6 결과: dropped 0건, 최종 HTTP `200` replay 101건
  - script-level retry 20건, 회복 20건
  - replay metric 101건, check 105 pass/0 fail
  - k6 summary status 0: 20건
- DB 수렴: iteration 101건, workflow 101건, 모두 `RESERVED`
- DB 수렴 세부: nonterminal 0, runner exit 0
- `200`: 완료된 동일 workflow의 replay 응답, k6 수락·`RESERVED` 계산
- 지표 구분: proxy replay 101건 ≠ k6 script-level retry counter 20건
- k6 HTTP client 내부 retry 관측: script counter만으로 전체 transport replay 수 집계 배제
- 비교 대상: proxy forwarded request 수·k6 custom counter
- fault probe 범위: 로컬 proxy·synthetic workflow만
- 검증 0건: PayPal capture UNKNOWN 복구, 사용자 client 전체 network stack

## Two-process recovery correctness smoke

- 환경: fresh Compose project, coordinator/location PostgreSQL
- 준비: recovery worker 비활성·location endpoint 거부 상태의 application instance
- 부하: K6 `5 workflow/s × 5초`, 25개 iteration/workflow 생성
- K6 runner: 성공, worker 재가동 전 workflow 25 nonterminal·0 `RESERVED`
- 두 JVM 실행: staging instance 종료 후 같은 coordinator DB 대상 독립 JVM 2개
- 두 번째 instance 시작 조건: 첫 instance 단독 동작 중 1/25 workflow `RESERVED` 확인
- recovery 설정: 두 process 모두 batch size 1, 1초 poll

| 관측 | 결과 |
|---|---:|
| Coordinator workflow | 25 total, 25 `RESERVED`, nonterminal 0 |
| Recovery claim metric | JVM A 15, JVM B 10 (두 metric 합계 25) |
| 두 번째 JVM 시작 후 drain | 10초 |
| Inventory location A | reservation 25, distinct order 25, `RESERVED` 25 |
| Inventory location B | reservation 25, distinct order 25, `RESERVED` 25 |

- 결과 성격: 같은 PostgreSQL 사용 두 application process의 `SKIP LOCKED` recovery·location idempotency 수렴
- 성격 세부: 중복 reservation 없는 correctness smoke
- 한계: 단일 host, 작은 표본, 고정 자원·처리량 비교 배제

## 판단과 미결 사항

- 판단: 1,000 workflow/s offered load는 모든 location/VU profile에서 dropped iteration 없이 지속 실패
- 고-VU: response tail 수십 초 확대
- 비교 배제: 기존 submit probe 최고 528.99 workflow/s, recovery probe 최고 775 workflow/s
- 비교 배제 근거: 각각 다른 synthetic workload ([EXP-056](EXP-056-order-inventory-recovery-capacity.md), [EXP-058](EXP-058-order-reservation-submit-capacity.md))
- [EXP-013](EXP-013-gate4-20-minute-calibration.md) = profile당 10분, [EXP-016](EXP-016-buyer-checkout-comparison.md) = 120초 profile
- NFR-002 잔여 과제: 전체 Buyer 60분, 2×/4× run
- NFR-002 잔여 과제: fixed node resource envelope, provider/network/PayPal path
- NFR-002 잔여 과제: 장시간 안정성
- tracked `buyer-checkout.js`: constant-arrival `checkout-only`·단일 iteration PayPal Sandbox smoke/verify 분리
- 실행 0건: full payment/capture 장시간 workload, 실제 Sandbox 대량 결제 profile
- 위 two-JVM smoke: correctness 검증만, 처리량, 운영 SLO, 고정 resource envelope 근거 배제

## 용량 가정

- 프로필: `P2` / `S3` 등록; 실제는 coordinator HTTP API, Docker VM 8 CPU/12.6 GiB, 앱 호스트 JVM, k6 4 CPU/6 GiB, 앱 / DB 고정 quota 미설정
- 실제 노드: `P2`의 app 4 CPU/2GiB / PG 2 CPU/2GiB와 불일치; 관측 부하는 50–1,000/s로 2,000/s offered `S3`와 별개
- 실측: 1,000/s×30초에서 iterations 15,195 / dropped 14,806(4,000 VU), 10,000 VU에서 22,003 / 7,899; p95 10.1–33.4초
- 산정: offered 30,000 ≈ iterations 15,195 + dropped 14,806(합 30,001), 수용률 약 50.6%; 1,000 workflow/s 지속 실패
- 신뢰도: 측정(profile당 n=1); 누락 가정: 자원 격리 / pool 고갈 원인, 201/202 응답 12,821건 대 workflow row 13,464건의 643 차이
- 상세: [capacity-claim-register#exp-059](../02-decisions/capacity-claim-register.md#5-문서별-등록)

## 검증 상태

- `측정`: 고부하 profile 6종, 1,000/s×30초에서 iterations 15,195, dropped 14,806, 10,000 VU에서 22,003, 7,899
- `계산`: offered 30,000 ≈ 15,195 + 14,806, 수용률 약 50.6%
- `설계상 제외`: PayPal capture UNKNOWN 복구, 사용자 client 전체 network stack(검증 0건)
- `설계상 제외`: full payment/capture 장시간 workload, 실제 Sandbox 대량 결제 profile(실행 0건)
- `가정`: 운영 SLO / 용량 보증은 이 profile 범위 밖
