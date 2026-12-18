# EXP-233: 실제 PayPal Sandbox 부하와 장애 검증

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU 3(순차 worker), S/P `S0/P0`
- 상태: 측정 완료, 실제 PayPal Sandbox, 단일 호스트, 시나리오별 run 1~3회, 검증 항목 전부 통과(중단 run 1건과 하네스 결함 run 3건은 한계 절에 기록)
- 날짜: 2026-12-18
- 관련: [#1362](https://github.com/Neo1228/ATLAS/issues/1362), [#1364](https://github.com/Neo1228/ATLAS/issues/1364), [EXP-231](EXP-231-process-manager-cutover-load.md), [EXP-066](EXP-066-db-outage-convergence.md), [EXP-070](EXP-070-real-stack-fault-injection.md), [ADR-0218](../02-decisions/adr/ADR-0218-process-manager-cutover-gate-result.md), [ADR-0217](../02-decisions/adr/ADR-0217-eda-cutover-and-rollback-procedure.md), [runbook](../02-decisions/eda-cutover-runbook.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능 검증과 소규모 부하) |
| rate | 미해당 (Sandbox rate limit 보호를 위해 worker 3개가 주문을 순차 처리) |
| VU/thread | 3 worker, worker당 구매자 계정 1개 |
| duration | 부하 40건 193.5초, 환불 13건 11.5초, 장애 시나리오 run당 약 2~3분 |
| dataset | 주문 40건과 환불 13건(부하), 주문 6건과 환불 4건(장애), SKU 1개, 단가 1,000원, 수량 1 |
| 공식 | 공식 미적용 (용량 산출 0건) |
| 판정 | 검증 항목 전부 통과 여부(중복 0, 수렴, 정체 행 0) |
| 한계 | 단일 호스트, 시나리오별 1~3회, 구매자 승인은 headless Chromium, 호스트 load1 오염 run 존재 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- [EXP-231](EXP-231-process-manager-cutover-load.md)의 한계: provider 호출 0건이라 process manager가 바꾼 결과 반영 경로(order, checkout, refund)는 부하 경로 밖
- 질문 1: 실제 PayPal Sandbox 호출(주문 생성, 구매자 승인, capture, 환불)을 포함한 경로에서 capture와 환불 중복 0, process 행 수렴이 성립하는가
- 질문 2: 그 경로 중 앱 PostgreSQL 컨테이너를 15초 pause 하거나 앱 JVM을 kill -9 해도 중복 없이 수렴하는가
- 질문 3: 이전 release(`b2525611`) jar를 새 DB와 cutover 뒤 DB에 각각 띄우면 같은 경로가 동작하는가

## 가설

- H1: 주문 40건과 환불 13건에서 Sandbox 기준 capture 중복 0, 환불 중복 0, DB 중복 0, 종료 뒤 `PENDING` 행 0, `FAILED` 행 0
- H2: capture 호출과 환불 호출이 진행 중인 시점(DB의 provider 호출 claim 저장 직후)에 DB pause 또는 kill -9를 걸어도 같은 불변식 유지
- H3: 이전 release jar가 새 DB와 cutover 뒤 DB 모두에서 기동하고 주문과 환불이 수렴
- 반증 조건: 검증 항목 1건 이상 실패 시 해당 가설 기각

## 조건

- 구성: ATLAS 호스트 프로세스 1개(JDK 25, `ATLAS_AUTH_THROTTLE_ORIGIN_LIMIT=100000` 외 기본 설정), 앱 PostgreSQL 18.6과 Mailpit은 Docker, 모놀리스 재고(location runtime 0개)
- PayPal: 실제 Sandbox(`api-m.sandbox.paypal.com`)로 직접 연결, stub, MockWebServer, fake provider 0건
- 구매자 승인: headless Chromium이 Sandbox 구매자 계정으로 실제 승인 화면 조작
- FX: `SYNTHETIC_FIXTURE` 1,400 KRW/USD 스냅샷(BOK ECOS 키 부재, [EXP-177](EXP-177-split-location-remote-e2e.md)과 같은 방식)
- 현재 jar: `39ef6f57` 기준 `bootJar`, sha256 `f356c767e73ed3889b669cca15a31a6baf59f4cf05b269c5a5346b1a99ae9ad1`(모든 현재 jar run 동일)
- 이전 release jar: `b2525611` 기준 `bootJar -x test`, sha256 `9ed80e7cdcf743e82aebc3d2bc9e1b7094b1de8e7e719b8a2dbfb143c81c293f`(EXP-231의 BEFORE jar와 같은 값, 재빌드 결과 일치)
- 호스트: macOS arm64, Colima VM 4 CPU/6 GiB, 호스트 전체 잠금 `measure-lock.sh` 보유
- 장애 트리거: 시각이 아니라 DB의 provider 호출 claim(`payment_attempt.provider_call_claim_until`, `payment_refund_operation.provider_call_claim_until`)이 현재 시각보다 뒤인 행이 생긴 순간([ADR-0120](../02-decisions/adr/ADR-0120-provider-phase-claims-across-instances.md)의 provider 호출 claim 저장 직후)
- 장애 시나리오 순서: 구매자 3명 승인 완료, return(capture) 3건 동시 전송, claim 확인 즉시 장애(첫 wave), 장애 없는 같은 크기 wave(대조), 환불 4건 동시 요청, claim 확인 즉시 장애
- 하네스: [`load-tests/paypal-real-load/`](../../load-tests/paypal-real-load/)(`compose.yaml`, `run-local.sh`, `load-flow.mjs`, `grafana/`), 계정과 승인과 PayPal 직접 조회는 [`paypal-real-fault/sandbox-session.mjs`](../../load-tests/paypal-real-fault/sandbox-session.mjs) 재사용
- 환경 가정: 앱 `application.yml` 기본값에서 환불 command outbox, 환불 결과 event(Kafka)는 꺼짐

## 부하 결과

`PHASES=load N_ORDERS=40 CONCURRENCY=3 REFUND_EVERY=3`, 측정 시작 load1 3.52, run 중 load1 4.06~4.48(clean window)

### 주문 40건

| 구간 | n | p50(ms) | p95(ms) | 최대(ms) |
|---|---|---|---|---|
| 로그인, 장바구니, checkout 생성(FX fixture SQL 포함) | 40 | 199 | 360 | 514 |
| 결제 제출(실제 PayPal 주문 생성 포함) | 40 | 1,136 | 1,914 | 2,258 |
| 구매자 승인(headless Chromium, 앱 밖) | 40 | 7,976 | 10,104 | 10,941 |
| 승인 return(실제 PayPal capture 포함) | 40 | 4,281 | 4,971 | 11,483 |
| capture 응답 뒤 PAID와 process `DONE`까지 | 40 | 59 | 80 | 93 |
| end-to-end(checkout 생성부터 수렴, 승인 포함) | 40 | 13,736 | 16,281 | 21,741 |
| end-to-end(승인 제외) | 40 | 5,727 | 7,334 | 12,849 |

- 40건 전부 HTTP 200, 승인 재시도 0건, 오류 0건
- 처리량: 40건 193.5초(분당 12.4건), 승인 브라우저 시간이 지배하는 값이라 용량 수치로 사용 불가
- 승인 return 구간에 실제 PayPal capture 호출이 들어 있어 앱 자체 시간과 PayPal 시간의 분리 불가(이 설계의 한계)
- 최댓값 11,483 ms는 한 건의 capture(나머지 39건은 5,263 ms 이하), 원인 진단 0건

### 환불 13건(3번째 주문마다)

| 구간 | n | p50(ms) | p95(ms) | 최대(ms) |
|---|---|---|---|---|
| 환불 요청 API(실제 PayPal 환불 포함) | 13 | 2,313 | 3,111 | 3,111 |
| 요청부터 `COMPLETED`와 refund process `DONE`까지 | 13 | 2,366 | 3,164 | 3,164 |

- 13건 전부 HTTP 200, 최종 상태 `COMPLETED/DONE/COMPLETED`(order refund, refund process, payment refund operation)

### 불변식과 backlog

| 항목 | 값 |
|---|---|
| Sandbox capture 객체 수 | 주문 40건 전부 정확히 1건, 2건 이상 0건 |
| Sandbox 환불 객체 수 | 13건(주문당 1건), 주문당 2건 이상 0건 |
| DB 중복 | checkout당 `payment_attempt` 2행 이상 0, capture 분개 2건 이상 0, 같은 key 환불 요청 2행 이상 0, 환불 요청 수 초과 `payment_refund_operation` 0 |
| `checkout_payment_process` | `DONE` 40행, `attempts` 전부 1, outcome `PAID` |
| `refund_payment_preparation`, `refund_payment_process` | 각 `DONE` 13행 |
| `order_payment_process` | 0행(checkout 경로는 이 표를 쓰지 않음, 주문 단위 결제 경로에서만 생성) |
| `refund_payment_outbox`, `payment_refund_result_outbox` | 0행(기본값에서 Kafka 경로 꺼짐) |
| 수렴 뒤 `PENDING` 행, `FAILED` 행 | 0, 0 |
| backlog(1초 표본 209개) | process `PENDING` 최대 1행(`checkout_payment_process`), 나머지 표 최대 0, 마지막 요청 응답 뒤 276 ms에 전부 0 |

## 장애 결과

### DB pause(`docker pause` 15초)

| 항목 | `dbpause2` | `dbpause3` | `dbpause4` |
|---|---|---|---|
| 측정 시작 load1, run 중 최대 | 7.52, 54.3 | 26.76, 21.5 | 7.86, 15.9 |
| capture 전송에서 pause까지 | 0.2초(claim 3건) | 0.2초(claim 3건) | 0.2초(claim 3건) |
| 장애 wave capture HTTP 응답 | 503 3건(2.4~3.1초 뒤) | 503 3건(2.8~3.1초 뒤) | 503 3건(3.0~3.2초 뒤) |
| 대조 wave capture | 200, `PAID/CAPTURED` 3건 | 200, `PAID/CAPTURED` 3건 | 200, `PAID/CAPTURED` 3건 |
| 장애 wave 수렴(capture 전송 기준) | 49.6, 68.2, 68.5초 | 50.5, 50.7, 50.8초 | 65.7, 65.9, 73.9초 |
| 같은 수렴(unpause 기준) | 34.4, 52.9, 53.2초 | 35.3, 35.5, 35.6초 | 50.5, 50.7, 58.7초 |
| 장애 wave 재시도 | 0건 | 0건 | 0건 |
| 환불 전송에서 pause까지 | 0.4초(claim 4건) | 0.8초(claim 4건) | 0.3초(claim 4건) |
| 환불 첫 요청 응답 | 기록 누락(하네스 결함, 한계 절) | 503 4건(2.7~3.3초 뒤) | 503 4건(2.4~2.9초 뒤) |
| 환불 수렴 중앙값(요청 기준) | 45.1초 | 48.6초 | 49.3초 |
| 환불 재시도 없이 수렴 | 4건 | 4건 | 4건 |
| 같은 key 재전송 | 200 4건 | 200 4건(25 ms 안팎) | 200 4건 |
| Sandbox capture 중복, 환불 중복 | 0, 0(환불 4건) | 0, 0(환불 4건) | 0, 0(환불 4건) |
| 종료 뒤 `PENDING`, `FAILED` 행 | 0, 0 | 0, 0 | 0, 0 |

- 재현 가능한 앱 설정: Hikari `connection-timeout` 500 ms, 최대 풀 10, pause 중 앱 로그에 `Connection is not available, request timed out after 50x ms`와 `CannotGetJdbcConnectionException` 다수
- Prometheus scrape: pause 구간에서 앱 `up`과 DB exporter 시계열이 약 15초 끊김(GUI 증거 참고), unpause 직후 Hikari pending 최대 5(`dbpause2` 패널)
- 장애 wave 3건 모두 PayPal 쪽 capture는 완료(Sandbox 기준 capture 1건), 앱은 503 응답을 돌려준 뒤 pause 해제 34~59초 만에 `PAID`와 process `DONE`으로 수렴, process `attempts` 1
- 환불은 첫 요청이 503으로 끝나도 재시도 없이 수렴(환불 4건씩), 요청 일부가 pause 전에 저장된 것으로 추정하나 저장 시점은 직접 조회하지 않음, 같은 key 재전송은 새 환불 없이 기존 결과 반환

### kill -9(`crash1`)

측정 시작 load1 7.21, run 중 최대 9.06(clean window)

| 항목 | 값 |
|---|---|
| capture 전송에서 kill까지 | 0.13초(claim 3건 확인) |
| 장애 wave capture HTTP 응답 | 연결 끊김(status 0) 3건 |
| 재기동 healthy | kill 뒤 5.9초 |
| 장애 wave 수렴(capture 전송 기준) | 51.6, 51.7, 72.1초, 재시도 0건 |
| 환불 전송에서 kill까지 | 0.23초(claim 4건 확인) |
| 환불 첫 요청 응답 | 연결 끊김(status 0) 4건(327 ms 뒤) |
| 재기동 healthy | kill 뒤 6.4초 |
| 환불 수렴(요청 기준) | 중앙값 49.1초, p95 49.3초, 재시도 없이 수렴 4건 |
| 같은 key 재전송 | 200 4건 |
| Sandbox capture 중복, 환불 중복 | 0(주문 6건), 0(환불 4건) |
| DB 중복, 종료 뒤 `PENDING`, `FAILED` | 0, 0, 0 |

- 장애 wave 3건의 process `attempts`는 1, 재기동 뒤 수렴까지의 시간은 claim과 lease 만료 대기(기본 lease 30초와 60초)와 같은 규모, 인수 worker의 로그 분리 0건
- 앱 재기동 전후 Prometheus `up`이 두 번 끊긴 구간이 kill 2회와 일치

### 이전 release 재배포(`b2525611`)

| 실험 | 결과 |
|---|---|
| `old-fresh`: 새 DB에서 이전 jar 기본 설정(flag 기본값), 주문 4건과 환불 2건 | 주문 4건 `PAID`와 process `DONE`, 환불 2건 `COMPLETED`, Sandbox capture 중복 0, 환불 중복 0, 종료 뒤 `PENDING` 0 |
| `redeploy2`: 현재 jar로 주문 1건 `PAID` 뒤 정상 종료(SIGTERM), 같은 DB에 이전 jar 기동 | healthy 6.2초, Flyway가 81개 migration을 검증하고 `Schema "public" has a version (87) that is newer than the latest available migration`을 WARN으로 남긴 채 진행, `flyway_schema_history` 최대 version 87과 81건은 기동 전후 동일 |
| 같은 `redeploy2`: 이전 jar에서 현재 jar가 만든 주문 환불 1건과 새 주문 1건 | 환불 `COMPLETED/DONE/COMPLETED`, 새 주문 `PAID`와 process `DONE`, Sandbox capture 중복 0, 환불 중복 0 |

- `b2525611`의 process manager flag 기본값이 true이므로 이 실험은 이전 release의 기본 경로(process manager 경로)이며, flag를 false로 둔 legacy 단일 transaction 경로가 아님
- 같은 시나리오의 첫 run `redeploy1`도 9/9 통과(Flyway 로그 필터가 좁아 version 경고 줄은 `redeploy2`에서 확인)
- 관찰 범위: 주문 2건과 환불 1건, 이 범위를 넘는 DB 상태 rollback 호환성 주장 0건

## GUI와 프로파일

- Grafana 12.1.1 + 공식 image renderer, 대시보드 [`paypal-real-load.json`](../../load-tests/paypal-real-load/grafana/dashboards/paypal-real-load.json), 패널 7종
  - process 대기 행 수(PENDING), process 완료 행 수(DONE), 앱 gauge, HTTP 최대 지연, Hikari와 scrape `up`, FAILED 행 수, 표별 최종 상태 표
  - 표 데이터는 postgres-exporter(2초 간격)로 DB를 직접 센 값이라 앱이 멈춰도 이어짐(DB pause 구간만 exporter도 끊김)
- 캡처 파일(로컬 작업 폴더의 exp233 결과 폴더, 저장소에 올리지 않음): `load2-pending.png`, `load2-done.png`, `load2-app-gauges.png`, `load2-http-max.png`, `load2-hikari-up.png`, `load2-failed.png`, `load2-final-state.png`
  - 같은 7종을 `dbpause2-`, `dbpause3-`, `dbpause4-`, `crash1-` 접두사로도 보관
- 읽는 법: `load2-done.png`는 `checkout_payment_process` `DONE`이 주문 40건을 따라 계단 모양으로 올라가고 마지막에 환불 준비와 refund process가 13까지 오르는 그림, `dbpause2-hikari-up.png`와 `crash1-hikari-up.png`는 scrape `up`이 끊긴 구간이 장애 구간
- 캡처 sha256: `load2-done.png` `4257fca9f1ea541792cc4912d8384f86a45d84cf0367113b0f771de98d743634`, `load2-pending.png` `228d44d9d7c9bdf1a6e5e4c8410836644d607f698b6907c2c609b598a0dc760a`, `load2-http-max.png` `a6d7cb74f413f1997972023a3c7899e89148a84d7226f7dd7c0e1e8df97b4de8`
- JFR: `load2` run 305초(`profile` 설정, HotSpot), flamegraph `load2-flamegraph.png`(sha256 `7f0effaa632f1f75210bd9c4ad8b22f87260e4afdd263a34a0df7ddd33ca9215`)와 `load2-flamegraph.html`, 변환 도구는 async-profiler 4.0 `jfrconv`
  - 변환 규칙: runnable 상태 표본 14,998개 중 selector poll, accept, park, socket read 스택 14,097개 제외, 남은 901개로 작성
  - 남은 표본의 구성(스택에 프레임 포함 여부, 겹침 있음): `DispatcherServlet` 322개(36%), `PBKDF2` 206개(23%, 하네스의 가입과 로그인 비밀번호 해시), `SpringApplication.run` 213개(24%, 기동), process scheduler 계열 24개(2.7%), `PayPal` 11개(1.2%)
  - 해석 범위: 표본 901개는 부하 190초와 기동을 합친 값이라 구간별 CPU 점유율 주장 0건

## 해석

- 질문 1: 주문 40건과 환불 13건에서 capture와 환불의 Sandbox 객체 수가 요청 수와 같고 DB 중복과 정체 행이 0, H1 성립(1회 관찰)
- 질문 2: DB pause 3회와 kill -9 1회에서 capture와 환불 호출이 진행 중(claim 저장 직후)일 때도 같은 불변식이 유지, H2는 관찰한 시점에서 성립
- 질문 3: 이전 jar가 새 DB와 cutover 뒤 DB 모두에서 기동하고 주문과 환불이 수렴, H3는 관찰한 범위에서 성립(flag 기본값 경로)
- 장애 구간의 사용자 영향: capture와 환불 요청이 pause 중에는 503(연결 풀 500 ms), kill 중에는 연결 끊김으로 실패하고 같은 key 재전송이 새 환불 없이 기존 결과를 반환, 사용자 화면의 재시도 정책은 이 실험 범위 밖
- 수렴 지연(DB pause는 unpause 뒤 34~59초, kill -9는 재기동 healthy 뒤 45~66초)은 lease와 claim 만료를 기다리는 구조와 같은 규모, 즉시 수렴 주장 0건

## 한계

- 단일 호스트, 단일 앱 인스턴스, 모놀리스 재고, 시나리오별 run 1~3회, 통계적 유의성 주장 0건
- 호스트 오염: `dbpause2`는 시작 7.52 뒤 최대 54.3, `dbpause3`는 21.3~26.8, `dbpause4`는 시작 7.86 뒤 최대 15.9로 사전 기준(시작 8 미만, 12 초과 오염)을 모두 충족하지 못함, 같은 시각 다른 프로젝트의 CPU 부하 프로세스가 호스트에 있었음, 따라서 DB pause 3회의 시간 값은 맥락용이고 중복 0과 수렴 같은 불변식만 근거
- 시간 값의 clean window: `load2`(load1 3.5~4.5), `crash1`(7.2~9.1), `redeploy2`(시작 7.6)
- 실제 PayPal 시간과 앱 시간을 분리하지 못함(stub 금지), 승인 return 4.3초 중앙값의 대부분이 Sandbox capture 호출일 가능성, 이 실험의 직접 측정 대상 아님
- 장애 지점은 provider 호출 claim 직후 1곳씩, 다른 crash 지점(claim 이전, 결과 저장 직전 등)은 [EXP-186](EXP-186-saga-crash-point-enumeration.md)과 통합 시험 소관
- 주문 단위 결제 경로(`order_payment_process`)는 checkout 경로가 지나지 않아 행 0건, 이 경로의 실제 Sandbox 시험은 실행 0건
- 환불 결과 event outbox(`payment_refund_result_outbox`)와 환불 command outbox는 Kafka를 요구하는 P2 flag라 기본값에서 꺼진 채로 행 0건만 관찰, Kafka를 켠 경로의 수렴은 실행 0건
- rollback: flag를 false로 둔 `b2525611` legacy 경로, 재배포 도중 kill, `b2525611` 이전 release로의 되돌림은 [EXP-239](EXP-239-redeploy-kill-and-readmodel-rollback.md) `redeploy-kill1` 관찰
- FX는 합성 스냅샷, Sandbox 구매자 계정 1개를 모든 승인에 사용
- 하네스 결함과 재실행 이력
  - 최초 부하 run(`load1`)은 전액 환불된 capture의 상태가 `REFUNDED`로 바뀌는 점을 놓쳐 감사 집계가 capture 0으로 표시, 코드 수정 뒤 `load2`로 재실행(`load1`의 40건 수렴과 환불 13건 수렴 결과는 같았고 호스트 load1은 시작 7.13)
  - 첫 `dbpause` run은 장애 직전 DB 조회가 호스트 load1 100 이상에서 10초 걸려 capture가 끝난 뒤에 pause, claim 트리거로 바꾸고 폐기
  - `dbpause2`는 환불 첫 요청 상태를 재시도가 덮어써 기록 누락, `dbpause3`부터 보존
  - 부하 첫 smoke는 `order_payment_process` 행을 수렴 조건에 넣어 240초 대기 3회 실패, 하네스 수정 뒤 해소
  - `dbpause`와 `crash`를 한 run에서 이어 돌린 `fault3`는 `crash` 단계 시작 때 앱에 연결하지 못해 중단(앱 로그 미보존으로 원인 미확정, 같은 시각 다른 에이전트의 프로세스 정리 가능성 포함), `crash`를 단독으로 다시 돌린 `crash1`은 통과
  - 호스트 load1 114에서 돌린 smoke(주문 4건)는 결제 제출 응답이 승인 URL 없이 HTTP 200인 건 2건과 이전 미결 checkout 때문의 409 2건으로 실패, 과부하 시 동작이며 원인 진단 0건
- 앱 로그 경고: 모든 run에서 `PayPalReconciliationScheduler`의 `UNMATCHED` 거래 경고가 반복(Sandbox 계정에 다른 거래가 존재), 이 실험의 대상 아님

## 재현

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@25 DOCKER_HOST=unix://$HOME/.colima/default/docker.sock TESTCONTAINERS_RYUK_DISABLED=true
# 부하(주문 40건, 환불 13건, Grafana 캡처와 JFR)
REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 JFR=1 N_ORDERS=40 CONCURRENCY=3 REFUND_EVERY=3 bash load-tests/paypal-real-load/run-local.sh
# DB pause 15초와 kill -9 (같은 하네스, 단계만 다름)
REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 PHASES=dbpause DB_PAUSE_SECONDS=15 bash load-tests/paypal-real-load/run-local.sh
REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 PHASES=crash bash load-tests/paypal-real-load/run-local.sh
# 이전 release: 해당 커밋에서 bootJar 빌드 뒤 jar 경로 지정
ATLAS_APP_JAR=<b2525611 jar> REAL_SANDBOX_OPT_IN=YES PHASES=load N_ORDERS=4 CONCURRENCY=2 REFUND_EVERY=2 bash load-tests/paypal-real-load/run-local.sh
REAL_SANDBOX_OPT_IN=YES PHASES=redeploy ROLLBACK_JAR=<b2525611 jar> bash load-tests/paypal-real-load/run-local.sh
# flamegraph: JFR을 async-profiler jfrconv(linux arm64 컨테이너)로 변환 뒤 load-tests/profiling/capture-flamegraph.sh로 PNG 캡처
```

- 필요: git 제외 `.env.local`의 Sandbox 자격 증명과 구매자 계정, Docker, JDK 25, node
- 결과 위치: `RESULTS_DIR`(기본은 로컬 작업 폴더), 원자료(`summary.json`, 주문별 JSON, backlog 표본, JFR)의 저장소 업로드 0건
- 이 문서의 표가 숫자의 정본, 원자료 삭제 시 `load-flow.mjs`와 위 명령으로 재생성

## 결론

- 실제 PayPal Sandbox 경로에서 cutover 뒤 process manager 3종 중 checkout과 refund 2종이 부하(주문 40건, 환불 13건)와 장애(DB pause, kill -9)에서 중복 없이 수렴, order 1종은 이 경로에서 행 0건
- 이전 release(`b2525611`) jar는 새 DB와 cutover 뒤 DB에서 모두 기동하고 같은 경로 동작, Flyway는 앞선 version을 경고만 남기고 수용
- 성능 개선 주장 0건, 최대 처리량 주장 0건, 사용자 화면 재시도 정책과 Kafka 경로는 범위 밖

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| 주문 40건과 환불 13건에서 Sandbox capture 중복 0, 환불 중복 0, DB 중복 0 | `load2` 검증 8건, Sandbox 직접 조회 | 측정 1회(단일 호스트, clean window) |
| 수렴 뒤 `PENDING` 행과 `FAILED` 행 0 | `load2`, `dbpause2`~`dbpause4`, `crash1`, `old-fresh`, `redeploy2` 종료 시점 조회 | 측정 각 1회 |
| DB 15초 pause 중 capture와 환불에서 중복 0과 수렴 | `dbpause2`, `dbpause3`, `dbpause4` 각 검증 9건 | 측정 3회(호스트 오염 run, 불변식만 근거) |
| kill -9 중 capture와 환불에서 중복 0과 수렴 | `crash1` 검증 9건 | 측정 1회 |
| 이전 jar가 cutover 뒤 DB에서 기동하고 주문 1건과 환불 1건 수렴 | `redeploy2` 검증 9건과 Flyway 로그 | 관찰 2건(DB 호환성 일반화 근거 부족) |
| 장애 뒤 수렴 시간: DB pause는 unpause 뒤 34~59초, kill는 재기동 뒤 45~66초 | `dbpause2`~`dbpause4`, `crash1` 시각 기록 | 측정 3회와 1회(lease 구조와 같은 규모, 오염 run 포함) |
| 성능 개선과 용량 | 미해당 | 주장 0건 |

## 검증 상태

- 실행한 시험: 부하 `load2` 8/8, DB pause `dbpause2`, `dbpause3`, `dbpause4` 각 9/9, kill -9 `crash1` 9/9, 이전 jar `old-fresh` 8/8과 `redeploy2` 9/9, 전부 실제 Sandbox
- 시간 값의 신뢰: clean window는 `load2`, `crash1`, `redeploy2`, 나머지는 불변식 근거로만 사용
- 범위 밖: 주문 단위 결제 경로, Kafka 기반 환불 event 경로, flag false legacy 경로, 재배포 도중 장애는 실행 0건
- 원자료: 로컬에만 보관(`summary.json`, 주문별 JSON, backlog 표본, JFR, Grafana PNG), 이 문서의 표가 정본
- 문서 검사: `python3 .omp/scripts/doc-style.py --base origin/main --head HEAD`
