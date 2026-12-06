# 분산 환경 준비 상태 점검

**추적 이슈:** [#356](https://github.com/Neo1228/ATLAS/issues/356)

**상태:** 조사 기록 ,  즉시 미도입

## 목적

ATLAS는 단일 모듈러 모놀리스로 시작. EXP-037/038에서 application replica를 3대로 늘려 측정, 그 과정에서 **여러 인스턴스에서만 드러나는 가정** 몇 곳 확인

이 문서는 그 지점의 **기록만**. 지금 미도입 이유는 측정으로 병목이 확인된 항목과 아직 `추가 검증` 항목의 구분

## 결론 요약

| 영역 | 현재 상태 | 다중 인스턴스 영향 | 판단 |
| --- | --- | --- | --- |
| HTTP 세션 | `STATELESS` (JWT) | 무영향 | 안전 |
| 만료 sweep | advisory lock으로 1개만 수행 | 무영향(중복 조회 제거됨) | 안전 |
| payment recovery | lease + `SKIP LOCKED`, `PROVIDER`/`APPLY` stage | 무영향(중복 호출은 provider request-id, 중복 owner 적용은 업무 키로 흡수 처리) | 안전 |
| webhook retry | `SKIP LOCKED` + lease | 무영향 | 안전 |
| **owner 단위 직렬화** | `OwnerLockRegistry`는 JVM-local 효율 장치, payment provider mutation phase에는 V22 DB claim | 같은 attempt의 새 jar 요청은 `payment_attempt` claim 아래 provider 호출 1회. mixed old/new 배포 구간은 PayPal idempotency가 금전 효과를 보호 | 주의, 세부는 [ADR-0120](adr/ADR-0120-provider-phase-claims-across-instances.md) |
| **admission sweep cursor** | 인메모리 `expiryCursor` | replica마다 다른 위치에서 스캔 | 주의(효율만) |
| **벽시계 직접 사용** | `Instant.now()` 다수 | 노드 간 시계 차이 | 주의 |
| **통화 가정** | KRW↔USD 하드코딩 | 다통화 확장 시 재설계 | 제약 |
| 로컬 파일 저장 | 미사용 | 무영향 | 안전 |
| 읽기 확장 | primary만 사용 | 읽기 부하가 primary에 집중 | 확장 지점 |

## 1. owner 단위 직렬화의 인스턴스 간 무효

`OrderServiceImpl`과 `PaymentServiceImpl`은 같은 주문, 결제의 동시 요청의 `OwnerLockRegistry` 직렬화

```java
// OrderServiceImpl.java:63
private static final OwnerLockRegistry ORDER_LOCKS = new OwnerLockRegistry();
// OwnerLockRegistry.java:18
synchronized (entry) { return action.get(); }
```

`static` + `ConcurrentHashMap` + `synchronized` 조합은 **한 JVM 안에서만** 유효. replica 2대가 같은 주문에 동시 결제 제출 시 두 스레드 병렬 진행

### 다중 인스턴스에서 실제로 남는 위험

이 락이 무효해도 **DB가 최종 방어선**. 경로별 확인 사실:

| 경로 | 인메모리 락 | DB 락 | 판정 |
| --- | --- | --- | --- |
| 결제 제출 `submitPayment` | 보유 | 주문 행 잠금과 [payment attempt provider-phase claim](adr/ADR-0120-provider-phase-claims-across-instances.md) | 상태 전이 안전, 새 jar의 동시 provider mutation phase는 DB claim으로 1회 제한 |
| 결제 대조 `reconcilePayment` | 보유 | 주문 행 잠금과 같은 attempt claim | claim 활성 중 다른 요청은 진행 상태 반환, provider 재호출 부재 |
| 주문 취소 `cancel` | 보유 | `lockOrder`와 provider phase claim | 취소, capture 결과는 기존 상태 전이 계약 준수, provider 결과 반영은 claim 소유자만 |
| 주문 만료 sweep | 미보유(advisory lock) | 조건부 `UPDATE` + `PESSIMISTIC_WRITE` | 안전 |

즉 상태 전이는 DB 락, 조건부 갱신이 보호, 같은 JVM의 `OwnerLockRegistry`는 경합 감소용 효율 장치로 잔존. provider mutation 중복 호출은 [ADR-0120](adr/ADR-0120-provider-phase-claims-across-instances.md)의 DB claim으로 새 jar replica 간 차단, PayPal request ID는 만료, rolling 배포 구간의 보조 안전장치

### 다중 인스턴스에서 달라지는 것

1개 인스턴스에서는 두 번째 요청이 인메모리 락 대기 후 즉시 반환. 여러 인스턴스에서는 두 요청 모두 DB까지 내려가 `PESSIMISTIC_WRITE` 경쟁, 재시도 유발. 부하 증가 시 지연 증가, 드물게 `CONFLICT` 응답의 사용자 노출 가능

**후속(2026-11-30):** `PaymentServiceImpl.reservePhase`가 payment attempt 행 lock 아래 DB 시각으로 phase claim 저장. provider HTTP는 commit 뒤 실행, finalize는 claim token 확인(EXP-129). Redis lock 미추가. configured provider call이 lease 산식 초과 또는 전체 replica 업그레이드 뒤에도 동일 operation call 중복 시 재검토

## 2. replica별 상이한 admission sweep cursor

```java
// AdmissionServiceImpl.java:52
private JdbcQueueRepository.DueTicketCursor expiryCursor;
```

이 cursor는 keyset 페이지네이션 위치 기억으로 다음 tick 이어 읽기용. 인메모리이므로 replica마다 자기 위치에서 시작

**영향:** 정확성 문제 부재. 만료 처리는 상태 조건부 갱신이라 중복 실행해도 1회만 반영. 다만 **같은 구간의 여러 replica 중복 스캔**으로 낭비가 replica 수에 비례. EXP-037에서 replica 3대일 때 sweep 실행 2분간 358회 관측과 같은 성질

**도입 검토 방향:** cursor의 DB 저장(작은 테이블 1행) 또는 cursor 없이 인덱스 조건만으로 처리하는 전환. 트래픽이 낮은 현재는 우선순위 하위

## 3. 벽시계 직접 읽기 지점

`Clock` 주입 사용처도 많지만 다음은 `Instant.now()` 직접 호출

- `PaymentServiceImpl` 3곳(320, 400, 450)
- `PayPalBalanceReportRunIngestionService`, `PayPalBalanceReportOperatorService`

**다중 노드 영향:** 노드 간 시계가 수 초 어긋나면 `updatedAt`, lease 만료 판정, 리포트 대조 시각의 노드별 상이. relay cursor lease는 `clock_timestamp()`(DB 시계)를 쓰지만, order inventory workflow lease·claim은 주입된 `Clock`의 `Instant`로 `lease_until`을 계산한다. 노드 시계가 앞서면 lease 만료가 빨라져 다른 replica가 일찍 claim할 수 있다

**완화:** fencing token이 옛 owner의 DB 쓰기를 막고(`finishWorkflow`, `updateLocation`의 `lease_token` 조건, #978), 원격 호출 중복은 location idempotency key가 흡수한다. lease safety margin은 `lease(30s) > clock_skew + p99(원격 호출 + DB 쓰기) + p99(GC pause) + safety`로 두고, NTP skew가 이 margin을 넘지 않도록 운영에서 점검한다

**도입 검토 방향:** 새 코드는 `Clock` 주입 유지, 기존 `Instant.now()` 호출은 `Clock`으로 통일. 다중 인스턴스뿐 아니라 테스트 결정성에도 기여

## 4. KRW·USD 2통화 고정

```java
// PaymentProvider.java:10
default String providerCurrency() { return "KRW"; }
// PayPalPaymentProvider.java:34
public String providerCurrency() { return "USD"; }
// OrderRefundServiceImpl.java:273
|| !"KRW".equals(payment.currency())
```

결제는 KRW 기록, provider에는 USD 전송 구조이며 FX 스냅샷이 그 사이를 연결. **의도된 설계**로 현재 요구사항 부합

**확장 시 걸림:** 다통화 판매(예: USD 직접 판매, EUR 추가)에는 `currency`가 이미 컬럼으로 있어 스키마 변경은 작지만, 환불, 정산, 리포트가 모두 "KRW 원장 + USD provider" 쌍 가정. 통화별 원장 분리 또는 환율 이력 관리 필요.

**지금 하지 않는 이유:** 현재 요구사항에 다통화 부재. 근거 없는 선제 일반화는 코드 복잡도만 증가

## 5. 읽기 확장 지점

현재 애플리케이션은 primary PostgreSQL만 사용. EXP-038에서 replica 3대, 80 it/s까지 primary로 충분(PostgreSQL CPU 31%), 160 it/s의 남은 병목은 연결 수 배제

**확장 검토 시점:** 다음 중 하나 관측 시

- 읽기 라우트 p95가 SLO를 넘으면서 PostgreSQL CPU가 70%를 15분 이상 유지
- 캐시 도입 후에도 목록 조회가 primary 읽기의 대부분을 차지
- replica lag이 문제되지 않는 경로(상품 목록, 카테고리)가 병목

read replica 도입 시 **read-after-write 경로는 replica 전송 제외.** `buyer-journey-capacity.js`가 측정하는 `fd_cart_read_after_write_ok`가 바로 그 성질

## 6. 확인 완료·문제 없음 항목

| 항목 | 확인 결과 |
| --- | --- |
| HTTP 세션 | `SessionCreationPolicy.STATELESS` — sticky session 불필요 |
| payment recovery | `FOR UPDATE SKIP LOCKED` + lease token fencing + `PROVIDER`/`APPLY` stage fencing ([ADR-0046](adr/ADR-0046-order-payment-transactional-outbox.md)) |
| webhook retry | `SKIP LOCKED` + lease, `LIMIT 1` claim |
| 만료 sweep 3종 | advisory try-lock으로 tick당 1개만 수행 |
| 로컬 파일 저장 | `Files.write`/`FileOutputStream` 사용 부재 |
| 정적 mutable 상태 | `static` 컬렉션 부재(위 owner lock 제외) |

## 7. 우선순위 제안

측정 근거, 위험도 종합 순서. **어느 것도 지금 바로 미도입.**

| 순위 | 항목 | 근거 | 선행 조건 |
| ---: | --- | --- | --- |
| 1 | `Instant.now()` → `Clock` 통일 | 다중 노드 시계 차이, 테스트 결정성 | 부재(작은 리팩터링) |
| 2 | owner 락의 다중 인스턴스 경쟁 측정 | 실제 경쟁 빈도는 EXP-118에서 측정 | 2대 이상에서 동일 주문 동시 결제 부하 |
| 3 | admission cursor 공유 | 중복 스캔 낭비 | sweep 비용이 유의미해질 때 |
| 4 | 읽기 확장(read replica 또는 캐시) | PostgreSQL CPU가 병목이 될 때 | 위 5절의 관측 조건 |
| 5 | 다통화 원장 | 요구사항 발생 시 | 제품 결정 |

## 8. 실제 PayPal Sandbox 계약 검증 결과

로컬 스텁은 기대 응답을 직접 작성한 것이라 PayPal이 필드, 상태 이름을 바꿔도 통과. 보완용으로 실제 `api-m.sandbox.paypal.com` 호출 워크플로(`.github/workflows/paypal-sandbox-contract.yml`)를 두고 1회 실행

| 확인 항목 | 실제 결과 |
| --- | --- |
| OAuth client_credentials | 토큰 발급 성공(길이 97) |
| 주문 생성 | `order_id=4V745537SE3747156`, `status=CREATED` |
| 주문 조회 | `status=CREATED`, `amount=1.00 USD` |
| `PayPal-Request-Id` 멱등성 | 같은 요청 ID 재전송 시 **동일 order_id 반환** |

즉 ATLAS 의존 요청 형식, 응답 필드(`id`, `status`, `links`, `purchase_units.amount`)의 실제 Sandbox 유효성 확인

이 멱등성은 PayPal의 요청 ID 기억 기간 내에서만 성립(엔드포인트별 기간과 그보다 늦은 재전송 경로는 [ADR-0108](adr/ADR-0108-paypal-request-id-reuse-limit.md))

**검증 중 발견한 워크플로 버그:** 첫 실행에서 토큰 발급, 주문 생성은 성공, 응답 검증은 `JSONDecodeError`로 실패. `printf ... | python3 - <<'PY'` 형태는 heredoc이 stdin을 차지해 파이프 데이터 미전달. 검증 스크립트, 응답의 파일 경유로 수정

**실측에서 확인한 PayPal 동작:** `payment_source`를 포함해 주문을 만들면 PayPal은 `approve` 대신 **`payer-action`** rel 반환. ATLAS 클라이언트는 두 rel 모두 처리하므로 코드 정상

**범위 밖:** 승인, 캡처, 환불은 구매자 승인 상호작용 필요로 이 워크플로 제외. 그 경로는 통합 테스트(MockWebServer), 로컬 실측 담당

**클라이언트 테스트를 넣지 않은 이유:** Sandbox 직접 호출 JUnit 테스트 3회 시도, 실패 원인은 계속 제품 코드가 아닌 테스트의 `RestClient` 구성. 맨 `RestClient.builder()`는 중첩 JSON의 `links`를 Map으로 미바인딩, Spring 7에서는 converter 등록 API도 deprecated. 실제 앱은 Spring Boot 구성 builder 주입. 검증 책임의 계층별 분리가 정직

| 계층 | 검증 대상 | 도구 |
| --- | --- | --- |
| PayPal API 계약 | OAuth, 주문 생성/조회, Request-Id 멱등성 | 이 워크플로의 curl |
| ATLAS 결제 흐름, 상태 전이 | 주문→승인→캡처→환불 로직 | MockWebServer 통합 테스트 |
| 결제 경로 지연 | 체크아웃, 결제 p95 | EXP-038 로컬 실측 |

## 9. 이 문서의 한계

- 코드 정적 분석, EXP-037/038 측정 근거, 다중 인스턴스 owner 락 경쟁은 `추가 검증`(EXP-118에서 측정)
- 다중 인스턴스 경합은 이후 [EXP-118](../03-experiments/EXP-118-multi-instance-assumption-audit.md)에서 실제 bootJar 인스턴스 2~3대와 PostgreSQL 하나로 측정(인증 주체 한도, 다른 인스턴스의 결제 스냅숏, 임시 JWT 키, 만료 sweep 잠금과 transaction pooler, V10 rolling 배포). 그 결과 결정은 [ADR-0107](adr/ADR-0107-multi-instance-shared-state-guards.md)과 [D-186](../00-governance/decision-log.md)에 존재. 위 1절의 owner 락 분류는 이 문서의 코드 읽기 그대로, 결제 경로 판정은 EXP-118 P칸 준수
- "안전" 분류 항목도 DB predicate 의존이므로 새 상태 전이 추가 시 그 predicate 유지 필요
- 이 문서는 결정 기록이 아닌 **점검 기록**. 실제 도입은 각 항목의 측정 근거 생성 뒤 별도 ADR로 진행

## 10. EXP-118 이후 운영 코드 재검사 (2026-11-30)

`EXP-118` 문서가 마지막으로 바뀐 commit `f00412d3`부터 현재 `origin/main`까지 운영 Java diff 재검색. 변경된 production Java 파일 111개. 추가된 `synchronized`, `ConcurrentHashMap`, `ConcurrentLinkedQueue`, `Atomic*`, `volatile`, `@Scheduled`, `SseEmitter`, static mutable collection 후보 **0개**, 정적 상수 검색 결과 4곳 모두 `Set.of(...)`: `ShoppingAssistantServiceImpl`, `InventoryLocationServiceTokenFilter`, `ProviderAdjustmentRecorder` 2곳. 따라서 이 diff에서 새 JVM-local correctness lock, work queue `부재`

기존 `AdmissionServiceImpl.expiryCursor`는 replica마다 due-ticket candidate 조회 반복에 따른 효율 비용으로 잔존. 쓰기는 `FOR UPDATE SKIP LOCKED`, 조건부 상태 전이가 보호하므로 새 correctness 결함 근거 부재. Inventory-location expiry worker도 같은 `SKIP LOCKED` 계약. 세 인스턴스가 같은 due-ticket set 처리 시 후보 조회 행 수와 실제 상태 전이를 분리 측정하는 시나리오에서 조회 비용의 운영 예산 초과 증거 발생 시 cursor 공유, 질의 변경 재비교

이 재검사는 정적 diff 분류, 부하 측정 배제. 이번 라운드 코드 변경은 실제 중복 provider call을 재현한 `OwnerLockRegistry` 결제 경로로 한정, 나머지 per-instance metric, log throttle은 EXP-118의 효율 분류 유지

## 검증 상태

- 다중 인스턴스 경합: `측정`(EXP-118, bootJar 2~3대, PostgreSQL 1대)
- PayPal Sandbox 계약: `측정`(워크플로 1회, OAuth, 주문 생성/조회, Request-Id 멱등성)
- 운영 Java diff 재검사: `계산`(production 111개 파일, 신규 후보 0)
- 신규 JVM-local 락 / work queue: `부재`(diff 후보 0)
- 승인, 캡처, 환불 PayPal 경로: `설계상 제외`(구매자 상호작용 필요, MockWebServer 통합 테스트)
