# EXP-219 결제 승인 복구가 구독 청구를 지연시키는지 비교

- 상태: **실행하지 않음**. 2026-12-16에 비교 도구와 판정 기준만 작성했다. 빌드·테스트·장애 주입·시간 측정 결과가 없다.
- 관련: [#1334](https://github.com/Neo1228/ATLAS/issues/1334) · [실행 계획](../plans/issue-1334-billing-recovery-isolation.md) · [ADR-0196](../02-decisions/adr/ADR-0196-failure-propagation-isolation.md) · [EXP-217](EXP-217-failure-propagation-verification.md)
- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md). 단일 프로세스 JUnit 계약 시험이다. 신규 부하 시나리오, 실제 결제, 외부 장애, 처리량·비용·SLA 주장 없음.
- 아래 수치는 측정치가 아니라 **추정 입력·판정선** 또는 해당 값의 산술 결과다. 운영 설정은 변경하지 않는다.

## 검증할 문제

결제 상태를 확인하느라 시간이 걸리면 관련 없는 구독자의 청구서까지 늦게 보일 수 있다. 현재 청구와 복구는 이미 다른 실행기를 쓴다. [기존 검증](EXP-217-failure-propagation-verification.md)은 빈 분리 근거이고 구매자가 볼 수 있는 시점의 비교값은 아니다. 실행기를 두 개 쓰는 비용을 지불해도 공용 연결 풀이나 행 잠금이 병목이면 발행은 계속 늦을 수 있다.

[청구](../../Atlas-application/src/main/java/com/atlas/application/service/SubscriptionBillingScheduler.java)와 [복구](../../Atlas-application/src/main/java/com/atlas/application/service/PaymentRecoveryScheduler.java)는 실제 빈과 서비스를 유지한다. 자동 등록을 끄고 같은 시각에 수동으로 예약한다. A만 청구 대상을 복구용 스레드로 바꾼다. 과거 커밋 두 개를 비교하면 그 사이의 재시도·오류 처리 변경이 섞인다. 풀을 늘리거나 청구 전에 대기를 넣어 원하는 결과를 만들지 않는다.

| 조건 | 청구가 쓰는 실행기 | 결제 상태 조회 8건 |
|---|---|---|
| A0 | 복구와 공유, 1스레드 | 지연 없음 |
| A1 | 복구와 공유, 1스레드 | 주문당 최초 GET 헤더 3초 지연 |
| B0 | 현행 분리, 각 1스레드 | 지연 없음 |
| B1 | 현행 분리, 각 1스레드 | 주문당 최초 GET 헤더 3초 지연 |

## 환경과 시간축

- JDK 25, Python 3.9 이상(표준 라이브러리), 로컬 Unix 소켓 Docker. 다른 작업이 없는 전용 환경에서만 수행한다. 새 JVM과 PostgreSQL 18.6 컨테이너를 조건마다 만든다. 결제·환율은 [JUnit용 loopback HTTP 대역](../../Atlas-application/src/test/java/com/atlas/payment/PayPalIntegrationTestSupport.java)만 쓴다. [대역 금지 범위](../../load-tests/REAL_PROVIDER.md)에 따라 k6·애플리케이션 서버·실제 계정·Sandbox를 쓰지 않는다.
- [실험용 설정](../../Atlas-application/src/test/java/com/atlas/payment/BillingRecoveryFixtures.java): 자동 등록 off, 청구 on·10초·50개, 복구 on·1초·10개·등록 지연 0초·점유 60초. 운영 기본 청구 off·주기 1분과 다르다. 연결 10개, 획득 500ms, 잠금 5초, SQL 30초, 결제 연결/읽기 2초/10초다. 별도 읽기 전용 세션 하나가 약 200ms 간격으로 관찰한다.
- [조건별 통합시험](../../Atlas-application/src/test/java/com/atlas/payment/BillingRecoveryIsolationIntegrationTest.java)은 1건씩 예열한 뒤 승인 대기 8건, 활성 구독 25건과 음성 대조 3건을 만든다. D는 첫 복구 예정 시각 S에서 3초 뒤다. 승인 만료를 S−1초로, 청구 기간을 D−30일부터 D까지로 맞추고 S 전에 커밋한다. 정지·취소 구독은 D, 미래 구독은 D+30일이다.
- 복구 시작 S, 청구 첫 예약 S+4초, 독립 표식 S+4초와 S+14초. 다음 예약은 **직전 종료+간격**이다. 밀린 호출이 두 개 쌓인다고 해석하지 않는다. 주입은 처음 한 번의 복구가 두 표식을 덮고, 그 안에서 각 주문 GET이 정확히 한 번이고, 응답 경과가 각각 2,990ms 이상이어야 한다(10ms 여유 추정).
- 공통 마감 C=S+84초와 첫 복구 종료 F+60초를 모두 기록하고 더 늦은 쪽까지 본다. 예상 지연 24초는 8×3초의 합이지 복구 실측치가 아니다. C 이후 발행이 성공해도 C 누락이다.

## 실행 순서

이 브랜치의 깨끗한 워크트리 루트에서 실행한다. 기존 서버나 다른 컨테이너를 종료하지 않는다. 실제 연결 설정을 담은 파일을 로드하지 않는다. 먼저 [계획의 기존 회귀 시험](../plans/issue-1334-billing-recovery-isolation.md#실행-명령과-증거)과 아래 대조군을 확인한다. 실패하거나 XML이 skipped이면 그 단계에서 중단한다.

```sh
unset ATLAS_TEST_SHARD FX_STUB_LATENCY_MS PAYPAL_BASE_URL ATLAS_PAYPAL_CAPTURE_BASE_URL
unset ATLAS_PAYMENT_PAYPAL_BASE_URL ATLAS_PAYMENT_PAYPAL_CAPTURE_BASE_URL ATLAS_PAYMENT_BOK_ECOS_BASE_URL
unset SPRING_DATASOURCE_URL SPRING_DATASOURCE_HIKARI_JDBC_URL SPRING_DATASOURCE_JNDI_NAME
unset SPRING_FLYWAY_URL SPRING_APPLICATION_JSON ATLAS_DB_SLOW_QUERY_THRESHOLD_MS
unset BILLING_ISOLATION BILLING_CONDITION BILLING_OUT BILLING_BATCH BILLING_CONTROLS
export ATLAS_TEST_FORKS=1
RUN="$PWD/.local/out/issue-1334/$(date -u +%Y%m%dT%H%M%SZ)"
./gradlew --no-daemon :Atlas-application:test --tests '*BillingRecoveryWiringTest'
python3 -B -m unittest discover -s Atlas-application/src/test/experiments -p 'test_billing_isolation.py'
for n in 49 50 51 250; do
  BILLING_BATCH="$n" ./gradlew --no-daemon :Atlas-application:test --rerun-tasks --tests '*BillingRecoveryBatchIntegrationTest' || break
done
BILLING_CONTROLS=1 ./gradlew --no-daemon :Atlas-application:test --rerun-tasks --tests '*BillingRecoveryControlsIntegrationTest' --tests '*BillingRecoveryRestartIntegrationTest'
BILLING_ISOLATION=1 BILLING_CONDITION=B1 BILLING_OUT="$RUN/pilot" ./gradlew --no-daemon :Atlas-application:test --rerun-tasks --tests '*BillingRecoveryIsolationIntegrationTest'
```

| 관문 | 필수 관찰 |
|---|---|
| [연결 계약](../../Atlas-application/src/test/java/com/atlas/application/config/BillingRecoveryWiringTest.java) | 실제 annotation의 풀 이름과 주기, 자동 등록 0, 별도 풀의 실제 스레드 접두사·각 크기 1 |
| [배치](../../Atlas-application/src/test/java/com/atlas/payment/BillingRecoveryBatchIntegrationTest.java) | 매번 새 DB. D−1ms 0건, D부터 최대 50개, D+1ms 잔여 처리. 51·250건에서 순서와 무관하게 2·5회 처리 후 각각 기간 1회 전진 |
| [오류 대조](../../Atlas-application/src/test/java/com/atlas/payment/BillingRecoveryControlsIntegrationTest.java) | 합성 한 행의 임시 제약이 전체 배치를 되돌리고, 다음 호출은 단 한 번 발행. 기존 기간 재처리와 트랜잭션 진입 순서를 바꾼 경합에서 중복 0건. 풀 고갈 시 대기만, 행 차단 시 DB 잠금만 관찰 |
| 결제 시간 초과 | 단일 GET 12초 지연. 만료 확인 응답이 UNKNOWN인 시점에 동일 시도·재고 예약 유지·매입 0, 작업 상태·횟수·다음 시각 기록. 이후 같은 주문의 정상 조회를 거쳐 VOIDED와 예약 반환 확인 |
| [재기동](../../Atlas-application/src/test/java/com/atlas/payment/BillingRecoveryRestartIntegrationTest.java) | 클래스 전체로 실행. APPLY 전 컨텍스트를 닫고 같은 DB에서 점유를 만료시킨다. 새 점유가 살아 있을 때만 이전 토큰의 완료 거절을 확인한다. 완료 후의 멱등 true와 구분한다. 재청구·결제 재호출 0건 |
| pilot | B1의 두 풀, GET 8건, 실제 점유와 첫 청구 겹침, 시계·대사·경고·관측 파일 확인. pilot은 비교에서 제외 |

대조와 pilot이 끝난 후 같은 셸에서 [비교 도구](../../Atlas-application/src/test/experiments/billing_isolation.py)를 사용한다. `matrix`도 종료 시 보고서를 작성한다. `report`는 원자료로 다시 계산하며 Gradle과 Docker를 호출하지 않는다.

```sh
python3 -B Atlas-application/src/test/experiments/billing_isolation.py matrix --seed 20261216 --blocks 8 --out "$RUN"
python3 -B Atlas-application/src/test/experiments/billing_isolation.py report --out "$RUN"
./gradlew --no-daemon check
```

## 판정과 보존

1. 네 조건 한 묶음이 한 표본이다. 1=A0, 2=A1, 3=B0, 4=B1. 1243·2314·3421·4132를 두 번씩 두고 묶음 순서만 섞는다. 최소 5묶음, 기본 8묶음이다. 조건마다 깨끗한 커밋과 실행 환경이 같아야 한다. 비교 중 다른 작업은 금지한다.
2. [행 대사](../../Atlas-application/src/test/java/com/atlas/payment/BillingRecoveryAudit.java)와 [SQL](../../Atlas-application/src/test/resources/billing-isolation/audit.sql)은 시험 전 저장한 약정값으로 검증한다. 청구서마다 OPEN 1건·시도 0·78,000원·기간 1회 전진·실패 횟수 유지, 음성 대조 발행 0이다. 25개의 합성 명목 금액은 1,950,000원이며 매출이 아니다. 복구 8건은 APPLY 완료, 결제 VOIDED, 주문과 checkout FAILED, 각 재고 1/0/0(가용/예약/확정), 매입·정산 0건이어야 한다.
3. [시간축](../../Atlas-application/src/test/java/com/atlas/payment/BillingRecoveryTimeline.java)은 실행 예정→진입, 연결 획득, 모델 생성→커밋, 커밋→최초 관찰을 구분한다. 지표는 최초 약정 D 대비 `pg_xact_commit_timestamp(xmin)` 지연이다. 모델 시각을 커밋으로 대체하지 않는다. 25건을 전체 표본으로 nearest rank p50·p95·p99·최대를 기록한다. 한 트랜잭션이면 25건이 독립 관찰값은 아니다.
4. ΔA=p95(A1)−p95(A0), ΔB=p95(B1)−p95(B0), 차분=ΔA−ΔB. A0·B0 각각 p95 20초 이내를 사전 대조로 둔다. **모든** 유효 묶음에서 ΔA≥10초, B1 p95≤20초, ΔB≤5초, B1의 실제 청구와 복구 겹침 및 위 대사를 모두 만족해야 `supported`이다. 하나라도 보호선 밖이면 `not-protected`, 공유 경합이 재현되지 않으면 `inconclusive`다.
5. XML skip, 파일 누락, 주입 실패, 자동 등록, 시간 역전·시계 오차 상한 10ms 초과 또는 초당 평균 관찰 1회 미만은 묶음 전체가 무효다. 목표 관찰 주기는 약 200ms이며 최장 관찰 공백도 남긴다. 원본을 남긴 채 같은 순서로 최대 한 번 재시도한다. 반면 청구·복구 누락, 금전·재고 이상, 연결 실패, 경고는 결과다. `unsafe`면 그 즉시 다음 조건을 멈추며 다시 뽑지 않는다. 느린 무장애 조건도 중단한다. 중단·혼합 표본을 성공으로 승격하지 않는다.
6. `$RUN/matrix.json`에 SHA·환경·시드·순서, `report.json`에 묶음별 수치·판정·배제 이유와 차분의 n·중앙값·범위를 남긴다. `block-NN-회차/순번-조건/`에는 `launch.json`, `manifest.json`, `timeline.csv`, `pools.csv`, `billing.csv`, `recovery.csv`, `scheduler.log`, 허용 행만 남긴 `gradle.log`와 실행 상태만 남긴 XML이 있다. 합성 UUID는 대사 파일에만 둔다. 원시 결제 본문·비밀·매개변수는 보고서로 복사하지 않는다.

## 실패 시 조치와 한계

- 미발행 최고 연령이 20초를 넘으면 시간축에 표시한다. 매입·정산·재고 이상은 즉시 예약 중단 후 진행 중 트랜잭션 반환을 기다리고 두 소유 업무를 대사한다. 직접 INSERT·완료 처리로 숫자를 맞추지 않는다. 컨테이너와 예약은 해당 JUnit 실행만 정리한다. 운영 변경이 없어 운영 롤백은 없다.
- B1도 늦으면 첫 진입 지연부터 본다. 진입 뒤라면 연결 획득 시간·대기 수와 DB 잠금, 모델→커밋과 GC 누적 변화 순으로 대조한다. 시간상 동시 발생만으로 원인을 확정하지 않는다. A/B 모두 같은 관찰 비용이 있으며 표본 사이의 짧은 대기는 놓칠 수 있다. 공용 풀 확대의 근거로 쓰지 않는다.
- 실제 다중 인스턴스 재배포·네트워크·운영 주기·실거래 분포는 검증하지 않는다. [#1341](https://github.com/Neo1228/ATLAS/issues/1341) 구독 상태 전이 변경 전에 기준선을 남기고 [#1337](https://github.com/Neo1228/ATLAS/issues/1337)의 재배포와 [#1336](https://github.com/Neo1228/ATLAS/issues/1336) 풀 변경은 같은 시간창에 섞지 않는다. [#1342](https://github.com/Neo1228/ATLAS/issues/1342) 승인 대역과 [#1344](https://github.com/Neo1228/ATLAS/issues/1344) 환율 대역을 합칠 때 GET 지연의 단회 소비와 초기화를 다시 확인한다.
- **결과: 미확정.** 다음 기록에는 실제 구현 SHA, VM·JVM·DB·관찰 비용, 통과한 대조 항목과 실패 원인, 묶음별 네 p95·ΔA·ΔB·차분·C와 F+60초의 청구/종결 건수·최대 대기·경고·배제 근거를 붙인다. 유의성이나 운영 환경의 개선율을 주장하지 않는다.
