# EXP-222 순차 재배포 중 결제 응답과 복구 작업의 인계

- 상태: ✓ 시험 도구 구현과 단위 검증, P5a 단건 정합성 확인, 전체 대조와 부하 미실행
- 날짜: 2026-12-16
- 관련: [#1337](https://github.com/Neo1228/ATLAS/issues/1337), [계획과 실패 경로](../plans/issue-1337-payment-drain-handoff.md), [운영 절차](../operations-guide.md#서버-교체-중-결제-인계), [트래픽 인벤토리](traffic-scenario-inventory.md)
- 근거: FR-017, BR-017, INV-014, FR-037
- 결정: [ADR-0038](../02-decisions/adr/ADR-0038-durable-payment-recovery-workflow.md), [ADR-0106](../02-decisions/adr/ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md)
- 기준선: `5d9d63ac27686c341274003c651ff2b2214ff9a0`, JDK 25, PostgreSQL 18.6, 시험 데이터의 `seed=1337`

## 문제 정의

서버를 한 대씩 교체하는 동안 결제 응답이 사라지거나 복구 작업의 인계가 늦어지는지 확인한다. 주문이 나중에 정상으로 돌아와도 구매자가 응답을 받았다는 뜻은 아니다.

## 개선 전과 변경

[EXP-146](EXP-146-two-instance-chaos-slo-matrix.md)의 두 서버 직행 시험에서는 분산기가 기존 연결의 다음 요청을 어느 서버에 보냈는지 기록하지 않았다. [기존 실행기](../../load-tests/chaos/stack.sh)의 중단 조건은 그대로 두고, 수신 경로와 복구 작업의 인계를 분리했다.

| 구분 | 변경 | 반증 조건 |
|---|---|---|
| A, B1 | A는 종료 신호부터 전송, B1은 새 요청을 생존 서버로 돌린 뒤 종료 신호 전송 | B1의 수신 제외 후 구 서버 진입, 본문 유실 또는 종료 한도 초과 |
| P3b | 첫 처리 후 장벽 설정. 배치당 한 번 검사하는 변이와 건별 검사 비교 | 변이의 두 번째 선점 미검출, 생존 서버 조기 진입, 차단 확인 후 구 서버의 새 선점 |
| L0, L1 | 단일 수신 서버 대조 후 기존 연결과 신규 연결의 교체 요청 비교 | L0에서도 처리 누락 시 교체 정책 판단 보류 |
| L2, L3 | 대체 서버 업무 경로 불량, 진행 요청의 의도적 지연 | L2의 다음 서버 교체 또는 L3의 주입 지점·응답 유실 미관측 |

운영 코드의 기본값, 공개 API, DB 스키마, 마이그레이션 변경은 없다. B1만으로 부족하다는 실측 전까지는 운영 선점 차단 장치를 추가하지 않는다.

종료 유예를 늘려도 새 요청은 들어온다. 기존 임대 외에 중앙 잠금을 두면 복구 작업의 장애 지점이 늘어난다.

## 시험 조건과 관찰

### P: 결제 경계

- [부모 시험](../../Atlas-application/src/test/java/com/atlas/payment/PaymentDrainProcessIntegrationTest.java): 군별 셀마다 독립 DB, 구매자별 재고 1개와 정가 10,000원, 기존 결제·환율 대역 하나와 자식 JVM 2개
- PostgreSQL: 실행 태그를 붙인 전용 컨테이너 1개, 마이그레이션을 적용한 템플릿에서 셀별 DB 복제
- 소유권: 컨테이너 기동 전과 셀 실행 전마다 실제 guard 통과. 로컬에 있는 이미지 사용, 다른 실행의 공용 컨테이너 재사용 0건
- [자식 프로세스](../../Atlas-application/src/test/java/com/atlas/payment/PaymentDrainNode.java): 실제 업무 경로와 별도 관리 포트, 제어용 표준 입출력, 공통 서명 키, 새 시험 세션
- P0~P2: 승인 50ms, 2초, 12초 지연. 매입 80ms 지연 또는 효과 기록 후 응답 단절
  - 대역의 효과 확인 뒤 종료 신호 전송, 생존 서버의 기존 거래 조회
- P3a: 구 서버의 같은 배치에서 두 번째 선점과 생존 서버의 선점 경합. 종료 이벤트로 장벽 해제, 실제 소유자 기록
- P3b: 5초 장벽, 생존 서버의 첫 선점 보류, 두 번째 작업의 가용 시각·미점유 상태 확인, 변이와 건별 차단 대조. 운영 종료 시간 집계 제외
- P4: 같은 DB 트랜잭션의 시각 기준 lease 만료 정각과 전후(±1µs), 토큰 변경 뒤 늦은 완료·재예약 거부
- P5a·P5b: 매입 확정 후 주문 적용 직전 중단 또는 적용 후 롤백, 생존 서버의 단일 적용
- P6: 두 서버의 승인 복귀 경합과 늦은 재전송. 승인 요청 수와 금전 효과의 별도 대조
- P7a·P7b: 승인 마감 ±1µs와 정각, 미승인 해제와 늦은 승인 구분
- P8a·P8b: 결과 기록 롤백, lease 만료 1회와 누적 8회의 재시도와 운영 검토 구분
- P9: 관리 경로 정상·업무 경로 실패 시 기존 서버 유지
- HTTP 관찰: 입력 순번과 `X-Request-ID`, 라우팅 세대, 응답 본문 수신, 종료 코드·시간
- 복구 관찰: 작업과 시도·임대 지문, DB 시각, 복구 상태, 외부 효과 수
- 대사: 저장 USD와 매입 ID, 주문 PAID, 재고 합 보존
- 정산: 매입 분개 1건과 차변·대변 각 10,000원. 금전 효과가 없는 셀과 별도 집계

P3~P5와 P7~P8은 다른 주기 작업의 간섭을 막기 위해 자동 스케줄링을 끄고 실제 복구 메서드를 호출한다. 짧게 만든 임대나 승인 마감은 시각 경계 시험이며 실제 대기 시간 측정이 아니다.

P0~P2는 별도 주문을 더 만들지 않고 기존 거래의 읽기 경로를 3초 간격으로 확인한다. 정상 조회 성공과 새 결제 성공을 구분한다.

### L: 비결제 예약 부하

- [실행기](../../load-tests/rolling-drain/run.sh): 기준 SHA의 모듈·빌드 설정을 별도 디렉터리에 추출한 뒤 양 군에 같은 시험 진입점 적용. 운영 소스 차이 발견 시 중단
- [관측](../../load-tests/rolling-drain/observe.py): 셀마다 새 프로젝트 이름과 소유 라벨, 임시 PostgreSQL, 임의 루프백 포트, 결제 공급자 비활성
- [입력](../../load-tests/rolling-drain/traffic.js): 웜업 30초 제외, 2세션/초 × 180초 = 360건, 8 VU 고정
- 데이터: 새 구매자별 1개, 본 측정 재고 1,000개. 3쌍(AB/BA/AB) 모두 **추정 입력**
- VU 가정: 최대 4초를 기다리는 경우 `2 × 4 = 8`. L0의 실제 p95·p99와 drop 대조 전까지 용량 주장 보류
- [라우팅](../../load-tests/rolling-drain/router.py): 장바구니 준비와 checkout 제출 후 같은 구매자의 RESERVED 조회. 기존 연결 후보와 새 연결 대상 절반씩 배정, 실제 재사용 여부 별도 기록
- L1: +45초, +120초 순차 교체. 준비 상태와 업무 조회가 3초 간격으로 두 번 연속 성공한 뒤 재합류
- L2: 대체 서버의 잘못된 업무 경로 주입, 다음 교체 중단과 생존 서버 유지 확인
- L3a·L3b: 실제 조회 진입 확인 후 13초 지연(10초 감시) 또는 47초 지연(45초 감시). 강제 종료와 응답 유실 구분
- 자원: 자식 JVM별 `-XX:ActiveProcessorCount=2 -Xmx512m`, 호스트 프로세스. 전용 2 vCPU·1GiB 격리와 다르므로 절대 용량 비교 제외
- [판정기](../../load-tests/rolling-drain/judge.py): 요청별 수락과 쓰기·본문 수신 대조, 고유 제출 대비 예약 완료율, 누락 셀과 중복 실행 검사
- 시간: 지연 백분위(p50, p95, p99), 종료 시간과 회복 시각

## P5a 실제 프로세스 인계

JDK 25 자식 JVM 2개가 같은 시험용 PostgreSQL을 사용했다. 구 서버 A가 로컬 결제 대역에서 매입을 확정하고 `CAPTURED/APPLY/PENDING`을 저장한 뒤 주문 반영 전까지 작업을 멈춰 두었다.

새 요청의 대상을 B로 바꾼 뒤 실행기가 직접 시작한 A만 강제 종료했다. 시험 DB의 작업 가용 시각을 현재로 맞추고 B에서 실제 복구 poll을 한 번 호출했다.

| 검증 대상 | 실측 결과 |
|---|---|
| 장애 직전 | 체크아웃 PAYMENT_PENDING, 결제 CAPTURED, 작업 APPLY/PENDING |
| 장애 이후 | B의 체크아웃 조회와 판매자 주문 PAID, 작업 APPLY/COMPLETED |
| 금전 효과 | 대역 매입 요청 1건, 고유 매입 효과 1건, 재매입 0건 |
| 원장 | 매입 분개 1건, 차변 합과 대변 합 각 10,000원 |
| 재고 | 시작 1개, 가용 0개, 예약 0개, 확정 1개 |
| DB와 시험 | Flyway 65개 적용 후 V67, JUnit 1건 통과, 실패와 오류 및 skip 0건 |
| 리소스 | 소유 guard 0, 소유 PG와 앱 종료, GUI 컨테이너 3개와 격리 network 정리 |

첫 두 시도는 JUnit 종료 코드 1이었다. 계정 서비스가 `JavaMailSender`를 찾지 못해 자식 JVM이 기동하지 않았다. 시험 자식만 `127.0.0.1:1` SMTP로 고정하고 알림 작업 비활성을 유지했다. 운영 설정 변경이나 실제 외부 결제 및 메일 송신은 없다. 세 번째 실행의 코드 기준은 `371755c408e3e3e5775bfa247c7ecba1279c4bbb`다.

### 시각화: API 변경 전 기록

B의 실제 `/actuator/prometheus`에서 APPLY/PENDING과 APPLY/COMPLETED를 각각 27회 관찰했다. 관측한 값과 epoch를 그대로 Prometheus에 적재하고 `query_range`의 각 시계열 27점을 대조했다. 수치 보간이나 생성 차트 없이 Grafana 공식 renderer로 캡처했다.

- 보는 법: PENDING은 0에서 1로 증가했다가 0으로 복귀, 생존 B의 반영 뒤 COMPLETED는 0에서 1로 전환
- 관측 창(UTC): `2026-12-16T13:28:19.292Z` ~ `2026-12-16T13:28:45.393Z`
- 절대 epoch ms: `1797427699292` ~ `1797427725393`
- 캡처: 공식 renderer 1600×720, 실제 두 시계열과 축 및 범례 확인, 빈 구간이나 개인정보 노출 0건
- PNG sha256: `8440aa5d1964d62cb46dcdf5e3f98a40081ba36c63727e55b08e3c24e0ab8d83`
- 원자료 sha256: `6922704691a5a8491ce4c001f5b49deb5040cf2f8375b54d73dc3954df0e3376`
- 판정 범위: 부하가 아닌 로컬 정합성 탐색 1건, 기본 스케줄링의 인계 시간이나 정상 종료 보장 미해당

이 그래프는 DB를 공유하는 복구 카운트의 상태 전이다. 일정 간격의 scrape와 5초 캐시가 있으므로 전환 시각을 실제 커밋 또는 종료 시각으로 읽지 않는다. 호스트의 시작 load1은 5.91이며 성능 비교 증거로 사용하지 않는다.

보조 시험과 로그, 검증 코드는 로컬 산출물로 분리했다. 실행 결과는 `$ATLAS_LOCAL/out/issue-1337/` 아래에 보관한다.

```sh
./gradlew --offline --no-daemon --max-workers=1 -I "$PREP/overlay.init.gradle" \
  :Atlas-application:test --tests '*PaymentDrainGuiWitnessTest'
docker compose run --rm --no-deps --entrypoint /bin/promtool prom \
  tsdb create-blocks-from openmetrics /evidence/drain.openmetrics /evidence/tsdb
docker compose up -d prom grafana renderer
load-tests/evidence/render-panel.sh atlas-drain1337-p5a 1 "$FROM" "$TO" "$DRAIN_OUT/payment-drain-apply-jobs.png"
```

위 시험, 적재, 기동, 렌더와 오프라인 증거 검사는 최종 실행에서 모두 종료 코드 0이다. 행렬에서 같은 결제 경계를 다시 보려면 아래의 `--mode protocol` 명령에 `DRAIN_CELLS=P5a DRAIN_PAIRS=1`을 지정한다. 행렬 실행과 보조 캡처를 같은 표본으로 합치지 않는다.

## 현재 main과의 호환

- 호환 기준: `de9e9c25a01fb6f04a804f692661793ecb39ae72`
- API 변경: `resumeExpiredApprovalWaits(int)`에서 DB의 `CURRENT_TIMESTAMP` 사용
- P7 보존: 같은 트랜잭션에서 `approval_expires_at`을 DB 시각의 전후 ±1µs 및 정각으로 설정
- P7 대조: 만료 직전 WAITING_FOR_BUYER 유지, 정각과 직후 PENDING 전환 및 두 DB 시각 열 일치
- L 기준선: 전체 SHA 명시, 운영 소스 및 빌드 대조, 예약 A에 자식 계측과 전용 Gradle 파일만 복사
- 기준선 사전 검사: 기존 SHA의 변경 파일 39개 확인, 기존 경로 패턴 검출 0개, 잘못된 기준선은 Docker 호출 전 종료 코드 2
- 현재 기준선 사전 검사: 운영 소스 및 빌드 일치 확인 후 별도 호스트 잠금 필수
- 시험 DB 범위: 주 DB의 `classpath:db/migration`만 적용, 별도 정산 projection과 해당 Flyway 실행 0건
- 실측 구분: 기존 P5a PNG는 `371755c408e3e3e5775bfa247c7ecba1279c4bbb`의 기록, 현재 기준선의 성능 증거 제외

## 재현 명령

메인 체크아웃의 공유 잠금 스크립트는 경로와 정리 방지 분기를 확인한 후에만 사용한다. 소유권 검사 때에는 정리 방지 변수를 제거한다.

다른 실험이 진행 중이거나 소유권 검사가 실패하면 측정을 중단한다. 외부 결제 자격 증명과 운영 DB 주입은 금지한다.

로컬 Colima에 `postgres:18.6` 이미지가 없으면 자동으로 가져오지 않고 중단한다.

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home
export ATLAS_MEASURE_LOCK="$(git rev-parse --path-format=absolute --git-common-dir)/../.omp/scripts/measure-lock.sh"
export ATLAS_LOCAL="$PWD/.local"
export DRAIN_OUT="$ATLAS_LOCAL/out/issue-1337/$(date -u +%Y%m%dT%H%M%SZ)"
export DRAIN_SEED=1337 DRAIN_PAIRS=3 DRAIN_ARMS=A,B1
bash load-tests/rolling-drain/run.sh --mode protocol --out "$DRAIN_OUT"
# 작업 트리와 운영 소스 및 빌드 설정이 같은 커밋의 전체 SHA 지정
: "${MATCHING_BASELINE_SHA:?예약 부하 기준 커밋의 전체 SHA 지정}"
bash load-tests/rolling-drain/run.sh --mode reservation-only --base "$MATCHING_BASELINE_SHA" --pairs 3 --seed 1337 --rate 2 --duration 180 --grace 45 --out "$DRAIN_OUT/L"
python3 -B load-tests/rolling-drain/judge.py --input "$DRAIN_OUT" --canary-seconds 60 --grace-seconds 45
```

## 검증과 한계

| 검증 | 명령·조건 | 종료 코드와 결과 |
|---|---|---|
| 판정기 | `python3 -B -m unittest discover -s load-tests/rolling-drain -v` | 0, 합성 자료 8건 통과 |
| 실행기 | `bash -n load-tests/rolling-drain/run.sh`, `shellcheck -x load-tests/rolling-drain/run.sh` | 각각 0. 최초 ShellCheck 1 이후 소유 태그 생성 실패 전파와 원문 비교 표기 수정 |
| 부하 설정 | `K6_NO_USAGE_REPORT=true k6 inspect -e DRAIN_ROUTER=http://127.0.0.1:1 -e DRAIN_SECONDS=180 -e DRAIN_RATE=2 load-tests/rolling-drain/traffic.js` | 0, 2세션/초, 180초, 8 VU 확인. 최초 환경변수 미전달 시 107, 외부 호출 0건 |
| 정적 구문 | Python AST, Ruby YAML 파서 | 각각 0. Compose 기동 결과와 별도 |
| 빌드, 정적 검사, JUnit | 아래 JDK 25 명령 | `fc4b302d`와 `c0f756ab`에서 각각 0, 테스트 39건씩 통과 |
| 신규 중단 경계 | `PaymentDrainFenceTest` 2회 추가 실행 | 각각 0, `fc4b302d`에서 2건씩 총 3회 통과 |
| Compose 설정 | `docker compose --env-file /dev/null -p drain1337configonly -f load-tests/rolling-drain/compose.yaml config -q` | 0, 임시 시험 입력으로 설정 검사. 기동 0건 |
| 최초 실행 차단 | `.omp/scripts/measure-lock.sh guard` | 6, 다른 실행의 Testcontainers 1개. load1 10.64, 기동 0건 |
| P5a 재시도 | 실제 guard 및 단건 통합 검증 | 0, 격리 PostgreSQL과 JVM 2개 기동, 금전 및 주문 대사 통과 |

```sh
./gradlew --offline --no-daemon --max-workers=1 \
  :Atlas-application:bootJar :Atlas-application:drainTestClasspath :Atlas-application:checkstyleTest \
  :Atlas-application:test --tests '*PaymentDrainFenceTest' --tests '*PaymentRecoverySchedulerTest' \
  --tests '*PlatformConfigurationTest' --tests '*SchedulingConfigurationTest' \
  --tests '*PackageLayoutRulesTest' --tests '*ConfigEnvVarReachabilityTest' --tests '*PayPalDoubleContractTest'
```

- 환경: 로컬 Mac arm64, OpenJDK 25.0.5.1, Gradle 9.8.2, Colima Docker
- 39건 검증 코드: `c0f756ab3ce2f5e4a31cb834c7ebc045b3048bc9`
- JUnit: 7개 suite, 테스트 39건, 실패와 오류 및 skip 0건
- 빌드 산출물: bootJar, 자식 진입점과 중첩 클래스 3개. 자식 classpath의 다른 시험 클래스 및 리소스 0개
- 실행 로그: `$ATLAS_LOCAL/out/issue-1337/runtime/`의 명령, 종료 코드, JUnit XML
- 최초 차단 해소: 다른 실행 종료 후 같은 Docker 호스트에서 자체 태그의 guard 0 확인
- 잔여 검증: 전체 P 행렬과 결제 회귀 통합, 예약 전용 L의 Compose 스모크 및 k6 실부하
- 적용 구분: P5a의 Flyway 적용과 GUI Compose 기동 완료, L의 실제 기동 0건
- 재실행 순서: 기존 결제 회귀 검증, P0와 P3b 1쌍, P 전체, L0와 L 전체
- 운영 기본값 변경 조건: B1의 교체 후 추가 점유 재현과 실제 사전 중단 신호 경로 확인

합성 자료의 판정 통과는 앱의 무중단 교체 증거가 아니다. 실제 결제사와 원격 재고, 운영 분산기의 제외 전파, 결제 포함 부하, 장기 재시도 창은 검증 대상이 아니다.

공통 설정의 변경은 #1334·#1336과 조율하고 #1342의 승인 선점, #1344의 환율 검증이 합쳐지면 새 기준 SHA로 다시 측정한다.
