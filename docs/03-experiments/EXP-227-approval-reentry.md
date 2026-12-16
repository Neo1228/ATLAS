# EXP-227: 두 프로세스 승인 복귀와 만료 인수 비교

- 상태: ✓ 시험 장치와 판정 기준 등록, 신규 실측 0건
- 트래픽 인벤토리: [S0/P0](traffic-scenario-inventory.md) 기능·장애 검증, 요청률·VU·실행 시간 미기록, 용량 주장 미해당
- 추적: [#1342와 계획 T0–T11](../plans/issue-1342-payment-auth-reentry.md), [ADR-0120](../02-decisions/adr/ADR-0120-provider-phase-claims-across-instances.md)
- 이전 근거: [EXP-132](EXP-132-two-jvm-payment-capture-remeasurement.md) 대표 회차의 매입 호출 100건·승인 대상 100개당 승인 요청 199건. 현재 기준선과 조건이 달라 참고만 적용

## 질문과 조건

동시에 돌아온 두 요청을 처리할 때 승인 호출은 줄고 결제 완료는 늦어지지 않는가? 실행자가 사라진 조건에서는 승인·매입 효과를 따로 세고 원장과 재고를 대조한다.

| 항목 | 사전 등록 |
|---|---|
| A | `0902d3f0dfc515927e4bbdf72394757dbe0a41de` + 시험 전용 import 보정 |
| B | `b2e32af7d0f5067f3fb8fa2164b38a3ddbec162e`의 후보 구현 + 같은 import 보정 |

기준선의 운영 코드는 `5d9d63ac`과 같다. A의 격리 작업트리를 준비할 때는 누락 import만 추가한 `65d69e6e9950cd693a54ff4acf6cc3ea15eedb8d`를 로컬 cherry-pick 대상으로 사용한다. B에도 같은 변경을 반영해 시험 장치의 해시를 맞춘다.
| 격리 | JDK 25, 전용 PostgreSQL 18.6 DB, 조건별 동일 SHA의 두 PID |
| 자원 | JVM당 논리 프로세서 설정 2, 최대 힙 768 MiB, DB 풀 10 |
| 입력 | 초기값 1342, SKU 재고 120, 주문당 17,200원, 쿠폰 미사용 |
| 환율 대조 | 1,332.4원/USD, 저장액 1,291센트, 원장 17,200원 |
| 대역 | 결제·환율 로컬 MockWebServer, 승인 50ms·매입 80ms 지연 |
| 정상 | 조건마다 웜업 10건 후 동시 복귀 100쌍, AB/BA/BA/AB 순서 |
| 제어군 | 단독 복귀 1건, 같은/다른 JVM에 2·8·20개 반환 |
| 장애 | 세 경계의 자식 종료, 응답 단절, 지연된 조회를 각각 10회 |
| 실시간 확인 | 실제 41초 호출 점유와 60초 작업 lease를 적용한 장애 1회 |
| 관측치 | 첫/두 응답·최종 정착 p50/p95/p99, 키별 호출 및 효과 |
| 교차 확인 | 원장·재고·주문·checkout·작업 일치, 스레드 수와 GC, 풀 대기 |

A/B 양쪽에서 모든 100개 입력을 기록한다. 같은 순번에 있는 두 컨트롤러가 최초 승인 응답보다 먼저 진입한 경우만 유효한 중첩으로 고른다. 같은 조건에서 최대 100쌍 보충이 가능하다. 입력 누락이나 상태 불일치가 나면 해당 실행을 불충분으로 판정한다. 독립 PID 미확인과 예상 밖 대역 호출도 실행 실패 조건이다.

- **정상 기준:** 결제 하나당 승인 요청·매입 요청·승인/매입 효과·분개 각 1개, 상태 불일치 0건
- **장애 기준(추정):** 장애 해소 뒤 120초 이내 복구, 재가동 뒤 효과 중복 0건
- **채택 보류:** 두 응답 또는 최종 정착 p95/p99가 A의 110% 초과, 또는 A에서 중복 미재현

안전 가드는 성능과 따로 평가한다. 목표 표본은 회차당 유효 중첩 100개와 장애 조건 51개다. 각 수치는 수집 전 추정이다.

## 검증 장치와 실행 계획

`ApprovalReentryProcessIntegrationTest`가 전용 DB·대역·검증된 자식 핸들을 소유한다. 시험 전용 source와 로컬 URI 외 입력을 차단한다. 자동 스케줄을 두 노드 모두 끈다. 장애 조건의 복구 노드만 worker bean을 만들어 명시적으로 `poll`한다. 운영 설정, 실제 계정·토큰·서명·헤더·콜백 URL 원문은 결과에 남기지 않는다.

다음은 **후속 실행 방법**이다. 기존·메인 작업트리는 건드리지 말고 각 참조를 가리키는 임시 격리 작업트리에서 각각 실행한다. T6 장시간 실행은 Docker와 JDK 25를 준비하고 적절한 격리 환경을 확보한 뒤에만 실행한다. 실제 사업자 연결을 대체 값으로 허용하지 않는다.

```sh
# 실행할 조건과 반복별로 값 지정: A/1, B/1, B/2, A/2, B/3, A/3, A/4, B/4
# A checkout 예: variant=A; run=1; mode=normal. B 장애 예: variant=B; run=fault; mode=fault.
# 중첩 부족 보충 예: variant=A; run=1-extra; mode=supplement (같은 쌍의 B도 같은 모드).
unset ATLAS_TEST_SHARD REAL_SANDBOX_OPT_IN PAYPAL_BASE_URL PAYPAL_CLIENT_ID PAYPAL_CLIENT_SECRET PAYPAL_WEBHOOK_ID
out="$PWD/.local/out/issue-1342/$variant/$run"
mkdir -p "$out"
ATLAS_TEST_FORKS=1 ATLAS_AUTH_1342_OUT="$out" ATLAS_AUTH_1342_VARIANT="$variant" ATLAS_AUTH_1342_MODE="$mode" \
  ./gradlew :Atlas-application:test --rerun-tasks --tests \
  'com.atlas.payment.ApprovalReentryProcessIntegrationTest'
cp Atlas-application/build/test-results/test/TEST-com.atlas.payment.ApprovalReentryProcessIntegrationTest.xml "$out/"
# 두 checkout에서 생성한 A와 B의 결과 디렉터리를 명시한다.
python3 docs/03-experiments/evidence/exp-227/compare.py "$baseline_output" "$candidate_output"
```

결과는 저장소에서 제외한 `.local/out`에 둔다. 비교기가 읽는 `manifest.json`, `requests.ndjson`, `effects.csv`, `states.csv`, `recovery.csv`, `resources.csv`와 Gradle 테스트 XML을 조건마다 보관한다. 결과 파일이 없거나 표본·중첩·복구 조건이 부족하면 성공으로 간주하지 않는다.

## 로컬 검증 기록

- **환경:** 2026-12-16 로컬 Mac, JDK 25.0.5.1, Gradle 9.8.2, offline 구성, 최대 worker 2·테스트 fork 1
- **첫 실행:** exit 1, `:Atlas-application:compileTestJava`의 `ApprovalNodeProcess`에서 `Map` import 누락
- **보정:** `65d69e6e`에 시험 소스의 import만 추가, 운영 코드와 스키마 변경 0건
- **재실행:** exit 0, 37초, `bootJar` 및 양쪽 모듈의 compile·Checkstyle·선택 시험 성공
- **JUnit XML:** 결제 모듈 8 suite 54건, 애플리케이션 7 suite 40건, 실패·오류·건너뜀 0건
- **격리 검사:** `measure-lock.sh guard issue-1342-verify` exit 6, 다른 소유자의 Testcontainers 감지, Database·프로세스 계약 시험 제외
- **명령 기록:** [로컬 검증 명령](../plans/issue-1342-payment-auth-reentry.md#로컬-검증-명령과-결과)

37초는 Gradle 명령의 실행 시간이다. 결제 요청의 지연이나 처리량 측정값은 아니다. 결제 모듈 시험은 첫 실행에서 끝났으며 재실행 시 Gradle 증분 결과를 XML로 확인했다.

## 결과와 한계

기준선·후보 전후 비교, 프로세스 종료, 실시간 기한 및 통계 비교기의 실측 자료 검증은 **실행하지 않음**. p95/p99와 효과 건수 차이는 측정 전까지 미확인이다.

- **로컬 한계:** 동일 호스트와 PostgreSQL 조건, 운영 트래픽·멀티 AZ·실제 자금 효과 대표성 미확인
- **표본 한계:** 100건 p99의 최댓값 인접 특성, 회차별·합산 분포 병기
- **장애 범위:** 시작 커밋 뒤 첫 GET 응답 전, 승인 효과 뒤 응답 전, 매입 커밋 뒤 주문 적용 전
- **실제 기한:** 자식은 직접 만든 핸들만 종료, 합성 작업에 DB lease 60초 등록 후 자연 경과
- **미확인:** 24시간 예산 전체, 혼합 버전, 쿠폰 사용 표본, 장기 미확정 상태의 실사업자 동작

성능 채택을 보류하더라도 최신 조회 증거 없는 미승인 종결과 낡은 응답의 상태 변경은 별개로 검토한다. 원격 재고 점유 이후 매입 규칙과 저장 FX 스냅샷은 유지한다.
