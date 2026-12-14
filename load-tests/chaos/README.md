> RETIRED: PayPal stub removed. Use the real PayPal sandbox; this document records stub-era measurements and cannot be rerun as written. See [REAL_PROVIDER](../../REAL_PROVIDER.md)

# 2-instance SLO·장애 matrix 하네스

- 목적: 단일 호스트 탐색 실험(EXP-070, EXP-071, EXP-118, EXP-136)을 반복 가능한 2-instance 신뢰성 하네스로 전환
- 범위: 앱 JVM 2대, 위치 서비스 JVM 2대, PostgreSQL 3개, Redis 1개, PayPal stub 1개
- 판정: 장애 시나리오마다 불변식 4종과 SLO 지표를 자동 계산
- 제외: 운영 SLO 승인, 다중 호스트, 실제 PayPal Sandbox, PR CI

## 구성

```text
host 127.0.0.1                    Docker (compose project atlas-chaos)
  app-a :18881  mgmt :18891        order-postgres        :18732
  app-b :18882  mgmt :18892        location-postgres-a   :18733
  location-a    :18690             location-postgres-b   :18734
  location-b    :18691             redis                 :18739
  paypal_stub   :18799             mailpit               :18725/18726
  probe.py (canary checkout)       prometheus            :18790
  k6 checkout.js                   pg/redis exporters    18791~18794
```

- 앱·위치 서비스: 호스트 JVM. `PayPalProperties.validateBaseUrl()`의 loopback 주소만 허용 조건이라 컨테이너 이름 기반 URL 사용 불가
- 앱 2대: 같은 `order-postgres` 공유. 위치 서비스: location별 DB 소유
- `prometheus/prometheus.yml`: 앱 2대의 `/actuator/prometheus`, PostgreSQL 3개, Redis를 2초 간격 scrape
- 모든 컨테이너에 `atlasexp=atlas-chaos` 라벨. 다른 측정 스택과의 겹침은 `measure-lock.sh status`로 확인

## 실행

```bash
# JDK 25: JDK25_HOME, 25 버전 JAVA_HOME, java_home, brew openjdk@25 순서
load-tests/chaos/stack.sh prepare          # jar 빌드, 잠금 불필요
load-tests/chaos/run.sh baseline           # 기준선 1회(control 120초, 2/s, VU 8), 약 3분
load-tests/chaos/run.sh matrix             # 전체 장애 8종, 약 15분
load-tests/chaos/run.sh matrix db-stop,redis-stop
```

- `run.sh`: 준비·빌드 뒤 호스트 측정 잠금(`measure-lock.sh acquire chaos-954 40`) 획득, 종료 시 해제
- 결과 경로: `$ATLAS_LOCAL/cache/chaos/results/<timestamp>-<mode>/`
  - `report.md`: 집계 표와 판정
  - `report.json`: 시나리오별 원자료
  - `<scenario>/summary.json`: k6 요약
  - `<scenario>/probe/timeline.jsonl`: canary 체크아웃 3초 간격 시계열
  - `<scenario>/scenario.json`: 해당 시나리오의 audit, SLO, Prometheus 값
- `KEEP_STACK=1`: 종료 시 스택 보존. 디버깅 뒤 `stack.sh down`으로 정리
- 비밀: 실행마다 생성해 `$ATLAS_LOCAL/cache/chaos/state.env`(0600)에만 저장, 저장소 미포함

## 장애 matrix

| 시나리오 | 주입 | 고정 길이 | 관측 지점 |
|---|---|---|---|
| `control` | 미주입 | 10초 표시 구간 | 기준선 p95/p99, 오류율 |
| `db-stop` | `compose stop -t 2 order-postgres` 뒤 start | 10초 | DB 정지 중 5xx, 재기동 뒤 결제·예약 수렴 |
| `db-restart` | `compose restart -t 5 order-postgres` | 8초 | 계획된 재시작의 연결 단절과 수렴 |
| `redis-stop` | redis stop 뒤 start | 10초 | admission gate breaker의 fail-open |
| `redis-restart` | redis restart | 8초 | 게이트 재연결 |
| `paypal-timeout` | stub authorize/capture 12초 지연 | 14초 | provider read timeout, 복구 worker 재시도 |
| `paypal-5xx` | stub authorize/capture 500 | 10초 | provider 오류의 구매자 노출 |
| `rolling-restart` | app-a 재기동·health 확인 뒤 app-b | 가변(약 60초) | 한 인스턴스씩 내려도 다른 인스턴스가 수용 |

- 위치 서비스: 재기동 미포함, `location-b` 장애는 `load-tests/fault-injection` 범위
- 시나리오마다 새 SKU 생성, location A/B 교대 사용. matrix 전체에서 두 위치 서비스 모두 사용
- SKU, 구매자, canary 구매자: 실행 태그로 구분, audit은 `buyer_ref`와 `created_at`으로 이번 시나리오 행만 집계

## 불변식

`audit.py`: 시나리오 종료와 수렴 대기 뒤 계산, 값 0이면 통과

| 이름 | 정의 |
|---|---|
| `oversell` | location 재고 `initial = available + reserved + claimed`, `available >= 0`, SKU별 `reserved`·`claimed`가 예약 행 합계와 일치 |
| `duplicate_payment` | PAID checkout당 CAPTURED attempt 1, capture id 1, journal 1, 차변=대변, money effect = PAID 수. 같은 request-id 재호출은 멱등 재시도로 별도 보고 |
| `reservation_converged` | PAID checkout의 모든 주문에 workflow 1건 CLAIMED, location command 1건 CLAIMED, 원격 예약 존재·CLAIMED, 주문 없음 0 |
| `duplicate_remote` | 주문당 location 예약 1건, workflow당 원격 예약 id 1개 |
| `stuck_workflow` | PENDING, RETRY_PENDING, COMPENSATING, COMPENSATION_REQUIRED, CANCEL_PENDING 잔존 0 |
| `payment_effects` | stub money effect 수 = PAID checkout 수 (빠진 provider 결과 탐지) |

- 수렴 대기: PAID checkout의 attempt, workflow, journal이 정상이 될 때까지 2초 간격 poll, 최대 90초
- 판정: 모든 불변식 0 그리고 canary 복구 60초 이내

## SLO 지표

`checkout.js`: 구매자 1명을 VU 1개에 고정, 다음 한 세션 반복

1. cart clear, SKU 1개 담기
2. checkout 생성
3. `POST /api/checkouts/{id}/payment`
4. 결제 승인 return을 **다른 인스턴스**로 전송
5. `GET /api/checkouts/{id}` poll로 `PAID` 확인 (최대 30초)

- 지표: end-to-end p50/p95/p99(ms), 세션 오류율, 완료율(계획 대비), HTTP 요청 실패율, dropped iterations
- 구간: `warmup`(장애 전), `fault`(주입 중), `recovery`(해제 뒤 20초), `after`(그 뒤)
- k6: 구간별 custom Trend/Counter 기록, tag submetric export 미의존
- 복구 시간: canary `probe.py`가 장애 해제 뒤 연속 2회 성공한 첫 시각 - 해제 시각. 3초 간격이므로 해상도 3초
  - fault end 정의: DB·Redis는 재기동 뒤 연결 수용 시점, PayPal은 주입 해제 시점, rolling restart는 두 앱 health 복귀 시점
  - rolling restart의 개별 인스턴스 다운타임: 복구 시간이 아닌 fault 구간 오류율로 판독
- SLO 목표: 하네스 판정값이 아닌 보고서의 비교 기준. 운영 승인 값 아님

### Prometheus

`promql.json`의 쿼리: 시나리오 구간 `query_range` 조회, max/min/last 기록

| 이름 | 의미 |
|---|---|
| `app_rps`, `app_5xx_per_s`, `app_p95_ms` | 앱 처리율, 5xx, HTTP p95 |
| `hikari_pending`, `hikari_timeouts` | DB 정지 중 커넥션 대기·타임아웃 |
| `pg_active`, `pg_backends`, `pg_longest_tx_s`, `pg_up` | `pg_stat_activity` 기반 적체와 DB 생존 |
| `redis_ops_per_s`, `redis_clients`, `redis_up` | admission gate 호출과 Redis 생존 |

- `pg_stat_activity` 상태 분포, 2초 초과 active 쿼리, 최장 쿼리 시간: 시나리오 전, 장애 중, 수렴 뒤 `psql` 직접 3회 snapshot, DB 정지 중 `unreachable` 기록

## 결과 해석

- `PASS`: 불변식과 복구 시간만 의미, `fault` 구간 오류율이 높아도 정합성 유지 시 통과
- `completion`: k6가 시작한 세션 중 PAID 도달 비율. `plannedRate`: `rate × duration` 대비 완료율
- `droppedIterations`: VU가 장애로 막혀 k6가 계획 도착률을 못 채운 수, 0이 아니면 부하가 계획보다 약한 상태
- `host.loadBefore/After`·`contaminated` 동시 확인. load1 12 초과 또는 다른 `atlasexp` 라벨 시 오염 표시 후 재실행

## 한계

- 단일 호스트, loopback 네트워크, 같은 커널: 다중 호스트 네트워크 분리와 실제 replica failover는 범위 밖
- PayPal stub: 성공, timeout, 5xx만 재현, 실제 PayPal 멱등과 샌드박스 동작, 금전 효과는 `PayPal-Request-Id` 멱등 가정에 의존
- 시나리오마다 1회 실행: 오류율과 복구 시간의 분산에는 반복 실행 요구
- rolling restart: k6 VU 절반이 재기동 중 인스턴스로 계속 요청. 로드밸런서 제거·drain 미재현
- 위치 서비스 장애, 네트워크 지연, 손실, DB crash recovery: `load-tests/fault-injection` 담당
- PR CI 미실행. 수동 workflow는 GitHub runner CPU·메모리가 달라 로컬 수치와 비교 불가

## 파일

| 파일 | 역할 |
|---|---|
| `compose.yaml` | PostgreSQL 3, Redis, Mailpit, exporter, Prometheus |
| `prometheus/prometheus.yml` | 앱 2대, DB 3개, Redis scrape |
| `stack.sh` | jar 빌드, 스택 기동·종료, 앱 재기동, 서비스 stop/start |
| `paypal_stub.py` | PayPal·BOK ECOS stub, `/__admin/fault` 주입, `/__stats` 계수 |
| `checkout.js` | k6 체크아웃 시나리오, 구간별 지표 |
| `probe.py` | canary 체크아웃, 복구 시각 측정 |
| `audit.py` | 불변식 SQL과 판정 |
| `slo.py` | k6 요약·시계열 → SLO 표 |
| `matrix.py` | 시나리오 실행, 장애 주입, 리포트 |
| `run.sh` | 잠금 획득, 준비, 실행, 정리 |
| `promql.json` | Prometheus 쿼리와 집계 방식 |
| `EXAMPLE-REPORT.md` | 리포트 형식 예시(EXP-146 실제 기준선 실행, 운영 SLO 승인 값 아님) |

## 재사용

- 새 장애: `matrix.py`의 `SCENARIOS` 항목과 `inject()` 분기 추가. 불변식은 그대로 사용
- 다른 부하: `checkout.js` 복사 대신 `RATE`, `VUS`, `DURATION`, `POLL_TIMEOUT_MS` 변경
- 결과 원자료: 저장소 미포함. `report.md`의 집계 표와 `EXAMPLE-REPORT.md`만 근거로 유지
