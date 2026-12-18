# EXP-239: 재배포 재시작과 read model rollback

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU 1~3(순차 worker), S/P `S0/P0`
- 상태: 측정 완료, 실제 PayPal Sandbox, 단일 호스트, 시나리오별 run 1회, 검증 항목 전부 통과
- 날짜: 2026-12-18
- 관련: [#1362](https://github.com/Neo1228/ATLAS/issues/1362), [#1363](https://github.com/Neo1228/ATLAS/issues/1363), [#1364](https://github.com/Neo1228/ATLAS/issues/1364), [EXP-233](EXP-233-real-paypal-load-and-fault.md), [EXP-235](EXP-235-readmodel-separation-and-network-partition.md), [EXP-237](EXP-237-db-partition-sigterm-kafka.md), [ADR-0218](../02-decisions/adr/ADR-0218-process-manager-cutover-gate-result.md), [ADR-0220](../02-decisions/adr/ADR-0220-separate-runtime-execution-result.md), [ADR-0221](../02-decisions/adr/ADR-0221-readmodel-separate-runtime-result.md), [runbook](../02-decisions/eda-cutover-runbook.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능 검증과 소규모 부하) |
| rate | 미해당 (순차 처리, 요청 속도 지정 0건) |
| VU/thread | 재배포 1 worker(구매자 2명), rollback 상품 쓰기 12건 순차 |
| duration | 재배포 kill run 약 1분 40초, read model rollback run 약 1분 40초 |
| dataset | 주문 2건과 환불 1건(재배포); 상품 12건과 추가 1건(read model rollback), SKU 1개, 단가 1,000원, 수량 1 |
| 공식 | 공식 미적용 (용량 산출 0건) |
| 판정 | 검증 항목 통과 여부(중복 0, 수렴, 정체 행 0, 원본 경로 검색 정상) |
| 한계 | 단일 호스트, 시나리오별 1회, 구매자 승인은 headless Chromium, 재배포 도중 kill은 기동 구간 1곳 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- runbook 장애 matrix의 "rollback 또는 재배포 도중 재시작"과 "flag 끔 rollback"에 실행 증거 0건
- 질문 1: 이전 release(`b2525611`) jar로 재배포하는 기동 구간에 JVM을 `kill -9`하고 다시 띄우면 기동, 주문, 환불이 중복과 정체 행 없이 수렴하는가
- 질문 2: 검색 read model을 별도 JVM과 전용 PostgreSQL로 돌린 뒤 rollback(role JVM과 DB 정지, 원본 앱을 같은 jar와 `atlas.catalog.search-read-model.enabled=false`로 재기동)하면 원본 `GET /api/products/search`가 정상 동작하는가

## 가설

- H1: 이전 jar 기동 중 `kill -9`와 재기동 뒤 Flyway가 앞선 version 87을 경고만 남기고 받아들여 healthy가 되고, 주문 2건과 환불 1건이 Sandbox와 DB 중복 0, 정체 행 0으로 수렴
- H2: role JVM과 검색 DB 정지 뒤 원본 앱을 같은 jar와 flag false로 재기동하면 read model 검색 경로가 사라지고 원본 경로 검색이 원본 DB 기준으로 정확히 응답
- 반증 조건: 검증 항목 1건 이상 실패 시 해당 가설 기각

## 조건

- 공통: [EXP-233](EXP-233-real-paypal-load-and-fault.md)과 같은 단일 호스트 ATLAS 1개(JDK 25), 앱 PostgreSQL 18.6, Mailpit, 실제 Sandbox 직접 연결, 구매자 승인은 headless Chromium, FX는 `SYNTHETIC_FIXTURE` 1,400 KRW/USD
- 현재 jar: `bootJar`, sha256 `f356c767e73ed3889b669cca15a31a6baf59f4cf05b269c5a5346b1a99ae9ad1`([EXP-233](EXP-233-real-paypal-load-and-fault.md)와 같은 값, 앱 코드 변경 0건)
- 이전 release jar: `b2525611` 기준, sha256 `9ed80e7cdcf743e82aebc3d2bc9e1b7094b1de8e7e719b8a2dbfb143c81c293f`([EXP-233](EXP-233-real-paypal-load-and-fault.md), [EXP-234](EXP-234-kafka-order-path-saturation.md)와 같은 값)
- 호스트 전체 잠금 `measure-lock.sh` 보유, Colima 4 CPU/6 GiB

### 2. 검색 read model rollback

- 하네스: [`load-tests/paypal-real-load/load-flow.mjs`](../../load-tests/paypal-real-load/load-flow.mjs)의 `phaseRedeploy`에 `REDEPLOY_KILL_AT_MS` 매개변수 추가
- 순서: 현재 jar로 주문 1건 PAID 수렴, 현재 jar `SIGTERM` 정상 종료, 이전 release jar를 같은 DB에 기동 시작, `REDEPLOY_KILL_AT_MS`(1,500 ms) 뒤 기동 중 JVM을 `kill -9`, 같은 이전 jar를 즉시 다시 기동, healthy 뒤 현재 jar가 만든 주문 1건 환불과 새 주문 1건 생성, 감사
- kill 대상: 포트를 아직 listen하지 않았으면 하네스가 띄운 자식 프로세스 PID, listen 중이면 포트 listener PID
- 감사: Sandbox 직접 조회 capture와 환불 수, DB 중복 4종, 종료 뒤 `PENDING` 행, `FAILED` 행

### 검색 read model rollback(`rollback` 단계)

- 하네스: [`load-tests/readmodel-separation/flow-readmodel.mjs`](../../load-tests/readmodel-separation/flow-readmodel.mjs)에 `rollback` 단계 추가, 실행은 `load-tests/readmodel-separation/run.sh`의 `PHASES=rollback`
- 순서: 별도 role JVM(같은 jar, `atlas.catalog.search-read-model.enabled=true`) 기동, 상품 12건 생성, Kafka로 read model이 원본과 같아짐, 별도 검색 API가 12건 반환 확인, DB 행과 트리거 상태 기록, role JVM `kill -9`와 검색 DB `docker stop -t 0`, 원본 앱 `SIGTERM` 종료 뒤 같은 jar와 `ATLAS_CATALOG_SEARCH_READ_MODEL_ENABLED=false`로 재기동
- 검증: 원본 앱 `GET /api/products/search` HTTP 200과 생성 상품 12건 일치, read model 검색 경로 404, rollback 뒤 상품 1건 추가 쓰기와 검색 반영, 앱 로그 `ERROR` 0줄, 원본 DB 행과 트리거 상태 재조회
- DB 상태 기록: 원본 상품 수, 검색 DB `product_search` 행 수, `product_change_event` 전체와 미발행 행 수, `settlement_entry_event_capture` 트리거 상태

## 결과: 재배포 도중 재시작

실행 `redeploy-kill1`, 측정 시작 load1 6.90(clean window, 재배포 단계는 run 중 표본 수집 없음), 검증 9/9 통과

| 항목 | 값 |
|---|---|
| 현재 jar 주문 1건 PAID 수렴 | 통과 |
| 현재 jar Flyway 최대 version과 적용 건수 | 87/81 |
| 현재 jar `SIGTERM` 정상 종료 | 30초 안 true |
| 이전 jar 기동 시작 뒤 kill -9 시점 | 1,573 ms (설정 1,500) |
| kill 순간 listen과 healthy | listen false, healthy false, 자식 PID 생존 true |
| kill -9 종료 확인 | 250 ms |
| 이전 jar healthy | 재기동 포함 true, 기동 시작부터 8,396 ms |
| 이전 jar Flyway | 81건 검증 통과, version 87을 앞선 version 경고만 남기고 수용, 최대 87/81 |
| 현재 jar 주문 환불 | HTTP 200, `COMPLETED/DONE/COMPLETED/-` 수렴 |
| 새 주문 1건 | 1건 시도, 1건 수렴, 오류 0건, 승인 재시도 0건 |
| Sandbox capture | 주문 2건 모두 capture 정확히 1건, 2건 이상 0건, 0건 0건 |
| Sandbox 환불 | 환불 요청 1건, 완료 1건, 주문당 2건 이상 0건 |
| DB 중복 4종 | `payment_attempt` 2행 이상 0, capture 분개 2건 이상 0, 같은 key 환불 요청 2행 이상 0, 환불 요청 수 초과 operation 0 |
| 종료 뒤 정체 행 | process 4종과 outbox 2종 전부 0 |
| `FAILED` process 행 | 3개 표 전부 0 |
| `checkout_payment_process` `DONE` | 2건, `order_payment_process` 행 0건 |

- kill은 이전 jar가 기동 중이고 포트를 열기 전 구간에 걸렸고, 같은 jar를 다시 띄운 뒤 Flyway가 앞선 version 87을 경고만 남기고 수용
- 재기동 뒤 그 이전 jar에서 현재 jar가 만든 주문의 환불과 새 주문 1건이 둘 다 수렴
- Grafana 패널 `redeploy-kill-done.png`에서 `checkout_payment_process` `DONE` 2건과 `refund_payment_process` `DONE` 1건 확인, `redeploy-kill-final-state.png` 표도 같은 값

## 결과: 검색 read model rollback

실행 `readmodel-rollback1`, 측정 시작 load1 7.49, run 중 최대 7.50(clean window), 검증 14/14 통과

| 단계 | 항목 | 값 |
|---|---|---|
| 기준선 | role JVM 기동 | 6,673 ms |
| 기준선 | 상품 12건 생성과 read model 일치 | 12건 생성, Kafka 경로 수렴, 별도 검색 API 12/12 HTTP 200 |
| rollback 전 | 원본 상품과 검색 DB `product_search` 행 | 12행과 12행 |
| rollback 전 | `product_change_event` 전체와 미발행 | 12행과 0행 |
| rollback 전 | `settlement_entry_event_capture` 트리거 | `D`(비활성) |
| 정지 | 검색 read model JVM과 검색 DB | JVM listener 없음, DB 정지 확인 |
| 앱 재기동 | 원본 앱 `SIGTERM` 종료 | 정상 종료 true, 502 ms |
| 앱 재기동 | 같은 jar, `ATLAS_CATALOG_SEARCH_READ_MODEL_ENABLED=false` | 180초 안 healthy true, 6,137 ms |
| 원본 검색 | `GET /api/products/search` | HTTP 200, 생성 상품 12건 전부 반환, 누락 0건 |
| 원본 검색 | `GET /api/read-model/products/search` | HTTP 404(경로 없음) |
| rollback 뒤 쓰기 | 상품 1건 추가 생성과 검색 | 생성 HTTP 201, 검색 HTTP 200과 새 상품 포함 |
| 로그 | rollback 앱 로그 `ERROR` | 0줄 |
| rollback 뒤 | 원본 상품과 `product_change_event` | 13행과 13/0(전체/미발행) |
| rollback 뒤 | 검색 DB 조회와 `settlement_entry_event_capture` | 검색 DB 조회 실패(정지), 트리거 `D` 유지 |
| rollback 전 | read model 행 수(정지 전) | 12행 |
| 표집 | 앱 DB transaction 나이 최대 | 0 ms, 1,500 ms 초과 0건(36표본) |

- rollback 뒤 원본 앱은 read model 검색 경로가 없고, 공개 검색 `GET /api/products/search`는 원본 DB 경로로 12건과 추가 1건을 반환
- 검색 DB가 정지 상태여도 원본 경로 검색과 상품 쓰기는 정상 응답
- `product_change_event` outbox는 rollback 뒤 새 쓰기까지 포함해 전부 발행(`13/0`), `settlement_entry_event_capture` 트리거 상태 불변
- 상품 변경은 트리거가 아니라 애플리케이션 outbox(`product_change_event`) 기록이므로 상품 테이블 트리거 상태 변경 0건
- Grafana `rollback-flagoff-catalog-jvm-db-up.png`에서 read model JVM과 전용 DB 지표가 0으로 내려가고 원본 앱 JVM이 재기동 뒤 1로 돌아옴

## 한계

- 단일 호스트, 시나리오별 1회, 재배포 kill은 기동 시작 1,573 ms 한 곳(포트 listen 전)만 관찰, listen 뒤 기동 중이나 healthy 뒤 즉시 kill과 `SIGTERM` 재배포 중 장애는 실행 0건
- 재배포 run은 `phaseRedeploy`에 run 중 load1 표본이 없어 시작 값만 기록
- 재배포 run의 주문은 2건과 환불 1건, 이전 release 경로는 flag 기본값 구성만 관찰
- rollback 첫 시도는 트리거 상태 조회 SQL의 `text || "char"` 연산자 오류로 rollback 전에 중단, 캐스트 수정 뒤 재실행
- rollback run의 원본 앱은 시작부터 `atlas.catalog.search-read-model.enabled` 기본값 false였고, rollback 단계에서 같은 jar를 명시적 false로 재기동해 read model 경로 404를 확인, 실행 중 true에서 false로 전환하는 hot reload는 지원 대상 아님
- rollback run의 공개 검색 경로는 flag와 무관하게 원본 DB `GET /api/products/search`이고, 검색 호출 측을 `/api/read-model/products/search`에서 원본 경로로 되돌리는 변경은 하네스 호출만 확인
- rollback 검증 범위는 상품 12건과 추가 1건, 검색 정확도와 순위 품질 비교 0건, 정산 투영 rollback은 [EXP-235](EXP-235-readmodel-separation-and-network-partition.md)의 트리거 `DISABLE`까지이고 V41 rollback SQL 실행 0건
- Grafana 패널 PNG는 작업 폴더 보관 2장(`redeploy-kill-done.png`, `rollback-flagoff-catalog-jvm-db-up.png`), 다른 대시보드와 시간대 표본 수집 0건

## 재현

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@25 DOCKER_HOST=unix://$HOME/.colima/default/docker.sock TESTCONTAINERS_RYUK_DISABLED=true
# 재배포 도중 재시작(이전 release jar 기동 1.5초 뒤 kill -9, 주문 2건과 환불 1건)
REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 SKIP_BUILD=1 PHASES=redeploy REDEPLOY_KILL_AT_MS=1500 ROLLBACK_JAR=<b2525611 jar> bash load-tests/paypal-real-load/run-local.sh
# 검색 read model rollback(role JVM과 DB 정지, 원본 앱 flag false 재기동)
REAL_SANDBOX_OPT_IN=YES EVIDENCE=1 SKIP_BUILD=1 PHASES=rollback ROLLBACK_PRODUCTS=12 bash load-tests/readmodel-separation/run.sh
```

- 필요: git 제외 `.env.local`의 Sandbox 자격 증명과 구매자 계정, Docker, JDK 25, node, `measure-lock.sh`(스크립트가 잡고 풂)
- 결과 위치: `RESULTS_DIR`, 원자료(`summary.json`, 주문별 JSON, Grafana PNG)의 저장소 업로드 0건
- 이 문서의 표가 숫자의 정본, 원자료 삭제 시 위 명령과 두 하네스로 재생성

## 결론

- 이전 release jar로 재배포하는 기동 중 `kill -9`와 재기동 뒤에도 앱이 healthy가 되고 주문 2건과 환불 1건이 Sandbox와 DB 중복 0, 정체 행 0으로 수렴
- Flyway는 앞선 version 87을 경고만 남기고 받아들여 재배포 도중 재시작이 migration 호환성 유지
- 검색 read model rollback(role JVM과 전용 DB 정지, 원본 앱 같은 jar와 flag false 재기동) 뒤 원본 경로 `GET /api/products/search`가 정상 동작하고 read model 경로는 404, 쓰기와 outbox 발행 정상
- 성능 개선 주장 0건, 용량 주장 0건

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| 재배포 기동 중 kill -9와 재기동 뒤 이전 jar가 같은 DB에서 healthy이고 Flyway가 version 87을 경고만 남기고 수용 | `redeploy-kill1` R2 관찰과 Flyway 로그 | 측정 1회 |
| 재배포 도중 재시작 뒤 주문 2건과 환불 1건이 Sandbox capture와 환불 중복 0, DB 중복 4종 0, 정체와 FAILED 행 0으로 수렴 | `redeploy-kill1` 검증 9건, Sandbox 직접 조회 | 측정 1회 |
| 검색 read model rollback 뒤 원본 경로 `GET /api/products/search`가 HTTP 200으로 상품 12건을 전부 반환하고 read model 경로는 404 | `readmodel-rollback1` 검증 14건 | 측정 1회 |
| rollback 뒤 검색 DB 정지 상태에서도 상품 쓰기와 outbox 발행이 동작하고 outbox 미발행 0, 트리거 상태 불변 | `readmodel-rollback1` RB4 관찰과 DB 조회 | 측정 1회 |
| 성능 개선과 용량 | 미해당 | 주장 0건 |

## 검증 상태

- 실행한 시험: `redeploy-kill1` 9/9와 `readmodel-rollback1` 14/14, 전부 실제 PayPal Sandbox 또는 실제 Docker PostgreSQL, 앱 코드와 설정 변경 0건
- 시간 값의 신뢰: 두 run 모두 clean window(시작 load1 6.90과 7.49~7.50), 재배포 run은 run 중 표본 0건으로 시간 값 맥락용
- 범위: 이전 jar 기동 중 kill -9 1회, 검색 read model rollback 1회
- 실행 0건: listen 뒤나 healthy 뒤 재배포 kill, 재배포 중 SIGTERM, 실행 중 flag true에서 false 전환, V41 rollback SQL
- 증거: Grafana 패널 PNG 2장은 작업 폴더에 보관, 이 문서의 표가 숫자의 정본
