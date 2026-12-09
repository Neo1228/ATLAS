# EXP-179: 환불 금액 정합성 PostgreSQL 증명

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `closed-loop`, VU `8/32/64 connections`, S/P `P1/S1`

- 상태: 측정 완료, 단일 호스트 PostgreSQL 18.6 컨테이너, host load 교락
- 날짜: 2026-12-09
- 관련: [#1219](https://github.com/Neo1228/ATLAS/issues/1219), [ADR-0162](../02-decisions/adr/ADR-0162-refund-cap-db-guard.md), [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md), [ADR-0133](../02-decisions/adr/ADR-0133-refund-and-provider-adjustment-shared-lock.md), [EXP-042](EXP-042-db-concurrency-guard-audit.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | P1/S1 |
| rate | closed-loop(pgbench, 연결당 직렬 재시도 없음) |
| VU/thread | 8, 32, 64 connections |
| duration | 표 칸 10s x 3 반복 x 전략 7 x 연결 3, 대표 칸 전략별 30s |
| dataset | PostgreSQL 1대; 라운드마다 새 capture 1건(10,007원, 751센트) |
| 공식 | 초과 라운드 = 환불 합 > capture 인 라운드 / 전체 라운드 |
| 판정 | 초과 라운드 0, 그다음 p95 |
| 한계 | host load1 10.5–30.9, 칸별 n=3, 앱 없는 SQL 수준 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- 환불, 반품, 정산 경로에서 PostgreSQL 통합 시험으로 증명되지 않은 금액 위험이 있는가
- 있다면 가장 좁은 계층에서 고칠 수 있는가
- capture 상한을 지키는 잠금 방식(row lock, advisory lock, 조건부 UPDATE, serializable 재시도, DB 트리거) 중 무엇이 경쟁에서 어떻게 움직이는가
- 앱 잠금이 빠진 경로를 DB가 마지막으로 막을 가치가 있는가

## 위험별 판정

기존 증명(EXP-042 전액 환불 4개, ADR-0030 순차 분할 환불, ADR-0133 공유 잠금, 같은 key 재시도 2개, 반품 요청 2개)을 먼저 확인하고, 증명되지 않은 조합만 새로 시험했다.

| # | 위험 | 시험 | 결과 |
|---|---|---|---|
| H1 | 서로 다른 key 부분 환불 64개가 capture 원화·센트 초과 | `RefundCapConcurrencyIntegrationTest` | 성립 안 함. 63/64개 수락, 합 9,891원, 센트 합 capture 이내 |
| H2 | 쿠폰 안분 반올림으로 환불 합과 줄 합계 불일치 | `OrderItemTest` 934,440개 조합 완전 탐색, 32 스레드 단위 환불 | 성립 안 함. 합 = 줄 합계, 잔차 0 |
| H3 | 환불과 반품 요청의 같은 수량 선점 | 반품 요청 32 스레드, 검수 5 스레드 동시 | 성립 안 함. 5개만 수락, 27개 CONFLICT, 환불 합 = 줄 합계, 재고 복원 20 |
| H4 | 분쟁 보류 중 판매자 전액 환불 후 구매자 승소 이중 차감 | `ProviderOriginatedMoneyEventIntegrationTest` | 성립 안 함. 분쟁 CLOSED, 분개 1건 |
| H5 | 원장 append, 환불 예약, 지급 요청, 잔액 마감 경쟁 | `SettlementConcurrentLedgerInvariantIntegrationTest` 64 스레드 | 성립 안 함. 교착·직렬화 실패 0, 마감+꼬리 = 항목 합, 원장 점검 0 |
| H6 | 환불 FX 센트 환산 | 같은 클래스 + 주문 수준 시험 | **결함 발견**: 큰 항목을 먼저 환불하면 누적 반올림이 마지막 센트를 선점해 남은 7원이 환불 불가 |
| H7 | 앱 잠금이 빠진 경로의 capture 초과 | 잠금 제거 변이 시험, V40 트리거 | 변이에서 38,445원 수락(capture 10,007원). 트리거는 23000으로 거절 |

### H6 결함

- 조건: 환율 1332.4원/USD, capture 10,007원 = 751센트
- 재현(수정 전): 10,000원 환불이 누적 반올림 751센트를 모두 가져가고 남은 7원 환불은 `Refund amount is below the PayPal minimum`으로 거절
- 주문 수준 재현: 10,000원 항목과 7원 항목 주문에서 7원 항목 환불이 거절(`Refund exceeds the remaining PayPal capture amount`)
- 수정: 원화 전액에 닿지 않는 환불의 누적 목표를 `capture 센트 - 1`로 제한, 마지막 센트는 원화 전액 환불만 수령
- 수정 후: 10,000원 환불 750센트, 이어 7원 환불 1센트, 합 751센트. 남은 3원만 먼저 환불하면 0센트라 거절(최소 환불 센트 규칙 유지)
- 기존 `PaymentLifecycleIntegrationTest` 25개, `ConcurrentRefundGuardTest` 2개 통과(1,000원 x 10회 750 아닌 751 계약 유지)

### 변이로 확인한 시험의 민감도

- 환불 예약의 `payment_attempt` 행 잠금과 advisory lock 제거: 64 스레드에서 수락 원화 합 38,445원(capture 10,007원)
- 같은 변이에 V40 트리거 존재: 수락 합 9,950원 이내, 나머지는 `payment_refund_exceeds_capture`
- 환불마다 따로 반올림하는 변이: 누적 반올림 기대 센트와 달라져 시험 실패

## 잠금 방식 비교

- 조건: `postgres:18.6`, 4 CPU, 메모리 4g, `shared_buffers=1GB`, pgbench 18.6(PostgreSQL 컨테이너 안)
- 질의: 라운드마다 새 capture 하나에 연결 N개가 연결당 20건씩 환불 시도(금액 50–1,500원, 상한 10,007원). 환불 합 읽기 후 상한 안이면 INSERT
- 전략 7개: 잠금 없음, `FOR UPDATE`, advisory lock, 카운터 행 조건부 UPDATE, SERIALIZABLE 재시도(최대 100회), V40 트리거만, row lock + advisory + 트리거
- 순서: 반복마다 전략 순서 무작위(seed 20261209), 칸 사이 2초 간격
- `measure-lock.sh` 보유 구간 실행. 첫 실행은 길이 초과로 중단, 칸 길이를 줄인 두 번째 실행의 값을 표에 기재

### 칸별 결과(칸당 10초, 3회 반복)

| 동시 연결 | 전략 | 상한 초과 라운드 | 최대 초과(원) | tx/s 중앙(최소–최대) | p95 ms 중앙 | 거절/재시도 |
|---:|---|---:|---:|---:|---:|---:|
| 8 | 잠금 미사용 | 101/101 | 7,487 | 1,388 (770–3,297) | 18.0 | 0/0 |
| 8 | row lock(FOR UPDATE) | 0/46 | 0 | 365 (120–695) | 73.0 | 0/0 |
| 8 | advisory lock | 0/42 | 0 | 506 (194–574) | 58.5 | 0/0 |
| 8 | 조건부 UPDATE(카운터 행) | 0/78 | 0 | 1,669 (209–1,731) | 20.2 | 0/0 |
| 8 | SERIALIZABLE 재시도 | 0/76 | 0 | 1,148 (145–1,723) | 28.1 | 0/1,320 |
| 8 | 지연 제약 트리거만 | 0/67 | 0 | 787 (368–1,358) | 28.1 | 583/0 |
| 8 | row lock + advisory + 트리거 | 0/47 | 0 | 353 (206–481) | 67.9 | 5/0 |
| 32 | 잠금 미사용 | 56/56 | 25,923 | 2,036 (1,738–2,966) | 44.7 | 0/0 |
| 32 | row lock(FOR UPDATE) | 0/22 | 0 | 404 (202–1,024) | 198.6 | 0/0 |
| 32 | advisory lock | 0/38 | 0 | 794 (133–2,117) | 126.9 | 0/0 |
| 32 | 조건부 UPDATE(카운터 행) | 0/71 | 0 | 3,340 (662–4,718) | 40.7 | 0/0 |
| 32 | SERIALIZABLE 재시도 | 0/34 | 0 | 1,000 (272–1,905) | 140.5 | 0/1,575 |
| 32 | 지연 제약 트리거만 | 0/47 | 0 | 526 (168–3,946) | 37.4 | 1,683/0 |
| 32 | row lock + advisory + 트리거 | 0/27 | 0 | 473 (225–1,617) | 189.9 | 19/0 |
| 64 | 잠금 미사용 | 23/23 | 49,939 | 831 (542–3,289) | 165.5 | 0/0 |
| 64 | row lock(FOR UPDATE) | 0/11 | 0 | 555 (295–595) | 304.0 | 0/0 |
| 64 | advisory lock | 0/17 | 0 | 567 (250–1,611) | 485.3 | 0/0 |
| 64 | 조건부 UPDATE(카운터 행) | 0/26 | 0 | 833 (301–3,675) | 303.5 | 0/0 |
| 64 | SERIALIZABLE 재시도 | 0/19 | 0 | 501 (261–2,533) | 633.9 | 0/1,537 |
| 64 | 지연 제약 트리거만 | 0/14 | 0 | 330 (245–1,366) | 23.7 | 935/0 |
| 64 | row lock + advisory + 트리거 | 0/8 | 0 | 207 (136–498) | 974.5 | 1/0 |

### 연결 64개 대표 칸(30초)

| 전략 | 라운드 | 초과 라운드 | tx/s | p50 ms | p95 ms | p99 ms | 거절/재시도 | lock 대기 세션 최대/평균 | host load1 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 잠금 미사용 | 16 | 16 | 951 | 10.5 | 234.1 | 718.7 | 0/0 | 0/0 | 13.5 |
| row lock(FOR UPDATE) | 5 | 0 | 226 | 96.8 | 1591.9 | 2119.7 | 0/0 | 63/56.2 | 13.0 |
| advisory lock | 13 | 0 | 634 | 59.9 | 298.8 | 532.8 | 0/0 | 64/45.8 | 11.2 |
| 조건부 UPDATE(카운터 행) | 36 | 0 | 2,358 | 2.6 | 102.9 | 417.3 | 0/0 | 63/23.3 | 11.2 |
| SERIALIZABLE 재시도 | 20 | 0 | 1,074 | 11.8 | 258.8 | 730.7 | 0/1,571 | 0/0 | 11.3 |
| 지연 제약 트리거만 | 41 | 0 | 2,402 | 0.5 | 6.1 | 67.8 | 2,736/0 | 63/13.4 | 11.0 |
| row lock + advisory + 트리거 | 18 | 0 | 889 | 46.1 | 190.4 | 387.3 | 11/0 | 63/56.7 | 10.5 |

- host load1: 대표 칸 10.5–13.5, 표 칸 11.0–30.9, 칸 간 tx/s 편차 최대 10배. 절대 처리량은 비교 근거 제외, 결론은 상한 초과 여부와 방향만 사용
- 거절 열: 트리거 전략의 거절은 벤치 SQL의 단순 상한이 원화만 검사해 트리거가 센트 초과를 거절한 건수(재확인: 단일 라운드의 `refunded_minor=753 capture_minor=751` 거절). 실제 앱은 원화와 센트를 모두 검사
- pgbench 18은 SQLSTATE 23000 건너뛰기 불가, 벤치에서만 같은 함수의 SQLSTATE를 40001로 교체(운영 함수는 23000)

### 트리거 추가 비용(row lock + advisory 기준)

- 방법: 연결 8개, 12초, 6쌍 교대 실행(순서 반복마다 뒤집음)
- 트리거 없음 중앙 **1,597 결정/s**, p95 12.9ms, p99 26.7ms
- 트리거 있음 중앙 **1,446 결정/s**(-9.4%), p95 18.6ms, p99 36.0ms
- host load1 4.4–6.6, 6쌍 중 5쌍에서 트리거 있음이 낮음, 마지막 쌍(load 6.5)은 둘 다 저하

### 해석

- 잠금 미사용: 모든 칸에서 초과(연결 8개 101/101, 32개 56/56, 64개 23/23), 최대 초과 49,939원
- row lock, advisory lock, 조건부 UPDATE, SERIALIZABLE 재시도, 트리거: 모든 칸에서 초과 0건
- 조건부 UPDATE: 상한 판정과 환불 행 삽입이 한 문장, 대기 짧음, 처리량 최상위권. 단점은 별도 카운터 행(`payment_refund_operation` 합과 카운터의 불일치 가능, 정의 2개 유지 비용)
- SERIALIZABLE: 재시도 1,571회(대표 칸), 연결 64개 p95 최대 증가
- 트리거만 사용: 처리량 높음, 앱은 거절 대신 커밋 실패 수신(다수 거절). 앱 잠금의 대체가 아니라 마지막 방어선
- 선택: 앱은 기존 row lock + advisory lock 유지(ADR-0133), DB는 V40 트리거 추가. 조건부 UPDATE 교체 보류(정합성 정의가 2개로 분리되는 비용이 처리량 우위보다 큼)

## 합계 정합성 점검 dry-run

- 점검 파일 `ledger-audit.sql`에 환불 상한, 항목 수량 상한, 반올림 잔차, 주문-결제 금액, capture 분개 금액 5개를 추가(전체 18개)
- 시드: capture 1,000건(37건 의도적으로 1원 초과 환불), 주문 500건(10건 안분 잔차 1원, 10건 수량 초과)
- 실행: 마이그레이션 전체를 적용한 새 DB에 시드 후 `psql -f ledger-audit.sql`
- 결과: `PAYMENT_REFUND_EXCEEDS_CAPTURE = 37`, `ORDER_ITEM_REFUND_QUANTITY_EXCEEDS = 10`, `ORDER_REFUND_AMOUNT_RESIDUE = 20`(안분 잔차 10건 + 수량 초과 10건), 나머지 15개 점검 0
- `SettlementLedgerAuditIntegrationTest`: 정상 흐름에서 18개 모두 0, 점검마다 위반을 주입해 해당 점검이 잡는지 확인(새 5개 포함)

### 시드 SQL(재현용)

```sql
-- 합계 불변식 dry-run 시드(재현용). 결정적 시드이고, 의도적으로 심은 위반 개수를 기대값으로 쓴다.
BEGIN;
SET LOCAL session_replication_role = replica;  -- V39 트리거를 우회해 위반 행을 심는다(운영에서는 하지 않는다).

-- A. capture 1,000건(10,007원 / 751센트). 963건은 환불 합이 상한 안이고 37건은 초과.
INSERT INTO payment_attempt (order_id, attempt_id, state, payment_phase, authorization_active, total_won,
    provider_capture_id, provider_amount_minor, provider_currency, fx_rate_won_per_usd, fx_rate_source, fx_rate_as_of)
SELECT gen_random_uuid(), ('00000000-0000-7000-8000-' || lpad(n::text, 12, '0'))::uuid, 'CAPTURED', 'CAPTURE', false,
       10007, 'cap-' || n, 751, 'USD', 1332.4, 'seed', date '2026-12-09'
FROM generate_series(1, 1000) n;

INSERT INTO payment_refund_operation (refund_operation_id, attempt_id, capture_id, idempotency_key, amount_won, currency,
    provider_request_id, refund_state, created_at, updated_at, provider_amount_minor, provider_currency)
SELECT gen_random_uuid(), ('00000000-0000-7000-8000-' || lpad(n::text, 12, '0'))::uuid, 'cap-' || n, 'k' || n || '-' || part,
       CASE WHEN n <= 963 THEN CASE part WHEN 1 THEN 4000 ELSE 6007 END       -- 합 10,007 = 상한과 같다(정상)
            ELSE CASE part WHEN 1 THEN 4000 ELSE 6008 END END,                  -- 합 10,008 = 1원 초과(위반)
       'KRW', gen_random_uuid(), 'COMPLETED', now(), now(),
       CASE WHEN n <= 963 THEN CASE part WHEN 1 THEN 300 ELSE 451 END ELSE CASE part WHEN 1 THEN 300 ELSE 452 END END, 'USD'
FROM generate_series(1, 1000) n, generate_series(1, 2) part;

-- B. 주문 500건(333원 x 3개, 쿠폰 100원: 줄 합계 899원). 단위 환불은 299, 300, 300원.
CREATE TEMP TABLE seed_order AS
SELECT n, gen_random_uuid() AS order_id, gen_random_uuid() AS item_id, gen_random_uuid() AS seller_id FROM generate_series(1, 500) n;
INSERT INTO order_item (order_item_id, order_id, product_id, seller_id, sku_id, product_name, quantity, unit_price_won, coupon_discount_won)
SELECT item_id, order_id, gen_random_uuid(), seller_id, 'seed-sku', 'seed', 3, 333, 100 FROM seed_order;

CREATE TEMP TABLE seed_refund AS
SELECT o.n, o.order_id, o.item_id, o.seller_id, u AS unit, gen_random_uuid() AS refund_id,
       CASE WHEN o.n <= 480 THEN (ARRAY[299, 300, 300])[u]            -- 정상: 합 899
            WHEN o.n <= 490 THEN (ARRAY[299, 300, 301])[u]            -- 안분 잔차: 합 900(1원 초과)
            ELSE (ARRAY[299, 300, 300, 300])[u] END AS amount_won     -- 수량 초과: 4개 단위
FROM seed_order o
JOIN LATERAL generate_series(1, CASE WHEN o.n > 490 THEN 4 ELSE 3 END) u ON true;
INSERT INTO order_refund_request (refund_id, order_id, seller_id, idempotency_key, amount_won, refund_status, created_at,
    payment_refund_status)
SELECT refund_id, order_id, seller_id, 'seed-' || refund_id, amount_won, 'PARTIALLY_RECORDED', now(), 'NOT_APPLICABLE' FROM seed_refund;
INSERT INTO order_refund_request_item (refund_id, order_item_id, quantity) SELECT refund_id, item_id, 1 FROM seed_refund;
COMMIT;
```

## GUI 증거

공식 grafana-image-renderer로 도커 Grafana 12.1.1 + Prometheus 3.5.0 + postgres-exporter(`pg_stat_activity`)에서 렌더링

- 1600x720, 대표 칸 7개 구간(2026-12-09 05:23:35~05:27:48 UTC)

- 구간 순서: 잠금 미사용, row lock, advisory lock, 조건부 UPDATE, SERIALIZABLE, 트리거만, row lock + advisory + 트리거. 칸 구간은 파란 음영 주석

![commit rate](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1222/money-commit-rate.png)

- sha256 `42a9b497d2fdf15a41895247ddf7500e2085816ecef404f2a384700a7c9ef5aa`

![lock waiters](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1222/money-lock-waiters.png)

- sha256 `968fc79338e39d6520e23b35c6d5cef735e7e2b7a5de9628183047dd40c78861`
- 구간별 lock 대기 세션 평균: row lock 56.2, advisory 45.8, 조건부 UPDATE 23.3, 트리거만 13.4, row lock + advisory + 트리거 56.7, 잠금 없음·SERIALIZABLE 0(Prometheus 질의 값)

![lock wait events](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1222/money-lock-wait-events.png)

- sha256 `4a82aee6b0bd9702a56baa50c5912472b91af2ce67597e3b06ffe7380744c343`
- row lock은 `tuple`, advisory는 `advisory`, SERIALIZABLE·트리거는 `transactionid` 대기가 지배
- 교착 계수 `pg_stat_database_deadlocks` 대표 칸 전체 0
- JFR/flamegraph: CPU 질문이 없어 N/A

## 검증

- 새 시험: `RefundCapConcurrencyIntegrationTest` 6, `ConcurrentRefundMoneyInvariantIntegrationTest` 4, `SettlementConcurrentLedgerInvariantIntegrationTest` 1, `ProviderOriginatedMoneyEventIntegrationTest` +1(12), `OrderItemTest` +1(8), `SettlementLedgerAuditIntegrationTest`(2) 모두 통과
- 수정 전 코드에서 실패 확인: `lastSubCentWonOfACaptureStaysRefundableAfterTheRestIsRefunded`(750 기대, 751 실제), `smallItemRefundedAfterTheLargeOneStillReachesTheCaptureExactly`(PaymentException)
- 회귀(수정·시험 추가 전 작업본 기준, 별도 실행): `atlas-order` 108, `atlas-payment` 100, `atlas-settlement` 108, `atlas-application` 935(skipped 2, 실패 0)
- V40 번호 변경(rebase 후 39 → 40) 뒤 최종 확인은 `최종 확인` 절
- Colima가 한 번 중단돼 첫 회귀 실행의 60개 실패 원인은 Docker 연결 오류, 재기동 후 재실행의 실패는 0개

## 최종 확인

- V40 적용·rebase(origin/main `1d3c8bc1`) 뒤 `:atlas-order:test`, `:atlas-payment:test`, `:atlas-settlement:test`, `:atlas-application:test`(`payment`, `order`, `settlement`, `schema`, `application` 하위, `ProviderOriginatedMoneyEventIntegrationTest`, `ModuleBoundaryTest`) 실행
- 결과: `atlas-order` 108, `atlas-payment` 100, `atlas-settlement` 108, `atlas-application` 912(skipped 2), 실패 0, BUILD SUCCESSFUL 10분 8초
- 전체 `./gradlew clean check`는 CI 결과 사용

## 실패 경로

- V40 트리거를 `FOR UPDATE`로 잠그면 환불 INSERT의 외래 키 `FOR KEY SHARE`와 맞물려 8개 잠금 없는 작성자 중 7개가 교착(40P01). `FOR NO KEY UPDATE`로 해결
- 트리거 거절의 앱 표면: 측정 당시 `DataIntegrityViolationException`(500), 정상 흐름은 앱 검사가 먼저 거절하므로 발동 0건, 잠금 우회 변이에서만 발동. 후속([Issue #1227](https://github.com/Neo1228/ATLAS/issues/1227))에서 409 `REFUND_EXCEEDS_CAPTURE` + ERROR 로그·counter·알림으로 변경([ADR-0162](../02-decisions/adr/ADR-0162-refund-cap-db-guard.md) 부록)
- 롤백: `scripts/db/rollback/V40__undo_payment_refund_cap_guard.sql`(트리거 3개, 함수 2개 삭제, 데이터 미변경)
- 적용 전 점검: `ledger-audit.sql`의 `PAYMENT_REFUND_EXCEEDS_CAPTURE` 0건 필요(기존 행 미검사)

## 한계

- 칸 비교는 앱 없는 SQL 수준, 앱의 provider 호출, 풀, 직렬화 미포함
- host load1 10.5–30.9, 칸별 n=3, 칸 간 편차 최대 10배, 처리량 순위는 결론 제외
- 단일 호스트, 단일 PostgreSQL 노드, 복제본·장애 전환 0건
- H1~H5는 이 시험 규모(32~64 스레드, capture 1건)에서 성립 0건, 모든 조합의 증명은 아님
- 다중 판매자 한 capture의 분쟁 환불(`MULTI_SELLER_CAPTURE`)은 운영자 검토로 분리되는 기존 동작이며 이번 범위 밖
- 환불 FX 수정은 환율 스냅샷 1332.4 한 값으로 재현. 후속([Issue #1227](https://github.com/Neo1228/ATLAS/issues/1227))에서 환율 격자 × capture 금액 × 시드 고정 분할 순열의 단위 시험으로 보강(`FxConversionServiceTest`, 반례 0건)

## 결론

- 환불 FX 마지막 센트 결함 1건을 수정(H6)
- 나머지 5개 위험은 PostgreSQL 통합 시험으로 성립하지 않음을 확인
- DB 트리거(V40)는 앱 잠금이 빠진 경로의 초과 환불(변이 38,445원)을 막고, 추가 비용은 8 연결 기준 결정 처리량 -9.4%, p95 +5.7ms
- 앱 잠금 방식은 ADR-0133 유지
