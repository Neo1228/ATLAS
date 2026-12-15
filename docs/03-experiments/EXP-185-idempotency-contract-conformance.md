# EXP-185: Idempotency-Key 계약 차등 검증

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate 미해당(기능 계약 검증), 동시성 `16-way same key`, 시나리오당 요청 3~16건
- 상태: ✓ 완료 — 사전 등록(측정 0건) 후 수정 전 행렬, 수정 3건과 회귀 테스트, 수정 후 격리 구성 재측정, 16-way GUI 증거("결과" 절)
- 날짜: 2026-12-10
- 관련:
  - [#1232](https://github.com/Neo1228/ATLAS/issues/1232)
  - [ADR-0050](../02-decisions/adr/ADR-0050-idempotency-key-limit.md), [ADR-0077](../02-decisions/adr/ADR-0077-keep-reorder-idempotency-records.md), [ADR-0134](../02-decisions/adr/ADR-0134-idempotency-request-facts.md)
  - [EXP-083](EXP-083-reorder-idempotency-retention.md), [EXP-179](EXP-179-refund-money-invariants.md)

## 문제

- ATLAS 쓰기 endpoint 약 40개의 `Idempotency-Key` 수신
- 기존 결정 3건은 각각 한 조각만 다룸: 길이 상한(ADR-0050), reorder record 보존(ADR-0077), 비교 fact(ADR-0134)
- 저장 수명, 요청 fingerprint, 동시 in-flight, 실패한 첫 시도 replay, tenant 범위, 만료 뒤 재사용을 endpoint 전체에 같은 시나리오로 대조한 기록 0건
- 질문: 하나의 일관된 계약인가, 우연히 생긴 변종 여러 개인가
- 성공 기준
  - 인벤토리 전 행을 같은 시나리오 행렬에 대조
  - 돈, 재고, 접근 통제 side effect 중복 또는 cross-tenant 누출을 만드는 divergence 0건으로 수렴하거나 수정
  - 상태 코드·본문 모양 차이는 통일과 문서화 중 근거 있는 쪽 결정

## 범위

| 구분 | 내용 |
|---|---|
| 범위 안 | `Idempotency-Key` 헤더를 받는 HTTP endpoint 전체(인벤토리 절). 키 길이, fingerprint, 동시성, 실패 후 재시도, tenant 범위, 보존 |
| 범위 밖 | 부하 시험, 새 공통 idempotency 저장소(ADR-0134가 보류한 결정을 근거 없이 뒤집지 않음), PayPal provider 쪽 `PayPal-Request-Id` 의미 |
| 환경 | PostgreSQL 18.6 Testcontainers, 실제 Spring Boot 컨텍스트, 실제 JWT(MockMvc), PayPal은 기존 MockWebServer(프로토콜 수준) |

## 외부 기준

### IETF draft

- 문서: [draft-ietf-httpapi-idempotency-key-header-09](https://datatracker.ietf.org/doc/draft-ietf-httpapi-idempotency-key-header/) (2026-11-21, Expires 2027-05-25, Internet-Draft이므로 "work in progress")
- 확인한 절

| 절 | 요구 | ATLAS와의 대조 질문 |
|---|---|---|
| 2.2 | key는 유일해야 하고 다른 payload와 재사용 금지. 유일 범위는 resource가 정의 | 범위 정의가 endpoint마다 다른지 |
| 2.3 | resource가 만료 정책을 정의하고 공개해야 함(SHOULD) | 만료 정책이 있는지, 공개했는지 |
| 2.4 | fingerprint 사용 시 문서화(SHOULD). 불일치 시 원 요청 결과를 돌려주지 않고 2.7로 실패. 미사용 시 다른 payload도 duplicate로 처리 | fingerprint 유무, 불일치 시 원 결과 노출 여부 |
| 2.6 | 첫 요청은 정상 처리. 재시도는 완료 결과와 일관된 응답. **동시 요청은 conflict 오류** | ATLAS는 직렬화 후 replay인지 409인지 |
| 2.7 | key 누락은 `400`, payload 불일치는 `422`, 처리 중 재시도는 `409`. 본문은 문서 링크를 담은 problem 설명 | 세 상황이 서로 다른 status로 구분되는지 |
| 5 | 저엔트로피 key는 다른 client의 cache entry 조회에 악용 가능. 고정 형식 공개, 처리 전 검증, client 속성을 섞은 composite key 권고 | 범위에 tenant 속성이 포함되는지, 검증이 처리 전인지 |

### Stripe

- 문서: [Idempotent requests](https://docs.stripe.com/api/idempotent_requests), [Low-level error handling](https://docs.stripe.com/error-low-level) (열람일 2026-12-10, API v1 서술)
- 확인한 사실
  - 첫 요청의 status code와 body를 실행 시작 시점에 저장하고, 같은 key 재시도에 `500` 포함 저장 응답 반환
  - 입력 검증 실패와 동시 실행 충돌은 결과 미저장(재시도 가능)
  - key 길이 최대 255자, 최소 24시간 보존 뒤 제거 가능, 제거 뒤 재사용 시 새 요청 실행
  - 같은 key에 다른 parameter는 오류
  - 실행 중인 같은 key는 `409`, 같은 key와 parameter로 대기 뒤 재시도
  - API v2는 replay 의미가 다르고 보존 창 30일(이 문서에서 v2 상세는 열지 않음)

### 비교 관점

| 축 | draft(09) | Stripe v1 | ATLAS 기대값(사전 등록 전 가설, 코드 읽기 근거) |
|---|---|---|---|
| 저장하는 것 | 규정 부재(응답과 일관) | status + body 원문 | 응답 원문이 아니라 도메인 row. replay는 현재 상태로 재구성 |
| 불일치 | `422` | 오류(상태 코드는 문서 미확인) | `409 CONFLICT`(코드 읽기) |
| 동시 in-flight | `409` | `409` | 락으로 직렬화한 뒤 replay(기대) |
| 만료 | 정의·공개 | 24시간 이후 제거 가능 | 영구 보존(기대) |
| 범위 | resource 정의, composite 권고 | 계정 | endpoint마다 다름 |

## 인벤토리(코드 읽기, `origin/main` 7ba314b9 기준)

- 정본은 이 표이고 측정 열은 "결과" 절이 채움
- 구동 열: `구동`은 하네스가 같은 행렬로 실행, `인벤토리`는 코드 근거만(사유 병기)

| # | endpoint | key 유일 범위(DB) | 길이 검증(서비스 / 컬럼) | 비교하는 fact | 저장하는 것 | 동시 같은 key 방어 | 구동 |
|---|---|---|---|---|---|---|---|
| 1 | `POST /api/buyers/{ref}/cart/checkout` | `buyer_checkout (buyer_ref, key)` | 221 / 256 | coupon 선택, cart 스냅샷, fingerprint(coupon, queue ticket, spending cap) | checkout + 자식 order row. 응답은 상태로 재구성 | cart row `FOR UPDATE` | 구동 |
| 2 | `POST /api/checkouts/{id}/reconcile`, `/cancel` | 0건(key는 provider request id 파생 입력) | 221 / 미해당 | 0건, checkout 상태 기계 | 0건 | JVM 내 `OwnerLockRegistry`(`synchronized`, 인스턴스 간 보호 아님) | 구동(cancel) |
| 3 | `POST /api/orders/{id}/reconcile`, `/cancel` | 0건 | 221 / 미해당 | 0건, order 상태 기계 | 0건 | JVM 내 `OwnerLockRegistry`(인스턴스 간 보호 아님) | 구동(cancel) |
| 4 | `POST /api/orders/{id}/reorder` | `order_reorder_request (seller, buyer, key)` PK | 256 / 256 | source order id, `confirmMerge` | record만. replay 응답은 **현재 cart** | order 락 + `INSERT ON CONFLICT DO NOTHING` | 구동 |
| 5 | `POST /api/sellers/{s}/orders/{o}/refund-records`, `/cancellations` | `order_refund_request (order_id, key)` | 128 / 128 | seller, line(item, qty), 취소 location | refund row(금액 포함). replay는 저장 row | `pg_advisory_xact_lock(order, key)` + order row 락 | 구동(refund) |
| 6 | `POST /api/buyers/{ref}/orders/{o}/returns` | `order_return (order_id, key)` | 128 / 128 | buyer, seller, line, reason, note | return row | order 락 | 구동 |
| 7 | `POST /api/sellers/{s}/orders/{o}/shipments` | `order_shipment (order_id, key)`, key nullable | 128(trim 뒤) / 128 | carrier, tracking, line, location | shipment row | order 락 | 구동 |
| 8 | `POST /api/internal/accounts/{a}/sellers/{s}/orders/{o}/refund` | 5와 같은 `(order_id, key)` | 5와 동일 | 5와 동일 + actor | 5와 동일 | 5와 동일 | 인벤토리(5와 같은 서비스 경로, 운영자 인증 추가) |
| 9 | `POST /api/campaigns/{c}/tickets` | `admission_ticket (campaign_id, key)` — **buyer 미포함** | 256 / 256 | sku, buyer | ticket row | Seller-SKU counter 락 | 구동 |
| 10 | `POST /api/skus/{s}/{sku}/queue-tickets` | 부분 unique `(seller, sku, key)` where campaign null | 256 / 256 | buyer만 | ticket row | Seller-SKU counter 락 | 구동 |
| 11 | `POST /api/sellers/{s}/inventory/{sku}/capacity-adjustments` (+ location 변형) | `inventory_capacity_adjustment (seller, location, sku, key)` PK | 256 / `text` 무제한 | delta, reason | adjustment row(결과 pool 스냅샷 포함) | advisory 락 | 구동 |
| 12 | `POST /api/sellers/{s}/inventory/transfers` | `inventory_transfer (seller, sku, key)` | 256 / 256 | 이동 사실 전체 | transfer row | 조회 뒤 비교(`IDEMPOTENCY_CONFLICT`) | 인벤토리(11과 같은 보존·범위 구조, location 2개 fixture 필요) |
| 13 | `POST /api/sellers/{s}/payouts` | `settlement_payout (seller, key)`(V28이 global에서 변경) | 128 / 128 | seller, 기간. 같은 기간은 key와 무관하게 중복 방지 | payout row. FAILED도 FAILED 그대로 replay | seller payout 락 | 구동 |
| 14 | `POST /api/internal/settlement/payouts/{id}/approve` 등 operator 9종 | `settlement_payout_operator_action (payout_id, key)` | 서비스별 / 128 | action, actor, reason | 감사 row | `ON CONFLICT DO NOTHING` 뒤 fact 비교 | 인벤토리(MFA·운영자 세션 fixture 필요) |
| 15 | `PUT /api/sellers/{s}/payout-profile`, `POST .../payout-profiles/{s}/verify` | `seller_payout_profile_action (seller, key)` | 서비스별 / 128 | request facts SHA-256 | 감사 row | `ON CONFLICT DO NOTHING` | 인벤토리(PayPal 프로필 검증 fixture 필요) |
| 16 | `POST .../balance-report/operator/runs/{r}/rows/{n}/dispositions` | `paypal_balance_report_disposition (key)` — **global** | 128 / 128 | run, row, disposition, actor, reason | 감사 row | `ON CONFLICT DO NOTHING` 뒤 비교 | 인벤토리(report 업로드 fixture 필요) |
| 17 | `POST /api/internal/payment/paypal/webhook-retries/{e}/requeue` | `paypal_webhook_retry_operator_audit (key)` PK — **global** | 128 / 128 | event, actor, reason | 감사 row | event row `FOR UPDATE` | 구동 |
| 18 | `POST /api/internal/payment/recovery/{j}/requeue` | `payment_recovery_operator_action (job, key)` | 128 / 128 | actor, reason | 감사 row. 응답 `202`, 본문 `duplicate` 플래그 | 조건부 UPDATE | 인벤토리(17과 같은 operator 구조) |
| 19 | `POST /api/internal/accounts/{a}/suspension`, `DELETE` | `account_suspension_action (account_id, key)` | **검증 0건** / 128 | **비교 0건**(key 존재 여부만 확인) | 감사 row | 선조회 뒤 INSERT. 경쟁 패자는 unique 위반 | 구동 |
| 20 | `POST /api/internal/order-inventory/reservations` | `order_inventory_reservation_workflow (key)` — **global** | 서비스 정규화 / 128 | order, 위치 계획 | workflow row. in-flight는 현재 상태 반환 | lease 선점 | 인벤토리(내부 서비스 간 API, 확인은 EXP-059가 담당) |

### 코드 읽기 사실(측정 전 확정)

- key 컬럼을 가진 테이블 20개(정정 1: 23개, 아래) 중 **삭제 경로가 있는 테이블 1개**: `admission_ticket` tombstone purge(`atlas.admission.tombstone.purge-enabled`, 정정 1: 기본 **활성**, 보존 30일)
  - 나머지 19개: 운영 코드 `DELETE` 0건, 감사 테이블은 append-only 트리거(V11) 보호
- 오류 매핑: `IDEMPOTENCY_PAYLOAD_MISMATCH`(admission), `CONFLICT`(그 밖 전부) 모두 HTTP `409`, 응답 `code`는 `CONFLICT`
  - 같은 key 다른 fact와 일반 상태 충돌의 wire 수준 구분 불가
- 소유 검증: `AccountOwnershipInterceptor`가 controller 이전에 path 변수(`buyerRef`, `sellerId`, `orderId`, `checkoutId`, `ticketId`)로 거절
  - body로 buyer를 받는 admission join은 controller의 `requireOwnBuyerRef`가 검증

## 하네스 설계

- 클래스: `IdempotencyConformanceIntegrationTest`(PostgreSQL Testcontainers, 실제 JWT, MockMvc)
- 한 행렬, endpoint별 adapter 하나씩: 요청 생성, 변형 요청, side effect 계수 SQL, 실패 주입과 해소
- 등장인물: tenant T1(account, buyer, seller), tenant T2(다른 account), 필요 시 운영자 basic 인증

| 코드 | 시나리오 | 관측 |
|---|---|---|
| R1 | 같은 key·같은 본문 순차 3회 | status, 응답 식별자 동일 여부, side effect 증가분 |
| R2 | 같은 key·fact 하나 변경 | status, 오류 `code`, side effect 증가분(0 기대) |
| R3 | 같은 key·같은 본문 16-way 동시(`CyclicBarrier`) | status 분포, 고유 응답 식별자 수, side effect 증가분 |
| R4 | 첫 시도 거절(실패 주입) → 조건 해소 → 같은 key 재시도 | 재시도가 실행인지 실패 replay인지, side effect 증가분 |
| R5 | T2 토큰으로 T1 자원 경로에 T1의 key 재사용 / T2 자기 자원에 같은 key | status, 본문의 T1 식별자 노출, key 충돌 |
| R6 | 길이 경계(1, 128, 129, 221, 222, 256, 257, 1000)와 header 누락·공백 | 수용 최댓값, status, 본문 모양 |

- 판정 근거: 건수와 불변식(DB 행 수, 원장 합계, 재고 합계). 시간 값 미사용
- 인벤토리 `인벤토리` 행은 구동하지 않는 이유를 결과 절에 행마다 기록

## 사전 등록 가설과 예측

- 아래는 **코드 읽기 이후, 시나리오 실행 0회 시점**의 예측. 측정 뒤 수정 금지, 불일치는 "결과" 절에 기록
- 코드 읽기는 근거이지 측정이 아님

### H1: 동시 같은 key exactly-once

- H1a(side effect): 구동 endpoint 전부에서 16-way 같은 key의 side effect 증가분은 정확히 1
  - 예측: **위반 endpoint 0개.** 모든 row 저장형 endpoint가 DB unique 제약(11번은 PK)을 가짐
- H1b(응답 균일성): 구동 endpoint 중 **적어도 1개**가 동시 패자 일부에 `2xx`가 아닌 응답
  - 예측 endpoint: 19번 account suspension(선조회 뒤 INSERT, 패자가 unique 위반 → 롤백 → `DataIntegrityViolationException` 매핑)
  - 예측 오답 조건(전부 `2xx`): 계약이 "직렬화 뒤 replay"로 균일

### H2: 같은 key 다른 fact

- H2a: 구동 endpoint 중 **적어도 1개**가 다른 fact를 오류 없이 replay(`2xx`, side effect 0)
  - 예측 endpoint: 19번. suspend에 쓴 key로 release 호출 시 `204`, 계정은 `DISABLED` 유지
- H2b: 11번은 같은 key를 다른 SKU에 쓰면 오류 없이 두 번째 adjustment 실행(side effect +1). key 유일 범위에 sku가 들어 있어서
- H2c: 4번 reorder는 replay 응답이 첫 응답이 아니라 현재 cart

### H3: 실패한 첫 시도 뒤 재시도

- 예측: 세 부류로 갈림
  - (a) 거절이 트랜잭션을 롤백해 key row가 남지 않음 → 재시도 실행(1, 5, 6, 7, 9, 11)
  - (b) 실패 상태까지 key에 묶어 저장 → 재시도가 실패를 그대로 replay(13번 FAILED payout)
  - (c) key가 provider request id 입력일 뿐이라 상태 기계가 결정(2, 3번)
- Stripe v1은 실행이 시작된 오류를 저장·replay, 검증 단계 오류는 저장하지 않는 구분. 위 (a)가 이 구분과 같은지 대조

### H4: 보존

- 예측: key 테이블 20개 중 삭제 경로 1개(opt-in), 나머지 보존 무기한. **만료 정책 문서화 0건**
- 측정: 코드 `DELETE` 전수 + 20개 테이블 행 수 증가 특성(요청당 1행)

### H5: cross-tenant

- H5a: 경로에 소유 변수가 있는 endpoint는 T2 토큰이 T1 자원에 같은 key를 써도 `403`이며 본문에 T1 식별자 0건
- H5b: 9번 campaign admission join의 key 유일 범위에 buyer 부재. T2의 T1 key 선점 시 T1의 같은 key 요청이 `409`(key squatting)
  - T2의 T1 응답 열람은 불가(`requireSamePayload`의 buyer 비교)
- H5c: global key(16, 17, 20번)는 서로 다른 자원에서 같은 key를 쓰면 `409`. 범위가 자원 범위인 endpoint는 충돌 0건

### H6: 길이 검증

- 예측: 실효 상한 구분 3개 이상(128, 221, 256 + 19번 무검증)
- 19번 129자 이상 key: 서비스 검증 부재로 DB 컬럼 `VARCHAR(128)` 초과 오류, status `400` 아님(예측: `409` 또는 `500`)

### H7: 오류 계약

- 예측: 구동 endpoint 중 "같은 key 다른 fact"의 HTTP status 종류 1개(`409`), `code` 값 종류 1개(`CONFLICT`). draft 2.7의 `422` 사용처 0건
- 예측: header 누락은 전부 `400`이나 본문 모양이 handler 유무에 따라 둘 이상

## 판정 규칙과 수정 기준(측정 전 고정)

| 결과 | 조치 |
|---|---|
| side effect 증가분 > 1(돈, 재고, 상태) | 코드 수정 + 회귀 테스트 필수 |
| cross-tenant 응답 본문에 타 tenant 식별자 | 코드 수정 + 회귀 테스트 필수 |
| 다른 fact가 오류 없이 성공하고 접근 통제, 돈, 재고에 영향 | 코드 수정(가장 좁은 계층) + 회귀 테스트 |
| 동시 패자의 비-`2xx`(side effect 정상) | 수정 대안 비교: 서비스 단 선조회 후 `ON CONFLICT` 정렬 vs 문서화. 운영자 endpoint 한정이면 문서화 선택 가능 |
| status, `code`, 본문 모양 차이 | 통일 vs endpoint별 예외 문서화 비교. API 호환 깨짐 비용이 이득보다 크면 문서화 |
| key 길이 비대칭 | ADR-0050 선례(하향 정렬)와 비교. 저장 컬럼 폭 초과 가능성이 있는 곳만 수정 |
| 보존 무기한 | 정리 도입의 정확성 위험(ADR-0077)으로 만료 계약 확정 전 도입 보류, 문서화 |

- 중지 조건: 인벤토리 `구동` 행 전부가 R1~R6 결과를 가지고, 수정한 divergence마다 회귀 테스트의 수정 전 실패·수정 후 통과

## 사전 등록 정정(측정 0건 시점, 하네스 구동 전)

- 정정 시각: 하네스 첫 실행 전. 코드를 다시 읽다 찾은 사실 오류이며 예측은 바꾸지 않고 오류만 기록
- 정정 1: `admission_ticket` tombstone purge는 기본 활성(`AdmissionTombstoneScheduler`의 `matchIfMissing = true`, `application.yml`의 `purge-enabled: true`), 보존 기준 `P30D`, 하한 1일
  - 이 보존 기간은 코드 주석과 `application.yml`에 "같은 Idempotency-Key 재요청이 기존 ticket을 돌려받는 기간"으로 명시
  - H4의 "만료 정책 문서화 0건"은 admission 한정으로 틀린 서술. 문서화 0건 → admission 1건으로 정정하고 판정에서 이 정정을 반영
  - 영향: 9, 10번 campaign/hot SKU join의 key는 EXPIRED/CHECKOUT_FAILED 상태 30일 뒤 재사용 가능. 이 재사용의 이중 side effect 여부는 구동 대상 아님(Clock 조작 필요), 코드 근거만 기록
- 정정 2: key 컬럼 보유 테이블은 `V1__baseline.sql`만 센 20개가 아니라 모듈 마이그레이션 전체 23개(`inventory_reservation`, `inventory_reservation_restock`, `order_inventory_restock` 계열 포함). 구동 결과의 `IDEM-SCHEMA` 줄로 catalog 재집계
- 정정 3: 엔드포인트는 method+path 기준 40개(controller 41행 중 중복 1). 인벤토리 20행은 같은 서비스 경로를 묶은 행

## 결과

- 상태: ✓ 완료 — 수정 전 행렬(기본 구성)과 수정 후 행렬(격리 구성), 회귀 테스트 3건
- 조건: PostgreSQL 18.6 Testcontainers, 실제 JWT, PayPal MockWebServer, 동시 16. 실행 시각 2026-12-10 05:59~06:02 KST, host load1 2.79→3.11, VM load1 3.24→1.74(측정 중), aiops 0
- 구성: 기본 `atlas.load-shedding.high-limit=12`, pool 10. 아래 503은 부하 차단 계층의 정상 거절(정상 동작), idempotency 위반 0건

### 계약 준수(수정 전, 12 endpoint)

| endpoint | R1 순차 replay | R2 같은 key 다른 body | R3 16-way 동시 | R6 수용 상한 |
|---|---|---|---|---|
| cart-checkout | 200×3, 효과 1 | 409 CONFLICT, 효과 0 | 200×12 + 503×4, 효과 1 | 221 |
| checkout-cancel | 200×3, 효과 1회 방출 | n/a(body 없음) | 200×12 + 503×4, 효과 1 | 221 |
| order-refund | 200×3, 효과 1 | 409 CONFLICT | **503×16** | 128 |
| order-return | 200×3, 효과 1 | 409 CONFLICT | 200×12 + 503×4 | 128 |
| order-shipment | 200×3, 효과 1 | 409 CONFLICT | 200×10 + 503×6 | 128 |
| order-reorder | 200×3, 효과 1 | 409 CONFLICT | 200×12 + 503×4 | 256 |
| campaign-join | 201×3, 효과 1 | 409 CONFLICT | 201×12 + 503×4 | 256 |
| hot-sku-join | 201×3, 효과 1 | n/a | 201×12 + 503×4 | 256 |
| capacity-adjustment | 200×3, 효과 1 | 409 CONFLICT | 200×12 + 503×4 | 256 |
| seller-payout-request | 201×3, 효과 1 | 409 CONFLICT | 201×12 + 503×4 | 128 |
| account-suspension | 204×3, 효과 1 | **204(오류 0)** | **204×6 + 500×8 + 503×2**, 효과 1 | **128, 129 이상 500** |
| webhook-requeue | 202×3, 효과 1 | 409 CONFLICT | 202×16 | 128 |

- H1a(동시 같은 key side effect 1): **지지**. 12 endpoint 전부 증가분 1
- H1b(동시 패자 중 비-2xx): **지지, 예측 endpoint 일치**. account-suspension 8/16이 `500 INTERNAL_ERROR`(unique 위반: `account_suspension_action_key_unique`)
- order-refund의 503×16은 부하 차단(12) + pool(10) 대기 30초 초과. refund가 advisory lock과 provider 호출을 잡고 있어 12건이 pool 30초에서 `503 SERVICE_UNAVAILABLE`, 4건이 `503 LOAD_SHED`
- R6: 상한이 128/221/256 세 종류. key 상한 검증이 없는 endpoint는 account-suspension 1개뿐

### 실패한 첫 시도 뒤 재시도(R4)

| endpoint | 첫 시도 | 재시도(같은 key) | key당 side effect |
|---|---|---|---|
| cart-checkout | 400 빈 cart | 200 | 1 |
| order-return | 409 미배송 | 200 | 1 |
| order-shipment | 409 미착수 | 200 | 1 |
| order-reorder | 409 미종료 주문 | 200 | 1 |
| campaign-join | 409 캠페인 미개방 | 201 | 1 |
| capacity-adjustment | 409 재고 부족 | 200 | 1 |
| seller-payout-request | 409 잔액 0 | 201 | 1 |
| order-refund | 200(FAILED) | 200(provider 재개) | 1 |

- H3: **지지**. 롤백된 실패는 key 행 부재로 재시도 실행, refund는 row 유지 후 provider 호출 재개(금액 재기록 0건)

### tenant·범위·보존

- H5a: 경로 소유 자원에 다른 tenant 토큰 + 같은 key → **403 FORBIDDEN, 유출 0건**(10 endpoint). 403 본문의 내부 식별자 0건
- H5b: campaign join key에 buyer 미포함, 선점 시 원래 buyer **409**(`squatter=201`, `victim=409`), hot SKU join 동일, 응답 유출 0건
- R7(같은 tenant, 같은 key, 다른 자원): 8 endpoint 재실행, webhook-requeue 1개 `409`(전역 key). 범위가 자원 범위인 나머지와 다름
- H4: key table 23개 중 삭제 경로 1개(`admission_ticket`, 기본 활성 `P30D`), 나머지 22개 만료 0건. 사전 등록의 "문서화 0건"은 admission 한정 오류로 정정 절 기록
- H6: **지지**. 상한 3종 + account-suspension 129자 `500`
- H7: **지지**. 다른 fact의 status 전부 `409`, `code`는 `CONFLICT` 한 종류, draft 2.7의 `422` 사용처 0건, header 누락과 공백은 12 endpoint 전부 `400 INVALID_REQUEST`

### 수정(측정이 요구한 3건)

| 결함 | 수정 전 측정 | 수정 | 회귀 테스트 |
|---|---|---|---|
| 같은 key 다른 action을 조용히 수락 | suspend key로 release → `204`, 계정 `DISABLED` 유지 | 감사 행 선점 후 action, actor, reason 비교, 불일치 `409` | `reusingASuspensionKeyForAnotherActionIsRejectedInsteadOfSilentlySucceeding` |
| 동시 같은 key 패자 `500` | 16-way 중 8건 `500 INTERNAL_ERROR` | `INSERT ... ON CONFLICT DO NOTHING`로 key 선점, 패자는 커밋된 행을 읽어 재생 | `concurrentSuspensionsWithOneKeyAllSucceedAndLeaveOneAuditRow` |
| key 129자가 `500` | 129~1000자 전부 `500 INTERNAL_ERROR` | 서비스에서 컬럼 폭(128) 검증 → `400` | `aKeyLongerThanTheAuditColumnIsABadRequestNotAServerError` |

- 결정 기록: [ADR-0165](../02-decisions/adr/ADR-0165-idempotency-key-contract.md)

### 수정 후 재측정(격리 구성)

- 로컬 재현: 같은 하네스 2회차(run4, 06:30 KST, host load1 2.73→2.70, VM load1 1.20→0.87, aiops 0) BUILD SUCCESSFUL, 계약 위반 0건, 관측 80줄

- 조건: `atlas.load-shedding.enabled=false`, pool 32(부하 차단·풀을 idempotency 변수에서 분리), 2026-12-10 06:20~06:22 KST, host load1 3.87→3.32, VM load1 1.35→0.88, aiops 0
- 계정 정지·해제: R2 `204`→**`409 CONFLICT`**(계정 `DISABLED` 유지, 감사 1행), R3 `{204×6, 500×8, 503×2}`→**`204×16`**, R6 129자 이상 `500`→**`400`**. 격리 구성의 16/16 전원 재생 응답
- order-refund R3: 기본 구성 `503×16` → 격리 구성 **`200×16`, 효과 1**. 503은 idempotency가 아니라 부하 차단(12)·pool(10) 대기에서 발생한 것임을 확인
- 나머지 10 endpoint: R1, R2, R6, R7 값이 수정 전과 동일(회귀 0건)
- 하네스 자체 결함 6건을 이 실행에서 발견해 수정: R1 효과 기대값이 endpoint별 단위(취소 예약 수량 2)를 반영하지 않음, 403 본문의 `instance`가 요청 경로를 반영해 "유출"로 오탐, body로 신원을 받는 admission join의 다른 tenant 응답은 `403`이 아니라 `409`(설계된 payload 불일치). 수정은 테스트 기대값에만 있고 제품 코드 변경 0건
- campaign join key 선점 수정: 근거(가용성 영향, 유출·중복 0건)와 비용(핫 경로 마이그레이션)을 비교해 보류. 재검토 조건은 ADR-0165 §6

### 16-way 같은 key GUI 증거

- 질문: 같은 `Idempotency-Key` 16개 동시 요청에서 상태 변경 1건만 실행되고 나머지 15건은 같은 `204`로 replay되는가
- 도구 선택 이유
  - Grafana + Prometheus: 18 round 누적 HTTP status 분포에 맞는 시계열 패널
  - Jaeger: 요청 1건씩의 DB write 유무에 맞는 trace 목록 span 수와 waterfall(Prometheus는 요청 단위 DB write 관측 불가)
- 대상: `POST /api/internal/accounts/{accountId}/suspension`(이 PR이 고친 endpoint, 인벤토리 19번)
- 방법
  - 스택: `load-tests/evidence/stack.sh up <tag> <commit>`, `EV_PROFILES=trace`(Jaeger 2.23.0 + OTel Java agent 2.34.0)
  - overlay(저장소 미포함)가 환경 변수만 추가
    - 운영자 endpoint 활성: `ATLAS_ACCOUNT_SUSPENSION_OPERATOR_ENABLED=true`, 사용자명과 비밀번호 32자 이상
    - `ATLAS_LOAD_SHEDDING_ENABLED=false`, `ATLAS_DB_POOL_MAX=32`: 부하 차단과 pool을 idempotency 변수에서 분리, "수정 후 재측정"과 같은 격리 구성
  - 구동: round 18회, round마다 새 계정 1행(`user_account` 직접 insert, 로그인 불가 fixture)과 새 key 1개, 같은 key, 같은 본문 POST 16개를 장벽으로 동시 발사, round 간격 10초
  - 수정 전 commit `004c02cb`, 수정 후 commit `d8b17030`, 나머지 구성, 구동기, fixture 동일
  - Grafana 패널 질의: `sum by (status) (http_server_requests_seconds_count{method="POST",uri="/api/internal/accounts/{accountId}/suspension"})`, 누적 counter, 선 하나가 status 하나
  - 캡처: `render-panel.sh`(grafana-image-renderer `/render/d-solo`) 1600x720, light, `Asia/Seoul`. Jaeger는 `capture-url.sh` 1600 폭, 마지막 round 구간(12초 이하)을 검색 URL의 `start`, `end`로 고정
- 한계
  - 패널은 15초 scrape 표본의 누적값이므로 round 안의 순서 관측 불가
  - 시간 범위는 첫 표본 격자부터 마지막 표본 격자까지, 왼쪽 끝 값이 0이 아닌 이유는 첫 scrape가 앞선 round를 이미 포함하기 때문
  - Jaeger 수치는 마지막 round(16 trace)만 집계, 나머지 17 round의 trace 미집계
  - 18 round 전체의 판정 근거는 아래 DB와 status 합계
  - 단일 호스트, 앱 JVM 1개, 시간 값은 맥락용

#### 실행 조건

| 항목 | 수정 전 | 수정 후 |
|---|---|---|
| commit / 이미지 | `004c02cb` / `ev-004c02cb25e5` | `d8b17030` / `ev-d8b1703031ed` |
| 요청 구간(KST) | 10:19:24.7 ~ 10:22:19.4 | 10:13:10.7 ~ 10:16:06.3 |
| 패널 범위(KST) | 10:19:45 ~ 10:22:45 | 10:13:30 ~ 10:16:15 |
| 시작 시점 부하 | host load1 4.87, VM load1 2.64 | host load1 5.92, VM load1 2.67 |
| 종료 시점 부하 | host load1 5.31, VM load1 1.69 | host load1 3.92, VM load1 2.14 |
| 같은 시각 다른 스택 | `saga-patterns` 라벨 컨테이너 4개(다른 에이전트), aiops 0 | 동일 |
| 측정 잠금 | `measure-lock.sh` 태그 `idemgui`(10:00:49 획득, 종료 후 release) | 동일 |

- 판정 근거: 건수와 불변식, 시간 값 미사용
- 다른 스택이 CPU를 나눠 썼으므로 지연 시간 비교 제외

#### 결과 수치(DB와 status 합계)

| 항목 | 수정 전 | 수정 후 |
|---|---|---|
| 요청 수 | 288(18 × 16) | 288(18 × 16) |
| HTTP status | `204`×252, `500`×36 | `204`×288 |
| 비-2xx 비율 | 36/288 = 12.5% | 0 |
| round별 `500` | 0~14건(round 0에서 14건, 이후 0~2건) | 0 |
| `account_suspension_action` 행 | 18(key 18개, 계정 18개) | 18(key 18개, 계정 18개) |
| 계정 `DISABLED` | 18/18 | 18/18 |
| key당 감사 행 | 1 | 1 |

- 효과 중복은 수정 전에도 0건(DB unique 제약). 수정 전의 결함은 패자 일부가 `500`을 받는 응답 균일성이었고, 수정 후 16/16이 같은 `204`
- 마지막 round의 Jaeger trace(16개)

| 항목 | 수정 전 | 수정 후 |
|---|---|---|
| 상태 변경 UPDATE를 가진 trace | 3(승자 1: 11 span, 패자 2: 7 span, 둘 다 `INSERT` span 오류) | 1(10 span: INSERT + UPDATE 4) |
| write span이 없는 trace | 13(6 span) | 15(6~7 span, `INSERT ... ON CONFLICT DO NOTHING`이 0행 삽입 뒤 기존 행 SELECT) |
| 오류 span이 있는 trace | 2 | 0 |

#### 이미지

1. 수정 전 status 분포

   ![idem-before-status-1600x720](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1241/idem-before-status-1600x720.png)

   - 볼 것: 초록 `HTTP 204`(252)와 빨강 `HTTP 500`(36)이 함께 늘어남. 500이 round마다 생김
   - 조건: commit `004c02cb`, 18 round × 16-way, 구간 10:19:45~10:22:45 KST, 1600x720
   - sha256: `1b308a1e8c263711a3173ea39874aff005f99b8e8ddd9e6e9b7a03e2a2e3e7de`

2. 수정 후 status 분포

   ![idem-after-status-1600x720](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1241/idem-after-status-1600x720.png)

   - 볼 것: 선이 `HTTP 204` 하나뿐이고 16씩 계단으로 288까지 늘어남. `HTTP 500` 선 0개
   - 조건: commit `d8b17030`, 같은 구동, 구간 10:13:30~10:16:15 KST, 1600x720
   - sha256: `c8727076ef739beb2e8ca29687241365fdcc7047fc79a62b09fa9ad41eaaf2d2`

3. 수정 전 마지막 round의 trace 16개(Jaeger 검색)

   ![idem-before-jaeger-search-1600x1150](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1241/idem-before-jaeger-search-1600x1150.png)

   - 볼 것: Spans 열에서 11 span 1개, 7 span 2개(각각 Errors 열 2, 빨간 표시), 나머지 13개가 6 span
   - 조건: 검색 구간 10:22:14~10:22:22 KST, 연산 `POST /api/internal/accounts/{accountId}/suspension`, 1600x1150
   - sha256: `740994cf469010d3cb384670465fdcafc4ffb4ab6affd1e6211b9e634bd6fbed`

4. 수정 후 마지막 round의 trace 16개(Jaeger 검색)

   ![idem-after-jaeger-search-1600x1150](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1241/idem-after-jaeger-search-1600x1150.png)

   - 볼 것: 16개 중 10 span trace가 정확히 1개, 나머지 15개는 6~7 span. Errors 열 0건
   - 조건: 검색 구간 10:16:00~10:16:12 KST, 1600x1150
   - sha256: `331684f288be51aea35553c1e734e3988085e42456c5846281e7011004505791`

5. 수정 후 승자 trace(10 span)

   ![idem-after-jaeger-winner-1600x720](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1241/idem-after-jaeger-winner-1600x720.png)

   - 볼 것: `INSERT account_suspension_action` 뒤에 `UPDATE user_account`, `refresh_token_family`, `account_refresh_token`, `account_mfa_challenge` 4개(상태 변경 실행)
   - 조건: trace `492140897c90b8e88dc7d520e3608e95`, 1600x720
   - sha256: `01b79908a57c9fb28a67af9db20a4ffbc1491734e3ea9961a2292e4bb7919c35`

6. 수정 후 replay trace(7 span)

   ![idem-after-jaeger-replay-1600x720](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1241/idem-after-jaeger-replay-1600x720.png)

   - 볼 것: `INSERT`(key 선점 시도) 뒤에 `SELECT account_suspension_action`(커밋된 행 확인)만 있고 `UPDATE` 0개
   - 조건: trace `9beba7bc3d2f42fbf31824d86eacef39`, 1600x720
   - sha256: `7ff2cbda9e799659dc936a702b8898d834abe0c396628feb57dd34c74876a48a`

- 게시 위치: 고아 브랜치 `evidence`의 `pr-1241/`
- 미게시: 구동기, overlay, 원자료(`experiment-artifacts.md` 기준 저장소 밖 보관), 재현 절차는 방법 절에 기록

## 정직한 한계(사전)

- adapter 20개 중 구동은 12개 안팎 예상. 나머지는 fixture 비용(MFA 세션, PayPal 프로필, report 업로드, 위치 2개)이 단일 시나리오 값어치를 넘어서는 곳이며, 같은 archetype의 구동 endpoint로 대표(근거는 결과 절)
- tenant 격리는 account 3개 범위. 소유 검증 전수는 EXP-101(`AccountOwnershipIntegrationTest`)이 담당
- 단일 호스트, Testcontainers, 동시 16 한 번. 시간 값은 맥락용
- 하네스는 JVM 1개라 2·3번의 JVM 내 락이 인스턴스 간 경쟁을 가림. 이 두 행의 동시성 판정은 "단일 인스턴스에서"로 한정하고 다중 인스턴스는 범위 밖(사유: 두 번째 Spring 컨텍스트 기동 비용 대비 새 질문 없음, 재검토 조건: 이 경로의 key 의미를 바꿀 때)
