# EXP-136: buyer DB 정지 결제 확정

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 상태: ✓ 완료, `authorized` arm 1회 통과(21/21)
- 범위 밖(설계상 제외): `capture-before-ledger`, `claim-before-commit` — 12분 lock 상한, 같은 스크립트 인자로 실행 범위
- 날짜: 2026-11-30
- 관련:
  - [#807](https://github.com/Neo1228/ATLAS/issues/807)
  - [ADR-0120](../02-decisions/adr/ADR-0120-provider-phase-claims-across-instances.md), [EXP-129](EXP-129-payment-provider-phase-claim-multi-instance.md)
  - [ADR-0106](../02-decisions/adr/ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md), [EXP-117](EXP-117-distributed-upgrade-candidates-reproduction.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | 63s |
| dataset | 1 order, SKU 1 |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Single arm; no sustained load |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 검증 상태

- `authorized` arm: `측정`(1회, wall 약 63초, 단언 21개)
- 자동 복구 수렴: `측정`(39.95초, 수동 reconcile 0건)
- capture 중복 호출 / 단일 금전 효과: `측정`(HTTP 2회, money effect 1, 원장 1건)
- `capture-before-ledger` / `claim-before-commit`: `설계상 제외`(12분 lock 상한, 같은 스크립트 인자로 실행 범위)
- replica failover / JVM kill / 부하: `설계상 제외`(별도 arm)

**결론: `authorized` arm 21/21 PASS / 자동 복구 수렴 39.95초 / 실패 0건; capture HTTP 2회, money effect 1회, 원장 1건, 예약 CLAIMED 1행.**

## 문제

- ADR-0120: `payment_attempt`의 PostgreSQL claim으로 provider 단계 중복 실행 차단
- `settlement_journal`: checkout, attempt unique 제약으로 capture 원장 중복 차단
- inventory-location 예약: `(fulfillment_location_id, idempotency_key)` unique와 상태 전이로 재시도 흡수
- 그러나 구매자의 checkout/PayPal capture/재고 claim/원장 적용 구간에서 buyer-side PostgreSQL을 정지 후 재기동했을 때
- 이 세 장치가 함께 수렴하는지 확인한 하네스는 0건

이 실험은 결제 성공을 전제로, `order-postgres`만 정지. location DB와 PayPal 스텁은 생존. 질문은 하나. **정지 지점 이후 복구가 주문 PAID 1회, capture 원장 1건, 재고 예약 CLAIMED(또는 RELEASED) 1건으로 수렴하는가.**

## 측정 조건

### 사전 등록과 가설

| # | 가설 | 반증 조건 |
|---|---|---|
| H1 | `authorized` 지점에서 DB 정지 후 재기동하면 한 번 PAID | PAID 행 0개 또는 2개, 중복 `purchase_order`, 중복 `payment_attempt` |
| H2 | capture는 money effect 1, capture id 1, 원장 1건으로 일치 | `provider_capture_id` 2개 이상, journal 0/2건, 차변≠대변 |
| H3 | location 예약 1행 CLAIMED, buyer command도 1회, 잔존 0건 | 예약 2행, 상태 불일치, 고아 RESERVED/RELEASED/EXPIRED |
| H4 | 실패는 payment, inventory recovery가 흡수, 모두 COMPLETED | NEEDS_REVIEW/PENDING 잔류, 수동 reconcile 없이는 수렴 불가 |

- H1 지점: 승인 커밋, capture 요청 in-flight, 재고 claim 완료
- H2 상세: buyer DB capture id 1개, 저널과 PSP_CLEARING DEBIT 각 1건
- H3 상세: buyer-side workflow/command도 1회 CLAIMED이고, PAID 주문에 비-CLAIMED 예약 잔존 0건

`authorized` arm은 위 H1–H4를 한 번에 반증 가능한 가장 이른 지점. `capture-before-ledger`는 H2만, `claim-before-commit`은 H3만 더 좁게 겨냥

### 방법

토폴로지:

```text
host 127.0.0.1
  paypal_stub.py                   성공 전용 PayPal, capture 요청 hold, 호출 계수
  atlas-application (JDK 25)       buyer/order/payment/ledger + order-side workflow
  atlas-inventory-location         location 예약 CLAIMED 효과
docker
  order-postgres                   buyer-side DB (정지 대상, atlas_order)
  location-postgres                location 예약·재고 (atlas_inventory)
  mailpit                          가입 메일 인증
```

- 구매자 1명 / 판매자 1명 / SKU 1개 / location 1개 / 수량 1, 가격 10,000 KRW
- PayPal 스텁은 create/get/authorize/capture만 구현하고, capture는 authorization id당 하나를 반환
  - `GET order`는 authorize 전 `APPROVED`, 뒤 `COMPLETED`
  - 구매자 승인 UI 모사 0건(승인 완료로 간주)
- 앱은 원격 재고 예약 모드(`atlas.order-inventory-reservation.enabled=true`)로 기동
  - checkout → location RESERVED 생성
  - 결제 return → `reconcileCheckoutAuthorization`, 이어 `claimBeforeCapture`(location CLAIMED), `reconcileCheckout(...:capture)`
- 장애는 `docker compose stop -t 2 order-postgres` 후 `start`, JVM은 미종료
- 따라서 in-memory owner lock과 Hikari pool은 유지되고, 애플리케이션 경계(provider 호출 vs DB commit)만 관찰
- PayPal connect/read는 production 기본값 2s/10s이고 claim lease는 ADR-0120의 41s. payment recovery poll은 0.5s, lease 10s, inventory recovery lease 8s로 arm 시간을 제한
- `authorized` arm은 스텁이 capture 요청을 붙잡은 동안 buyer DB를 멈추고, 그 다음 capture 응답을 해제. DB가 죽은 상태에서 provider capture가 성공하고, buyer DB는 그 결과를 기록하지 못하는 window을 생성
- `capture-before-ledger`와 `claim-before-commit`은 buyer DB에만 5초 `pg_sleep` trigger를 설치해 이미 존재하는 transaction window을 확장. 장애 자체는 container stop이며 trigger는 응용 코드 불변
- 호스트 전체 measure lock을 compose/JVM 기동 전에 잡고 teardown 뒤 해제. arm 시작, 끝의 load1과 다른 labelled stack 유무를 기록

## 정지 지점과 각 지점이 증명하는 것

| point | 정지 직전 관찰 | 증명하는 것 | 이 arm이 증명하지 않는 것 |
|---|---|---|---|
| `authorized` | authorization 커밋, capture 요청 stub hold, 재고 claim 완료 | authorization, claim 생존, capture 재시도 1 money effect, 원장 1건 | capture 자체의 timeout/응답 유실 |
| `capture-before-ledger` | `CAPTURED` 커밋, 정산 insert 열림, claim/command CLAIMED | capture 뒤 원장 적용 전 DB 정지에서 원장 exactly-once | provider 응답 유실, 원장 write 이후 crash |
| `claim-before-commit` | location DB CLAIMED, buyer commit 전, payment AUTHORIZED | 원격 claim과 buyer-side 기록의 split에서 예약 재사용, 고아 방지 | 반대 split(location DB 유실), capture 이후 claim 실패 |

## 불변식과 정확한 SQL

값은 복구 수렴 뒤 독취. `run.sh`는 서버가 만든 UUID/문자열을 literal로 치환

| id | 불변식 | 기대 |
|---|---|---|
| O1 | checkout PAID 1회, buyer의 PAID checkout 1회 | `1 / 1` |
| O2 | 판매자 주문 1건, PAID 1건, distinct order 1 | `1 / 1 / 1` |
| O3 | attempt 1, CAPTURED 1, capture id 1, live claim 0 | `1 / 1 / 1 / 1 / 0` |
| O4 | capture journal 1건 | `1` |
| O5 | PSP_CLEARING DEBIT 1건 | `1` |
| O6 | 그 금액 = checkout total | `total_won` |
| O7 | 분개 균형 | `>=2 entries / debit=total / credit=total` |
| O8 | journal → 유일 attempt 지정 | `1` |
| O9 | workflow 1건 CLAIMED | `1 / 1` |
| O10 | command 1건 CLAIMED, remote reservation id 1개 | `1 / 1 / 1 / 1` |
| O11 | checkout에 workflow 1건 | `1` |
| O12 | workflow event log의 마지막이 CLAIMED, CLAIMED event 1건 | `RESERVATION_CLAIMED / 1` |
| O13 | payment recovery job 완료 | `>=1 job / 0 unfinished` |
| L1 | location 예약 1행 CLAIMED, distinct id 1 | `1 / 1 / 0 / 1` |
| L2 | buyer-side remote id와 location 행 일치 | `1` |
| L3 | 예약 item 1행, 수량 1 | `1 / 1` |
| L4 | 재고 보존, claimed 1 | `5 / 4 / 0 / 1 / t` |
| L5 | PAID 주문에 비-CLAIMED 예약 0 | `0` |
| S1 | provider money effect 1개, capture/authorization id 일치 | `1 distinct / equality` |
| S2 | capture HTTP 시도 계수 기록(중복 호출 허용) | `>=1` |
| A1 | 공개 checkout 응답 PAID/CAPTURED/child PAID | `PAID / CAPTURED / PAID` |

```sql
-- O1
SELECT
  (SELECT count(*) FROM buyer_checkout WHERE checkout_id = :checkout_id AND state = 'PAID') || '|' ||
  (SELECT count(*) FROM buyer_checkout WHERE buyer_ref = :buyer_ref AND state = 'PAID');
-- O2
SELECT count(*) || '|' || count(*) FILTER (WHERE state = 'PAID') || '|' ||
       count(DISTINCT order_id)
FROM purchase_order WHERE checkout_id = :checkout_id;
-- O3
SELECT count(*) || '|' || count(*) FILTER (WHERE state = 'CAPTURED') || '|' ||
       count(DISTINCT provider_capture_id) || '|' ||
       count(*) FILTER (WHERE provider_capture_id IS NOT NULL) || '|' ||
       count(*) FILTER (WHERE provider_call_claim_token IS NOT NULL)
FROM payment_attempt WHERE checkout_id = :checkout_id;
-- O4
SELECT count(*) FROM settlement_journal
WHERE checkout_id = :checkout_id AND source_refund_id IS NULL AND source_order_id IS NULL;
-- O5
SELECT count(*) FROM settlement_entry e JOIN settlement_journal j USING (journal_id)
WHERE j.checkout_id = :checkout_id AND e.account_code = 'PSP_CLEARING' AND e.entry_side = 'DEBIT';
-- O6
SELECT e.amount_won FROM settlement_entry e JOIN settlement_journal j USING (journal_id)
WHERE j.checkout_id = :checkout_id AND e.account_code = 'PSP_CLEARING' AND e.entry_side = 'DEBIT';
-- O7
SELECT count(*) || '|' ||
       COALESCE(sum(e.amount_won) FILTER (WHERE e.entry_side = 'DEBIT'), 0) || '|' ||
       COALESCE(sum(e.amount_won) FILTER (WHERE e.entry_side = 'CREDIT'), 0)
FROM settlement_entry e JOIN settlement_journal j USING (journal_id)
WHERE j.checkout_id = :checkout_id;
-- O8
SELECT count(*) FROM settlement_journal j
JOIN payment_attempt p ON p.attempt_id = j.source_attempt_id
WHERE p.checkout_id = :checkout_id;
-- O9
SELECT count(*) || '|' || count(*) FILTER (WHERE workflow_state = 'CLAIMED')
FROM order_inventory_reservation_workflow WHERE order_id = :order_id;
-- O10
SELECT count(*) || '|' || count(*) FILTER (WHERE command_state = 'CLAIMED') || '|' ||
       count(*) FILTER (WHERE remote_reservation_id IS NOT NULL) || '|' ||
       count(DISTINCT remote_reservation_id)
FROM order_inventory_location_command WHERE workflow_id = :workflow_id;
-- O11
SELECT count(*) FROM order_inventory_reservation_workflow w
JOIN purchase_order o ON o.order_id = w.order_id
WHERE o.checkout_id = :checkout_id;
-- O12
SELECT
  (SELECT event_type FROM order_inventory_event WHERE workflow_id = :workflow_id
   ORDER BY event_seq DESC LIMIT 1) || '|' ||
  (SELECT count(*) FROM order_inventory_event
   WHERE workflow_id = :workflow_id AND event_type = 'RESERVATION_CLAIMED');
-- O13
SELECT count(*) || '|' || count(*) FILTER (WHERE status <> 'COMPLETED')
FROM payment_recovery_job WHERE payment_attempt_id = :attempt_id;
-- L1 (location DB)
SELECT count(*) || '|' || count(*) FILTER (WHERE status = 'CLAIMED') || '|' ||
       count(*) FILTER (WHERE status <> 'CLAIMED') || '|' ||
       count(DISTINCT reservation_id)
FROM inventory_reservation WHERE order_id = :order_id;
-- L2
SELECT count(*) FROM inventory_reservation
WHERE reservation_id = :reservation_id AND order_id = :order_id AND status = 'CLAIMED';
-- L3
SELECT count(*) || '|' || COALESCE(sum(quantity), 0)
FROM inventory_reservation_item WHERE reservation_id = :reservation_id;
-- L4
SELECT initial_capacity || '|' || available_quantity || '|' || reserved_quantity || '|' ||
       claimed_quantity || '|' ||
       CASE WHEN initial_capacity = available_quantity + reserved_quantity + claimed_quantity
            THEN 't' ELSE 'f' END
FROM inventory_location_stock
WHERE fulfillment_location_id = :location_id AND seller_id = :seller_id AND sku_id = :sku_id;
-- L5
SELECT count(*) FROM inventory_reservation
WHERE order_id = :order_id AND status IN ('RESERVED', 'EXPIRED', 'RELEASED', 'CANCELLED');
```

S1은 `GET /_control/state`의 `distinct_capture_ids`와 `payment_attempt.provider_capture_id`, `authorization_id`를 비교하고, S2는 `capture_http_calls`를 기록. A1은 구매자 토큰으로 `GET /api/checkouts/{id}`를 독취하며, SQL은 `harness.py`가 실행해 `result.json`에 같은 문자열을 기록

## 결과

- 실행: `load-tests/payment-failover/run.sh authorized` 1회, run id `pf-222651-56778`, JDK 25.0.5.1
- prebuilt jar: `atlas-application.jar` sha256 `357e61e6…`, `atlas-inventory-location.jar` sha256 `391120aa…`
- 브랜치 기준 커밋 `bb2f5233`, jar 빌드 시점 트리는 별도 확인 0건, hash만 기록
- measure lock: arm 시작 전 `held by payfail until 22:30:08`, load1 `4.88 5.45 5.94`; teardown 뒤 load1 `6.46 5.73 6.00`. 다른 labelled stack 0건
- 정지 전 fence:
  - `payment_attempt=CAPTURE_PENDING`, `provider_authorization_id=AUTH-…`, `provider_capture_id` 0건
  - claim token 존재, `settlement_journal=0`
  - command `CLAIMED`, location `CLAIMED`, checkout `PAYMENT_PENDING`
  - capture 요청은 스텁에 hold된 상태
- 복구: 자동 recovery 도달, `recovery_seconds=39.95`, `recovery_mode=automatic`
- 수동 `POST /reconcile` 호출 0건
- 전체 arm wall time 약 63초(스택 기동, 정리 포함)
- 결과: 21/21 PASS, 실패 0

| id | 기대 | 관측 | 판정 |
|---|---|---|---|
| O1 checkout PAID / buyer PAID checkout | `1\|1` | `1\|1` | ✓ |
| O2 주문 / PAID / distinct order | `1\|1\|1` | `1\|1\|1` | ✓ |
| O3 attempt / CAPTURED / capture id / 보유 / live claim | `1\|1\|1\|1\|0` | `1\|1\|1\|1\|0` | ✓ |
| O4 capture journal | `1` | `1` | ✓ |
| O5 PSP_CLEARING DEBIT | `1` | `1` | ✓ |
| O6 capture 금액 = total | `10000` | `10000` | ✓ |
| O7 분개 균형(entries/debit/credit) | `>=2\|10000\|10000` | `2\|10000\|10000` | ✓ |
| O8 journal → 유일 attempt | `1` | `1` | ✓ |
| O9 workflow / CLAIMED | `1\|1` | `1\|1` | ✓ |
| O10 command / CLAIMED / remote id / distinct remote id | `1\|1\|1\|1` | `1\|1\|1\|1` | ✓ |
| O11 checkout의 workflow | `1` | `1` | ✓ |
| O12 마지막 event / CLAIMED event 수 | `RESERVATION_CLAIMED\|1` | `RESERVATION_CLAIMED\|1` | ✓ |
| O13 recovery job / 잔여 | `>=1\|0` | `1\|0` | ✓ |
| L1 location 예약 / CLAIMED / 비-CLAIMED / distinct id | `1\|1\|0\|1` | `1\|1\|0\|1` | ✓ |
| L2 buyer remote id와 location 행 일치 | `1` | `1` | ✓ |
| L3 예약 item / 수량 | `1\|1` | `1\|1` | ✓ |
| L4 stock(initial/available/reserved/claimed/conserved) | `5\|4\|0\|1\|t` | `5\|4\|0\|1\|t` | ✓ |
| L5 고아 예약 | `0` | `0` | ✓ |
| S1 provider money effect / id 일치 | `1\|match\|match` | `1\|match\|match` | ✓ |
| S2 capture HTTP 호출 계수 | `>=1` | `2` | ✓ (중복 호출 2, money effect 1) |
| A1 공개 checkout 응답 | `PAID\|CAPTURED\|PAID` | `PAID\|CAPTURED\|PAID` | ✓ |

S2의 `2`는 capture HTTP 호출이 두 번 발생했고 두 호출이 같은 capture id를 받았다는 뜻. O3의 `count(DISTINCT provider_capture_id)=1`과 함께 ADR-0120이 말한 “호출 중복은 가능하지만 금전 효과는 하나”를 이 arm에서 관측. 호출 수 1의 불변식 주장 0건

## 판단

**`authorized` arm에서 정지 후 복구가 주문 PAID 1회, capture 원장 1건, 예약 CLAIMED 1행으로 일치(H1–H4 반증 실패)**

- 자동 복구 39.95초, 실패 0건

- `capture-before-ledger`와 `claim-before-commit`은 설계상 제외 → 해당 지점의 원장, 예약 split은 이 결과로 주장 0건
  - 두 arm은 서로 다른 불변식(O4–O8, O9–O10)을 겨냥
  - 공유 measure lock에서 arm마다 최대 5분이 더 필요해 이번 12분 상한 안에 미포함. 실행 0건 결과를 통과로 미사용

### 실행 중 수정한 하네스 결함

최종 측정 전에 하네스 자체 결함 세 건을 실행 로그로 확인해 수정. 이는 응용 결함이 아니며 최종 실행 결과에는 미포함

1. 승인 URL이 `?token=`을 포함하지 않아 하네스가 PayPal order id 파싱에 실패해, 스텁 승인 링크를 `?token=<order_id>`로 수정
2. PayPal 클라이언트가 create-order 본문을 chunked transfer로 보내 스텁이 금액을 `0.00`으로 독취, 스텁이 chunked body를 읽도록 수정
3. 불변식 SQL이 여러 값을 `||`로 한 컬럼에 합쳤는데 하네스가 컬럼을 나눠 읽어 `ledger_balanced`, `recovery_jobs_settled`, `stock_conserved`에서 `int()` 파싱이 실패. `split('|')`로 수정, L4는 boolean text를 `t/f`로 고정

위 결함들은 최종 실행 전에 수정됐고, 최종 실행은 21/21 PASS

## 근거 보강

- **주장/결정**: `authorized` 지점에서 buyer DB 정지 후 재기동 시 주문 PAID 1회, capture 원장 1건, 예약 CLAIMED 1행 수렴(21/21 PASS, 실패 0건, 자동 복구 39.95초)
- **측정 환경/표본**: 호스트 JVM 1대(JDK 25), docker `order-postgres` / `location-postgres` / Mailpit, 성공 전용 PayPal 스텁, 구매자 1 / 판매자 1 / SKU 1 / 수량 1 / 10,000 KRW, `docker compose stop -t 2` 후 start, arm 1회 / wall 약 63초, measure lock과 load1 4.88~6.46 기록
- **가정**: 스텁은 즉시 완전 응답이라 capture 응답 유실 / timeout / decline 부재, container stop은 connection refused로 replica failover 아님, 앱 미종료로 in-memory lock / Hikari 유지; claim lease 41초, recovery poll 0.5초 / lease 10초/8초
- **공식/재계산**: 복구 39.95초 < claim lease 41초, capture HTTP 2회 ÷ money effect 1회 = 2:1(중복 호출 / 단일 금전 효과), 원장 DEBIT 10,000 = capture total 10,000, entries 2(차변 / 대변 균형); 요청 1건으로 RPS 산정 대상 제외
- **신뢰도/한계**: measured(arm 1회, 단언 21개), `capture-before-ledger` / `claim-before-commit` 설계상 제외(12분 상한), 네트워크 분할 / replica failover / JVM kill / 다중 인스턴스 claim 경합 / 부하 미시험
- **연결**: 장애 실험 프로필 [capacity-claim-register](../02-decisions/capacity-claim-register.md), 외부 static stability / failover 기준 [external-capacity-review](../02-decisions/external-capacity-review.md); ## 한계

- **네트워크 분할, 패킷 손실**: container stop은 connection refused
  - half-open TCP, iptables DROP, DNS 실패는 범위 밖
  - Toxiproxy(`EV_PROFILES=fault`)가 별도 도구
- **provider timeout, 응답 유실**: 스텁은 즉시 완전한 응답 제공. capture 응답 유실, claim 만료 뒤 늦은 응답, 422/decline은 범위 밖
- **실제 replica failover**: streaming replica / 동기 정족수 / promotion / WAL replay는 미시험. `stop -t 2`는 fast shutdown이며, 필요하면 다음 start가 WAL 재생 가능하지만 이는 failover와 무관
- **JVM kill/pause**: 앱 프로세스는 미종료. `load-tests/fault-injection`의 `app-kill`/`app-pause`가 별도 arm
- **다중 인스턴스 claim 경합**: ADR-0120/EXP-129의 주제. 이 arm은 앱 1대, 요청 1건
- **location service/DB 장애**: location은 arm 동안 생존. capture 이후 claim이 PENDING으로 남는 경로는 이 실험 미생성
- **부하, Hikari 고갈**: 요청 1건

## 재현

```bash
# JDK 25와 두 bootJar가 필요하다. Gradle은 run.sh가 실행하지 않는다.
load-tests/payment-failover/run.sh authorized
```

- measure lock: `.omp/scripts/measure-lock.sh acquire <tag> 15` → arm, 이어 `release`
- 결과는 run.sh가 출력하는 임시 디렉터리의 `result.json` / `meta.txt` / `app.log` / `location.log` / `paypal-stub.log`에 존재. 저장소에는 집계 표만 기록
- `authorized` arm의 reproduction은 `run.sh authorized` 한 줄. `capture-before-ledger`와 `claim-before-commit`은 같은 스크립트의 인자로 실행
