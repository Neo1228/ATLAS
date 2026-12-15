# EXP-199 Spring 자원 최적화와 코드 구조 정리 검증

- 상태: 검증 완료
- 날짜: 2026-12-15
- 관련: [#1297](https://github.com/Neo1228/ATLAS/issues/1297), [ADR-0176](../02-decisions/adr/ADR-0176-spring-resource-and-code-structure-cleanup.md), [D-269](../00-governance/decision-log.md)

## 목적

- 요청·스케줄러 경로의 반복 meter 등록, 해시·직렬화 객체 생성, 무한 cell/gauge 증가를 제거한다.
- Hikari, Hibernate, Tomcat, test JUnit 설정을 같은 기준으로 맞춘다.
- CI shard 가중치 누락과 서비스 계층 이름·nested 구조 불일치, raw 실험 파일 추적을 정리한다.

## 조건

- 코드 기준: `perf/1297-spring-resource-optimization`
- 테스트/CI 기준: `atlas-application` test class 180개, 최근 성공 Backend CI 실행 `49469427452`, `49472833452`의 `CLASSTIME`
- 외부 공식 문서 조사: ADR-0176의 Micrometer, JDK 25, Jackson, Spring transaction/TestContext, JUnit, Gradle, Testcontainers 링크
- 부하·지연 측정: 이번 회차에서 별도 load 실험 미실행(구조·설정 변경과 회귀 검증만 수행)

## 결과

### shard 가중치

- `python3 scripts/ci/update-test-shard-weights.py --run 49469427452 --run 49472833452 --write`
  - 수집 성공 2회, 클래스 180개, 실행당 클래스 시간 합 평균 1,568초(최소 1,530, 최대 1,606)
  - 기존 파일: 클래스 91개, 실행마다 파일에 없는 클래스 평균 88.5개(시간 1,067초, 합의 68%)가 이름 해시로 배정
  - 기존 최대 shard 클래스 시간 합 평균 522초, 최대/평균 1.331
  - 새 가중치 학습 실행 기준 399초, 최대/평균 1.018
  - 5회 미만 수집이라 참고값이며 CI 반복 실행으로 재확인 필요

### 적용 항목

| 영역 | 변경 | 검증 상태 |
|---|---|---|
| 광고 입찰·이벤트 | finite meter 사전 등록, `ThreadLocal` SHA-256, `HexFormat` | `AdServingIntegrationTest` 통과 |
| 인증·장바구니 | `ThreadLocal` SHA-256/hex 재사용 | `AuthAttemptLimiterIntegrationTest`, `CheckoutBehaviorTest` 통과 |
| 상품 검색 | 기존 `JsonMapper` 재사용 | `OpenSearchProductSearchRepositoryTest` 통과 |
| 위치 호출 | endpoint 사전 검증, cell별 meter 재사용, unknown UUID cell/gauge 생성 차단 | `LocationCellGuardTest` 통과 |
| transaction | `holds`, `preview`, 광고 조회 `readOnly = true` | `ModuleBoundaryTest`, `CheckoutBehaviorTest` 통과 |
| Hikari/JPA/HTTP/테스트 | validation/connection timeout 정렬, batching, JUnit timeout | 설정 검증·전체 `clean check` 결과 참고 |
| 이름·nested | `Worker`→`Scheduler`, `Processor`/`Workflow` 대체 이름, `Jdbc*Repository` 접두사 제거, 단일 호출자 helper nested | `ModuleBoundaryTest`와 impacted module test 통과 |
| 저장소 정리 | raw JSON/log/JSONL/text 실험 덤프 git 제외, 재사용 하네스 ignore 예외, 관련 문서 경로 수정 | `git ls-files -ci --exclude-standard` 0건 |

### 실행 명령

- targeted: `./gradlew :atlas-order:test --tests 'com.atlas.order.service.impl.CartCheckoutAllocationPolicyTest' --tests 'com.atlas.order.service.impl.CheckoutBehaviorTest' :atlas-application:test --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.application.provider.location.LocationCellGuardTest' --tests 'com.atlas.account.AuthAttemptLimiterIntegrationTest' --tests 'com.atlas.ad.AdServingIntegrationTest' --tests '*SchedulerTest' --console=plain` → BUILD SUCCESSFUL
- 전체: `./gradlew clean check --console=plain` → BUILD SUCCESSFUL (9m 8s, exit 0)

## 한계

- 처리량·지연·CPU 절감량은 부하 profile 측정 전까지 수치로 주장하지 않는다.
- shard 가중치 수치는 2회 CI 실행 기반 참고값이다.
- 대용량 통합 테스트, Testcontainers 공유, Spring context cache 공유는 위험·자원 측정 후속 과제다.
