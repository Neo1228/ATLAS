# EXP-231 cutover 전후 checkout 부하 비교

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — W1 checkout 100 세션/s, W2 결제 제출 50 세션/s, 24 VU, 각 60초
- 상태: 사전 등록 완료(실행 전 작성)
- 날짜: 2026-12-18
- 관련: [#1364](https://github.com/Neo1228/ATLAS/issues/1364), [#1359](https://github.com/Neo1228/ATLAS/issues/1359), [ADR-0218](../02-decisions/adr/ADR-0218-process-manager-cutover-gate-result.md), [ADR-0217](../02-decisions/adr/ADR-0217-eda-cutover-and-rollback-procedure.md), [EXP-016](EXP-016-buyer-checkout-comparison.md)

## 문제 정의

- ADR-0218이 order, checkout, refund process manager 3종의 old path와 flag를 삭제했고 같은 ADR의 한계에 "부하와 GUI 증거 미수행"을 기록한 상태
- 이슈 #1364 완료 조건: cutover 뒤 처리량, p95/p99, 오류율을 사전 기준과 비교한 기록
- 이번 회차의 질문: cutover 전 커밋과 현재 `origin/main`에서 같은 checkout 경로 부하를 걸었을 때 p95와 오류율이 사전 기준 안에 드는가
- 범위 제한: 결제 provider는 실제 PayPal Sandbox만 허용(`load-tests/REAL_PROVIDER.md`), 이번 회차의 provider 호출 0건
  - provider 응답 뒤의 결과 반영 단계(process manager가 바꾼 부분)는 이 부하의 경로 밖

## 사전 등록

실행 전에 확정한 항목이며 첫 측정 전에 커밋한다. 측정 뒤에는 이 절을 고치지 않고, 이후 발견한 사실은 결과와 한계 절에 추가한다.

### 비교 대상

| arm | 커밋 | 경로 설정 |
|---|---|---|
| BEFORE | `b2525611`(#1401, cutover 직전 checkout 준비 분리) | `ATLAS_CHECKOUT_PAYMENT_PROCESS_ENABLED=false`, `ATLAS_ORDER_PAYMENT_PROCESS_ENABLED=false`, `ATLAS_REFUND_PAYMENT_PROCESS_ENABLED=false`(이 커밋의 rollback 스위치, legacy 단일 transaction 경로, process scheduler 3종 미기동). 이 커밋의 기본값 그대로 `ATLAS_REFUND_PREPARATION_ENABLED=false`, `ATLAS_REFUND_PREPARATION_WORKER_ENABLED=false`, SKU 재고 pool outbox 부재 |
| AFTER | `39ef6f57`(`origin/main`, #1406 병합 직후) | flag 없음(코드에서 삭제), process scheduler 3종과 환불 준비 scheduler 항상 기동, #1402가 넣은 SKU 재고 pool outbox scheduler 항상 기동(poll 1초) |

- 두 커밋 사이 병합은 #1402, #1403, #1404, #1405, #1406 5건이므로 arm 차이는 cutover 단독 효과가 아니라 이 5건 합계
- 같은 jar를 `./gradlew :Atlas-application:bootJar -x test`로 각 커밋에서 빌드(JDK 25), 두 arm이 같은 k6 스크립트(`b2525611`과 `39ef6f57`에서 `buyer-checkout.js`, `lib/auth.js`, `compose.yaml` 동일)와 같은 compose 스택 사용

### 워크로드

| 이름 | 스크립트 | 내용 | 부하 |
|---|---|---|---|
| W1 checkout | `load-tests/buyer-checkout.js`, `PAYMENT_MODE=checkout-only`, `PROFILE=one-seller` | 장바구니 2회 PUT, checkout POST(재고 예약, 응답 검증) | `constant-arrival-rate` 100 세션/s(요청 300건/s), `FIXED_VUS=24`, 60초 |
| W2 결제 제출 | W1 스크립트 사본에 `payment-submit-disabled` 모드만 추가한 일회용 스크립트 | W1 한 세션 뒤 `POST /api/checkouts/{id}/payment` 1회. provider가 `disabled`이므로 응답 503 `PAYMENT_PROVIDER_DISABLED`가 기대값 | 50 세션/s(요청 200건/s), `FIXED_VUS=24`, 60초 |

- W2의 범위: 결제 시도 준비(payment 소유 transaction), checkout 상태 전이, provider 호출 직전까지의 경로, 거절 뒤 되돌림
  - 실제 결제 승인, 캡처, 결과 반영은 경로 밖
- VU 24는 inventory 산식 `L = rate × p95_s`(100 × 0.02초 = 2) 대비 큰 여유값이며, 구매자 계정 수도 VU 수와 같아 VU당 구매자 1명
- 응답이 기대 상태(503)와 다르면 W2 세션 오류로 계산
- 한 run에서 W1을 먼저 실행하고 W2를 뒤에 실행(W2가 남기는 결제 복구 재시도가 W1에 섞이지 않도록)
- 각 workload 앞에 같은 스크립트로 warm-up(W1 20초, W2 15초) 1회, warm-up 결과는 집계에서 제외
- 부하 수준 선택: AFTER jar 보정 2회(80/40 세션/s에서 오류 0건, 150/60 세션/s에서 W1 오류 3건), 두 값 사이인 100/50 세션/s 채택
  - 보정 결과는 집계에서 제외

### 데이터셋

- run마다 PostgreSQL과 Mailpit 컨테이너와 볼륨을 새로 만들어 이전 run의 상태 0건
- k6 `setup()`이 판매자 1명, 상품 1개, SKU 2개(`initialStock` = 계획 세션 수 + 1), 구매자 24명(VU 수)을 workload마다 합성 생성(RUN_ID 접두사 run별 고유)
- 카탈로그 대량 seed 0건(checkout 경로는 카탈로그 목록 조회 경로 밖)

### 자원

- Colima VM 10 CPU/13 GiB, Docker Compose 프로젝트 하나, `compose.yaml`의 observability 프로필 재사용
- application: `eclipse-temurin:25-jre`(Dockerfile 고정 digest), jar 마운트, CPU 4, 메모리 2 GiB, `JAVA_TOOL_OPTIONS=-Xms1g -Xmx1g -XX:+UseG1GC`
- PostgreSQL 18.6: CPU 3, 메모리 3 GiB, 설정 기본값, 두 arm 동일
- k6 2.3.0: CPU 2
- 앱 기본 설정 유지(부하 shedding 켬, `ATLAS_PAYMENT_PROVIDER=disabled`). 하네스 때문에 바꾼 값은 구매자당 미결 checkout 한도, SKU 보유 예산, 인증 origin 한도 3군데뿐이며 두 arm 동일
- 호스트 전체 잠금 `measure-lock.sh`를 측정 시작 전에 획득해 끝날 때까지 보유, 스택은 `atlasexp` 라벨 부착

### 지표

| 구분 | 지표 | 출처 |
|---|---|---|
| 처리량 | 완료 세션 수 / 60초 | k6 `completedCheckoutSessionTps` |
| 지연 | 세션 p50, p95, p99, W2는 결제 제출 요청 p95 | k6 `checkout_session_duration`, `payment_submit_duration` |
| 오류율 | 세션 오류 수 / 시도 세션 수, 드롭된 iteration 수 | k6 `checkoutSessionErrors`, `attemptedSessionSamples`, `droppedIterations` |
| DB | `pg_stat_database`의 commit, rollback, `active_time`, `idle_in_transaction_time` 증가량, `pg_stat_activity` 1초 표본의 최대 연결 수와 최대 transaction 경과 시간 | psql 직접 조회 |
| 풀 | Hikari active 최대, pending 최대, acquire 최대, timeout 증가량 | Prometheus `/api/v1/query` |
| 앱 | `process_cpu_usage` 평균, GC pause 합, 5xx 증가량 | Prometheus |
| 환경 | 호스트 load1(5초 표본), 컨테이너 CPU/메모리(4초 표본) | `sysctl vm.loadavg`, `docker stats` |

- DB, 풀, 앱 지표의 창에는 k6 `setup()` 약 30초가 들어가며(두 arm 동일), 지연과 처리량은 부하 구간만 집계

### 반복과 순서

- arm당 3회, 순서 BEFORE-1, AFTER-1, BEFORE-2, AFTER-2, BEFORE-3, AFTER-3(교차), run마다 스택 재생성
- 집계값: arm별 3회의 중앙값(지연, 처리량), 오류는 3회 합산, 최솟값과 최댓값 병기
- run 시작 조건: 호스트 load1 8 미만(최대 10분 대기)
- 오염 run 조건: run 중 load1 12 초과, 앱 또는 k6 컨테이너 재시작
  - 오염 run은 같은 순번에 재실행하고 사유 기록

### 합격 기준

workload마다 따로 판정하며, 한 workload라도 실패하면 전체 실패로 기록한다.

1. AFTER의 세션 p95 중앙값 ≤ 1.10 × BEFORE의 세션 p95 중앙값
2. AFTER의 오류율(3회 합산) ≤ BEFORE의 오류율(3회 합산)
3. 두 arm 모두 드롭된 iteration 0건 및 Hikari timeout 0건(어긴 arm이 있으면 부하 수준이 시스템 한계에 닿은 run이므로 판정 대상에서 빼지 않고 실패로 기록)

- 기준은 지연 중앙값 비교이므로 BEFORE 3회 사이의 p95 분산(최대/최소)을 함께 적어 1.10배가 분산 안에 있는지 판독
- 개선 주장 0건, 기준 통과의 의미는 "회귀 기준 안"일 뿐 속도 향상이 아님

### 한계(사전)

- 단일 호스트, 합성 부하, 단일 앱 인스턴스, 3회 반복이라 통계적 유의성 주장 불가
- provider 호출 0건이므로 process manager가 바꾼 결과 반영 단계(order, checkout, refund 각 결제 결과 적용)는 부하 경로 밖
  - 측정 대상: checkout 준비 경로, AFTER에서만 상시 기동하는 scheduler 5종(process 3종, 환불 준비, SKU 재고 pool outbox)의 polling 비용
- BEFORE의 flag 3개는 scheduler 기동 여부와 결과 반영 경로를 함께 변경, 이번 부하가 지나는 쪽은 전자뿐
- 두 arm 차이에 #1402~#1406 5건이 모두 포함
- 앱 컨테이너 CPU 한도 4개, 부하 shedding 한도(critical 8, high 12 동시 요청) 안에서 만든 수준이며 최대 처리량 측정 아님

## 검증 상태

- 이 절 작성 시점에 jar 2개 빌드와 AFTER 보정 2회만 끝났고 비교 run 0회
- 보정 두 번은 부하 수준 선택에만 사용하며 집계 제외
- 결과, 합격 판정, GUI 증거 절은 측정 뒤 추가
