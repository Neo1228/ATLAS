# EXP-084: 테스트 중복 감사와 중복 검증 3건 제거

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**상태:** 로컬 측정, 공유 머신(다른 작업 동시 실행), 시간은 성능 근거에서 제외

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 999 tests; 169 classes |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Test audit; no experiment workload |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 목적과 범위

- 범위: `.omp/rules/test-hygiene.md` 첫 번째 삭제 근거만
- 근거 내용: 더 낮은 계층, 더 정확한 테스트의 동일 동작 검증
- 목표: 테스트 수 축소가 아니라 목(mock)으로 같은 불변식을 한 번 더 고정한 테스트의 탐색
- 시간 단축: 목표에서 배제

## 기준선

- 대상 커밋: `546d8002`(origin/main), 변경 없는 worktree
- 명령: `./gradlew --no-daemon --console=plain clean check`, 래퍼 `$TMPDIR/afull.sh`
- 결과: `BUILD SUCCESSFUL`
- JUnit XML 합계: 클래스 169개, 테스트 999건, 실패 0, 건너뜀 0
- 소스 집계: `@Test`/`@ParameterizedTest` 926건, 파라미터 테스트의 실행 수 증가
- 실행 범위: `atlas-application` 테스트만 실제 실행, 클래스별 시간 합 281초
- 나머지 모듈 `test`: Gradle 빌드 캐시 복원(`FROM-CACHE`), 시간은 이전 실행 값
- 최장 클래스(합 281초): `LocationFaultConvergenceIntegrationTest` 21.6초, `BuyerFlowIntegrationTest` 19.5초
- 다음 순위: `PayoutDispatchProviderIntegrationTest` 19.2초, `LocationReservationServiceIntegrationTest` 18.0초
- 중복 입증 0건, 전부 유지

## 방법

1. 클래스별 테스트 메서드 이름과 SUT 나열
2. 같은 SUT 메서드를 같은 단정 의도로 확인하는 쌍 탐색
3. 테스트당 `verify`, `times`, `never` 밀도 계산, 목 호출 횟수 고정 클래스 선별
4. 상위: `CheckoutBehaviorTest` 4.2, `OrderReturnServiceImplTest` 4.0, `PayPalWebhookServiceTest` 3.5건/테스트
5. 후보 본문 검토, 덮는 테스트의 실제 PostgreSQL 통합 테스트 여부 확인
6. 삭제 대상이 지키던 동작을 깨는 변이(mutation) 삽입
7. 삭제 대상과 덮는 테스트의 동시 실패 확인

## 삭제한 테스트 3건

| 삭제한 테스트 | 같은 불변식을 덮는 테스트 | 변이 | 변이 결과 |
| --- | --- | --- | --- |
| `PayPalWebhookOperatorServiceImplTest.idempotencyKeyCannotBeReusedForDifferentActorEventOrReason` | `PaymentLifecycleIntegrationTest.webhookOperatorIdempotencyAndAuditSurviveQueueDeletion`(같은 키, 다른 actor/event/reason이면 conflict, 감사 행 1건) | `PayPalWebhookOperatorServiceImpl` 재생 검사에서 `!record.actor().equals(actor)` 조건 제거 | 삭제 대상 실패, 덮는 통합 테스트 실패 |
| `PayPalWebhookOperatorServiceImplTest.durableAuditHistoryStopsFourthRequeue` | `PaymentLifecycleIntegrationTest.threeRequeueLimitSurvivesWorkerDeletionAndQueueRecreation`(큐 행 삭제에도 4번째 재큐 conflict, 감사 3건) | `manualRequeues >= MAX_MANUAL_REQUEUES`를 `>`로 변경 | 삭제 대상 실패, 덮는 통합 테스트 실패 |
| `PayPalWebhookServiceTest.orderCaptureRedeliveryRetriesReconciliationAfterFailure` | `PaymentLifecycleIntegrationTest.sameCaptureWebhookRedeliveryRetriesOrderReconciliationAfterEventCommit`(재조정 실패 뒤 같은 webhook 재전달의 재조정 재호출, 이벤트 PROCESSED) | `PayPalWebhookService`의 `orders.reconcilePayment` 호출 줄 제거 | 삭제 대상 실패, 덮는 통합 테스트 실패 |

- 변이 실행: 변이당 1회(표본 3건, 반복 없음)
- 변이 결과 확인 후 rollback, 저장소 미포함
- 세 번째 변이: 단위 테스트 `captureWebhookTransactionRunsInsideOwnerLockAndReconciliationRunsAfterRelease`도 실패
- 같은 변이: 단위 테스트 `webhookAndRealOrderOwnerLockCompleteWithoutPaymentToOrderLockCycle`도 실패
- 주문 경로 재조정 호출: 삭제 후에도 단위 테스트 2건, 통합 테스트 1건이 담당

### 삭제 근거

- 근거 1: 중복 검증(규칙 1)
- 근거 2: 목이 현실을 대체(규칙 5), 삭제 대상 3건 모두 저장소·서비스를 목으로 대체
- 호출 횟수 고정: `verify(..., never())`/`times(2)`
- 삭제 전 확인: 삭제 대상만 가진 단정의 존재 여부
- 첫 두 건: 통합 테스트가 같은 입력, 같은 결과를 실제 DB로 확인
- 세 번째: 주문 경로 재조정의 소유자 잠금 해제 뒤 실행 단정이 `captureWebhookTransactionRunsInsideOwnerLockAndReconciliationRunsAfterRelease`에 잔존

## 기각한 후보와 이유

| 후보 | 기각 이유 |
| --- | --- |
| `order`/`payment`의 `OwnerLockRegistryTest` 두 개(본문 diff 0줄) | SUT 두 개, 테스트 중복 아님(상세 아래) |
| `ExpirySweepPolicyTest`(order)와 `AdmissionExpirySweepPolicyTest` | 서로 다른 SUT 클래스(본문 diff 40줄) |
| `InventoryLocationLayerBoundaryTest`와 `ModuleBoundaryTest` | `ModuleBoundaryTest`에 `inventorylocation` 참조 0건, 구조 테스트라 보존 대상 |
| `FxRateCallCostIntegrationTest.identicalAmountConversionsReuseTheCachedQuote`와 `CachingExchangeRateProviderTest.repeatedLookupsWithinTtlHitTheDelegateOnce` | EXP-041 인용 테스트, 클래스 1.8초, context 공유로 삭제 이득 0 |
| `PayPalWebhookServiceTest.checkoutCaptureRedeliveryRetriesReconciliationAfterFailure` | 단정이 이 테스트에만 존재(변이 3종 상세 아래) |
| `PayPalWebhookOperatorServiceImplTest`의 나머지 7건 | 같은 단정의 통합 테스트 미발견, 유지 |
| `PayPalWebhookRetryHistoryRedactionTest`와 `PayPalWebhookOperatorSecurityTest.authenticatedReadReturnsSafePage...` | 검증 DTO 상이(pending page, summary, exhausted page) |
| `FxRateLatencyProbeTest`(1.7초)와 `InventoryFlashSaleContentionIntegrationTest`(5.1초, 최대 128 스레드) | 측정 도구, 옵트인 분리 후보(상세 아래) |
| `LocationFaultConvergenceIntegrationTest`(21.6초, sleep, await 7곳) | 간헐 실패 근거 0, EXP-097 결과 추종(상세 아래) |
| `PayPalWebhookServiceTest` 이외 웹훅 재조정 경로 | 별도 단정 없음, 통합 검증으로 충분 |

### 후보별 상세

- `OwnerLockRegistryTest` 두 개: 두 모듈의 같은 이름 클래스 각각 검증, SUT 두 개
- `OwnerLockRegistryTest` 실행(EXP-105): 두 클래스 `diff` 비교
- 차이: `package` 줄, `@Component` import와 어노테이션, `public` 한정자까지 7줄
- 락 로직 본문: 동일
- `OwnerLockRegistryTest` 결정: 클래스 통합은 모듈 경계(order와 payment의 상호 비의존) 설계 판단이라 감사 범위 밖
- `OwnerLockRegistryTest` 유지: SUT가 둘인 동안 삭제 보류
- `OwnerLockRegistryTest` 재검토: 한쪽만 수정되고 다른 쪽 미추종인 변경의 `git log` 1건, 또는 `ModuleBoundaryTest`의 공용 모듈 허용 전환
- `ExpirySweepPolicyTest`: 서로 다른 SUT, 본문 diff 40줄
- `InventoryLocationLayerBoundaryTest`: `ModuleBoundaryTest`에 `inventorylocation` 참조 0건(grep), 구조 테스트라 규칙상 보존
- `FxRateCallCostIntegrationTest`: 불변식 중복이나 EXP-041의 측정 근거 인용, 클래스 전체 1.8초, 같은 Spring context 공유로 삭제 이득 0
- `checkoutCaptureRedeliveryRetriesReconciliationAfterFailure`: 재조정 재시도는 통합 테스트와 중복, 소유자 잠금 경계 단정은 이 테스트 전용
- `checkoutCaptureRedeliveryRetriesReconciliationAfterFailure` 실행(EXP-105): 병합 전 `origin/main` 별도 worktree, 변이 3종, 매번 원본과 `cmp` 일치 복원
- 변이 (a): 체크아웃, 주문 재조정 두 호출 모두 소유자 잠금 안으로 이동, 3건 중 3건 실패
- 변이 (b): 체크아웃 재조정만 잠금 안으로 이동, 3건 중 2건 실패
- 변이 (b) 실패 2건: 이 테스트와 `captureWebhookTransactionRunsInsideOwnerLockAndReconciliationRunsAfterRelease`, 후자는 `findByAttemptId` 잠금 밖 단정을 공유하나 이 변이가 그 호출 위치도 이동
- 변이 (c): `findByAttemptId`는 잠금 밖, 체크아웃 재조정 호출만 `withPayPalWebhookOwnerLock` 안으로 이동, 이 테스트 1건만 실패, 나머지 2건 통과
- 무변경 대조군: 3건 모두 통과(`BUILD SUCCESSFUL`)
- 결론: 체크아웃 경로 재조정의 잠금 해제 뒤 실행 단정은 이 테스트 전용, 실행으로 확인(근거: 변이 (c), n=1)
- `PayPalWebhookOperatorServiceImplTest` 나머지 7건: 재생 시 큐 무변경, 새 재큐의 큐
- 위 7건의 나머지: 감사 기록, NOT_FOUND/CONFLICT 구분, lost update 경합, 페이지 경계
- 동일 단정 통합 테스트: 미발견
- `PayPalWebhookRetryHistoryRedactionTest`: DTO 상이(pending page, summary와 exhausted page)
- 목 호출 밀도 상위(`CheckoutBehaviorTest`, `PayoutDispatchApprovalCommitServiceTest`, `AccountServiceTest`): 서비스의 포트 호출이 계약, 하위 계층·통합 테스트의 동일 단정 미발견
- `FxRateLatencyProbeTest`: 1.7초, 단정 `isNotEmpty()`
- `InventoryFlashSaleContentionIntegrationTest`: 5.1초, 최대 128 스레드
- 공통: 측정 도구의 `check` 배치, 규칙 4 해당 가능성
- 두 테스트 유지 이유: EXP-041/EXP-044의 재현 방법 직접 인용, 옵트인 방식과 문서 수정의 동시 필요, 정리 종류(중복 제거와 실험 분리)의 상이
- 두 테스트 결정: 이 PR 미포함, 후속 후보
- `FlashSale` oversell 불변식(`available` 음수 아님, `available + reserved` 보존) 대조(EXP-105): `InventoryConcurrencyIntegrationTest`와 본문 비교
- `InventoryConcurrencyIntegrationTest` 확인: `accepted == capacity`, `available == 0`
- 이어서: `reserved == capacity`, `claimed == 0`
- 합계: 초기 용량(`assertConserved`), 같은 PostgreSQL
- 겹침: oversell, 보존 불변식
- 비겹침: `FlashSale` 처리량 보고, 128 스레드 규모
- 결정: 중복 제거 감사에서 제외, 실험의 `check` 옵트인 분리를 별도 정리로 분리
- 재검토: EXP-041/EXP-044 재현 방법의 옵트인 명령 전환 PR, 또는 두 클래스 중 하나의 CI 간헐 실패 1건
- `LocationFaultConvergenceIntegrationTest`(21.6초, sleep, await 7곳): 최장이나 감사 시점의 간헐 실패 로그·반복 실행 증거 0, 근거 없는 축소 배제
- 이후 [EXP-097](EXP-097-ci-observation.md): CI의 LocationFault 계열 간헐 실패 관측, 원인은 죽은 DB 대기의 컨텍스트 종료 지연, #609로 이관
- 결정: 중복 근거 아님, 축소 배제
- 재검토: EXP-097 재수집의 재실패, 또는 클래스 시간 합이 shard 시간의 10% 초과

## 한계

- 후보 탐색: 이름과 본문 읽기 기반, 미탐 중복 가능성
- 검증 0건: 커버리지 도구로 같은 분기 통과 여부
- 결정: 이 저장소의 커버리지 gate 부재(테스트 정리 기준 5번), 도구 신규 도입은 감사 범위 밖
- 대체: 후보마다 변이 실행으로 같은 단정 여부 직접 확인
- 재검토: 커버리지 gate 도입, 또는 리뷰의 미탐 중복 1건 지적
- 변이: 수동 선정 3건과 EXP-105의 3종, 변이 점수 계산 아님
- 결정: 변이 점수 계산(예: PIT 도입)은 도구 도입이라 범위 밖, 삭제 판단은 후보별 변이 실행으로 충분
- 재검토: 삭제 PR의 1회 10건 이상 확대
- 기준선 시간: 공유 머신 값, 일부 모듈은 캐시 복원 값이라 성능 근거에서 제외
- 삭제 후 `clean check` 결과: PR 본문 기록

## EXP-105 종결 결과

- 재실행 표기: 변이 3종, 무변경 대조(PayPalWebhookServiceTest 3/3 등), 롤백 드릴은 이전 에이전트 보고 값
- 이 에이전트: 재실행 없음, local-only(이전 에이전트 보고)
- 인벤토리 삼각형 1건: 후보표의 체크아웃 재조정 잠금 경계 주장
- 결정: 변이로 검증한 유일한 단정이라 테스트 유지
- 실행 범위: 기존 테스트 3건, 신규 `check` 테스트 0, production 코드 무변경

| 변이 | 변경 | 결과 |
|---|---|---|
| no-change | `./gradlew --no-daemon --console=plain :atlas-application:test --tests 'com.atlas.application.service.PayPalWebhookServiceTest'` | 3/3 통과, `BUILD SUCCESSFUL` |
| negative 1 | 체크아웃, 주문 재조정 모두를 owner-lock lambda 안으로 이동 | 3/3 실패 |
| negative 2 | 체크아웃 재조정과 그 안의 `findByAttemptId`를 lock 안으로 이동, 주문 재조정은 밖 | 2/3 실패, `findByAttemptId` 잠금 밖 단정 추가 발동 |
| negative 3 | 원래 `findByAttemptId`는 밖, 체크아웃 `reconcile` 호출만 `withPayPalWebhookOwnerLock`으로 감쌈 | 대상 테스트 1/3 실패, 다른 2건 통과 |

- 각 변이: 위의 동일 Gradle 명령 실행, 표본은 변이별 1회, 신뢰도 구간 미주장
- 매 변이 뒤 production 파일과 복원 파일의 `cmp` 일치 확인
- 세 번째 변이: 의도한 checkout-only 단정의 격리
- 환경: JDK 25, 단일 JVM, 세 테스트, Docker/PostgreSQL 의존 테스트 미포함
- 의미: 기존 테스트가 더 정확한 통합 테스트와 비중복이라는 근거
- 추가 확인: 두 모듈 `OwnerLockRegistry` 본문 차이는 package, `@Component` import/annotation, visibility까지 7줄
- 추가 확인: `InventoryFlashSaleContentionIntegrationTest`의 oversell/conservation assertion은 `InventoryConcurrencyIntegrationTest`의 PostgreSQL 검증과 중복
- 차이: 처리량 보고, 128-thread 범위
- 결정: 테스트 유지, 옵트인 분리 후보
- 되돌리기 드릴: 임시 worktree의 `origin/main`에 `git apply "$PATCH"` 적용, `git apply -R "$PATCH"` 역적용
- 검증: `git diff --exit-code`와 `cmp` 통과, 원본 파일과 바이트 단위 일치
- 컴파일 코드: 무변경

### Claims (claim | evidence | confidence)

| Claim | Evidence | Confidence |
| --- | --- | --- |
| 체크아웃 재조정은 owner lock 해제 뒤 실행, 이 단정은 유지 테스트로 담당 | no-change 3/3 통과, 변이 대상 1/3 실패, `cmp` 복원 | local-only |

## 검증 상태

- 측정: 기준선 999건 실패 0, 삭제 3건 변이 각 1회, EXP-105 변이 3종
- 계산: 클래스 169, `@Test` 926건, 실행 시간 합 281초
- 가정: 시간은 공유 머신 값이라 성능 근거 제외, 후보 탐색은 이름과 본문 읽기
- 설계상 제외: 커버리지 도구 분기 검증, 변이 점수(PIT), 옵트인 분리
- 추가 검증: EXP-097([#609](https://github.com/Neo1228/ATLAS/issues/609)), EXP-105
