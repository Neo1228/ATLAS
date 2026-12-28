# EXP-108: 의존성 지연과 스레드 고갈

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `catalog 20/s; webhook 1-8/s; location 10-40/s`, VU `max 1,500`, S/P `-`

- 상태: ✓ 완료(가짜 PayPal, 위치 서버, 단일 호스트, 칸당 n=3)
- 가설·반증 조건: 첫 측정 실행 전 커밋 고정
- 비교 칸 보강: 비교 칸 측정 전 커밋
- 날짜: 2026-11-26
- 관련: [#696](https://github.com/Neo1228/ATLAS/issues/696), [ADR-0055](../02-decisions/adr/ADR-0055-extreme-load-boundaries-and-infra-gates.md), [EXP-050](EXP-050-toxiproxy-postgres-fault-probe.md), [ADR-0084](../02-decisions/adr/ADR-0084-checkout-ttl-authorize-slo-and-load-contract.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | catalog 20/s; webhook 1-8/s; location 10-40/s |
| VU/thread | max 1,500 |
| duration | 5s+25s+15s cells |
| dataset | 2,000 products, 4,000 SKU |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | Per-cell arrival rates; no single dominant rate |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 문제

- 요청 스레드: PayPal·위치 서비스 동기 대기 동안 Tomcat 스레드(최대 40) 점유
- 질문 1: 묶이는 스레드 수 = 도착률 × 지연 여부
- 질문 2: 의존성 미사용 요청(카탈로그 조회)의 지연 여부
- 질문 3: bulkhead/점진 복구 breaker/read timeout 단축 중 증거 기반 선택
- 측정 환경: 실제 앱·PostgreSQL
- 코드 변경 여부: 이 문서 결과로 결정

## 코드 읽기 (기준 커밋 `9a14fe4c`)

### PayPal 동기 호출 경로

| 진입점 | 호출 체인 | provider 호출 위치 | DB transaction 안인가 |
|---|---|---|---|
| `POST /api/orders/{id}/payment` | `OrderServiceImpl.submitPayment` → `PaymentServiceImpl.submitInitial` | `OrderServiceImpl.java:199`(주석 196 "업무 DB transaction 밖") | 아니오. 준비 transaction은 194행 종료 |
| `POST /api/checkouts/{id}/payment` | `CheckoutPaymentServiceImpl` → `PaymentServiceImpl.submitCheckout*` | `CheckoutPaymentServiceImpl.java:147-148` | 아니오. transaction은 139행 종료 |
| `GET /api/checkouts/{id}/payment/return`, `/api/orders/{id}/payment/return` | `completeCheckoutApproval`/`completeApproval` → `PaymentServiceImpl.completeApprovalForOwner` | `PaymentServiceImpl.java:192` | 아니오. 조회 transaction(170-188)이 끝난 뒤 호출 |
| `POST …/reconcile`, `POST …/cancel` | `reconcile*`, `voidAuthorization*`, `reconcileForCancellation` → `performPhase` | `PaymentServiceImpl.java:625,627,630` | 아니오. `reservePhase` 520-563과 `finalizePhase` 580-601 사이에서만 호출 |
| `POST /api/webhooks/paypal`(인증 없음, `ApiSecurityConfiguration`의 `permitAll`) | `PayPalWebhookService.handle` → `PaymentWebhookProcessor.verifyPayPalWebhook` → `PayPalRestClient.postWebhook` | `PayPalWebhookService.java:39`, `PaymentWebhookProcessor.java:63` | 아니오. 검증은 transaction(`PayPalWebhookService.java:51`) 시작 전 |
| 환불 | `OrderRefundServiceImpl.refund` → `PaymentRefundWorkflow` | `OrderRefundServiceImpl.java:154-155`, `PaymentRefundWorkflow.java:214-216` | 아니오 |

- 모든 provider 호출: `PayPalRestClient` 경유
- 연결 2 s/읽기 10 s: `PayPalRestClient.java:54-55` 정의, `:305-312` JDK `HttpClient`·`setReadTimeout` 적용
- 자동 재시도: 0건
- OAuth 토큰 요청: `PayPalRestClient.api()`(`:287`) 내부
- 토큰 실패: `PayPalUnavailableException`(`:301`)
- 토큰 캐시 시 호출: 0건
- 첫 provider 호출 앞 FX 스냅샷: `PaymentServiceImpl.ensureFxSnapshot`(`:433-464`)
- 환율 API: 읽기 3 s, `FrankfurterExchangeRateProvider.java:41`, 같은 요청 스레드
- 기존 완화: 실패 뒤 15 s 재호출 억제(`application.yml` `failure-backoff`)
- 같은 owner(주문, checkout) provider 호출: `OwnerLockRegistry.java:20` `synchronized` 직렬화(`PaymentServiceImpl.java:801`)
- 같은 owner 중복 요청: 두 번째 스레드의 잠금 대기
- 코드 관찰(측정 0건): `OrderServiceImpl.java:187`·`CheckoutPaymentServiceImpl.java:130`의 `payments.prepareInitial`/`prepareCheckout`
- 호출 위치: 호출자 DB transaction 내부, `withOwnerLock` 사용(`PaymentServiceImpl.java:94,105`)
- 위험: 같은 owner의 PayPal 호출 스레드가 잠금 보유 시 DB 연결 보유 채 `synchronized` 대기
- 규모: 중복 제출 1건당 연결 1개, 이번 실험 범위 밖(후속 후보)

### PayPal 예외와 상태 기계

- `PayPalUnavailableException`(`PayPalRestClient.java:452`)의 두 용도
- 전송 전 실패: `api()` 자격 증명 없음·OAuth 실패(`:283-302`)
- 전송 후 결과 미상: `post()` `RestClientException`(`:246-248`)
- 호출자의 두 경우 구분: 0건
- `PayPalPaymentProvider.perform`/`completeApproval`: `PAYMENT_PROVIDER_UNAVAILABLE` 래핑(`:50,66,332-340`)
- `PaymentServiceImpl`: `finalizePhase(start, null, UNKNOWN)`로 상태 `UNKNOWN`(`:193-195`, `:632-634`)
- 구매자 응답: `GlobalExceptionHandler.java:146-147`의 503
- `UNKNOWN` 재시도: 같은 요청 재시도(`canExecutePhase` 허용, `:566-577`), 복구 worker의 PayPal-Request-Id 멱등 재실행
- EXP-050 capture 12 s 칸: commit 후에도 3/3 중복 0건 수렴
- 전송 전 거절: `UNKNOWN` 경로라도 재시도 중복 capture 0건
- 비용: 불필요한 복구 작업(최초 지연 30 s)

### worker provider 호출 경로

- `PaymentRecoveryWorker`: `resolveExpiredApproval`(`:217`)와 `orders.reconcilePayment`(`:241`), `retryRefundOperation`(`:258`)
- 실행 컨텍스트: 스케줄러 스레드, 요청 경로와 같은 `PaymentServiceImpl`/`PayPalRestClient`
- 호출 스택 구분: 요청 스레드·worker 구분 불가
- 위치 worker: `LocationReservationServiceImpl.recoverDue`(`:280`)에서 `process`(`:302`), `inventory.reserve`(`:345,411`)
- `LocationRestockServiceImpl.java:177`: `restock` 호출

### 위치 서비스 동기 호출 경로

| 진입점 | 호출 | 위치 | transaction 안인가 |
|---|---|---|---|
| `POST /api/buyers/{ref}/cart/checkout`(`CartController.java:59-67`) | `CartCheckoutServiceImpl.remoteCandidates`: Seller의 활성 location마다, SKU마다 `availableStock`을 **순차** 호출 | `CartCheckoutServiceImpl.java:122,447-455`. 실패 location은 건너뜀(`:456-462`) | 아니오. `transactions.execute`(124) 앞 |
| 같은 요청의 후반 | `finishLocationReservation` → `CheckoutFinalizationServiceImpl.settle` → child order마다 `coordinator.retry`(순차) → `inventory.reserve` | `CartCheckoutServiceImpl.java:137`, `LocationReservationServiceImpl.java:345,411` | 아니오. `submit`의 transaction은 116행에서 끝나고 `process`는 121행 |
| 결제 직전 claim | `claimBeforeCapture` → `coordinator.claim` → `inventory.claim` | `CheckoutPaymentServiceImpl.java:180,224,243-244`, `LocationReservationServiceImpl.java:241` | 아니오 |
| 내부 예약 API | `LocationReservationController.reserve` → `coordinator.submit` → `process` | `LocationReservationController.java:36`, `LocationReservationServiceImpl.java:121` | 아니오 |
| 입장 gate(Redis 또는 precheck 사용 시) | `inventory.availableStock` | `PrecheckStockAdmissionControl.java:58`, `RedisStockAdmissionControl.java:220` | 해당 gate를 켠 경우만 |

- `HttpLocationClient`: 연결 250 ms·읽기 2 s(`:39-40`, 적용 `:205-207`), 호출당 재시도 0건
- 최악 점유: 호출 수 × (연결 + 읽기), location 수 × SKU 수의 순차 호출
- 측정 단위: 호출 1개(2 s)만
- DB transaction 내 위치 서비스 호출: 읽은 범위 0건

### 설정 값

- Tomcat: 최대 스레드 40·대기 큐 100(`application.yml:9-13`)
- Hikari: 풀 10(기본값)·연결 대기 상한 500 ms(`application.yml:59`)
- 부하 계약: 지속 세션 10/s, 버스트 30/s, 결제 제출 p95 1.5 s(ADR-0084 54-58행)
- 세션당 PayPal 호출 1건 이상, 아래 도착률 1~8/s는 계약 범위 내
- 기존 breaker: `RedisStockAdmissionControl`의 최소 2 s breaker 1개
- bulkhead: 0건
- ADR-0055(92-96행): 점진 복구(33/67/100%) 없는 breaker 도입 금지
- EXP-050(186, 191행): Tomcat 40·200 비교 0건, bulkhead 미확정

## 측정 방법 (사전 등록)

- 대상: `9a14fe4c`의 `atlas-application` bootJar, 별도 JVM(JDK 25, `-Xms1g -Xmx1g`)
- PayPal: `ATLAS_PAYMENT_PROVIDER=paypal`·로컬 가짜 서버(`ATLAS_PAYPAL_LOCAL_PROXY_ENABLED=true`)
- 위치 서비스 endpoint: 로컬 가짜 서버
- PostgreSQL: 18.6 컨테이너(`max_connections=200`)
- 시드: `load-tests/seed-catalog-read.sql`(sellers=20, products_per_seller=100 및 상품 2,000/SKU 4,000)
- 가짜 PayPal·위치 서버: 저장소 밖 로컬 asyncio 서버 1개
- PayPal 토큰: `expires_in` 32400, 웹훅 검증 `SUCCESS`, 주문 생성 `PAYER_ACTION_REQUIRED`
- 데이터 호출 모드: `ok`; `delay`(고정 지연); `hang`; `err5xx`; `refuse`(수신 소켓 닫음)
- 계수: 클라이언트 선행 끊김·동시 처리 중 호출 최대 수
- 느린 호출 경로(PayPal): `POST /api/webhooks/paypal`
- 해당 경로: 인증 없이 요청 스레드의 PayPal 검증 동기 호출, DB 연결 미사용
- 느린 호출 경로(위치): `POST /api/internal/order-inventory/reservations`
- 해당 경로: 요청 스레드의 `HttpLocationClient.reserve` 호출, 서비스 token 헤더 요구
- 무관 요청: `GET /api/products?limit=20`, 20 req/s 고정 도착률(k6 `constant-arrival-rate`), 실행 전체
- 의존성 호출: 0건
- 칸 구조: 기준 5 s(카탈로그만), 장애 25 s(지연 모드 + 느린 호출 스트림), 복구 15 s(`ok` 복귀·같은 도착률)
- 시작 조건: 앱 유휴(busy ≤ 2, 가짜 서버 처리 중 0)
- 재시작: 칸 사이 0건, 측정 전 워밍업 칸 1개 폐기
- 표집(1 Hz): Micrometer `tomcat.threads.busy`, `tomcat.threads.current`, Hikari active/pending/timeout, `http.server.requests` 상태별 count
- 스택 표집(2 s): `jcmd <pid> Thread.print`의 `http-nio-*-exec-*`
- 분류: `PayPalRestClient`/`PayPalPaymentProvider`는 paypal; `HttpLocationClient`는 location; `HikariPool.getConnection`은 hikari; 유휴는 idle; 그 밖은 other
- 가짜 서버 계수: 처리 중 호출 최대 수·클라이언트 끊김 수
- 정의 h: 느린 호출 1개가 요청 스레드를 묶는 시간 = min(가짜 서버 지연, 클라이언트 읽기 상한)
- PayPal: 지연 3 s에서 h ≈ 3 s, 지연 10 s는 읽기 상한과 같아 h ≈ 10 s
- 위치: 지연 5 s 입력에 읽기 상한 2 s가 h
- 정상 상태 구간: 장애 시작 + h + 3 s ~ 장애 끝
- 저하 카탈로그 요청: 지연 1,000 ms 초과 또는 비2xx(클라이언트 시간 초과 포함)
- D: 정상 상태 구간의 저하 비율, D_base: 기준 구간의 같은 비율(호스트 소음 보정)
- PayPal 칸: 지연 3 s/10 s × 도착률 1/2/4/8/s × n = 3
- 위치 칸: 도착률 10/20/40/s × 지연 5 s(h = 2 s) × n = 3
- 대조군: 웹훅 8/s + 카탈로그 20/s, 지연 0, n = 3
- 위치 대조군: 예약 40/s, 지연 0, n = 3
- 조건 순서: 같은 반복 번호 안에서 무작위
- 호스트 규약(부모 지시): 측정 칸은 `measure-lock.sh` 잠금 보유 구간에만 실행
- 칸별 기록: `measure-lock.sh status`(load·다른 에이전트 라벨 컨테이너), `uptime`
- 오염 표시: 시작 load1 > 12 또는 다른 스택 컨테이너 겹침, 별도 열 보고
- 평균 혼입: 0건
- 시간 값(p95, 복구 초): 맥락, 결론은 스레드·요청 개수
- 비교 칸 조건: PayPal 8/s × 10 s, 장애 25 s, n = 3
- (A1) bulkhead: 요청 스레드 호출 동시 20개 제한, 가득 차면 대기 없이 즉시 거절
- (A2) 단순 breaker: 최근 10개 중 5개 이상 2 s 초과·실패면 5 s 열림, 시험 호출 1개 성공 시 닫힘
- (A3) 점진 복구 breaker: A2 열림 조건, 33%에서 67%, 100%로 각 5 s, 단계 내 나쁜 호출 시 재열림
- (A4) 읽기 상한 3 s: 기존 jar `atlas.payment.paypal.read-timeout=PT3S`
- A1~A3: 측정용 임시 구현, 저장소 반영은 증거가 지지하는 최소 1개

## 가설과 반증 조건 (실행 전 등록)

| # | 가설 | 반증 조건 | 지표 |
|---|---|---|---|
| H1 | Little 법칙: 묶인 평균 ≈ λh, PayPal 10 s는 4/s, 위치 2 s는 20/s에서 40개 | 비포화 ±25% 밖 2/3 이상 또는 포화 busy < 38 2/3 | `jcmd` 분류, busy 최댓값, 처리 중 최대 |
| H2 | 포화 시 무관 카탈로그 GET 지연: D ≥ 0.20(8/s 또는 40/s), 4/s는 D = 0 | 포화 D < 0.05 2/3 또는 비포화 D ≥ 0.05 2회 | k6 지연/상태/D/D_base/시간 초과 |
| H3 | bulkhead 20 보호: D < 0.05, paypal ≤ 22, 거절 503, 수락 = 수신 | D ≥ 0.20/paypal > 22/수신 > 수락 | 같은 지표, 거절 계수기, 503 수 |
| H4a | 완료 기반 breaker의 포화 차단 실패: 첫 열림 ≥ 10 s, 그 전 busy ≥ 38 | 첫 열림 ≤ 7 s 또는 첫 10 s busy < 38(2/3) | 상태 전이 로그, busy 시계열 |
| H4b | 단순 breaker 열림-시험-열림 반복: 열림 ≥ 2회, 시험 성공 0회 | 열림 ≤ 1회 2/3 또는 A3 busy ≤ A2 2회 | 열림 전이 수, 시험 결과, busy 최댓값 |
| H5 | 탐지기 유효: 대조군 paypal ≤ 3·D < 0.05, 포화 40 탐지 | 대조군 paypal ≥ 10 또는 D ≥ 0.05 | `jcmd` 분류, D |

### 사전 등록 보강 (2026-11-26 17:25)

- 부모 요청: 느린 호출 비율 breaker를 비교에 포함, bulkhead 편향 방지
- 명시 대상: (A2)·(A3)의 열림 조건 = **느린 호출 비율**
- 고정 시점: (A3) 기대 동작·반증 조건, 비교 칸 측정 전
- 선행 실행: PayPal/위치 matrix(`pp` 19칸, `ctl` 3칸), 보강과 해석 불변
- 비교 칸(A1~A4): 이 보강 커밋 뒤 실행

- 열림 조건(A2/A3 공통): 완료 호출 최근 10개 중 5개 이상 느림(2 s 이상) 또는 실패
- 파라미터: `slowCallDurationThreshold` 2 s, `slowCallRateThreshold` 50%, window 10개, 실패 포함
- 첫 판단 하한: 읽기 상한 10 s(호출 종료 후 window 반영)
- (A3) 기대 동작(도착률 8/s × 10 s)
- ① 첫 10 s: 완료 느린 호출 0건으로 미개방, busy 38 이상(H4a)
- ② 열린 5 s: 요청 스레드 호출 전 거절, busy 급감(대부분 즉시 503)
- ③ 33% 단계: 8 × 0.33 ≈ 2.7/s × 10 s ≈ 27개 점유, 67% 단계: 8 × 0.67 ≈ 5.3/s × 10 s ≈ 53개
- 67% 단계 내 busy 40 도달, 카탈로그 지연
- 단계 전환: 나쁜 결과 인지가 10 s 점유 뒤라 5 s 전환보다 지연
- 귀결: 장애 25 s 내 열림 전이 ≥ 2회, 정상 상태 구간(장애 시작 + 13 s~) D > (A1: bulkhead 20)
- (A3) 반증 1: 3개 중 2개 이상에서 정상 상태 D < 0.05 → "카탈로그 보호" 기록, H4a·H4b 해석 변경
- (A3) 반증 2: 첫 열림 7 s 이내가 2개 이상 → H4a 반증
- 선택 기준: 정상 상태 D(3개 중 2개 이상 < 0.05)·호출 전 거절 여부(가짜 서버 수신 = 수락)
- (A4: 읽기 3 s): h = 3 s, 8/s에서 λ × h = 24 < 40, H1 기준 비포화 기대
- (A4) 대가: 실제 10 s 지연 호출 차단(응답 가능 호출 폐기), 표에 병기
- arm 간 조정: 다른 arm 기본값 참조 0건

- 판정 표본: 칸당 n = 3(대조군 n = 3)
- 비율 판정: "3개 중 2개 이상"
- 0건 상한: rule of three(3/n)
- 오염 칸: 판정 제외 0건, 전체·오염 제외 두 집계 병기

## 결정 규칙 (실행 전 등록)

- H2 전 포화 칸 반증 시: 코드 변경 0건
- 기록: 이 범위의 굶음 0건, 재검토 조건 수치 명시
- 재검토 예: 운영 `tomcat.threads.busy` ≥ 35의 10초 이상 유지, PayPal read timeout·도착률 변화로 λ × h ≥ 40
- H2 확인 시: (a) bulkhead/(b) 점진 복구 breaker/(c) read timeout 단축 비교
- 구현 범위: 증거가 지지하는 최소 1개
- 소유: 결제 모듈의 단순 클래스
- 기본값: 동작 불변 또는 보수적, 설정 노출
- 계기: 거절 Micrometer 계수기
- 거절 시점: 전송 전, worker 호출은 상한 대상 밖

## 대안

| 대안 | 평가 |
|---|---|
| 측정 없는 Resilience4j 도입 | 새 의존성, H2 근거 0건. 기각 |
| 시험 클래스 1개, 같은 JVM 스레드 흉내 | 실제 Tomcat 스레드/Hikari/소켓 미경유. 기각 |
| 실제 PayPal Sandbox 지연 주입 | 지연/도착률 통제 불가, 계정/한도 위험. 스레드 점유 질문에는 가짜 서버 충분. 기각 |

## 한계 (실행 전 인지)

- 가짜 서버 용량 제한: 0건
- 실제 PayPal 과부하 시 추가 지연 가능, "되돌아온 폭주" 진동 재현 불가
- H4b 범위: 의존성 지속 지연 구간의 열림-시험-열림만
- 호스트 공유: 부하 변동, 시간 값은 맥락
- 대표 경로: 웹훅·내부 예약 API, 구매자 checkout 전체 경로 아님
- 구매자 `POST /payment`: 같은 `PayPalRestClient` 사용, 이번 부하 경로에서는 제외
- `jcmd Thread.print`: safepoint로 앱 교란, 모든 칸 동일 적용

## 결과

- 실행: 2026-11-26 16:58~17:55 KST, Apple Silicon Mac(Colima VM) 1대, 호스트 잠금 구간만
- 앱: 기준 커밋 `9a14fe4c` bootJar(비교 칸 A1~A3은 임시 bulkhead·breaker 추가 jar)
- 환경: PostgreSQL 18.6, JDK 25
- 칸별 load1 기록, 시작 load1 > 12·다른 스택 겹침은 "오염" 표시
- 시작 load1: 2.7~10.0
- 오염 칸 7개: 포화 칸 3개(`armB2`, `armB3` 반복 2, `loc` 반복 3) 포함
- 오염 칸 목록 1: armB2-l8-d10000-r2; armB3-l8-d10000-r2; loc-l40-d2000-r3
- 오염 칸 목록 2: locctl-l40-d0-r3; pp-l1-d10000-r1; pp-l2-d10000-r1; pp-l2-d3000-r1
- 판정 영향: 같은 칸의 비오염 반복과 같은 방향, 변경 0건

### PayPal 칸 (웹훅, 카탈로그 20/s, n=3)

| 칸 | 반복 | λ, h | busy 최댓값(장애 구간) | 묶인 의존성 스레드 평균(정상 상태) | 묶인 의존성 스레드 최댓값 | 정상 상태 D (요청 수, 저하 수) | 장애 전체 D | 카탈로그 p95(ms, 정상 상태) | 느린 호출 결과(장애+복구) | 복구 초 | load1 시작 | 오염 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| ctl 8/s × 0s | 1 | 0 | 0 | 0 | 0 | 0.000 (339, 0) | 0.000 | 19 | 2xx=280 | 0.0 | 9.1 | 아니오 |
| ctl 8/s × 0s | 2 | 0 | 2 | 0.1 | 1 | 0.000 (341, 0) | 0.000 | 28 | 2xx=281 | 0.1 | 6.2 | 아니오 |
| ctl 8/s × 0s | 3 | 0 | 1 | 0 | 1 | 0.000 (341, 0) | 0.000 | 6 | 2xx=280 | 1.0 | 4.6 | 아니오 |
| pp 2/s × 3s | 1 | 6 | 7 | 6 | 6 | 0.000 (280, 0) | 0.000 | 16 | 2xx=71 | 1.9 | 7.2 | 예 |
| pp 2/s × 3s | 2 | 6 | 8 | 6 | 6 | 0.000 (279, 0) | 0.000 | 9 | 2xx=70 | 2.0 | 5.8 | 아니오 |
| pp 2/s × 3s | 3 | 6 | 8 | 6 | 6 | 0.000 (280, 0) | 0.000 | 9 | 2xx=70 | 2.0 | 4.1 | 아니오 |
| pp 4/s × 3s | 1 | 12 | 14 | 12 | 12 | 0.000 (281, 0) | 0.000 | 10 | 2xx=140 | 3.0 | 5.8 | 아니오 |
| pp 4/s × 3s | 2 | 12 | 13 | 12 | 12 | 0.000 (281, 0) | 0.000 | 13 | 2xx=141 | 2.1 | 5.8 | 아니오 |
| pp 4/s × 3s | 3 | 12 | 13 | 12 | 12 | 0.000 (279, 0) | 0.000 | 7 | 2xx=140 | 2.6 | 4.1 | 아니오 |
| pp 8/s × 3s | 1 | 24 | 26 | 24 | 24 | 0.000 (281, 0) | 0.000 | 13 | 2xx=280 | 3.0 | 9.1 | 아니오 |
| pp 8/s × 3s | 2 | 24 | 26 | 24 | 24 | 0.000 (279, 0) | 0.000 | 13 | 2xx=280 | 3.0 | 6.3 | 아니오 |
| pp 8/s × 3s | 3 | 24 | 25 | 24 | 24 | 0.000 (280, 0) | 0.000 | 6 | 2xx=280 | 3.0 | 5.4 | 아니오 |
| pp 1/s × 10s | 1 | 10 | 11 | 10 | 10 | 0.000 (240, 0) | 0.000 | 32 | 2xx=17 503=23 | 7.1 | 8.9 | 예 |
| pp 1/s × 10s | 2 | 10 | 11 | 9.8 | 10 | 0.000 (239, 0) | 0.000 | 10 | 2xx=15 503=24 | 7.0 | 10.0 | 아니오 |
| pp 1/s × 10s | 3 | 10 | 10 | 10 | 10 | 0.000 (240, 0) | 0.000 | 7 | 2xx=15 503=25 | 7.1 | 5.2 | 아니오 |
| pp 2/s × 10s | 1 | 20 | 22 | 19.8 | 20 | 0.000 (241, 0) | 0.000 | 9 | 2xx=31 503=50 | 9.0 | 8.6 | 예 |
| pp 2/s × 10s | 2 | 20 | 22 | 20 | 20 | 0.000 (241, 0) | 0.000 | 6 | 2xx=30 503=51 | 9.0 | 6.7 | 아니오 |
| pp 2/s × 10s | 3 | 20 | 22 | 20 | 20 | 0.000 (241, 0) | 0.000 | 9 | 2xx=30 503=51 | 9.1 | 3.3 | 아니오 |
| pp 4/s × 10s | 1 | 40 | 40 | 39.7 | 40 | 0.000 (240, 0) | 0.000 | 239 | 2xx=109 503=51 | 10.0 | 9.0 | 아니오 |
| pp 4/s × 10s | 2 | 40 | 40 | 39.7 | 40 | 0.000 (239, 0) | 0.000 | 226 | 2xx=108 503=51 | 10.0 | 7.8 | 아니오 |
| pp 4/s × 10s | 3 | 40 | 40 | 39.5 | 40 | 0.000 (241, 0) | 0.000 | 228 | 2xx=109 503=51 | 9.1 | 4.9 | 아니오 |
| pp 8/s × 10s | 1 | 80 | 40 | 40 | 40 | 1.000 (188, 188) | 0.783 | 14483 | 2xx=209 503=81 | 10.1 | 6.1 | 아니오 |
| pp 8/s × 10s | 2 | 80 | 40 | 40 | 40 | 1.000 (189, 189) | 0.781 | 14438 | 2xx=232 503=57 | 10.0 | 6.5 | 아니오 |
| pp 8/s × 10s | 3 | 80 | 40 | 40 | 40 | 1.000 (189, 189) | 0.781 | 14435 | 2xx=236 503=53 | 10.0 | 3.5 | 아니오 |

### 위치 칸 (내부 예약 API, 지연 5 s, h = 2 s)

| 칸 | 반복 | λ, h | busy 최댓값(장애 구간) | 묶인 의존성 스레드 평균(정상 상태) | 묶인 의존성 스레드 최댓값 | 정상 상태 D (요청 수, 저하 수) | 장애 전체 D | 카탈로그 p95(ms, 정상 상태) | 느린 호출 결과(장애+복구) | 복구 초 | load1 시작 | 오염 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| loc 40/s × 2s | 1 | 80 | 40 | 40 | 40 | 1.000 (271, 271) | 0.949 | 7477 | 2xx=1219 | 1.1 | 4.1 | 아니오 |
| loc 40/s × 2s | 2 | 80 | 40 | 39.6 | 40 | 0.985 (271, 267) | 0.935 | 7282 | 2xx=1227 | 2.0 | 7.2 | 아니오 |
| loc 40/s × 2s | 3 | 80 | 40 | 39.6 | 40 | 0.989 (271, 268) | 0.938 | 7321 | 2xx=1227 | 1.9 | 5.0 | 예 |
| locctl 40/s × 0s | 1 | 0 | 2 | 0.1 | 1 | 0.000 (340, 0) | 0.000 | 10 | 2xx=1400 | 1.0 | 4.2 | 아니오 |
| locctl 40/s × 0s | 2 | 0 | 2 | 0 | 0 | 0.000 (341, 0) | 0.000 | 7 | 2xx=1401 | 1.0 | 8.1 | 아니오 |
| locctl 40/s × 0s | 3 | 0 | 2 | 0 | 1 | 0.000 (340, 0) | 0.000 | 8 | 2xx=1401 | 1.0 | 4.3 | 예 |

### 비교 칸 (PayPal 8/s × 10 s)

| arm | 반복 | busy 최댓값(첫 10 s) | 정상 상태 D | 장애 전체 D | 카탈로그 p95(ms) | 열림 전이 | 첫 열림(s) | 닫힘 전이 | PayPal에 도달한 호출 | k6 느린 호출 | 보내기 전 거절(추정) | load1 | 오염 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| A1 bulkhead 20 | 1 | 21 | 0.000 | 0.000 | 7 | 0 | - | 0 | 137 | 320 | 183 | 3.6 | 아니오 |
| A1 bulkhead 20 | 2 | 21 | 0.000 | 0.000 | 7 | 0 | - | 0 | 138 | 321 | 183 | 2.7 | 아니오 |
| A1 bulkhead 20 | 3 | 20 | 0.000 | 0.000 | 8 | 0 | - | 0 | 138 | 320 | 182 | 5.0 | 아니오 |
| A1 bulkhead 30 | 1 | 31 | 0.000 | 0.000 | 8 | 0 | - | 0 | 168 | 321 | 153 | 5.8 | 아니오 |
| A1 bulkhead 30 | 2 | 31 | 0.000 | 0.000 | 6 | 0 | - | 0 | 167 | 320 | 153 | 5.1 | 아니오 |
| A1 bulkhead 30 | 3 | 30 | 0.000 | 0.000 | 6 | 0 | - | 0 | 168 | 321 | 153 | 4.8 | 아니오 |
| A2 단순 breaker (상태 이월, 첫 실행) | 1 | 40 | 0.000 | 0.196 | 8 | 2 | 10.5 | 1 | 164 | 320 | 156 | 4.3 | 아니오 |
| A2 단순 breaker (상태 이월, 첫 실행) | 2 | 40 | 0.000 | 0.197 | 6 | 2 | 10.5 | 1 | 164 | 320 | 156 | 5.3 | 아니오 |
| A2 단순 breaker (상태 이월, 첫 실행) | 3 | 40 | 0.000 | 0.195 | 8 | 2 | 10.5 | 1 | 165 | 321 | 156 | 4.8 | 아니오 |
| A3 점진 복구 breaker (상태 이월, 무효) | 1 | 27 | 0.000 | 0.000 | 10 | 4 | 10.3 | 0 | 54 | 321 | 267 | 4.0 | 아니오 |
| A3 점진 복구 breaker (상태 이월, 무효) | 2 | 27 | 0.000 | 0.000 | 6 | 4 | 10.1 | 0 | 54 | 321 | 267 | 4.2 | 아니오 |
| A3 점진 복구 breaker (상태 이월, 무효) | 3 | 27 | 0.000 | 0.000 | 8 | 4 | 10.0 | 0 | 55 | 321 | 266 | 3.4 | 아니오 |
| A4 읽기 상한 3 s(지연 3 s 입력) | 1 | 25 | 0.000 | 0.000 | 7 | 0 | - | 0 | 321 | 321 | 0 | 3.4 | 아니오 |
| A4 읽기 상한 3 s(지연 3 s 입력) | 2 | 26 | 0.000 | 0.000 | 6 | 0 | - | 0 | 321 | 321 | 0 | 4.9 | 아니오 |
| A4 읽기 상한 3 s(지연 3 s 입력) | 3 | 25 | 0.000 | 0.000 | 6 | 0 | - | 0 | 320 | 320 | 0 | 5.4 | 아니오 |
| A2 단순 breaker (칸마다 새 프로세스) | 1 | 40 | 0.000 | 0.221 | 30 | 2 | 11.1 | 1 | 170 | 321 | 151 | 6.1 | 아니오 |
| A2 단순 breaker (칸마다 새 프로세스) | 2 | 40 | 0.000 | 0.217 | 19 | 2 | 11.1 | 1 | 171 | 321 | 150 | 7.6 | 예 |
| A2 단순 breaker (칸마다 새 프로세스) | 3 | 40 | 0.000 | 0.221 | 9 | 2 | 11.1 | 1 | 170 | 321 | 151 | 4.2 | 아니오 |
| A3 점진 복구 breaker (칸마다 새 프로세스) | 1 | 40 | 0.000 | 0.220 | 18 | 3 | 11.1 | 0 | 97 | 320 | 223 | 6.2 | 아니오 |
| A3 점진 복구 breaker (칸마다 새 프로세스) | 2 | 40 | 0.000 | 0.225 | 14 | 3 | 11.2 | 0 | 97 | 321 | 224 | 4.3 | 예 |
| A3 점진 복구 breaker (칸마다 새 프로세스) | 3 | 40 | 0.000 | 0.219 | 8 | 3 | 11.1 | 0 | 98 | 321 | 223 | 4.2 | 아니오 |

- "정상 상태 D": 장애 시작 + h + 3 s ~ 장애 끝
- breaker 칸: 구간 내 이미 열림으로 0, "장애 전체 D" 병기
- "보내기 전 거절(추정)" = k6 느린 호출 수 − 가짜 서버 수신 수(호출 1건당 PayPal 1회, OAuth 토큰 캐시)
- 거절 계수기: 표집기 지표 이름 필터 불일치로 칸 수집 0건
- 계수기·"보내기 전" 성질: PostgreSQL 시험이 직접 확인
- A2/A3 첫 실행: 같은 앱 프로세스, breaker 상태 워밍업과 앞 칸 이월
- A3 busy 27: 이월 33% 단계 통과 호출(8 × 0.33 × 10 s ≈ 27), 새 장애 동작 아님
- 처리: A3 첫 실행 무효, 칸마다 새 프로세스 재측정
- 판정 사용: 새 프로세스 행만

### 사전 등록 규칙 평가

| 가설 | 판정 | 개수 |
|---|---|---|
| H1 Little 법칙 | 지지 | 비포화 15칸 ±25% 내, 포화 3/3 busy 40·평균 39.5~39.7 |
| H2 무관 GET 지연 | 부분 지지 | 8/s·위치 40/s D ≈ 1.0, 4/s D = 0(반증), 비포화 0.000 |
| H3 bulkhead 보호 | 지지 | 3/3 D = 0, paypal ≤ 20, busy 20~21, 도달 137~138 |
| H4a 완료 기반 breaker 지연 | 지지 | 새 프로세스 3/3 첫 열림 11.1~11.2 s, busy 40 |
| H4b 단순 breaker 반복 | 부분 지지 | 열림 2~2회(3/3), A3 busy > A2 0/3, A3 열림 3회 |
| H5 탐지기 유효 | 지지 | 대조군 paypal ≤ 1·D 0.000, 포화 40 |

- H1 상세: 비포화 15칸 평균 ±25%(최소 ±2) 내, 경계 λh = 24
- H1 상세: 포화 3/3 busy 40/묶인 스레드 최댓값 40/평균 39.5~39.7, paypal 최댓값 35 이상, busy 기준 38
- H2 상세: 8/s × 10 s D = 1.0(카탈로그 188~189건 전부 저하, p95 14435~14483 ms)
- H2 상세: 위치 40/s D = 0.985~1.000, 4/s D = 0(반증), 호출 0.25 s 주기로 스레드 복귀
- H3 상세: 3/3 D = 0, paypal 최댓값 20/busy 20~21/도달 137~138건, 나머지 503 거절
- H4b 상세: 열림 전이 2회(3/3), A3 열림 3회, A3 busy > A2 0/3

## 해석

- **H1 지지**: 묶이는 스레드 수 = 도착률 × 지연(비포화 15칸 평균 모두 ±25% 내)
- 산술 확인: PayPal 10 s × 4/s = 40개 점유, 위치 2 s × 40/s = 80개
- 위치 20/s 칸: 시간 예산으로 측정 0건(범위 밖 결정)
- 범위 밖 근거: 40/s 포화·PayPal 4/s 경계 동작, 같은 곱의 20/s는 같은 경계로 판단
- 재검토: 위치 호출 보호 시 이 칸 우선 측정
- **H2 성립 조건: 도착률 > 용량(40/h)**
- 8/s × 10 s·위치 40/s: 카탈로그 GET 전부 1 s 초과(D ≈ 1.0, p95 7 s 이상)
- 4/s × 10 s: 스레드 40개 점유에도 D = 0
- 결론: "PayPal 10 s·4/s에서 40개 점유"는 성립, "무관 요청 지연"은 λ × h > 40에서만 성립
- 계약 범위: 지속 10 세션/s·버스트 30 세션/s, 세션당 PayPal 1건 이상
- 8/s 포화: PayPal이 읽기 상한 10 s까지 무응답 시 계약 범위 내 발생
- **bulkhead(A1) 결함 차단**: 상한 20·30에서 카탈로그 저하 0건(3/3)
- 초과 호출: PayPal 미도달(8/s × 40 s = 320건 중 137~138건 도달, 상한 30은 167~168건)
- **breaker 지연**: 느린 호출 비율 breaker(2 s 이상·실패, 최근 10개 중 5개)는 호출 종료 후 판단
- 첫 열림 11 s(읽기 상한 10 s 뒤), 그 전 8/s가 5 s에 40개 점유(busy 40, 6/6)
- 장애 전체 D: 단순 0.22, 점진 복구 0.22, bulkhead 0
- 점진 복구 이점: 이 측정 0건(busy 최댓값 동일, 열림 3회 대 2회), 상태 기계만 증가
- **읽기 상한 3 s(A4): 입력 변경 비교**
- 지연 10 s 입력: 전 호출 3 s 절단(321건 전부 PayPal 도달, 느린 응답 503 200건)
- λ × h = 24로 포화 차단(D = 0), 문턱 40/3 ≈ 13/s로 이동
- 대가: PayPal 3~10 s 정상 응답 호출 절단, UNKNOWN·복구 작업 증가
- 검증 범위: (a)와 같은 목적의 다른 비용만, 문턱 이동 측정 0건(13/s 칸 실행 0건: 산술 대체)
- **H5**: 대조군 묶인 스레드 ≤ 1·D = 0, 포화 칸 40

## 결정

- 채택: **PayPal 호출의 요청 스레드 동시 상한, 옵트인(기본 0 = 이전 동작)**([ADR-0098](../02-decisions/adr/ADR-0098-paypal-call-bulkhead-opt-in.md), D-176)
- 구현: 결제 모듈 소유 `PayPalCallBulkhead` 1클래스(약 50줄), `Semaphore`·거절 `Runnable` 훅
- 계수기 연결: application의 `PayPalCallBulkheadConfiguration`(결제 모듈의 지표 라이브러리 의존 회피)
- Resilience4j: 미도입(세마포어 1개·요청 스레드 판별은 직접 구현)
- breaker/읽기 상한 변경: 미도입(위 해석, ADR 대안 표)
- 위치 서비스 호출: 같은 결함 측정, 호출 종류별 거절 경로 검증 필요로 이번 변경 0건
- 재검토 조건: 수치로 기록

- 기본값 미활성 이유: 평상시 동시 PayPal 호출 수(실제 Sandbox·운영 지연) 측정 0건
- 가짜 서버 확인 범위: 포화 기전·상한 효과만

## 회귀 시험과 변이 확인

- 추가: `PayPalBulkheadIntegrationTest` 3개(실제 PostgreSQL 18.6 Testcontainers, 실제 `PayPalRestClient`, 로컬 PayPal 대역, 상한 1)
- 불변식: 돈·상태

- `requestThreadOverTheLimitIsRejectedBeforeSendingAndItsPaymentCanBeRetried`: 상한 보유 호출 중 다른 요청 스레드 create-order의 PayPal 미도달(대역 수신 1건)
- 해당 시험: 결제 `UNKNOWN`·주문 ID 0건, 상한 해제 뒤 재시도 새 주문 2건
- `rejectedCaptureSendsNothingAndTheRetryCapturesExactlyOnce`: authorize 결제 capture 거절 시 PayPal capture 0건·결제 `UNKNOWN`
- 해당 시험: 재시도 뒤 `CAPTURED`, capture 정확히 1건
- `callsFromNonRequestThreadsAreNotLimitedWhileRequestThreadsHoldTheLimit`: 서블릿 밖 스레드(복구 worker 조건)는 상한 보유 중에도 PayPal 도달
- 해당 시험: 거절 계수기 증가 0건

- `PayPalIntegrationTestSupport` 추가: 다음 create-order 1건 포착 훅(`holdNextCreateOrder`)
- 변이 확인: 같은 시험을 변경 전·후 코드에 실행

| 코드 | 시험 3개 결과 |
|---|---|
| 수정 후(실제) | 3 통과, 실패 0 |
| M0: 변경 전 운영 코드(`PayPalRestClient`를 `HEAD` 원본으로) | 2 실패(1, 2번): 거절이 없어 대역이 2건을 받고 capture가 나감 |
| M1: worker 스레드도 상한 대상 | 1 실패(3번) |
| M2: 거절하면서도 호출을 먼저 전송 | 2 실패(1, 2번) |

- 변이 복원: `cmp` 동일 확인
- 기존 `atlas-payment` 시험: 통과(`:atlas-payment:test`)

## 후속

- 위치 서비스 호출 동시 상한: 재검토 조건 ADR-0098 ③
- 코드 관찰(측정 0건): `OrderServiceImpl.java:187`·`CheckoutPaymentServiceImpl.java:130`의 `prepareInitial`/`prepareCheckout`
- 대기 지점: 호출자 DB transaction 내 `OwnerLockRegistry` `synchronized`
- 조건: 같은 주문 중복 제출, PayPal 호출 스레드의 잠금 보유
- 대기 상한: PayPal 읽기 상한
- 판단: 측정 전 결함 단정 0건

## 한계

- 가짜 PayPal 용량 제한 0건, "되돌아온 폭주" 진동 재현 불가
- H4b: 의존성 지속 지연 구간만
- 대표 경로: 웹훅 검증, 구매자 `POST /payment` 부하 미경유
- 같은 `PayPalRestClient`이나 OwnerLock 직렬화·FX 조회 선행
- 호스트 공유: 시간 값(p95, 복구 초) 맥락, 결론은 스레드·요청 개수
- 위치 서비스: 40/s 한 점만 측정(20/s 범위 밖)
- PayPal 8/s × 3 s 비포화, 읽기 상한 3 s 비교(A4)는 지연 10 s 입력만
- 클라이언트 선행 끊김: `aborted`만 계수, PayPal commit 효과 미모사
- commit 후 응답 유실: EXP-050의 실제 Sandbox 범위
- 거절 계수기 값: 칸 수집 0건(표집기 필터 이름 오류)
- "보내기 전 거절": k6·가짜 서버 호출 수 차이 추정, 시험 직접 확인
- 폐기 실행 기록(은폐 0건)
- (1) 17:00 첫 실행 직후 중복 실행기 발견·중단, 4개 칸 디렉터리 `aborted-*` 보존, 17:00 재시작
- (2) 17:39 중복 실행기의 앱 변경으로 `armA1` 반복 3·`armB2` 반복 1 손상, `aborted-*` 보존 후 같은 조건 재실행
- (3) A2·A3 첫 실행: breaker 상태 이월로 A3 무효, 새 프로세스 재측정 표 병기
- (4) smoke 실행 3개 출력 폴더: 정리 시 삭제, 어떤 표에도 미사용
- S4 부하 구간(~16:35 이전) 겹침 가능 smoke 값: 미사용
- 표의 모든 칸: 호스트 잠금 구간(16:58 이후) 신규 측정

## 주장 표

| 주장 | 확신도 | 근거 |
|---|---|---|
| 묶인 요청 스레드 수 ≈ 도착률 × 지연 | confirmed(n=3, 칸 8개) | 위 PayPal, 위치 칸 |
| PayPal 10 s·8/s에서 무관 카탈로그 GET 전부 저하 | confirmed(n=3, D = 1.0) | PayPal 칸 |
| 위치 40/s(h = 2 s)에서 같은 현상 | confirmed(n=3, D ≥ 0.985) | 위치 칸 |
| λh = 40(4/s × 10 s)의 무관 요청 지연 | not confirmed(반증, n=3, D = 0) | PayPal 칸 |
| 요청 스레드 동시 상한 20·30의 무관 요청 보호 | confirmed(n=3씩) | 비교 칸 |
| 거절의 전송 전 발생·capture 중복 0건 | confirmed(PostgreSQL 시험, 변이 M0, M2로 실패 확인) | 회귀 시험 |
| 복구 worker 등 요청 밖 스레드의 상한 제외 | confirmed(PostgreSQL 시험, 변이 M1로 실패 확인) | 회귀 시험 |
| 느린 호출 비율 breaker(단순·점진)의 차단 실패: 첫 열림 11 s, 40개 점유 | confirmed(n=3씩, 가짜 서버 조건) | 비교 칸 |
| 점진 복구 breaker의 단순 대비 장기 개방·안정성 | not confirmed(반증: 열림 3회 대 2회, busy 최댓값 같음) | 비교 칸 |
| 읽기 상한 3 s의 같은 입력 포화 차단 | confirmed(n=3), 문턱 이동과 UNKNOWN 증가의 대가 | 비교 칸, 산술 |
| 실제 PayPal Sandbox·운영의 동일 문턱 | not confirmed | 가짜 서버만 사용 |
| 평상시 PayPal 동시 호출 수 < 상한 20~30 | not confirmed | 실제 지연 분포 측정 0건 |
| 호스트 부하 낮은 칸 값만 사용한 결론 | local-only(오염 표시 칸 7개는 방향이 같음) | 칸별 load1, 다른 스택 열 |

## 삭제한 파일의 내용

- 구동·분석 파일: 저장소 미반영, 작업 폴더 보존(삭제 0건)
- 결과 정본: 위 표
- 이 절: 같은 측정 재현용 동작, 매개변수, 명령
- 파일 필요 시: 이 PR 이력에 없으므로 아래 명세로 재작성

### 가짜 PayPal·위치 서버 (Python asyncio 약 190줄)

- 인자: `<PayPal 포트> <위치 포트> <제어 포트>`(모두 127.0.0.1)
- 입력: HTTP/1.1 keep-alive, chunked·`Content-Length` 본문 모두 판독(Spring `RestClient`의 chunked JSON)
- PayPal 응답: `POST /v1/oauth2/token` → `{"access_token":"fake-…","token_type":"Bearer","expires_in":32400}`
- 웹훅 검증: `POST /v1/notifications/verify-webhook-signature` → `{"verification_status":"SUCCESS"}`
- 주문 생성: `POST /v2/checkout/orders` → `PAYER_ACTION_REQUIRED`·`payer-action` 링크
- 그 밖의 경로: `{}`
- 위치 응답: `/availability/` → `{"available":100}`
- 예약: `POST …/reservations` → `RESERVED`·2분 뒤 `expiresAt`
- 제어 API(제어 포트/POST): `/pp?mode=<m>&delay_ms=<n>` 및 `/loc?mode=<m>&delay_ms=<n>`, `/token?mode=ok|delay|hang`, `/reset`, `GET /stats`
- 데이터 모드: `ok`; `delay`(지연 응답, 끊김 시 `aborted` 계수); `hang`(3,600 s); `err5xx`(503); `refuse`(수신 소켓 닫음)
- 토큰 호출: 데이터 호출과 독립 모드
- `GET /stats`: 서버별 `started`(경로 종류별); `completed`; `aborted`; `inflight`; `max_inflight`

### 부하 생성기 (k6 스크립트 약 70줄)

- 카탈로그: `constant-arrival-rate`와 `GET /api/products?limit=20`; 20/s; 실행 전체; timeout 60 s; 최대 VU 1,500
- 느린 호출: 같은 실행기, 기준 구간 뒤 시작, 장애·복구 구간 지속
- 웹훅 스트림: `POST /api/webhooks/paypal`(서명 헤더 5개, `{"id":"WH-1","event_type":"X.Y"}`)
- 위치 스트림: `POST /api/internal/order-inventory/reservations`(헤더 `X-Atlas-Service-Token`, 호출마다 새 `Idempotency-Key`)
- 위치 본문: `{"orderId":<UUID>,"allocations":[{"fulfillmentLocationId":<위치 ID>,"items":[{"sellerId":<UUID>,"skuId":"sku-1","quantity":1}]}]}`
- 기록: 모든 요청의 지연/상태/`error_code`를 `Trend` `lat`에 `kind`(cat, slow)/`phase`/`status`/`err` 태그
- 출력: JSON(`--out json`)

### 표집기 (Python 약 100줄)

- 1 Hz: `/actuator/prometheus?includedNames=…` 판독
- 지표: `tomcat_threads_busy_threads`; `tomcat_threads_current_threads`; `hikaricp_connections_active|pending|timeout_total`; `http_server_requests_seconds_count`(uri·상태별); `atlas_payment_paypal_bulkhead_rejected_total`
- 출력: JSON 줄
- 2 s: `jcmd <pid> Thread.print`의 `http-nio-*-<앱 포트>-exec-*` 스택 분류
- 분류: `PayPalRestClient`/`PayPalPaymentProvider`는 `paypal`; `HttpLocationClient`는 `location`; `HikariPool.getConnection`은 `hikari`; `ThreadPoolExecutor.getTask`/`TaskQueue.take|poll`은 `idle`; 나머지는 `other`
- 우선순위: 이 순서의 첫 일치

### 칸 실행기와 매트릭스 (Python 약 200줄)

- 인자: `<라벨> <느린 호출 도착률/s> <h(ms)> <반복 번호> [--fake-delay-ms N] [--mode delay|ok] [--kind webhook|loc] [--t-base 5] [--t-fault 25] [--t-post 15] [--cat-rate 20]`
- 순서 1: 가짜 서버 `ok` 복귀 → 위치 칸이면 `order_inventory_reservation_workflow` 초기화
- 순서 2: 앱 유휴 대기(3 s 간격 시작 호출 수 불변, busy ≤ 2, 처리 중 0)
- 순서 3: 표집기와 k6 시작, 기준 구간 끝 지연 모드 전환
- 순서 4: 장애 구간 끝 `ok` 복귀, k6 종료 대기, 가짜 서버 통계와 `uptime`, `measure-lock.sh status` 기록
- PayPal 매트릭스 1: 지연 3 s × 도착률 2/4/8/s × 장애 20 s
- PayPal 매트릭스 2: 지연 10 s × 1/2/4/8/s × 장애 25 s, 대조군 8/s/지연 0/20 s
- 위치 매트릭스: 10/20/40/s × 가짜 지연 5 s(h = 2 s)/20 s, 대조군 40/s/지연 0/20 s
- 순서: 반복 번호별 고정 시드 무작위, 완료 칸 건너뜀
- 선행: 워밍업 칸 1개(도착률 0·5 s) 폐기
- 구간 분할: k6 JSON을 요청 시작 시각(완료 − 지연)으로 기준/정상 상태/복구 구간 분할
- 집계: D/D_base/상태별 개수, `jcmd` 표본의 정상 상태 의존성 스레드 평균, 장애 구간 최댓값
- 복구 초: 장애 끝 이후 busy ≤ (기준 구간 busy 최댓값 + 2) 첫 1 Hz 표본까지(복구 15 s 내 없으면 값 없음)
- 오염 표시: 시작 load1 > 12 또는 시작·끝 `measure-lock.sh status`의 `ds` 외 라벨 컨테이너

### 비교용 임시 breaker (Java 약 70줄, 사용 후 폐기)

- `ExperimentBreaker`: `PayPalCallBulkhead.call` 내부, 요청 스레드 호출에만 적용
- 나쁜 결과: 호출 1건 2 s 이상·예외 종료
- 단순(A2): CLOSED에서 최근 완료 10개 중 5개 이상 나쁨 → OPEN
- OPEN: 5 s 전 호출 전 거절, 5 s 뒤 HALF_OPEN 시험 1개
- HALF_OPEN: 성공 시 CLOSED(window 초기화), 나쁨 시 재OPEN
- 점진 복구(A3): 열림 조건·5 s 대기 동일
- 단계: 3개 중 1개(33%), 2개(67%), 전부(100%), 단계마다 최소 5 s
- 재열림: 단계 내 나쁜 결과 시 OPEN
- 단계 상승 조건: 나쁘지 않은 완료 결과 ≥ 1건
- 상태 전이: 시각(ms)과 함께 앱 로그 1줄, 칸별 계수

### 임시 bulkhead·breaker 구성

- A1: 이 PR의 `PayPalCallBulkhead` 동일 구현(상한 20·30)
- A2/A3/A4: 위 임시 breaker, `--atlas.payment.paypal.read-timeout=PT3S`
- 칸마다 새 프로세스: `start-app`, 카탈로그 60회 워밍업, 칸 실행기

### 실행 명령 (삭제 파일, 위 명세로 재작성)

```sh
# PostgreSQL 18.6 컨테이너(라벨 atlasexp=ds)와 카탈로그 시드
docker run -d --name <이름> --label atlasexp=ds -e POSTGRES_USER=atlas -e POSTGRES_PASSWORD=<로컬 전용> \
  -e POSTGRES_DB=atlas -p 127.0.0.1:<포트>:5432 postgres:18.6 -c max_connections=200
docker exec -i <이름> psql -U atlas -d atlas -v sellers=20 -v products_per_seller=100 < load-tests/seed-catalog-read.sql
# 앱(기준 jar: 이 PR의 기준 커밋 9a14fe4c의 bootJar)
ATLAS_PAYMENT_PROVIDER=paypal PAYPAL_BASE_URL=http://127.0.0.1:<PayPal 포트> ATLAS_PAYPAL_LOCAL_PROXY_ENABLED=true \
PAYPAL_CLIENT_ID=<가짜> PAYPAL_CLIENT_SECRET=<가짜> PAYPAL_WEBHOOK_ID=<가짜> ATLAS_EXCHANGE_RATE_PROVIDER=frankfurter \
java -Xms1g -Xmx1g -jar atlas-application.jar --server.port=<앱 포트> --management.server.port=<관리 포트> \
  --spring.profiles.active=observability --atlas.order-inventory-reservation.enabled=true \
  --atlas.order-inventory-reservation.api-token=<32자 이상> --atlas.order-inventory-reservation.service-token=<32자 이상> \
  "--atlas.order-inventory-reservation.location-endpoints=<위치 ID>=http://127.0.0.1:<위치 포트>"
```

## 검증 상태

- `측정`: 가짜 PayPal / 위치 서버 칸당 n=3, 비교 칸, 결정 규칙 평가
- `계산`: 묶이는 스레드 수 = 도착률 × 지연, 40/s 포화와 문턱 40/3 ≈ 13/s 이동
- `설계상 제외`: 위치 20/s 칸(시간 예산, 40/s 포화와 같은 곱으로 판단), 13/s 칸(산술 대체)
- `가정`: 평상시 PayPal 동시 호출 수는 상한 20~30 미만
- `운영 게이트`: 실제 PayPal Sandbox / 운영 지연 분포(가짜 서버 대체, 실 지연 측정이 수용 기준)
