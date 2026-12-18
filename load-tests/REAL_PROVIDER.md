# Real provider tests

PayPal stub servers are removed. Load/fault harnesses must use the real PayPal Sandbox API

- `PAYPAL_BASE_URL=https://api-m.sandbox.paypal.com`
- sandbox client id/secret and webhook id from the environment; never commit them
- fault injection (`paypal-timeout`, `paypal-5xx`, capture hold) cannot be reproduced with the real API; those experiments are retired, not silently mocked
- unit/integration tests may still use `MockWebServer` for protocol-level contract tests; that is a test double, not a load-test provider

Stub-based harnesses (`load-tests/payment-failover`, `load-tests/chaos`, `load-tests/multi-instance`) exit 2 until rewritten for the real API

## split-location e2e

`load-tests/split-location-e2e/`는 split allocation 결제, ADR-0158 location별 출고 전 취소(`flow.mjs`), 출고 이후 반품, 환불, restock(`flow-return.mjs`)을 stub 없이 검증한다

- 구성: location runtime 2개(별도 PostgreSQL, `compose-inventory-location.yaml` include), 앱 PostgreSQL, Mailpit은 Docker. ATLAS는 호스트 JDK 25, 구매자 승인은 headless Chromium
- 실행: `REAL_SANDBOX_OPT_IN=YES [EVIDENCE=1] [KEEP_STACK=1] [SKIP_BUILD=1] [FLOWS="flow.mjs flow-return.mjs"] bash load-tests/split-location-e2e/run-local.sh` (`FLOWS` 기본값은 `flow.mjs`, 시나리오마다 `$RESULTS_DIR/<시나리오>/`에 결과를 쓴다)
- 필요: git 제외 `.env.local`의 Sandbox 자격 증명과 구매자 계정, `measure-lock.sh` 단독 보유(스크립트가 잡고 푼다)
- `EVIDENCE=1`: 같은 compose project에 Prometheus, Grafana, 공식 image renderer 추가, 패널 PNG는 `$RESULTS_DIR/evidence/` 생성
- `flow.mjs` 시나리오: A=2, B=3 재고에 4개 구매, capture, A 전량 취소, replay, 충돌, 초과 확인, B 부분 취소(같은 key 동시 3요청), 남은 수량 취소
- `flow-return.mjs` 시나리오: 같은 재고와 구매, capture, 출고 규칙 거절, A 출고, B 출고, 배송 완료, B 출고분 반품(요청, replay, 수령, 권고, 검수, 환불), A 출고분 부분 반품, 한도 초과, 출처 모호, 출고 이후 취소 거절, 검수 실패 반품
- `flow-location-outage.mjs` 시나리오: 승인 뒤 location B JVM 정지, 승인 return은 PAID 아님, B 시작 뒤 capture 1건으로 PAID 수렴
- `flow-location-stop-release.mjs` 시나리오(EXP-232, `DOWN_S` 기본 20초): 결제 전 분할 checkout에서 B의 JVM과 전용 PostgreSQL을 함께 정지, 구매자 취소(CANCELLED)와 만료(EXPIRED, 만료 시각 픽스처) 각각 B 시작 뒤 수렴, PayPal 호출 0건, 이중 해제 0건, 앱 DB transaction 나이 표집
- 공유 도구: 두 시나리오 공용 `split-location-e2e/stack.mjs`(스택 연결, 검증 기록, DB 조회, 분할 주문 결제 시작점, Grafana 캡처), 장애 주입 하네스와 공용 `paypal-real-fault/sandbox-session.mjs`(계정, 카탈로그, 승인, PayPal 직접 조회), `paypal-real-fault/start-app.sh`(`DIRECT_PAYPAL=YES`, `APP_EXTRA_ENV`, `APP_EXTRA_ARGS`)
- 결과: 검증 항목별 pass/fail을 `$RESULTS_DIR/summary.json`에 쓰고 하나라도 실패하면 종료 코드 1

## paypal-real-load

`load-tests/paypal-real-load/`는 cutover 뒤 process manager 경로를 실제 Sandbox 호출(주문 생성, 구매자 승인, capture, 환불)로 부하와 장애에서 검증한다([EXP-233](../docs/03-experiments/EXP-233-real-paypal-load-and-fault.md))

- 실행: `REAL_SANDBOX_OPT_IN=YES [EVIDENCE=1] [JFR=1] [PHASES="load,dbpause,crash,redeploy"] [N_ORDERS=40 CONCURRENCY=3 REFUND_EVERY=3] [ATLAS_APP_JAR=<jar>] [ROLLBACK_JAR=<jar>] bash load-tests/paypal-real-load/run-local.sh`
- 구성: 호스트 ATLAS, 앱 PostgreSQL, Mailpit은 Docker, `EVIDENCE=1`이면 Prometheus, postgres-exporter, Grafana, image renderer 추가
- 단계: `load`(순차 worker로 N건과 환불), `dbpause`(provider 호출 claim 직후 `docker pause`), `crash`(같은 시점 kill -9와 재기동), `redeploy`(현재 jar 뒤 이전 release jar를 같은 DB에 기동)
- 단계(EXP-234 추가): `kafka`(`KAFKA=1` 필요, 환불 command outbox와 환불 결과 event outbox를 Kafka broker로 돌리고 환불 절반은 provider 호출 claim 직후 broker를 `docker pause`), `orderpay`(campaign ticket 주문, 즉 `order_payment_process`를 쓰는 주문 단위 결제 경로 결제와 환불), `saturation`(checkout 생성과 결제 제출을 worker 3, 6, 12, 24 단계로 고정 시간씩 돌려 처리량과 p95, 오류 비율이 임계를 넘으면 중단)
- 추가 변수(EXP-234): `KAFKA=1`, `KAFKA_ORDERS`(기본 20), `KAFKA_REFUNDS`(기본 10), `KAFKA_PAUSE_SECONDS`(기본 15), `ORDERPAY_ORDERS`(기본 6), `ORDERPAY_REFUNDS`(기본 2), `SAT_WORKERS`(기본 `3,6,12,24`), `SAT_DURATION_S`(기본 20), `SAT_STOP_ERROR_RATE`(기본 0.01), `APP_EXTRA_ENV_ADD`(앱에 더하는 비밀 아닌 환경 변수), `FLAG_OFF=1`(이전 release jar의 payment-process flag를 false로 둔 경로, process 표 행 0을 정상으로 판정)
- 단계(EXP-237 추가): `dbpartition`(앱과 앱 PostgreSQL 사이 Toxiproxy에 `timeout` toxic hang을 `DB_PARTITION_SECONDS`, 기본 20초), `sigterm`(같은 claim 트리거에서 앱 JVM에 SIGTERM 정상 종료와 재기동, 종료 시간 기록)
- 추가 변수(EXP-237): `DB_PARTITION_SECONDS`(기본 20), `TOXI_API_URL`·`TOXI_DB_PROXY`(`dbpartition` 단계, `run-local.sh`가 toxiproxy proxy를 만들어 넘김), `KAFKA_BROKERS=3`(`KAFKA=1`과 함께 KRaft broker 3개, profile `kafka3`, 복제 계수 3, `min.insync.replicas=2`, `kafka` 단계가 `kafka2`를 `KAFKA_PAUSE_SECONDS` 동안 `docker stop`/`start`), `KAFKA_STOP_CONTAINER`(`run-local.sh`가 넘기는 stop 대상 컨테이너, 비면 기존 `docker pause`)
- GUI 캡처(EXP-237): `dbpartition`, `sigterm`, `kafka` 단계 모두 `EVIDENCE=1`이면 같은 대시보드 7개 패널을 단계 이름 접두사 PNG로 저장
- 이전 release jar의 flag false 경로: `ATLAS_APP_JAR=<b2525611 jar> FLAG_OFF=1 APP_EXTRA_ENV_ADD="ATLAS_CHECKOUT_PAYMENT_PROCESS_ENABLED=false ATLAS_ORDER_PAYMENT_PROCESS_ENABLED=false ATLAS_REFUND_PAYMENT_PROCESS_ENABLED=false" PHASES=load N_ORDERS=4 CONCURRENCY=2 REFUND_EVERY=2`
- 검사: Sandbox 직접 조회 capture와 환불 객체 수, DB 중복, 종료 뒤 `PENDING`과 `FAILED` 행, 결과는 `$RESULTS_DIR/summary.json`, 하나라도 실패하면 종료 코드 1
- 필요: git 제외 `.env.local`, `measure-lock.sh`(스크립트가 잡고 풂, `MEASURE_LOCK_HELD=1`이면 호출자 잠금 사용), 시작 시점 load1 8 미만 대기(`LOAD1_START_MAX`, `LOAD_WAIT_SECONDS`)
