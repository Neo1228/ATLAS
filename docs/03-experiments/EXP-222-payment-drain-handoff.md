# EXP-222 순차 재배포 중 결제 응답과 복구 작업의 인계

- 상태: ✓ 시험 도구 구현과 단위 검증, 결제 교체 시험과 부하 측정 외부 차단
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
bash load-tests/rolling-drain/run.sh --mode reservation-only --pairs 3 --seed 1337 --rate 2 --duration 180 --grace 45 --out "$DRAIN_OUT/L"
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
| 실제 교체와 부하 | `.omp/scripts/measure-lock.sh guard` | 6, 다른 실행의 Testcontainers 1개. load1 10.64, 기동 0건 |

```sh
./gradlew --offline --no-daemon --max-workers=1 \
  :Atlas-application:bootJar :Atlas-application:drainTestClasspath :Atlas-application:checkstyleTest \
  :Atlas-application:test --tests '*PaymentDrainFenceTest' --tests '*PaymentRecoverySchedulerTest' \
  --tests '*PlatformConfigurationTest' --tests '*SchedulingConfigurationTest' \
  --tests '*PackageLayoutRulesTest' --tests '*ConfigEnvVarReachabilityTest' --tests '*PayPalDoubleContractTest'
```

- 환경: 로컬 Mac arm64, OpenJDK 25.0.5.1, Gradle 9.8.2, Colima Docker
- 최종 검증 코드: `c0f756ab3ce2f5e4a31cb834c7ebc045b3048bc9`
- JUnit: 7개 suite, 테스트 39건, 실패와 오류 및 skip 0건
- 빌드 산출물: bootJar, 자식 진입점과 중첩 클래스 3개. 자식 classpath의 다른 시험 클래스 및 리소스 0개
- 실행 로그: `$ATLAS_LOCAL/out/issue-1337/runtime/`의 명령, 종료 코드, JUnit XML
- 외부 차단 해소: 다른 실행의 Testcontainers가 종료되고 같은 Docker 호스트에서 자체 태그의 guard가 0일 때 재실행
- guard 6으로 미실행: 결제 통합과 정합성 대사
  - 인프라 검증 제외: Compose 기동과 스모크, Flyway 적용, k6 실부하
- 재실행 순서: 기존 결제 회귀 검증, P0와 P3b 1쌍, P 전체, L0와 L 전체
- 운영 기본값 변경 조건: B1의 교체 후 추가 점유 재현과 실제 사전 중단 신호 경로 확인

합성 자료의 판정 통과는 앱의 무중단 교체 증거가 아니다. 실제 결제사와 원격 재고, 운영 분산기의 제외 전파, 결제 포함 부하, 장기 재시도 창은 검증 대상이 아니다.

공통 설정의 변경은 #1334·#1336과 조율하고 #1342의 승인 선점, #1344의 환율 검증이 합쳐지면 새 기준 SHA로 다시 측정한다.
