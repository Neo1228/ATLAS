# ADR-0176: Spring 자원 효율과 프로덕션 코드 구조 정리

- 상태: 채택
- 날짜: 2026-12-15
- 관련: [#1297](https://github.com/Neo1228/ATLAS/issues/1297), [EXP-199](../../03-experiments/EXP-199-spring-resource-optimization.md)
- 관련 결정: [D-269](../../00-governance/decision-log.md), [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md), [ADR-0150](ADR-0150-service-decomposition-boundary.md)

## 문제

- 광고 입찰, 인증 제한, 장바구니 fingerprint, 상품 검색 핫패스가 요청마다 Micrometer meter를 다시 등록하거나 `MessageDigest.getInstance("SHA-256")`, `JsonMapper`를 새로 만든다.
- 위치별 동시 호출 제한은 설정에 없는 UUID마다 cell과 gauge를 영구히 만들어 무한히 증가할 수 있다.
- Hikari `validation-timeout`이 `connection-timeout`보다 길고, 보조 read pool·inventory-location 모듈은 주 연결 풀 설정과 기준이 다르다.
- 테스트 shard 가중치가 실제 `atlas-application` 테스트 클래스 180개 중 91개만 포함해 무거운 통합 테스트가 이름 해시로 배치된다.
- 서비스 계층에 `Worker`, `Processor`, `Workflow` 접미사와 단일 호출자 전용 보조 클래스가 남아 있고, `Worker`/`Jdbc*Repository` 이름이 같은 책임의 다른 클래스와 섞여 있다.
- 실험 raw JSON/log/text 덤프가 저장소에 추적되고, 재사용 하네스 파일 일부가 `.gitignore`와 충돌한다.

## 결정

1. **요청 경로 할당과 등록 비용 제거**
   - `AdServingServiceImpl`: 결과·사유·이벤트 조합별 `Counter`/`Timer`를 생성 시 한 번 등록하고, SHA-256은 `ThreadLocal<MessageDigest>`와 `HexFormat`을 재사용한다.
   - `AuthAttemptLimiterImpl`, `CartCheckoutServiceImpl`: SHA-256 digest와 hex 변환을 `ThreadLocal`/`HexFormat`으로 재사용한다.
   - `OpenSearchProductSearchRepository`: 검색 본문 직렬화에 기존 `JsonMapper`를 재사용한다.
   - `RemoteLocationClient.CellGuard`: cell 생성 전에 `RemoteLocationClient`가 설정된 location endpoint를 확인하고, cell별 meter를 cell 생성 시 한 번 등록한다.
2. **transaction·연결 설정 정렬**
   - 읽기 전용 조회(`CheckoutFinalizerLeaseRepository.holds`, `CartCheckoutServiceImpl.preview`, `AdCampaignServiceImpl` 조회)에 `readOnly = true`를 적용한다.
   - Hikari `validation-timeout`을 `connection-timeout`보다 짧게 두고, 보조 read pool과 `atlas-inventory-location` 기본값을 같은 기준으로 맞춘다.
   - Hibernate JDBC batch 50과 insert/update 정렬, PostgreSQL URL의 `reWriteBatchedInserts`·`tcpKeepAlive`를 켠다. JUnit 메서드 timeout 120초, class 수명주기 timeout 300초, timeout thread dump를 설정한다.
3. **테스트·CI 자원**
   - 최근 성공한 Backend CI 실행 2회의 `CLASSTIME`에서 `atlas-application` shard 가중치 180개 클래스를 생성한다. 5회 미만 수집이라 기준선 참고값이며, CI에서 재확인한다.
   - 확인된 테스트 클래스 이름 변경과 shard 가중치 키를 함께 맞춘다.
4. **프로덕션 코드 구조 정리**
   - 예약 주기 실행 클래스는 `*Scheduler`, 결제 helper는 `PaymentRefunds`/`PaymentWebhooks`, 예약 상태 전이 helper는 `ReservationTransitions`로 이름을 정렬한다. `service..` 최상위 클래스에 `Worker`/`Processor`/`Workflow`/`Applier`/`Helper`/`Util`/`Manager`/`Support` 접미사를 금지하는 ArchUnit 규칙을 추가한다.
   - `Jdbc*Repository` 접두사를 제거해 같은 패키지의 다른 `*Repository`와 이름을 맞춘다.
   - 단일 호출자 보조 클래스는 소유 클래스의 nested class/method로 합친다: `CheckoutIdempotencyKeys`, `LocationAllocationPolicy`는 `CartCheckoutServiceImpl`, `ReservationWorkflowResponses`는 `LocationReservationServiceImpl`, `ReservationRules`는 `ReservationTransitions`.
5. **저장소 오염 제거**
   - 실험 raw JSON/log/JSONL/text 덤프는 git에서 제외하고 로컬 작업 폴더에 남긴다. 문서의 집계 표를 정본으로 유지하고 raw 파일을 가리키던 링크를 수정한다.
   - 재사용 하네스 `catalog-read-capacity.js`, `seed-catalog-read.sql`은 `.gitignore` 예외로 추적을 유지한다.
   - 근거 화면 PNG와 재현 스크립트·설정은 남긴다.

6. **남은 helper class 삭제와 테스트 대규모 정리**
   - 단일 호출자·공유 helper를 소유 클래스 nested로 합치고 top-level class를 삭제: `PaymentServiceImpl.Preconditions`, `CartCheckoutServiceImpl.HoldLimits`, `OrderServiceImpl.HistoryReader`, `LocationReservationServiceImpl.MetricsSnapshot`, `LocationReservationServiceImpl.RequestNormalizer`, `OrderServiceImpl.OwnerLocks`, `PaymentServiceImpl.OwnerLocks`, `RemoteLocationClient.CellGuard`, `ShoppingAssistantServiceImpl.ReplyAmountGuard`, `ShoppingAssistantServiceImpl.ReplyLanguageGuard`.
   - 테스트는 돈·재고·권한·동시성·transaction·복구 불변식을 남기고 중복 보안 fixture, 내부 상수·annotation·로그 문자열·private reflection·live 모델 실험 하네스, mocked SQL 세부 검증을 삭제·축약.
   - 제거한 실험 하네스·raw 데이터의 결과·설정·판정은 각 EXP/ADR 마크다운과 기존 해시 표에 보관. 추적되는 PNG 증거와 재현 스크립트는 유지.

## 대안과 trade-off

- 외부 캐시·전용 JVM 증설 대신 요청 경로 할당 제거와 설정 정렬을 먼저 적용했다. 처리량·지연 개선 수치는 별도 부하 측정 전까지 주장하지 않는다.
- 공유 DB/singleton Testcontainers와 Spring context 공유는 격리·connection 한도 위험이 커서 이번 범위에서 제외하고, 먼저 shard 가중치와 timeout으로 CI 편차를 줄였다.
- `ProductServiceImpl` 검색 read cache single-flight의 transaction 밖 이동과 광고 빈도 제한 Redis 호출의 transaction 밖 이동은 동시성·보상 경계를 다시 설계해야 하므로 후속 후보로 남긴다.
- `LocationAllocationPolicy`를 nested로 옮겨도 계산 규칙·테스트 기대값은 바꾸지 않는다.

## 결과

- 요청마다 meter 등록, digest 생성, mapper 생성이 반복되던 경로 제거
- 잘못된 location UUID로 cell·gauge가 누적되지 않음
- 읽기 전용 transaction hint, connection/timeout·batching 기본값 일관화
- shard 가중치 누락 클래스 제거(180개 가중치), JUnit timeout으로 CI hang 상한 설정
- 계층·역할 이름과 nested 구조 일관성 확보, raw 실험 파일 저장소 제거

## 검증

- `./gradlew clean check --console=plain` → BUILD SUCCESSFUL(10m 49s, exit 0), targeted `ModuleBoundaryTest`·`AdServingIntegrationTest`·`RemoteLocationClientCellGuardTest`·`AuthAttemptLimiterIntegrationTest`·`PaymentRefundsTest`·`SettlementServiceImplTest`·Scheduler tests 통과. 상세는 `EXP-199` 참고.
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

- 생산 환경 지연·CPU·메모리 개선량은 부하/profile 측정 전까지 수치화하지 않는다.
- shard 가중치는 최근 2회 실행 기반이고, 5회 이상 실행 뒤 재생성이 필요하다.
- Ad frequency cap과 catalog read cache의 외부 I/O를 DB transaction 밖으로 옮기는 작업은 별도 설계·검증이 필요하다.
- Testcontainers 공유와 Spring context 재사용은 데이터 격리 위험 검증 후 별도 ADR로 다룬다.
