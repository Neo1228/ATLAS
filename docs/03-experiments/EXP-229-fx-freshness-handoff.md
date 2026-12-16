# EXP-229 서버 간 환율 인계와 신규 결제 금액 고정 기한

- 날짜: 2026-12-16
- 상태: 단위 계약과 PostgreSQL 후보 시험 완료, 교대 비교 및 운영 적용 판단 보류
- 대상: [#1344](https://github.com/Neo1228/ATLAS/issues/1344), [계획](../plans/issue-1344-fx-freshness-handoff.md)
- 근거: [ADR-0051](../02-decisions/adr/ADR-0051-payment-fx-cache-single-flight.md), [ADR-0185](../02-decisions/adr/ADR-0185-event-dlq-shared-fx-and-expiry-cursor.md)
- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md), S0/P0 기능 검증

## 문제 정의

다른 서버가 599초 전에 조회한 환율을 넘겨받고 2초를 더 기다린 경우, 마지막 정상 조회 후 601초가 지난 값을 신규 결제에 쓸 위험

- 신규 결제: 마지막 성공 후 600초 이내의 환율로만 금액 고정
- 기존 결제: 승인 재시도와 환불 시 원래의 금액, 출처, 고시일 유지
- 구분: 조회 기한과 환율 고시일은 별개 기준

## 개선 전

- 생산 코드: `5d9d63ac27686c341274003c651ff2b2214ff9a0`
- 반례 시험만 추가한 기준선: `9b034b72feedad77a0362964170ef1843ec64270`
- H1: 공유값 나이 599초를 TTL 60초로 줄여 재시도 대기가 끝나기 전인 600초+1ns에 잘못 반환
- H2: 외부 응답 대기 전의 DB 시각으로 판정해 599초에서 2초 더 기다린 값도 반환
- 관찰: 두 시험 모두 예외 없이 만료값을 반환해 실패, JUnit 메시지 `Expecting code to raise a throwable`
- 해석 범위: 시각을 주입한 단위 반례 2건, 운영 주문이나 금전 손실의 증거는 0건

## 변경

- 후보: `36553780862682008b839e6bbfed200d4e4a643a`
- 인계: 환율과 원래 조회 시각의 근거를 한 객체로 게시, 동일 세대의 나이 감소 금지
- 공유값의 나이 상한: DB의 `db_now - fetched_at`에 SQL 직전부터의 단조 경과 시간 합산
- 새 성공의 저장 시각: 응답 검증부터 DB 시각 수신까지 걸린 시간을 빼고 마이크로초 미만 절삭
- 경합: 처음 읽은 `fetched_at`과 일치할 때만 갱신, 충돌 시 한 번만 재조회
- 고정: 결제 행 잠금 뒤 기존 고정값부터 확인, 최초 설정 직전과 flush 직후 같은 증명 재검사
- 실패: 사용 기한 초과 시 롤백, 신규 외부 주문 없이 기존 503 및 `Retry-After` 계약 유지
- 대안 제외: TTL만 줄이면 행 잠금 대기 누락, 매번 공유 행을 읽으면 정상 적중에도 SQL 추가
- 비용: 새 성공마다 DB 시각 조회 1회, 최초 금액 고정 시 명시적 flush, 보수적인 조기 차단 가능성

## 개선 후

| 항목 | 관찰 결과 | 해석 범위 |
| --- | --- | --- |
| H1, H2 | 기준선 2건 실패, 후보 2건 통과 | 정확히 600초 허용, 600초+1ns와 601초 거절 |
| H3 | 잠금 만료, flush 만료, 다른 요청의 고정, 취소 경합 4건 통과 | 모의 저장소와 트랜잭션 관리자 기준 |
| H4 | 늦은 성공과 실패, 저장 응답 유실, DB 역행 시험 통과 | 실제 SQL 경합 미검증 |
| H5 | 독자 8개가 세대 교체 1,000회 전후의 값과 기한을 각각 확인 | 장벽으로 순서를 고정한 8,000쌍, 실서비스 분포와 별개 |
| 기존 금액 | 17,200원 기준 1,332.4원/USD의 1,291센트와 1,340원/USD의 1,284센트 구분 | 기존 금액으로 부분 환불 후 잔액 환불 합계 1,291센트 |
| 오류 응답 | 503, `PAYMENT_PROVIDER_UNAVAILABLE`, 재시도 지시 1~3초 | 합성 예외로 검증한 오류 처리기, 실제 HTTP 왕복 미실행 |

## 환경과 측정 조건

- 호스트: macOS arm64, Temurin 25.0.5+8, Gradle 9.8.2 오프라인 실행
- 단위 시계: `2026-12-15T00:00:00Z`에서 시작하는 가상 경과 시간
- 실행 제한: Gradle worker 최대 2개, 테스트 fork 1개
- 첫 검증 시점의 PostgreSQL 18.6 F01~F12 실행 0회, 계획한 AB·BA 교대 6쌍 중 유효 0쌍
- 표본 가정: 노드당 독자 8개 × 64회, 양쪽 합계 1,024회 정상 적중과 타이머를 줄인 대조 1회
- 추정 보류 기준: 6쌍 중 5쌍 이상에서 정상 조회 p95가 10% 초과 악화
- 정합성 우선: 만료값 반환이나 신규 금액 고정, 잘못된 외부 주문, 기존 금액 변경 중 1건만 있어도 채택 보류
- 무효 조건: 분모 0 또는 시험 입력 불일치, 장벽 미진입, 모호한 경계 시각, 최초 커밋 시각 누락
- 제외: 실제 결제사와 운영 DB, 자금 이동, 외부 부하 생성기, 운영 처리량 주장

## 실행 명령과 결과

실행 위치는 워크트리 루트, 기준선은 `git archive 9b034b72`를 푼 별도 디렉터리

```sh
unset FX_HANDOFF ATLAS_TEST_SHARD FX_STUB_LATENCY_MS
export ATLAS_TEST_FORKS=1
g() { ./gradlew --offline --no-daemon --max-workers=2 -Dorg.gradle.java.installations.auto-download=false "$@"; }

# 기준선에서 먼저 실행한 반례
g :Atlas-payment:test \
  --tests '*CachingExchangeRateProviderTest.handingOffDuringBackoffDoesNotRenewTheLastGoodQuote' \
  --tests '*CachingExchangeRateProviderTest.expiredWhileWaitingForTheDelegateIsNotAValidFallback'

# 후보에서 실행한 빌드와 계약 시험
g --continue :Atlas-payment:check :Atlas-application:bootJar :Atlas-application:compileTestJava \
  :Atlas-application:checkstyleTest :Atlas-application:checkstyleMain :Atlas-application:test \
  --tests '*ModuleBoundaryTest' --tests '*ModularDataOwnershipTest' --tests '*PackageLayoutRulesTest' \
  --tests '*GlobalExceptionHandlerTest' --tests '*FxQuoteMetricsConfigurationTest'

# 공통 통합시험 파일 두 개를 복사한 기준선에서 실행
g :Atlas-application:compileTestJava

# 후보의 판정기와 설정
python3 -B -m unittest discover -s Atlas-application/src/test/experiments -p 'test_fx_handoff.py' -v
docker compose --env-file /dev/null -p atlas-fx-1344 -f compose.yaml config -q
bash "$(git rev-parse --git-common-dir)/../.omp/scripts/measure-lock.sh" guard issue-1344
```

| 명령 | 종료 코드 | 결과 |
| --- | ---: | --- |
| 기준선 반례 | 1 | 2건 중 2건 실패 |
| 후보 최초 실행 | 1 | 시험의 `SimpleMeterRegistry`에 `AutoCloseable` 가정 오류, `finally`에서 명시적 종료로 수정 |
| 후보 재실행 및 최종 실행 | 0 | payment 126건, application 49건 통과, 실패와 건너뜀 각 0건 |
| 공통 시험의 기준선 컴파일 | 0 | 후보와 동일한 두 파일의 SHA-256 대조 일치 |
| Python 판정기 | 0 | 합성 입력 4건 통과, 실제 경합 결과와 별도 |
| Compose 설정 | 0 | 구문과 변수 결합 확인, 기동 확인과 별개 |
| 측정 잠금 확인 2회 | 6 | 다른 작업의 Testcontainer 실행 중, 스택 실행 중단 |

### 경보 규칙 검증

- Docker 실행 대신 Prometheus 3.5.0 공식 darwin-arm64 배포본의 `promtool` 사용
- 배포 파일 SHA-256: `c17bc2c992f0b5515eebe2b4ccd626214f8e309a0fe6ec40ed13c42ec13d05fb`
- 설정 변경 범위: 임시 복사본에서 컨테이너 내부 경로만 로컬 규칙 파일 경로로 치환
- 결과: 설정 검사 종료 코드 0, 규칙 35개 확인, 경보 시험 종료 코드 0

```sh
export ATLAS_LOCAL="$PWD/.local"
source load-tests/lib/atlas-local.sh
P="$ATLAS_LOCAL/tmp/issue-1344/prometheus"
PROMTOOL="$P/prometheus-3.5.0.darwin-arm64/promtool"
cd observability
sed "s|/etc/prometheus/alerts.yml|$PWD/alerts.yml|" prometheus.yml > "$P/prometheus.yml"
"$PROMTOOL" check config "$P/prometheus.yml"
"$PROMTOOL" test rules alerts.test.yml
```

### 증거와 후속 실험

- 기준선: `$ATLAS_LOCAL/out/issue-1344/baseline.log`
- 후보: `$ATLAS_LOCAL/out/issue-1344/candidate3.log`, `Atlas-{payment,application}/build/test-results/test/`
- [공통 시험](../../Atlas-application/src/test/java/com/atlas/payment/FxQuoteHandoffIntegrationTest.java) SHA-256: `fbf942519fe957df460977c40e6dc586a980afe74765cca0a5135d20cbf1410d`
- [관찰기](../../Atlas-application/src/test/java/com/atlas/payment/FxHandoffFixture.java) SHA-256: `6d2addd37ff9d75d69ef4d664bcbce2c6bf3c28d1388e5dcbd6ae4d49dbe7f73`
- [비교 실행기](../../Atlas-application/src/test/experiments/fx_handoff.py): 기동 오류와 판정 위반 분리, 전용 잠금 확인 후 독립 디렉터리 사용
- 재개 조건: 다른 실험 종료, 전용 측정 잠금 소유, `guard issue-1344` 종료 코드 0
- 재개 순서: [계획의 실행 명령](../plans/issue-1344-fx-freshness-handoff.md#정확한-명령과-산출물)에서 단일 후보 시험 후 6쌍 비교
- 첫 검증에서 미실행: DB 역할과 행 잠금 경합, Flyway 적용, 앱 기동과 Docker 이미지 빌드
- 첫 검증에서 미측정: 주문 승인 및 환불 통합 경로, 두 앱의 동시 적중 비용

## 후보의 PostgreSQL 경합 시험

- 코드: `7c65e92bfb32b8592259760ee7a17c3319ea235f`, 생산 코드 변경 0건
- 실행: F01~F12 후보 1회, JUnit 1건과 내부 판정 121건, 위반 0건
- 나이 경계: 초과 환율 반환 0/7, 초과 신규 고정 0/5, 금지된 외부 주문 0/5
- 동시 제출: 선점 순서를 교차한 2회에 각각 8개 요청, 각 회차의 결제 시도와 최초 고정 전이 각 1개
- 저장과 장애: 행 잠금 시간 초과, flush 롤백, 커밋 응답 유실 확인
- 공유 저장: 지연 성공·실패의 덮어쓰기 차단 및 공유 행 접근 제한 확인
- DB 관찰: 최초 전이 감사 행 7개에서 커밋 시각 7개 확인, 정상 대조의 허용 기한 판정 3/3
- 기존 금액: 변경 0/7, 기존 매입 내 환불과 새 시도의 1,284센트 고정 확인
- 정상 적중: 노드당 512개, 합계 1,024개, 추가 공유 SQL 및 외부 호출 0건
- 비용 판단: 후보 1회로만 재현, 사전 등록 AB·BA 6쌍과 지연 개선 주장 제외

```sh
ATLAS_TEST_FORKS=1 FX_LOCK_TAG=issue-1344 FX_ARM=candidate FX_HANDOFF=1 FX_SEED=20261216 \
  FX_OUT="$RUN/case" g :Atlas-application:test --tests '*FxQuoteHandoffIntegrationTest'
```

- Gradle 종료 코드 0, 실행 시간 1분 57초
- 판정 SHA-256: `0f2fe646d43699a8eaf91ca751cfb2030f44aee490fe044fae1dbbd0a618041b`
- 사건 SHA-256: `d60f128185b079069e8d195f2c6346bba01ce47f979470ae5cbd0f2e4aa9e390`
- 호출 SHA-256: `4f9fd327c65e86e8060b7f7c7896d2f29f81ee3b0cf9371d3f295d75ba65c8b3`
- 고정 전이 SHA-256: `05d7f8b366290cddc69e7052f3cc12dbb6a6516837d48de35756838342404406`

## 두 앱의 실제 계측

- 시험: `FxQuoteHandoffGuiIntegrationTest.exportsObservedQuoteAgeDecisionsAndBlockedSnapshots`
- 실행 조건: Temurin 25.0.5+8, fork 1개, 격리 PostgreSQL 18.6, 루프백의 PayPal 및 ECOS 대역
- 측정 창: UTC `2026-12-16T12:42:17.635Z`부터 `2026-12-16T12:42:33.135Z`까지, 500ms 간격
- 범위 고정: 첫·마지막 실제 표본 기준 `from=1797424937635`, `to=1797424953135`
- 수집: node-2의 실제 `/actuator/prometheus`, 시계열당 32개 표본
- 전송 분리: Grafana에 실제 Prometheus TSDB 스냅샷 연결, 호스트 주소와 합성 주문 ID는 패널에서 제외
- 도구: Prometheus 3.5.0 및 Grafana 12.1.1 공식 Image Renderer, 1,600 × 720, UTC

표본의 고시일은 그대로 두고 시험 DB 행의 마지막 정상 조회 시점만 596초 전으로 주입했다. node-2에서 공유값을 읽고 4.5초 뒤 신규 금액 고정을 요청하자 차단됐다.

차단 시점에 외부 주문은 추가로 발생하지 않았다. Q1 응답 뒤 같은 시도를 재개해 1,284센트로 고정했다. 먼저 고정한 주문은 1,291센트를 유지했다.

| 패널 | 조회식 근거 | 관찰 |
| --- | --- | --- |
| 환율 나이 | `atlas_payment_fx_age_seconds_max` | 관측된 나이의 이동 최대 600.641960167초 |
| 판정 | `atlas_payment_fx_decisions_total` | `stale`, `expired`, `fresh` 순서, 각 1건 |
| 금액 고정 | `atlas_payment_fx_snapshot_total` | 만료 때 `blocked` 1건, 복구 뒤 `fixed` 1건 |

나이 패널은 이동 최대값이므로 새 조회에 성공해도 이전의 큰 값이 바로 사라지지 않는다. 이 값은 앱이 관측한 나이의 상한이며 최종 금액 고정 시각이나 물리적 커밋 시각이 아니다.

독립 DB 관찰 및 JUnit으로 신규 외부 주문의 증가 여부와 저장 금액을 대조했다. 이 한 번의 진단은 운영 성능이나 오류율의 근거가 아니다.

### 계측 명령과 증거

```sh
# 전용 측정 잠금을 소유하고 실제 Docker guard가 0인 워크트리에서 실행.
ATLAS_TEST_FORKS=1 FX_LOCK_TAG=issue-1344 FX_ARM=candidate FX_HANDOFF=1 FX_GUI=1 \
  FX_SEED=20261216 FX_OUT="$RUN/case" g :Atlas-application:compileTestJava \
  :Atlas-application:checkstyleTest :Atlas-application:test --tests '*FxQuoteHandoffGuiIntegrationTest'

# Prometheus의 실제 수집 표본을 TSDB snapshot에 고정한 뒤 공식 도구에서 패널 출력.
RENDER_WIDTH=1600 RENDER_HEIGHT=720 RENDER_TZ=UTC bash load-tests/evidence/render-panel.sh \
  fx-1344-handoff "$PANEL_ID" 1797424937635 1797424953135 "$RUN/panel-$PANEL_ID.png"
```

- JUnit 및 Checkstyle: 종료 코드 0, 1건 실행, 실패와 건너뜀 각 0건
- Prometheus 구간 조회: 최초 `step=0.5s`에 HTTP 400, 같은 TSDB에서 `step=500ms`로 재조회 후 종료 코드 0
- Grafana 렌더링 및 `evidence-check.py --offline --files`: 종료 코드 0, 세 패널의 축과 실제 선 직접 확인
- Prometheus 원표본 묶음 SHA-256: `97b5c8c8836c14796afe37c3712c10eb254a0209e4d5f69048665dd3367ab987`
- 표본 창과 요약 SHA-256: `8be59c45196ae3fd5c8545264a018e55010b2ccbfa39b89d91e06e46ab7b2e41`
- 나이 패널 SHA-256: `c387e731c741c813f655b8c35bf5a516b41d80bcf2fb1fd285b0a384fa4f4c70`
- 판정 패널 SHA-256: `d1e6c541fa5ade00259a556f65bd6792aec0b6d91e15a97f958873fca8fdaf20`
- 차단·복구 패널 SHA-256: `5ac41e69f4615165fd52fb737fb602e227d1fd44aafcea8228c334de3c51c34f`

## 이미지와 격리 스택 검증

- 이미지: 고정 Temurin 25 JRE 다이제스트와 후보의 `bootJar`, Docker 빌드 종료 코드 0
- 프로젝트: `atlas-issue-1344-smoke`의 PostgreSQL 18.6, Mailpit, 애플리케이션
- Compose 설정과 기동: 종료 코드 0
- 안전 조건: 외부 통신 차단용 내부 네트워크, 결제와 LLM 비활성화, 새 PostgreSQL 볼륨
- HTTP 관찰: 호스트의 관리 포트 접근 종료 코드 7, 같은 컨테이너에서 readiness, liveness, Prometheus 각각 200
- 마이그레이션: Flyway 성공 65개, 실패 0개, 최신 v67, 이 변경에서 추가한 마이그레이션 0개

```sh
docker build --builder default --pull=false --network=none \
  -t atlas-application:issue-1344-smoke Atlas-application
docker compose --env-file /dev/null -p atlas-issue-1344-smoke \
  -f compose.yaml -f "$SMOKE_OVERRIDE" --profile observability config -q
docker compose --env-file /dev/null -p atlas-issue-1344-smoke \
  -f compose.yaml -f "$SMOKE_OVERRIDE" --profile observability up -d --no-build --pull never postgres mailpit application

# 내부 네트워크의 앱 컨테이너에서 loopback으로 조회. APP과 POSTGRES는 이 프로젝트의 컨테이너만 지정.
docker exec "$APP" bash -c 'exec 3<>/dev/tcp/127.0.0.1/8081; printf "GET %s HTTP/1.0\r\nHost: localhost\r\nConnection: close\r\n\r\n" "$1" >&3; cat <&3' \
  probe /actuator/health/readiness
docker exec "$POSTGRES" psql -U atlas -d atlas -tAc \
  'SELECT count(*), coalesce(sum(CASE WHEN success THEN 0 ELSE 1 END),0) FROM flyway_schema_history'
```

이 스택은 실제 결제 기능을 검증하지 않는다. 운영 서비스에 연결하지 않고 이미지의 부팅, DB 마이그레이션 및 헬스체크를 확인하기 위한 용도다.

## 정합성 및 문체 검토

- 기준선 생산 코드 대조: `git diff --exit-code 5d9d63ac 9b034b72 -- Atlas-payment/src/main Atlas-application/src/main` 종료 코드 0
- 결제 모듈의 관측 계약과 앱의 계측 구현 분리, 기존 모듈 경계 및 오류 계약 시험 통과
- `python3 -B load-tests/generate-traffic-inventory.py` 종료 코드 0, EXP-229 포함 184행 생성
- `python3 -B load-tests/traffic-inventory_check.py` 종료 코드 1, 기존 EXP-193~217의 감사 행 25개 누락
- 기준선과 후보의 누락 목록을 `cmp`로 대조한 결과 종료 코드 0, 이 작업에서 새로 누락한 행 0개
- `markdownlint-cli2` 종료 코드 0, 직접 편집한 문서 5개 위반 0건
- 최초 문체 검사: `doc-style.py --base 6257c234 --head HEAD` 종료 코드 0, 변경분 6개 경고 0건
- 공개 문체 기준: 실제 작업 기준 `5d9d63ac`에서 계획 목록과 표를 명사형으로 정리, 원래 URL과 수치 보존
- 문장 검토: 머리말·번호 표기 변경과 가능 표현의 명시적 위험 문구 치환, 주장과 예상 범위 유지
- `korean-noun-style`의 신규 실험 문서 및 추가 문구 검사 종료 코드 0
- 전체 계획의 명사형 검사 종료 코드 1, 기존 서술형 문장 지적 347건에서 338건으로 감소
- `humanize-korean`의 수정 전후 수치 대조 종료 코드 1, 새 숫자 표기 13개 경고
- 수치 출처 확인: 커밋 SHA 2개, EXP-229 번호, JUnit 합계 126건과 49건으로 13개 모두 대조

## 한계와 적용 판단

- 마지막 트랜잭션 내 검사와 물리적 COMMIT 사이의 지연 보장 부재
- 시도 행의 최종 수정 시각 대신 최초 고정 감사 행의 `pg_xact_commit_timestamp(xmin)` 대조로 판정
- 노드 벽시계 차이와 별개로 VM 장시간 정지나 복원 중 경과 시간 누락 가능성
- 공유 행과 결제 행의 소수 자릿수 차이 유지, 환율 반올림 정책 변경 제외
- 결론: 기준선 단위 반례와 후보 경합 1회 확인, 교대 비교 및 전환 절차 검증 전 운영 채택 보류
