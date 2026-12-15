# ADR-0176: Spring 자원 효율과 프로덕션 코드 구조 정리

- 상태: 채택
- 날짜: 2026-12-15
- 관련: [#1297](https://github.com/Neo1228/ATLAS/issues/1297), [EXP-199](../../03-experiments/EXP-199-spring-resource-optimization.md), 후속 [ADR-0180](ADR-0180-external-io-transaction-boundary.md)
- 관련 결정: [D-269](../../00-governance/decision-log.md), [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md), [ADR-0150](ADR-0150-service-decomposition-boundary.md)

## 문제

- 광고 입찰, 인증 제한, 장바구니 fingerprint, 상품 검색 핫패스의 요청별 Micrometer meter 재등록과 `MessageDigest.getInstance("SHA-256")`, `JsonMapper` 생성
- 설정에 없는 UUID마다 위치별 cell과 gauge를 영구 생성하는 무한 증가 가능성
- Hikari `validation-timeout`이 `connection-timeout`보다 긴 설정과 보조 read pool, `Atlas-inventory-location` 모듈의 기준 차이
- 테스트 shard 가중치의 `Atlas-application` 테스트 클래스 180개 중 91개만 포함, 무거운 통합 테스트의 이름 해시 배치
- 서비스 계층의 `Worker`, `Processor`, `Workflow` 접미사와 단일 호출자 전용 보조 클래스, `Worker`/`Jdbc*Repository` 이름 혼재
- 실험 raw JSON/log/text 덤프의 추적과 재사용 하네스 파일 일부의 `.gitignore` 충돌

## 결정

1. **요청 경로 할당과 등록 비용 제거**
   - `AdServingServiceImpl`: 결과, 사유, 이벤트 조합별 `Counter`/`Timer` 생성 시 1회 등록, SHA-256 `ThreadLocal<MessageDigest>`/`HexFormat` 재사용
   - `AuthAttemptLimiterImpl`, `CartCheckoutServiceImpl`: SHA-256 digest와 hex 변환의 `ThreadLocal`/`HexFormat` 재사용
   - `OpenSearchProductSearchRepository`: 검색 본문 직렬화의 기존 `JsonMapper` 재사용
   - `RemoteLocationClient.CellGuard`: cell 생성 전 location endpoint 확인, cell 생성 시 cell별 meter 1회 등록
2. **transaction과 연결 설정 정렬**
   - 읽기 전용 조회(`CheckoutFinalizerLeaseRepository.holds`, `CartCheckoutServiceImpl.preview`, `AdCampaignServiceImpl` 조회)의 `readOnly = true` 적용
   - Hikari `validation-timeout`을 `connection-timeout`보다 짧게 설정, 보조 read pool과 `Atlas-inventory-location` 기본값 정렬
   - Hibernate JDBC batch 50, insert/update 정렬, PostgreSQL URL `reWriteBatchedInserts`/`tcpKeepAlive` 활성화, JUnit method timeout 120초, class 수명주기 timeout 300초, timeout thread dump 설정
3. **테스트와 CI 자원**
   - 최근 성공 Backend CI 2회의 `CLASSTIME` 기반 `Atlas-application` shard 가중치 180개 클래스 생성, 5회 미만 수집 참고값과 CI 재확인 조건 명시
   - 테스트 클래스 이름 변경과 shard 가중치 키 정렬
4. **프로덕션 코드 구조 정리**
   - 예약 주기 실행 클래스 `*Scheduler`, 결제 helper `PaymentRefunds`/`PaymentWebhooks`, 예약 상태 전이 helper `ReservationTransitions` 이름 정렬, `service..` 최상위 클래스의 `Worker`/`Processor`/`Workflow`/`Applier`/`Helper`/`Util`/`Manager`/`Support` 접미사 금지 ArchUnit 규칙 추가
   - `Jdbc*Repository` 접두사 제거와 같은 패키지 `*Repository` 이름 정렬
   - 단일 호출자 보조 클래스의 소유 클래스 nested class/method 병합: `CheckoutIdempotencyKeys`, `LocationAllocationPolicy`는 `CartCheckoutServiceImpl`, `ReservationWorkflowResponses`는 `LocationReservationServiceImpl`, `ReservationRules`는 `ReservationTransitions`
5. **저장소 오염 제거**
   - 실험 raw JSON/log/text 덤프의 git 제외와 로컬 작업 폴더 보관, 문서 집계 표 정본 유지와 raw 링크 수정
   - 재사용 하네스 `catalog-read-capacity.js`, `seed-catalog-read.sql`의 `.gitignore` 예외 추적 유지, `traffic-audit-2026-12.jsonl` 정본 추적 유지
   - 근거 화면 PNG와 재현 스크립트, 설정 보존
6. **남은 helper class 삭제와 테스트 대규모 정리**
   - 단일 호출자와 공유 helper의 소유 클래스 nested 병합 및 top-level class 삭제: `PaymentServiceImpl.Preconditions`, `CartCheckoutServiceImpl.HoldLimits`, `OrderServiceImpl.HistoryReader`, `LocationReservationServiceImpl.MetricsSnapshot`, `LocationReservationServiceImpl.RequestNormalizer`, `OrderServiceImpl.OwnerLocks`, `PaymentServiceImpl.OwnerLocks`, `RemoteLocationClient.CellGuard`, `ShoppingAssistantServiceImpl.ReplyAmountGuard`, `ShoppingAssistantServiceImpl.ReplyLanguageGuard`
   - 테스트의 돈, 재고, 권한, 동시성, transaction, 복구 불변식 보존과 중복 보안 fixture, 내부 상수, annotation, 로그 문자열, private reflection, live 모델 실험 하네스, mocked SQL 세부 검증 삭제·축약
   - 제거한 실험 하네스와 raw 데이터의 결과, 설정, 판정은 각 EXP/ADR 마크다운과 기존 해시 표에 보관, 추적 PNG 증거와 재현 스크립트 유지

## 대안과 trade-off

- 외부 캐시와 전용 JVM 증설 대신 요청 경로 할당 제거와 설정 정렬 우선, 처리량·지연 개선 수치는 별도 부하 측정 전까지 미주장
- 공유 DB/singleton Testcontainers와 Spring context 공유는 격리와 connection 한도 위험으로 범위 제외, shard 가중치와 timeout으로 CI 편차 축소
- `ProductServiceImpl` 검색 read cache single-flight의 transaction 밖 이동과 광고 빈도 제한 Redis 호출의 transaction 밖 이동은 동시성·보상 경계 재설계가 필요한 후속 후보
- `LocationAllocationPolicy` nested 이동과 계산 규칙·테스트 기대값 보존

## 결과

- 요청마다 meter 등록, digest 생성, mapper 생성이 반복되던 경로 제거
- 잘못된 location UUID로 cell과 gauge 누적 차단
- 읽기 전용 transaction hint, connection/timeout, batching 기본값 일관화
- shard 가중치 누락 클래스 제거(180개 가중치), JUnit timeout으로 CI hang 상한 설정
- 계층과 역할 이름, nested 구조 일관성 확보, raw 실험 파일 저장소 추적 제거

## 검증

- `./gradlew clean check --console=plain` → BUILD SUCCESSFUL(1h 51m 24s, exit 0), targeted `ModuleBoundaryTest`, `AdServingIntegrationTest`, `RemoteLocationClientCellGuardTest`, `AuthAttemptLimiterIntegrationTest`, `PaymentRefundsTest`, `SettlementServiceImplTest`, Scheduler tests 통과, 상세는 `EXP-199`
- 외부 근거 확인 출처:
  - Micrometer registry 성능 지침: https://docs.micrometer.io/micrometer/reference/concepts/registry.html
  - JDK 25 `MessageDigest`: https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/security/MessageDigest.html
  - Jackson performance: https://github.com/fasterxml/jackson-docs/wiki/presentation:-jackson-performance
  - Spring transaction annotations: https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/annotations.html
  - Spring TestContext cache: https://docs.spring.io/spring-framework/reference/testing/testcontext-framework/ctx-management/caching.html
  - JUnit timeouts: https://docs.junit.org/6.1.3/writing-tests/timeouts.html
  - Gradle Test task: https://docs.gradle.org/current/dsl/org.gradle.api.tasks.testing.Test.html
  - Testcontainers lifecycle: https://java.testcontainers.org/test_framework_integration/manual_lifecycle_control/

## 한계

- 생산 환경 지연, CPU, 메모리 개선량은 부하/profile 측정 전까지 미수치화
- shard 가중치는 최근 2회 실행 기반 참고값, 5회 이상 실행 뒤 재생성 조건
- Ad frequency cap과 catalog read cache의 외부 I/O를 DB transaction 밖으로 옮기는 작업은 별도 설계·검증 대상
- Testcontainers 공유와 Spring context 재사용은 데이터 격리 위험 검증 후 별도 ADR 검토
