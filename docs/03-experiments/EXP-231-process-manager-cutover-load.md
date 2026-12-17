# EXP-231 cutover 전후 checkout 부하 비교

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — W1 checkout 100 세션/s, W2 결제 제출 50 세션/s, 24 VU, 각 60초
- 상태: 측정 완료, 합격 기준 W1, W2 모두 통과(회귀 기준 안), 개선 주장 0건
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

- W2의 범위: 결제 시도 준비(payment 소유 transaction), checkout 상태 전이, provider 호출 직전까지의 경로, 거절 뒤 rollback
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

## 실행 기록

- 사전 등록 커밋 `4d9c1baf`(2026-12-17 16:17 UTC), 첫 run 시작 16:18 UTC(커밋이 먼저)
- 호스트: macOS arm64, Colima VM 10 CPU/13 GiB(VM 기본 4 CPU/6 GiB를 이번 회차만 올림), Docker 29.10.0, 호스트 전체 잠금 `measure-lock.sh acquire` 보유(스택 기동 때마다 `guard` 통과)
- 하네스: 로컬 compose override와 구동 스크립트(저장소에 올리지 않음, `experiment-artifacts.md` 기준), 원자료는 로컬 작업 폴더에만 보관
- BEFORE jar sha256 `9ed80e7cdcf743e82aebc3d2bc9e1b7094b1de8e7e719b8a2dbfb143c81c293f`, AFTER jar sha256 `1e019db6557252982ad8e624318c05396e5f7513c94d84a819b8b5e2fc355ebd`(컨테이너 안에서 다시 계산해 일치 확인)
- BEFORE 컨테이너 환경 변수에서 flag 3개 `false`, AFTER 컨테이너에는 flag 변수 부재(jar의 `application.yml`에 키 3개가 남아 있으나 코드가 읽지 않는 죽은 설정)

### 사전 등록 정정

- 하네스 때문에 바꾼 값은 "3군데뿐"이라고 적었으나 실제 변경은 환경 변수 5개
  - `ATLAS_CHECKOUT_BUYER_LIMIT_OPEN_CHECKOUTS=500`, `ATLAS_CHECKOUT_BUYER_LIMIT_RESERVED_UNITS=100000`, `ATLAS_CHECKOUT_BUYER_LIMIT_SKU_HOLD_BUDGET=PT24H`, `ATLAS_CHECKOUT_BUYER_LIMIT_CANCELLED_HOLD_BUDGET=PT1M`, `ATLAS_AUTH_THROTTLE_ORIGIN_LIMIT=100000`
  - 두 arm 동일, 첫 run 전에 정해진 값이며 결과를 본 뒤의 변경이 아니라 기재 오류
- 사전 등록 절의 문체 수정 1건: W2 범위 문장의 "되돌림"을 text-lint 규칙에 따라 "rollback"으로 교체(뜻 동일, 측정 전 합의한 기준 변경 0건)
- 재실행 3회의 load1 대기 상한을 25분으로 늘렸으나(사전 등록은 10분) 세 번 모두 대기 0초에서 시작

### 보정 run(집계 제외)

- 작은 k6 보정 3회(AFTER jar, 새 JVM): 44.48 세션/s 6 VU p95 63.9 ms, 80 세션/s p95 24 ms 오류 0건, 120 세션/s에서 세션 오류 194건/3,601세션(출력해 본 오류 표본은 모두 `LOAD_SHED` 503)
- 전체 절차 보정 2회(AFTER jar): 80/40 세션/s는 W1 p95 16 ms, 오류 0건, 150/60 세션/s는 W1 p95 20 ms, 오류 3건
- 전체 절차 보정 2회의 원자료 디렉터리는 작업 중 실수로 삭제, 위 숫자는 당시 콘솔 출력 기준(집계에 쓰지 않음)

## 결과

arm별 중앙값의 기준은 유효 run 3회(BEFORE: `b1`, `b2`, `b3r`, AFTER: `a1`, `a2`, `a3rr`), 괄호는 최솟값~최댓값

### W1 checkout(100 세션/s, 60초)

| 지표 | BEFORE | AFTER |
|---|---|---|
| 처리량(세션/s) | 100.02 (98.88~100.02) | 100.02 (100.02~100.02) |
| 세션 p50(ms) | 8 (8~8) | 7 (7~9) |
| 세션 p95(ms) | 30 (28~33) | 16 (11~18) |
| 세션 p99(ms) | 59 (44~194) | 28 (14~28) |
| 세션 오류(3회 합산) | 67/18,002 | 0/18,003 |
| 드롭 iteration, Hikari timeout | 0, 0 | 0, 0 |
| Hikari active 최대, pending 최대 | 3 (2~10), 0 (0~8) | 2 (1~3), 0 (0~0) |
| Hikari acquire 최대(ms) | 75 (61~162) | 75 (64~109) |
| 앱 CPU 평균(`process_cpu_usage`) | 12.1% (11.2~12.3) | 10.2% (9.3~11.8) |
| GC pause 합(초) | 0.160 (0.155~0.177) | 0.156 (0.129~0.190) |
| `pg_stat_database` commit 증가 | 74,179 (74,062~74,258) | 74,962 (74,886~75,216) |
| `pg_stat_database` active_time 증가(ms) | 17,994 (16,295~25,757) | 12,709 (11,964~14,154) |
| `pg_stat_database` idle_in_transaction_time 증가(ms) | 26,513 (25,544~31,176) | 19,837 (17,985~23,414) |

### W2 결제 제출(50 세션/s, 60초)

| 지표 | BEFORE | AFTER |
|---|---|---|
| 처리량(세션/s) | 50.02 (50.00~50.02) | 50.02 (50.00~50.02) |
| 세션 p50(ms) | 12 (11~12) | 12 (11~12) |
| 세션 p95(ms) | 27 (18~44) | 16 (15~17) |
| 세션 p99(ms) | 45 (29~80) | 24 (20~24) |
| 결제 제출 요청 p95(ms) | 8.3 (5.4~13.5) | 4.8 (4.6~5.0) |
| 세션 오류(3회 합산, 503 외 응답) | 0/9,002 | 0/9,002 |
| 드롭 iteration, Hikari timeout | 0, 0 | 0, 0 |
| Hikari active 최대, pending 최대 | 2 (1~2), 0 | 1 (1~1), 0 |
| 앱 CPU 평균 | 6.8% (6.5~8.1) | 6.3% (5.8~6.6) |
| `pg_stat_database` commit 증가 | 86,308 (86,166~86,662) | 87,031 (87,003~87,198) |
| `pg_stat_database` active_time 증가(ms) | 10,872 (10,589~13,468) | 10,473 (9,680~10,508) |
| `pg_stat_database` idle_in_transaction_time 증가(ms) | 14,070 (13,186~19,892) | 12,614 (11,812~13,467) |

- W2의 기대 응답 503 `PAYMENT_PROVIDER_DISABLED`는 오류가 아니므로 Prometheus 5xx 증가량(run당 약 3,100건)은 오류율에 불산입
- run `b2`, `a2` 종료 시점의 `buyer_checkout`: 두 run 모두 `PAYMENT_PENDING` 3,751건(W2 세션 수, warm-up 포함), 나머지는 `RESERVED`
  - provider 거절 뒤 checkout 상태가 `RESERVED`로 돌아가지 않고 `PAYMENT_PENDING`에 머무는 현상은 두 arm 동일(원인 분석은 이 회차 범위 밖)
  - 앱 WARN 로그는 run당 644~677건으로 두 arm 비슷, 보정 run 로그 표본의 경고는 `PaymentRecoveryScheduler` 재시도

### run별 값

load1 칸은 시작 시점과 run 중 최댓값(5초 표본), W1과 W2 칸은 처리량, 세션 p50/p95/p99(ms), 오류 순서

| run | load1 시작, 최대 | W1 | W2 | 판정 |
|---|---|---|---|---|
| `b1` BEFORE-1 | 2.61, 4.4 | 98.9, 8/33/194, 67/6,000 | 50.0, 12/44/80, 0 | 유효 |
| `a1` AFTER-1 | 4.42, 7.1 | 100.0, 9/18/28, 0/6,001 | 50.0, 12/17/24, 0 | 유효 |
| `b2` BEFORE-2 | 3.68, 5.6 | 100.0, 8/28/44, 0/6,001 | 50.0, 12/18/29, 0 | 유효 |
| `a2` AFTER-2 | 3.85, 3.8 | 100.0, 7/11/14, 0/6,001 | 50.0, 12/16/20, 0 | 유효 |
| `b3` BEFORE-3 | 2.83, 61.9 | 100.0, 7/20/36, 0/6,001 | 50.0, 37/93/151, 0 | 오염(load1 > 12), 제외 |
| `a3` AFTER-3 | 7.59, 62.6 | 92.1, 29/207/284, 470/5,995 | 50.0, 12/42/63, 0 | 오염, 제외 |
| `b3r` BEFORE-3 재실행 | 7.85, 9.3 | 100.0, 8/30/59, 0/6,001 | 50.0, 11/27/45, 0 | 유효 |
| `a3r` AFTER-3 재실행 | 3.79, 17.5 | 99.8, 21/43/104, 12/6,000 | 50.0, 13/52/97, 0 | 오염(load1 17.5), 제외 |
| `a3rr` AFTER-3 재재실행 | 4.60, 6.7 | 100.0, 7/16/28, 0/6,001 | 50.0, 11/15/24, 0 | 유효 |

- 오염 3건 모두 호스트의 다른 프로젝트 빌드(`ps`에서 `rustc`, `cargo test` 확인)가 CPU를 쓴 시각과 겹침
- `b3`는 W2 구간, `a3`는 W1 직전부터, `a3r`는 W1 구간에서 load1이 12를 넘었고 사전 등록 규칙대로 같은 순번에 재실행
- 제외한 run의 원자료는 삭제하지 않고 보관, 제외 결정은 결과 값을 보기 전에 정한 load1 기준만 사용
- 집계가 끝난 뒤 시도한 첫 `a3rr` 실행은 도구 시간 제한으로 중단, 중단 산출물은 별도 이름으로 보관하고 같은 순번을 새로 재실행

### 합격 기준 판정

| 기준 | W1 | W2 |
|---|---|---|
| 1. AFTER p95 중앙값 ≤ 1.10 × BEFORE p95 중앙값 | 16 ≤ 33.0(BEFORE 30), 통과, 비율 0.53 | 16 ≤ 29.7(BEFORE 27), 통과, 비율 0.59 |
| 2. AFTER 오류율 ≤ BEFORE 오류율 | 0/18,003 ≤ 67/18,002, 통과 | 0/9,002 ≤ 0/9,002, 통과 |
| 3. 드롭 iteration 0건, Hikari timeout 0건 | 통과 | 통과 |

- 결론: 사전 등록 기준 3개 모두 통과, 전체 판정 통과
- 통과의 의미는 "이번 부하 수준과 경로에서 AFTER가 BEFORE 대비 회귀 기준 안"이며 AFTER가 빨라졌다는 주장 0건

### 결과를 읽을 때 주의할 점

- AFTER 중앙값이 BEFORE보다 낮게 나왔으나 개선 근거로 쓰지 않는 이유
  - BEFORE 첫 run `b1`의 W1에서 오류 67건, Hikari active 최대 10(풀 최대치 근방), pending 최대 8, p99 194 ms
  - `b1`은 시퀀스의 첫 run이고 BEFORE의 `b2`, `b3r`과 AFTER 유효 run 3회에서는 같은 현상 0건
- 보조 run(역순 순서)이 같은 현상을 반대 arm에서 재현
  - AFTER를 첫 번째, BEFORE를 두 번째로 실행한 쌍 `s4`: AFTER W1 p95 42.7 ms, 오류 95/6,001, p99 222 ms, BEFORE W1 p95 29 ms, 오류 0/6,001, W2 p95는 AFTER 25 ms, BEFORE 16 ms
  - 두 run 모두 run 중 load1 최댓값이 12.31, 12.03으로 오염 기준(12)을 근소하게 넘어 집계에서 제외
  - 쌍에서 먼저 실행한 arm이 불리했다는 관찰, arm 효과와 순서 효과의 분리 불가
- BEFORE 3회 사이 W1 p95 범위(28~33 ms), W2 p95 범위(18~44 ms)와 AFTER 범위(11~18, 15~17 ms)가 W1에서는 겹치지 않고 W2에서는 겹침
  - W2의 BEFORE 44 ms는 `b1`(위 첫 run 현상과 같은 run)
- 두 arm 차이는 #1402~#1406 5건의 합이며 이 값에서 cutover 단독 효과 분리 불가

## GUI 증거

- Grafana 12.1.1 + 공식 image renderer, 단일 패널 대시보드(`checkout/payment request p95`), 2026-12-17 16:28:27~16:38:22 UTC, 1600×720
  - 구간: 앞쪽이 `b2`(BEFORE-2, 16:28:27~16:33:24), 뒤쪽이 `a2`(AFTER-2, 16:33:24~16:38:22), 두 run 모두 load1 최대 6 미만인 유효 run
  - 쿼리: `1000 * histogram_quantile(0.95, sum by (le, uri) (rate(http_server_requests_seconds_bucket{uri=~".*cart/checkout|.*checkouts/.*/payment|.*cart/items.*"}[30s])))`
  - 보는 법: 초록 선이 `cart/checkout` 요청 p95(ms), 파랑이 결제 제출, 노랑이 장바구니 항목 PUT, 선이 끊긴 구간은 요청이 없는 시간(k6 setup, 단계 사이, 컨테이너 교체)
  - 캡처 sha256 `4a8fe95f313f8873b753b4c3fe296901ceda6b4459b586d33fdcf7b194684538`, `evidence-check.py` 통과
  - 이 PNG는 로컬에만 있고 이 커밋에 포함하지 않음, PR을 열 때 `load-tests/evidence/publish.sh`로 게시하고 URL을 본문에 추가
- 같은 시간 범위의 기존 `atlas-capacity` 대시보드 panel 2(`Latency p95 / p99 by route`)도 캡처했으나 가입, 인증 등 route가 한 화면에 섞여 판독이 어려워 게시 대상에서 제외
- Prometheus와 Grafana는 `compose.yaml` observability 프로필 재사용, 기동 비용 약 6초

## 한계

- provider 호출 0건이므로 process manager가 바꾼 order, checkout, refund 결과 반영 경로는 부하 경로 밖
  - 그 경로의 성능과 정합성은 이 문서의 근거 범위 밖
- 이번 비교가 측정한 것은 checkout 준비 경로와 AFTER 쪽 scheduler 5종의 polling 비용, 이 비용이 지연에 보이는 변화는 관찰되지 않았으나 p95 1.10배 기준은 run 간 분산(BEFORE W1 28~33 ms)에 비해 좁은 판별력
- 앱 CPU 평균 10~12%(4 CPU 한도), W2 6~7%로 포화 부하 아님, 최대 처리량 주장 0건
- arm 사이에 #1402~#1406 5건이 모두 들어 있어 cutover 단독 효과 분리 불가
- 각 쌍에서 BEFORE를 먼저 실행하는 순서를 3회 반복했고 첫 run 현상(`b1` 오류 67건)이 순서 효과인지 arm 효과인지 이 설계로는 분리 불가
  - 역순 보조 쌍은 load1이 오염 기준을 근소하게 넘어 집계 제외, 순서 효과를 설명하는 정황으로만 사용
- 3회 반복, 단일 호스트, 외부 프로세스 부하가 run 3건을 오염시켜 재실행 3회 추가
- DB, 풀, 앱 지표의 창에 k6 `setup()` 약 28초가 포함(두 arm 동일), `pg_stat_database` 값은 run 전체의 DB 시간이며 요청별 transaction 시간이 아님
- `pg_stat_activity` 1초 표본의 최대 transaction 경과 시간은 run 사이 편차가 커서(유효 run 66~1,469 ms) 비교 지표에서 제외
- 사전 등록 하네스 변경 환경 변수 개수 정정(위 정정 절)

## 재현

일회용 구동 스크립트는 저장소에 올리지 않았으므로 아래 내용이 재현 정보의 전부다.

```sh
# 두 jar: 각 커밋에서 JDK 25로 빌드
git worktree add --detach <before-dir> b2525611
./gradlew :Atlas-application:bootJar -x test        # b2525611, 39ef6f57 각각

# 스택: compose.yaml observability, loadtest 프로필 + override(application 이미지는 Dockerfile 고정 digest의 eclipse-temurin:25-jre, jar 마운트)
#   postgres cpus 3 / 3 GiB, application cpus 4 / 2 GiB, k6 cpus 2
#   application 환경 변수: JAVA_TOOL_OPTIONS="-Xms1g -Xmx1g -XX:+UseG1GC", ATLAS_AUTH_THROTTLE_ORIGIN_LIMIT=100000,
#   ATLAS_CHECKOUT_BUYER_LIMIT_OPEN_CHECKOUTS=500, _RESERVED_UNITS=100000, _SKU_HOLD_BUDGET=PT24H, _CANCELLED_HOLD_BUDGET=PT1M
#   BEFORE만: ATLAS_{CHECKOUT,ORDER,REFUND}_PAYMENT_PROCESS_ENABLED=false
# run마다 application, postgres, mailpit 컨테이너와 postgres 볼륨 새로 생성, Prometheus는 전 구간 유지

# W1 (warm-up은 DURATION=20s)
k6 run -e BASE_URL=http://application:8080 -e RUN_ID=<고유> -e DURATION=60s -e SESSION_RATE_NUMERATOR=100 \
  -e SESSION_RATE_TIME_UNIT=1s -e FIXED_VUS=24 -e PROFILE=one-seller -e PAYMENT_MODE=checkout-only \
  -e UNIT_PRICE_WON=100 -e SUMMARY_FILE=<요약.json> --summary-export <k6요약.json> load-tests/buyer-checkout.js
# W2: 위 스크립트 사본에 아래 4곳을 바꾼 파일, -e PAYMENT_MODE=payment-submit-disabled -e EXPECTED_SUBMIT_STATUS=503
#     -e SESSION_RATE_NUMERATOR=50 (warm-up은 DURATION=15s)
```

- W2 스크립트의 `buyer-checkout.js` 대비 변경(전체 diff)
  - `lib/auth.js` import를 컨테이너 절대 경로로 변경
  - 허용 `PAYMENT_MODE`에 `payment-submit-disabled` 추가
  - 세션 안에서 checkout 응답 검증 뒤 `POST /api/checkouts/{id}/payment` 1회를 보내고 응답 상태가 `EXPECTED_SUBMIT_STATUS`와 다르면 `failed('payment_submit_status')`, 응답 시간을 `payment_submit_duration` Trend로 기록
  - `handleSummary`에 `paymentSubmitLatencyMs`(p50, p95, p99) 추가
- 측정 규칙: `measure-lock.sh acquire LoadEvidence 150`, 스택 기동 전 `guard`, 각 run 시작 전 호스트 load1 8 미만, run 순서와 run 로그는 로컬 `run-all.log`
- 문서 검사: `python3 .omp/scripts/doc-style.py --base origin/main --head HEAD`

## 검증 상태

- 실행한 비교: BEFORE, AFTER 각 유효 run 3회(오염 3건 제외, 재실행 3회), W1·W2 workload 2종, 합격 기준 3개 모두 통과
- 측정 범위: provider 호출 0건, checkout 준비 경로와 scheduler polling 비용만, process manager 결과 반영 경로는 범위 밖
- 해석 범위: 회귀 기준 통과만 주장, 개선 효과 0건 주장, 순서 효과와 5건 병합 혼재로 cutover 단독 효과 분리 불가
- GUI 증거: Grafana 단일 패널 캡처 1장(로컬 파일), 게시는 PR 단계의 `publish.sh`
- 원자료: 로컬에만 보관(k6 요약 JSON, `pg_stat_database` 스냅샷, Prometheus 질의 결과), 이 문서의 표가 숫자의 정본
