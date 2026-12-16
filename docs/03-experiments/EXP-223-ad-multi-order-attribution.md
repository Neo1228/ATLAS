# EXP-223 다주문 광고 전환의 귀속·보정 대조와 잠금 비용

- 상태: 빌드, 단위 및 구조 검사, PostgreSQL·Redis 통합, Grafana 정확성 검증 통과. 사전 등록 부하 미실행
- 작성: 2026-12-16, [#1338](https://github.com/Neo1228/ATLAS/issues/1338), [구현 계획과 판정표](../plans/issue-1338-ad-multi-order-attribution.md), [운영 절차](../operations-guide.md)
- 변경 근거: [FR-028~030](../01-requirements/requirements-index.md), [ADR-0175](../02-decisions/adr/ADR-0175-ad-click-attribution-token-reconciliation.md), [ADR-0183](../02-decisions/adr/ADR-0183-ad-conversion-refund-adjustment.md), [ADR-0186](../02-decisions/adr/ADR-0186-ad-dispute-allocation-and-daily-snapshot.md)

[EXP-198](EXP-198-ad-click-token-reconciliation.md)과 [EXP-205](EXP-205-ad-conversion-adjustment.md)는 같은 토큰에 결제 주문이 여러 건 연결된 경우를 대조하지 않았다.

## 문제와 가설

광고 성과에 합산한 주문과 환불 때 차감할 주문이 어긋날 위험이 있다. 기준 코드 `5d9d63ac`의 자동 대조는 여러 주문을 더해도 첫 주문 ID만 남긴다. 명시 요청과 보정은 한 주문을 조회한다. 실제 발생 빈도나 운영 손실액은 모른다.

같은 광고의 주문 A·B가 보이면 기존 자동 경로만 B까지 합산한다는 가설이다. 예약을 잠그기 전 첫 조회는 대기 중 들어온 결제나 클릭을 놓칠 위험이 있다. 잠금 뒤 단일 토큰 재조회로 정확도를 높인다면 그 응답 비용을 별도로 확인한다.

- 대조군 A `legacy`: 명시 경로의 지정 주문 합계, 자동 경로의 기존 다주문 합계
- 실험군 B `single-order`: 예약 잠금 뒤 최신 클릭과 적격 주문 재조회, 결제 기준 시각·UUID 문자열 순으로 첫 주문의 적격 항목 저장, 요청 주문 불일치 409

두 조건에는 계측, 클릭 잠금, 재전송 처리가 공통으로 들어 있다. 변경 전 바이너리와의 절대 성능 비교가 아니다. 전환 확정 뒤 들어온 주문은 선택을 바꾸지 않는다. 반복 구매 전체를 집계해야 한다면 후보를 기각하고 다중 주문 원장과 주문별 손실 상한을 설계한다.

## 고정 입력과 독립 판정

아래는 모두 **추정 실험 조건과 기대값**이다. 외부 결제는 호출하지 않는다. 실제 광고 서비스로 입찰, 낙찰, 노출, 클릭을 만들며 각 주문은 별개 checkout의 결제 완료 DB 상태부터 시작한다. 따라서 실제 결제 승인부터 이벤트 생성까지의 경과 시간은 측정하지 않는다.

1. 공통 입력: UTC 2026-12-01 00:00:00에 1원 과금 노출과 클릭 순차 접수. 같은 토큰에 A(1초 뒤 10,000원 × 2 + 5,000원), B(2초 뒤 7,000원), 다른 판매자 D(8,000원) 연결
2. 전환 판정: B 명시 요청 409, 별개 입찰로 실행한 A 명시·자동 경로는 각각 2개 항목과 25,000,000,000 micro-won 저장
3. 보정 판정: B 전액 환불, A 보류 환불, 미확정 분쟁의 순액 변화 0원, A 첫 SKU 한 개 환불 완료 시 15,000원, 확정 분쟁 3,000원의 항목별 배분 2,000원, 1,000원과 최종 12,000원
4. 뒤늦은 환불: 확정 분쟁의 이전 배분과 재계산 결과가 다를 때 `ALLOCATION_DRIFT` 보류, 임의 재배분 0건

부하는 A와 B만 사용하고 주문·항목 ID, 출처별 음수 전표, 원 전환과 순액, 광고주 통계 응답을 독립 기대값과 비교한다. 순액이 같더라도 차감 출처가 다르면 실패로 판정하고, 마감 뒤 스냅숏의 불변은 별도로 확인한다.

`purchase_order.updated_at`은 결제 원천의 불변 시각이 아니다. 운영 복구·배송 경로에서 값이 달라지는지 확인하기 전에는 후보를 채택하지 않는다.

[통합 시험](../../Atlas-application/src/test/java/com/atlas/ad/AdAttributionRaceIntegrationTest.java)은 경합 중 주문 커밋, 뒤늦은 주문, 시간 경계, 만료, 재전송, 두 번째 항목 오류, 잠금 초과, 컨텍스트 재생성, 과거 혼합 행을 다룬다. [단위 시험](../../Atlas-ad/src/test/java/com/atlas/ad/service/impl/AdAttributionSelectionTest.java)은 순서, 동률, 곱셈과 덧셈 오버플로를 분리한다.

## 환경과 실행

[계획의 실행 명령](../plans/issue-1338-ad-multi-order-attribution.md#실행-명령과-산출물) 순서로 진행한다. 합성 부하는 기본 비활성이다. JDK 25, PostgreSQL 18.6 Testcontainers, Hikari 상한 32, 스케줄러, 빈도 제한, 외부 결제 중지, 고정 Clock, 예약 TTL 300,000ms, 입찰 기한 10,000ms를 양쪽에 똑같이 적용한다. Redis 7.4는 기존 통합 시험에만 필요하다.

부하는 Docker가 있는 로컬에서만 빈 출력 디렉터리로 실행한다. 기존 CSV 덮어쓰기나 원격 서버·운영 DB 연결은 금지한다. Testcontainers 기동 직전 저장소의 실험 잠금과 `measure-lock.sh guard <tag>` 종료코드 0 확인이 필요하다.

```bash
set -euo pipefail
export JAVA_HOME=/opt/homebrew/opt/openjdk@25
export ATLAS_TEST_FORKS=1
unset ATLAS_TEST_SHARD ATLAS_DB_SLOW_QUERY_THRESHOLD_MS
source load-tests/lib/atlas-local.sh
export ATLAS_OUT="$ATLAS_LOCAL/out/issue-1338/$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$ATLAS_OUT"
git rev-parse HEAD > "$ATLAS_OUT/revision.txt"
"$JAVA_HOME/bin/java" -version > "$ATLAS_OUT/jdk.txt" 2>&1
docker info --format '{{.ServerVersion}} {{.NCPU}} {{.MemTotal}}' > "$ATLAS_OUT/docker.txt"
ATLAS_1338_LOAD=1 ./gradlew :Atlas-application:test --rerun-tasks \
  --tests 'com.atlas.ad.AdAttributionLoadTest' --console=plain | tee "$ATLAS_OUT/load.log"
```

### 표본과 순서

[부하 시험](../../Atlas-application/src/test/java/com/atlas/ad/AdAttributionLoadTest.java)은 AB, BA, AB, BA 4쌍을 만든다. 위치마다 별도 DB 복제본과 새 앱 컨텍스트를 사용한다. JVM과 PostgreSQL 서버는 공유하므로 완전 독립 시행으로 보지 않는다.

- 조건당 주문 밀도: 1, 2, 20건, 무매칭(8일 경과)
- 명시 요청 스레드: 1·8개, 조건별 100입찰 웜업 제외 후 100입찰씩 10회
- 묶음 구성: 80건 명시 요청 완료 뒤 나머지 20건 자동 대조 1회, 무매칭 100건 전부 자동 대조
- 동일 예약 경합: 별도 입찰과 연결 2개로 명시 선점·자동 선점 각 100회, `pg_blocking_pids`로 실제 대기 확인, 확인 실패 회차는 미완료
- 외부 변수: 호스트, VM, 컨테이너 CPU/메모리 한도, 백그라운드 작업, 캐시, 체크포인트, 측정 중 GC와 생성기 포화. 다른 실험과 겹친 쌍은 무효

자동 호출 1회의 시간을 여러 독립 지연 표본으로 복제하지 않는다. 자동은 단일 작업자이며 스레드 수에 따른 자동 처리량 비교가 아니다. 선점 호출 지연은 외부 커밋 대기를 제외하므로 경합 지연과 밀도별 지연은 따로 보고한다. 주문 번호는 논리 입력에서 유도하며 CSV에 무작위 입찰·항목 ID와 토큰 원문을 넣지 않는다.

[S0/P0 트래픽 인벤토리](traffic-scenario-inventory.md)에 기록했다. 완료 뒤 다음 작업을 보내는 시험이라 운영 용량을 근거로 삼지 않는다.

### 산출물과 판정

| 파일 | 읽는 법 |
|---|---|
| `cases.csv` | 쌍, 위치, 시나리오, 입력 해시별 주문, 항목, 금액, 과금, 종료 대조. 기존 자동 반례는 `canonical=false`, `expected_outcome=true` |
| `timings.csv` | 호출별 지연(ns), 실행 스레드 SQL 문 수, 결과. 테스트 데이터 준비와 판정 쿼리 제외 |
| `summary.csv` | 성공 호출 최근접 순위 p50, p95, p99, 전체 오류, 미완료, 락 대기, 보유 추정 합, 그룹별 GC 시간 |
| `pairs.csv` | 단일 주문 명시 요청의 스레드 수별 p95와 후보/기준 비율. 4쌍 중 3쌍 이상 1.20 초과 시 비용 경보(추정 기준) |

잠금 대기는 SQL 왕복을 포함하고 보유는 트랜잭션 종료 콜백까지의 추정치다. 같은 트랜잭션의 보유 구간은 서로 겹치므로 합계는 실제 경과 시간과 다르다. 대조군 반례가 기대대로 나타나도 후보 채택 근거로 세지 않는다.

한 쌍이라도 입력이 다르거나 후보의 금액, 소속, 전표 오류, 미완료, 예상 밖 거절, 5xx가 있으면 채택을 보류한다. 실행이 중단된 CSV는 증거로 채택하지 않는다. 비용 경보 시 대표 SQL의 `EXPLAIN (ANALYZE, BUFFERS)`와 락 보유 구간을 비교한 뒤 재설계한다. 4쌍은 탐색용이며 개선률, 운영 용량의 근거가 아니다. [실험 점검표](experiment-checklist.md)의 독립 반복, 생성기 분리, 표본 조건을 충족하기 전에는 절대 성능을 주장하지 않는다.

## 다주문 귀속의 GUI 검증 절차

이 절은 부하 시험과 분리한 정확성 검증이다. 그래프는 처리 건수·금액의 변화를 확인하는 용도다. 다른 주문 항목이 섞이지 않았는지와 차감 전표의 출처는 같은 실행의 PostgreSQL 조회로 확인해야 한다.

1. 격리 조건: 저장소 잠금과 guard 확인, 실행 전용 PostgreSQL 및 앱, `ATLAS_AD_ATTRIBUTION_MODE=single-order`, 외부 결제 비활성
2. 기준 표본: Prometheus의 신규 앱 표본과 Grafana datasource 연결 확인, 새 전환·보정이 없는 시점의 첫 표본 보관
3. 실제 전환: 광고 HTTP로 입찰, 낙찰, 노출, 클릭 순서 실행. 같은 토큰에서 서로 다른 checkout의 결제 완료 A와 B를 주입한 뒤 앱의 자동 전환 대조 결과 검증
4. 실제 보정: B 전액 환불, A의 `PENDING` 환불과 `HOLD` 분쟁에서 보정 0건 확인. A의 `COMPLETED` 전환 뒤 환불 1개, `POSTED` 분쟁 뒤 항목별 차감 2개 추가 검증
5. 독립 판정: 선택 주문 A의 항목 2개와 과금 1건, 원 전환 25,000원 및 순액 12,000원, B 출처 0건, 출처별 합계와 재대조 멱등성 확인

결제와 환불 입력은 테스트 데이터다. 실제 PayPal 호출은 하지 않으며 광고 이벤트와 보정 전표는 앱만 기록한다. `AdServingIntegrationTest`와 `AdAttributionRaceIntegrationTest`의 Redis·PostgreSQL 회귀 시험은 별개이며 그래프로 대체하지 않는다.

| 화면 | 실제 시계열과 범위 |
|---|---|
| 전환 금액 | `atlas_ad_conversion_value_micros_total`의 원자료. 초기 0에서 25,000,000,000 micro-won(25,000원) 증가, `atlas_ad_attribution_decision_total{path="automatic",outcome="accepted"}`의 1건과 대조 |
| 차감 전표 | `atlas_ad_conversion_adjustment_total{type="RETRACT"}`의 0, 1, 3 변화. 이미 반영된 전표를 다시 세지 않도록 같은 실행의 DB 합계 대조 |

시계열은 실제 표본의 첫 시각과 마지막 시각을 epoch 밀리초로 고정한다. 확정 단계 사이에 scrape가 들어왔는지 확인한 뒤 공식 [Grafana 렌더러](../../load-tests/evidence/render-panel.sh)로 캡처한다. 짧은 검증에서는 `rate` 대신 누적값을 본다. 0 계열만 남거나 구간이 비면 게시 근거로 쓰지 않는다.

이미지는 실제 수치와 축 단위를 확인한 뒤 보관한다. 주문 ID, 사용자 정보, 토큰, 내부 주소가 보이면 원본을 게시하지 않는다. 게시용 캡션에는 실행 조건, 절대 시각 범위, 읽는 법, 산출물의 SHA-256을 남긴다. 성능 개선, 장기 부하, 운영 발생률은 이 화면으로 주장하지 않는다.

## 로컬 검증 결과

대상 커밋 `8428c95dbedb51709d0b1f364b695dfb5d3e32ea`, 실행일 2026-12-16, JDK 25.0.5.1. Gradle offline에 최대 작업자 2개와 테스트 fork 1개를 사용했다. 결과에는 실제 테스트 컨테이너나 외부 결제 호출이 없다. 로컬 검증 회차 `verification-20261216T112317Z`에는 명령별 종료코드, Gradle 로그, 테스트 XML 집계를 보관했다. 재실행 산출물은 `ATLAS_LOCAL`의 `out/issue-1338` 아래에 둔다.

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@25 ATLAS_TEST_FORKS=1
unset ATLAS_TEST_SHARD ATLAS_1338_LOAD
./gradlew --offline --no-daemon --max-workers=2 \
  :Atlas-ad:check :Atlas-application:bootJar :Atlas-application:testClasses \
  :Atlas-application:checkstyleMain :Atlas-application:checkstyleTest --console=plain
./gradlew --offline --no-daemon --max-workers=2 :Atlas-application:test --console=plain \
  --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.ModularDataOwnershipTest' \
  --tests 'com.atlas.PackageLayoutRulesTest' \
  --tests 'com.atlas.application.config.ConfigEnvVarReachabilityTest' \
  --tests 'com.atlas.application.service.AdConversionSchedulerTest'
docker compose --profile observability --profile loadtest --profile edge-cache config --quiet
```

| 검증 | 종료코드 | 결과 |
|---|---:|---|
| Gradle 빌드와 Checkstyle | 0 | 광고 단위 테스트 9건, 실패, 오류, 건너뛴 사례 각각 0건, bootJar 생성과 통합 테스트 코드 컴파일 |
| Gradle 선택 테스트 | 0 | 모듈·테이블 소유권, 패키지 배치, 설정 키와 스케줄러 37건. 실패, 오류, 건너뛴 사례 각각 0건 |
| Compose 설정 | 0 | 설정 구문 확인, `ATLAS_AD_ATTRIBUTION_MODE`의 `legacy`, `single-order`, `pause`와 빈 값 전달 대조 |
| 저장소의 `measure-lock.sh guard issue-1338` | 6 | 실험 잠금 소유자가 아닌 기존 PostgreSQL Testcontainers 컨테이너 감지. 새 컨테이너 미기동 |

### PostgreSQL·Redis 통합 검증

대상 커밋 `07683d36c4ece4cd7fbd992d8222a110b8713cca`, 2026-12-16 13:09:53~13:10:26 UTC. JDK 25.0.5.1, PostgreSQL 18.6, Redis 7.4, 작업자 최대 2개, 테스트 fork 1개. 앞선 guard 차단과 다른 회차다. 다른 실험이 없는 상태에서 저장소 잠금을 잡은 뒤 실제 Docker guard 종료코드 0을 확인했다.

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@25 ATLAS_TEST_FORKS=1
unset ATLAS_TEST_SHARD ATLAS_1338_LOAD
timeout 270 ./gradlew --offline --no-daemon --max-workers=2 :Atlas-application:test --console=plain \
  --tests com.atlas.ad.AdServingIntegrationTest \
  --tests com.atlas.ad.AdAttributionRaceIntegrationTest \
  --tests com.atlas.application.provider.ad.RedisAdFrequencyCapTest
```

종료코드는 0이다. Gradle의 JUnit XML에 기록된 실행은 41건이고, 실패, 오류, 건너뛴 사례는 각각 0건이다.

| 검증 | 실행 | 확인 내용 |
|---|---:|---|
| `AdServingIntegrationTest` | 17건 | 기존 귀속·차감 동작과 Redis 빈도 제한 |
| `AdAttributionRaceIntegrationTest` | 20건 | 명시·자동 귀속, 실제 예약 잠금과 대기, 잠금 초과 뒤 재시도, 항목 삽입 실패 뒤 롤백, 앱 컨텍스트 재생성 뒤 재전송 |
| `RedisAdFrequencyCapTest` | 4건 | Redis 빈도 제한과 연결 실패 정책 |

### 실제 Grafana 화면과 원자료 대조

대상 커밋 `07683d36c4ece4cd7fbd992d8222a110b8713cca`의 앱과 PostgreSQL을 격리하고 `single-order`를 한 차례 검증했다. 기존 예약과 자료가 없는 DB에서 시작했다.

실제 광고 API로 입찰, 낙찰, 노출, 클릭을 만들었다. A와 B의 결제 완료 행, 환불과 분쟁 상태는 합성 입력으로 넣었다. PayPal을 호출하지 않았다. 전환과 차감 전표는 앱의 자동 대조가 기록했다.

| Prometheus 표본 시각(UTC) | 관찰 지점 | 누적 전환 금액 | 누적 차감 전표 |
|---|---|---:|---:|
| 13:12:02.185 | 입력 전 | 0원 | 0건 |
| 13:12:17.185 | A·B 연결 뒤 A만 선택 | 25,000원 | 0건 |
| 13:12:32.187 | B 환불 완료, A 환불 보류, 분쟁 미확정 | 25,000원 | 0건 |
| 13:12:47.182 | A 환불 완료 | 25,000원 | 1건 |
| 13:13:02.187 | A 분쟁 확정 | 25,000원 | 3건 |
| 13:13:17.182 | 재대조 | 25,000원 | 3건 |

DB 조회에서 A의 원 전환 1건, 결제 기준 시각과 구매 항목 2개 일치, 과금 1건, B 차감 전표 0건 확인. A 환불 전표 1개는 10,000원, 확정 분쟁 전표 2개는 각각 2,000원, 1,000원 차감. 원 전환은 25,000원에 머물고 순액은 12,000원. 앱의 최종 자동 귀속 판정은 1건. 화면의 누적값만으로 커밋이나 출처를 판단하지 않았다.

절대 범위는 2026-12-16 13:12:02.185~13:13:17.182 UTC(`1797426722185`~`1797426797182`). Grafana 12.1.1 및 Prometheus 3.5.0. Grafana의 Instant 쿼리에서 다음 범위 벡터를 읽어 실제 scrape 6개를 대조했다. 그래프의 점은 관측값이다. 계단선은 다음 표본까지의 구간을 잇는다. 1원은 1,000,000 micro-won이다.

```promql
atlas_ad_conversion_value_micros_total{job="Atlas-application"}[90s]
atlas_ad_conversion_adjustment_total{job="Atlas-application",type="RETRACT"}[90s]
```

아래 명령은 두 시계열을 담은 Grafana 대시보드 등록과 전용 스택 기동 뒤 실행한다. `OUT`은 산출물을 보관할 디렉터리다.

```bash
RENDER_WIDTH=1600 RENDER_HEIGHT=720 RENDER_TZ=UTC \
  load-tests/evidence/render-panel.sh issue-1338-attribution 1 1797426722185 1797426797182 "$OUT/atlas-1338-conversion-value.png"
RENDER_WIDTH=1600 RENDER_HEIGHT=720 RENDER_TZ=UTC \
  load-tests/evidence/render-panel.sh issue-1338-attribution 2 1797426722185 1797426797182 "$OUT/atlas-1338-retract-receipts.png"
```

bootJar, 로컬 이미지 빌드, Compose 설정 검사와 시작 및 종료의 종료코드는 모두 0이다. 광고 HTTP와 저장 결과 대조, Prometheus 원자료 대조, Grafana 캡처도 각각 0으로 끝났다.

두 PNG를 열어 제목, 축, 시계열을 확인했다. 사용자 정보, 주문 ID, 토큰, 내부 주소는 표시되지 않는다. 로컬 `evidence-check.py --offline --files` 검사는 종료코드 0으로 통과했다.

| PNG | SHA-256 |
|---|---|
| `atlas-1338-conversion-value.png` | `206fe2eece655b03b31b7066c4285475e4413053c22c5103b0ba26eaeceb12bd` |
| `atlas-1338-retract-receipts.png` | `2d23287f1b9cf2b4a6d6ddda8398a732e3c8eb9d722c0b2114fde3f066a0c41b` |

명령, 출력, 검증 XML과 시계열 표본은 `ATLAS_LOCAL`의 `out/issue-1338`에 있는 회차 `runtime-issue-1338-20261216130937`에 보관. 이 표본은 한 합성 시나리오의 정확성만 보여 준다.

### #1346 통합 뒤 검증 범위

[PR #1346](https://github.com/Neo1228/ATLAS/pull/1346)이 먼저 반영돼 자동 대조의 트랜잭션 경계를 맞췄다. 이전 실험 커밋은 한 주기를 묶었다. 통합 뒤에는 후보마다 전환과 항목을 원자적으로 저장하고, 롤백된 후보에서 다음 후보로 넘어간다.

[기존 항목 실패 통합 시험](../../Atlas-application/src/test/java/com/atlas/ad/AdAttributionRaceIntegrationTest.java)에 다음 정상 후보의 커밋 확인을 추가했다. 위 JUnit 결과와 그래프는 이전 코드에서 얻은 증거다. 경계를 바꾼 커밋의 통합 시험과 부하 비교는 별도로 실행해야 한다.

## 한계와 후속 검증

`AdAttributionLoadTest`의 사전 등록 부하 비교는 **실행하지 않음**. 비교 회차별 실패, 미완료, 금액과 출처 불일치, 잠금 대기와 p95는 미측정. 로컬에서 확인한 정확성 결과는 운영 발생률이나 성능 개선의 근거가 아니다.

운영 혼합 건수, 과거 자료 보정 승인, 결제 기준 시각의 불변성, 다중 노드의 쓰기 정지 또한 확인하지 않았다. 후보 도입은 이 검증과 정책 승인 이후 결정한다.
