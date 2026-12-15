# EXP-088: PayPal 확정 거절과 만료 authorization

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 질문 1: [EXP-081](EXP-081-paypal-double-vs-sandbox.md)의 기록, PayPal 4xx 전부를 결과 불명(UNKNOWN) 처리, 복구 최대 8회 재시도
- 질문 2: [EXP-086](EXP-086-admission-k-ttl-and-authorize-window.md)의 기록, authorization `expiration_time` 미독취, 만료·void 미처리
- 질문 3: 이 두 빈 곳의 실제 실패 방식과 안전한 수정 범위
- 상태: 로컬 재현과 수정 검증
- 응답 모양 출처: EXP-081, EXP-086의 실제 Sandbox 관측을 로컬 PayPal 대역(`PayPalIntegrationTestSupport`)에 이식
- 이번 실험: Sandbox 신규 호출 0건
- 미관측: 실제 PayPal의 만료 authorization capture·조회 응답
- 날짜: 2026-11-25
- 관련 결정: [ADR-0079](../02-decisions/adr/ADR-0079-paypal-definitive-rejection-and-authorization-expiry.md), [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md), [ADR-0038](../02-decisions/adr/ADR-0038-durable-payment-recovery-workflow.md), [ADR-0047](../02-decisions/adr/ADR-0047-abandoned-approval-deadline.md)
- 관련 기록: [D-147](../00-governance/decision-log.md), [Issue #639](https://github.com/Neo1228/ATLAS/issues/639)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | - |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Mock PayPal; zero Sandbox calls |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 가설 (측정 전에 적음, 2026-11-25)

- 근거: 코드 읽기(`PayPalRestClient`, `PayPalPaymentProvider`, `PaymentServiceImpl.finalizePhase`)만 사용
- 시점: 실행 전 기록, 아래 "가설 대조"에서 확인
- **H1.** 주문 생성(`POST /v2/checkout/orders`) 422(검증 오류) 시 시도 UNKNOWN
- H1 계속: 복구마다 같은 Request-Id로 PayPal 재호출, 호출 수는 복구 횟수만큼 증가
- **H2.** capture 422 `AUTHORIZATION_VOIDED`, 주문 조회 `authorizations[].status=VOIDED`(PayPal의 만료·void authorization 모양)
- H2 계속: 복구는 이 결과를 capture 단계에 미적용
- H2 원인: `captureResult`의 `VOIDED` 분기 부재로 `IllegalStateException`
- H2 결과: 복구 worker 재시도, 운영자 검토 이관
- **H3.** void 422 `PREVIOUSLY_VOIDED` → UNKNOWN, 목표 상태("void됨") 도달에도 해당
- **H4(통제).** 401, 429, 5xx, 연결 끊김은 확정 거절 아님
- H4 계속: 422 `AUTHORIZATION_ALREADY_CAPTURED`도 확정 거절 아님
- H4 결과: 수정 전후 모두 UNKNOWN, 같은 Request-Id 복구
- **H5(수정 뒤 기대).** 확정 분류 응답은 PayPal 호출 1회(capture는 호출 1회와 주문 조회)로 종결 상태 도달
- H5 종결 상태: 주문 생성 거절 DECLINED, 만료·void된 capture와 void 거절 VOIDED
- H5 불변식: 주문 FAILED 1회 전이, 재고 1회 반환

## 환경과 방법

- 코드: 수정 전 `origin/main` a9c41a55에 새 테스트·대역 확장 추가 작업 트리, 수정 후 이 브랜치
- 테스트: `PayPalDefinitiveRejectionIntegrationTest`(Atlas-application, PostgreSQL 18.6 Testcontainers, PayPal MockWebServer 대역)
- 복구: `PaymentRecoveryScheduler` 운영 값(최대 시도 8회, 24시간 window), 재시도 간격만 1~5ms, 같은 스레드 `poll()` 20회
- 실행 대상: 주문, 재고, 체크아웃은 실제 서비스
- 대역 확장: `queueRejection(operation, status, issue)`로 다음 요청 하나에 EXP-081 모양 오류 본문(`name`, `details[].issue`) 제공
- 대역 확장: authorization 응답·주문 조회에 `expiration_time` 추가(Sandbox 값 `2026-12-24T01:19:22Z`)
- 표본: 칸마다 n=1, 반복 0회
- 반복 근거: 대역과 같은 JVM의 결정적 흐름, 같은 입력의 같은 결과 기대, 반복 확인 0회
- 머신: 다른 실험과 공유(시작 시 `uptime` load average 5~17, 8코어 VM)
- 시간: `설계상 제외`, 결론은 호출 수와 상태 불변식 근거

## 결과 1: 수정 전 동작 (재현)

- 실행: 수정 전 작업 트리, 같은 테스트
- 기대: 결과 불명 통제 2건 통과, 나머지 실패

| 시나리오 | 수정 전 관측 |
| --- | --- |
| 주문 생성 422 `DECIMALS_NOT_SUPPORTED` 거절(대역 10번 거절) → 제출 → worker 20회 | 호출 9회(제출 1회 + 재시도 8회), 전부 같은 거절, 기대 1회와 상이 |
| capture 422 `AUTHORIZATION_VOIDED` 뒤 복구의 주문 조회 `authorizations[0]=VOIDED` | `IllegalStateException`, H2와 일치 |
| capture 422 `AUTHORIZATION_EXPIRED` | UNKNOWN |
| capture 거절, 주문 조회에 capture 존재 | UNKNOWN(조회 결과 미사용) |
| void 422 `PREVIOUSLY_VOIDED` | UNKNOWN |
| 429 주문 생성 거절 → 복구 | 통과: UNKNOWN 뒤 같은 `PayPal-Request-Id` 재전송으로 진행 |
| capture 422 `AUTHORIZATION_ALREADY_CAPTURED`, 조회와 어긋난 `AUTHORIZATION_VOIDED` | 통과: UNKNOWN 유지 뒤 복구로 CAPTURED |

- 단일 테스트 클래스 8건(G2 확인 제외): 6건 실패, 2건 통과(통제)
- 첫 실행(payment 수준 7건): 5건 실패, 2건 통과
- 만료와 void 체크아웃 흐름(주문, 재고): 수정 전 `capture` 호출 수 단정(기대 1회, 관측 2회)에서 선실패, 최종 상태 미해석
- 그 흐름의 성질: 대역 큐 소진으로 세 번째 복구에서 capture 성공, "수정 전 주문 종결" 근거로 부적합
- 만료·void authorization 수정 전 동작 근거: 위 `IllegalStateException` 1건(payment 수준)
- **H1 보정.** "끝나지 않는다"가 아니라 복구 최대 시도 8회에서 정지(제출 1회 + 8회 = 9회)
- 이후: 운영자 검토(`PaymentRecoveryScheduler.process`의 예외마다 `reschedule`, `maxAttempts` 초과 시 NEEDS_REVIEW)
- 근거 구분: 코드 읽기, NEEDS_REVIEW 도달은 이 실험에서 직접 단정 배제

## 결과 2: 수정 후

| 시나리오 | 수정 후 관측 |
| --- | --- |
| 주문 생성 422 확정 거절 + worker 20회(체크아웃, 주문, 재고 실제 서비스) | 호출 1회, DECLINED/FAILED, 재고 불변식, job COMPLETED |
| 만료 void authorization capture 거절, 조회 capture 부재(`AUTHORIZATION_VOIDED`, `AUTHORIZATION_EXPIRED` 각 1) | 결제 VOIDED, authorization 비활성, capture 호출 1회 |
| 위 흐름을 체크아웃, worker로 | 주문 FAILED, 재고 반환 1회, job COMPLETED, capture 호출 1회 |
| capture 거절, 조회에 capture 존재 | CAPTURED |
| void 422 `PREVIOUSLY_VOIDED` | VOIDED, void 호출 1회(두 번째 요청은 호출 없음) |
| 429 주문 생성, `AUTHORIZATION_ALREADY_CAPTURED`, 조회와 어긋난 `AUTHORIZATION_VOIDED` | UNKNOWN 유지 뒤 복구(수정 전과 동일) |
| authorize 응답의 `expiration_time` | `payment_attempt.authorization_expires_at`에 기록, NEEDS_REVIEW 목록 행에 노출 |

- 만료·void 흐름: 같은 시도의 두 번째 `reconcile`도 PayPal 재호출 0회
- 재고 수치: available 1, reserved 0, claimed 0
- `PayPalDefinitiveRejectionIntegrationTest` 9건 통과(실패 0, 건너뜀 0)
- 실행: `./gradlew :Atlas-application:test --tests '*PayPalDefinitiveRejectionIntegrationTest'`

## 결과 3: 변이 검증

- 방식: 규칙 고의 파괴, 대상 테스트 실패 확인(각 1회)
- rollback: 확인 뒤 복원, `cmp`로 원본 동일 확인

| 변이 | 실패한 테스트 |
| --- | --- |
| capture 거절 뒤 "주문에 capture가 있으면 그 결과를 따른다" 확인 삭제 | `captureRejectedButOrderShowsACaptureEndsCaptured`만 |
| 주문 생성 거절 분류에서 상태 조건(400, 422) 삭제, 429도 확정 거절 | `throttledOrderCreationStaysUnknownAndRecoversWithTheSameRequestId`만 |
| `authorization_expires_at` 기록 줄 삭제 | `authorizationExpirationIsRecordedAndShownInTheReviewList`만 |

- 앞의 두 변이: 동시 삽입, 1회 실행, 두 테스트의 각자 실패
- 변이·실패 대응: 테스트 이름과 규칙으로 판단

## 가설 대조

| 가설 | 판정 |
| --- | --- |
| H1 | 부분 일치, 재시도 8회 정지(호출 9회), Request-Id 비교는 429 통제만 |
| H2 | 일치(`IllegalStateException`) |
| H3 | 일치 |
| H4 | 일치(통제 2건 수정 전후 모두 통과) |
| H5 | 일치(주문 생성 호출 1회, 주문 FAILED 1회, 재고 반환 1회, capture 호출 1회) |

- H1 상세: 거절 반복 시나리오에서 요청 헤더 비교 배제
- H5 상세: capture 뒤 주문 조회 횟수 미집계

## 해석

- 결함 1: 확정 거절로 인한 낭비 호출(주문 생성 8회 재시도)
- 결함 2: void·만료 authorization의 복구 예외 반복, 운영자 검토 경로
- 결함 2 성질: 4xx 분류와 무관한 상태 전이 구멍("주문 조회 VOIDED를 capture 단계가 미수용")
- 수정 범위: "응답이 작업 미발생을 증명"하는 쌍만([ADR-0079](../02-decisions/adr/ADR-0079-paypal-definitive-rejection-and-authorization-expiry.md)의 표)
- capture 거절: 본문 단독 신뢰 대신 주문 조회 1회 추가 확인
- 안전성 1: 미분류 4xx, 5xx, 연결 실패, 비PayPal 형식 4xx는 UNKNOWN 유지(통제 테스트)
- 안전성 2: 확정은 DECLINED·VOIDED만, CAPTURED는 주문 조회의 capture 표시 시에만

## 한계

- **Sandbox 미호출.** 응답 본문은 EXP-081·EXP-086 문서의 관측(조건별 n=1, 만료 값 n=3)을 대역에 이식
- 저장소 기록 Sandbox 본문(`responses.json`): `AUTHORIZATION_VOIDED`, `PREVIOUSLY_VOIDED`, 주문 생성 검증 오류 부재(`ORDER_NOT_APPROVED`, `AUTHORIZATION_ALREADY_CAPTURED` 등 6건만)
- 규칙 근거: EXP-081의 문장, 기록 응답 재생 아님
- **`AUTHORIZATION_EXPIRED`와 만료 뒤 주문 조회: 미관측.** 29일 대기 불가
- 이슈 이름 출처: PayPal OpenAPI v2.12 예시(`authorizations_capture_422_expired`)
- 확인 0건: 만료 authorization 조회의 `VOIDED`·`CREATED` 구분, 만료 거절은 둘 다 수용
- 같은 `PayPal-Request-Id` 재생의 보존 기간(idempotency): 여전히 측정 0건
- 확정 분류: 재생 비의존으로 결정, 주문 생성 검증 거절은 재전송에도 동일
- 호출 수: 단일 스레드, 1회 실행
- 복구 간격: 1~5ms 축소, 실제 24시간 window·15분 최대 backoff 미관측
- 다중 replica 경쟁: 이 실험 범위 밖
- 주문 생성 400·422 확정 근거: "검증 거절은 리소스 미생성" PayPal 오류 규약 가정
- 미관측: 400·422에서 주문 생성된 경우, 반대 사례
- 구매자 쪽 거절(카드 거절, `INSTRUMENT_DECLINED` 등)과 authorize 거절: Sandbox 생성 불가로 미분류, UNKNOWN 유지
- reauthorize, 자동 void, 만료, void webhook: 미구현
- 알림 임계: 미구현
- 이유와 되돌릴 조건: ADR-0079
- Live 응답: Sandbox 동일 보장 부재

## 재현

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home
export DOCKER_HOST=unix://$HOME/.colima/default/docker.sock TESTCONTAINERS_RYUK_DISABLED=true
./gradlew :Atlas-application:test --tests '*PayPalDefinitiveRejectionIntegrationTest'
./gradlew :Atlas-payment:test --tests '*PayPalSandboxResponseReplayTest'
```

- 수정 전 동작: `origin/main`에 대역 확장(`PayPalIntegrationTestSupport`)과 같은 테스트 클래스(G2 확인 제외)만 추가, 같은 명령으로 실패

## 되돌리는 법

- 코드 변경: provider 분류, `captureResult`의 `VOIDED` 분기, 만료 시각 기록과 목록 노출
- PR rollback: 이전 동작(모든 4xx UNKNOWN) 복귀
- V3 마이그레이션: 적용된 DB에서 삭제 불가(Flyway 단방향)
- 되돌릴 때: NULL 허용 열 `authorization_expires_at`의 미사용 잔존
- 필요 시: 후속 마이그레이션으로 열 삭제

## 후속 제안(적용하지 않음)

- 수동 실행 계약 검사(`.github/workflows/paypal-sandbox-contract.yml`)에 주문 생성 검증 거절(422)과 void 재전송 거절의 `details[].issue` 확인 단계 추가
- 위 단계 의미: 이번 규칙이 기대는 두 응답의 실제 Sandbox 확인
- 29일 대기 후 만료 뒤 capture·주문 조회 응답 기록, `AUTHORIZATION_EXPIRED` 가정 확정

## 검증 상태

- `측정`: 대역 8건 중 수정 전 6건 실패 / 2건 통과(통제), 수정 뒤 8건 통과
- `측정`: 변이 2건, 각자 해당 테스트 실패 검출
- `가정`: 400 / 422 검증 거절은 리소스 미생성, PayPal 오류 규약 기준
- `설계상 제외`: 실제 Sandbox 만료 호출(29일 대기)과 Live 응답 차이, 응답 본문은 EXP-081 / EXP-086 재생
- `추가 검증`: 수동 실행 계약 검사에 422와 void 재전송 확인 단계 추가, Issue #639
