# ADR-0124: 핫 SKU admission queue 편입

- 상태: Accepted(판매자가 hot으로 표시한 SKU만; 축소 측정)
- 날짜: 2026-11-30
- 관련:
  - [#819](https://github.com/Neo1228/ATLAS/issues/819)
  - [EXP-138](../../03-experiments/EXP-138-hot-sku-admission-queue-and-waiting-ux.md)
  - [ADR-0005](ADR-0005-seller-sku-inventory-global-admission.md)
  - [ADR-0041](ADR-0041-bounded-admission-expiry-sweep.md)
  - [ADR-0066](ADR-0066-redis-admission-gate.md)
  - [ADR-0083](ADR-0083-admission-operational-values-and-lock-failure.md)
  - [ADR-0088](ADR-0088-admission-tombstone-purge-and-live-ticket-limit.md)
  - [ADR-0053](ADR-0053-shared-infra-adoption-gates.md), D-214
  - 후속: [ADR-0132](ADR-0132-admission-buyer-turn-fairness.md)

## 결정

**판매자가 hot으로 표시한 SKU만 기존 queue로 보호. 대기 ticket은 K개 상한, 위치, 재시도 계약 추가, 새 인프라 0건.**

1. **판매자 표시가 유일한 진입점.**
   - 기존 `PUT /api/sellers/{sellerId}/skus/{skuId}/admission-policy`로 K를 설정한 뒤 `PUT .../admission-policy/hot`으로 `hot_sku=true` 설정
   - 표시가 없으면 장바구니 경로는 지금과 완전히 동일. 재고 수량 자동 판정 미적용
   - 재고 조회는 경로마다 다른 캐시, 원격 값을 쓰므로 "재고 100 이하"를 게이트 조건으로 삼으면 같은 SKU가 인스턴스마다 다르게 라우팅
   - 따라서 판매자 의도를 정본으로 설정
2. **기존 queue를 Campaign 없이 재사용.** 새 표, 새 큐, Redis 미생성
   - 재사용 대상: `admission_counter` / Seller-SKU 전역 FIFO / `admission_ticket` / checkout slot / 만료 sweep / tombstone 정리
   - `admission_ticket.campaign_id`를 NULL로 허용 → Campaign 없는 ticket의 멱등 키는 `(seller_id, sku_id, idempotency_key)` unique
   - Campaign ticket의 키, TTL, FK 의미는 불변
3. **대기열 길이를 TTL로 제한.**
   - slot이 없고 `ceil((앞선 대기 + 1) / K) × TTL > TTL`이면 ticket을 만들지 않고 `429 QUEUE_FULL` + `Retry-After: TTL`을 반환
   - 즉 대기 ticket은 `K`개까지만 발급. 50,000명이 와도 50,000개 ticket과 50,000명 폴러는 0건
4. **대기 UX의 추정 노출.** ticket 응답 필드:
   - `position`(1부터), `waitingAhead`
   - `estimatedWaitSeconds = ceil(position/K) × TTL`(상한)
   - `retryAfterSeconds = clamp(ceil(estimated/4), 2, 30)`
   - `estimatedWaitSeconds`는 확정 시간이 아니라 "slot이 TTL 안에 반드시 끝난다"는 보장만 쓴 상한
   - 클라이언트는 `Retry-After`보다 자주 조회하지 않는 계약이고, 조회 `GET`은 side effect 0건
5. **장바구니 계약.**
   - hot SKU가 든 장바구니 checkout은 `X-Atlas-Queue-Ticket` 헤더 필수. 없으면 `429 QUEUE_REQUIRED`, 아직 대기 중이면 `429 QUEUE_WAITING`(위치, 재시도 힌트), slot을 쥐었으면 통과
   - 한 장바구니에 hot SKU가 둘 이상이면 ticket 하나로 SKU 특정 불가 → 400으로 거절(가장 작은 규칙 적용)
   - checkout이 실패하면 같은 트랜잭션에서 ticket 상태 변경도 롤백 → slot 미소모. 성공하면 `CHECKOUT_SUBMITTED`로 전환하고 다음 대기 ticket을 승격
6. **새 인프라, 설정 0건.**
   - 새 환경 변수/config key 미추가. K와 TTL은 기존 `atlas.admission.*` 값 사용, hot 여부는 DB의 판매자 표시
   - Redis가 필요한 규모, 효과는 ADR-0066이 이미 측정했고 이 경로는 Redis 없이 동작

## 근거

### 문제

- Campaign 경로는 Seller-SKU별 FIFO ticket과 제한된 checkout slot(K)으로 동시 진입을 차단
- 일반 상점(`ONLINE_STORE`)의 장바구니 checkout에는 같은 보호가 없는 상태
- 재고 100인 SKU에 2,000 checkout/s가 도착하면 승인 불가능한 요청도 `buyer_checkout`, `purchase_order`, `inventory_reservation` 트랜잭션을 만들고 재고 행 잠금을 기다린 뒤 409로 종료
  - ADR-0066이 같은 구조를 주문 workflow에서 측정: 거절 주문당 약 5.6~5.9 transaction
- 구매자는 실패 이유와 기다릴 위치를 모르고 즉시 재시도
- 기존 ticket 조회는 Seller-SKU 전역 `sequence`만 반환
- 대기자 50,000명이 1초마다 조회하면 조회 부하 50,000/s이고, "내 앞에 몇 명인가" 질의는 대기 수에 비례해 증가
- 위치를 알려 주더라도 이 대기열을 TTL 안에 비우지 못하면 정확한 ETA 약속 불가

### 확인한 근거와 수치

EXP-138의 표가 정본. 요약(구매자 200명 / 재고 100 / K=10 / 4회, 단일 호스트):

| 항목 | gate 미적용 | hot queue | 판정 |
|---|---:|---:|---|
| 성공 checkout | 100/100/100 | 17/19/16 | 재고 100에서 초과 판매 0 |
| 재고 거절 | 100/100/100 | 0/0/0 | gate가 재고 경합 전에 거절 |
| `QUEUE_FULL`(join) | 0 | 180 (분해 회차) | 대기 ticket을 만들지 않고 shed |
| `QUEUE_REQUIRED`/`QUEUE_WAITING`(checkout) | 0 | 180 / 2 (분해 회차) | ticket 없는 재시도와 미승격 대기 |
| 시도당 order DB transaction | 1.92~2.90 | 0.645~2.17 | 감소 미확정(회차 변동, 주장하지 않음) |
| 대기자가 만든 주문, 예약 행 | — | 0 | 확인 |
| 동시 slot 최대 | — | 10/10/10 | K 이하 |

- 남은 재고 81~84개는 팔리지 않은 수요가 아니라 실행 window 안에 승격되지 않은 대기 ticket의 몫. window 이후 구매 완료는 `설계상 제외`, EXP-138 4회 window 안 성공 checkout만 집계
- 50,000 대기 ticket에서 위치 질의는 `Index Only Scan`으로 shared buffer 810, 중앙값 7.28ms(앞선 대기 49,999)
- 50,000명이 1초마다 폴링하면 초당 약 4천만 buffer 필요 → 대기 ticket 수를 K로 묶고 `Retry-After`로 폴링을 제한하는 결정 3, 4의 근거

## 대안

| 대안 | 판단 |
|---|---|
| Redis 재고 gate(ADR-0066) 단독 | ✗ 대기 상태, 위치, 재시도 계약 부재 |
| Campaign 자동 생성 후 기존 join API 사용 | ✗ 판매 기획, TTL, 오픈 상태의 별도 수명주기 |
| hot SKU ticket 무제한 발급과 위치, ETA 노출 | ✗ O(N²) 조회, 승격 전 만료 |
| 매 폴링마다 `count(*)`로 정확 위치 계산 | △ 미채택. join, 조회 시 한 번 세고 폴링 제한 |
| 클라이언트(프런트)의 순서 결정 | ✗ 서버가 강제하지 않으면 새로고침, 다중 탭, 직접 API 호출로 우회 가능 |

- Redis gate 단독: 2,000/s 처리량이 precheck와 구분되지 않았고, 이번 요구는 "대기 UX"를 포함
- Campaign 자동 생성: 일반 상점 SKU 개방 → 판매자 의도와 감사 기록 왜곡, `CAMPAIGN` 채널 가용성 변경 동반
- 무제한 ticket: 50,000 대기 × 1초 폴링은 O(N²) 조회가 되고, TTL 2분, K 50이면 99% 이상이 승격 전에 만료. 만료될 ticket에 순번 약속 불가
- 매 폴링 count(*): 대기 ticket 수 자체를 K로 묶어 count 비용도 K 범위로 제한

## 검증

- `HotSkuQueueIntegrationTest` 시나리오:
  - ticket 없는 hot SKU checkout → 429 `QUEUE_REQUIRED`, `buyer_checkout`, `purchase_order`, `inventory_reservation` 행 0건
  - 대기 ticket → `QUEUE_WAITING`과 위치 수신
  - slot ticket → checkout 성공, 다음 대기 ticket 승격
  - TTL 안에 승격 불가한 join → ticket 미생성
  - 재고 0 SKU에서 실패한 checkout → ticket slot 유지
  - HTTP는 429 코드와 `Retry-After` 헤더 확인
- 변이: gate 호출을 빼면 위 테스트가 실패하는지 확인(EXP-138)
- 전체 `./gradlew clean check`는 PR CI가 최종 gate

## 재검토 조건

- 운영에서 대기 p95가 `estimatedWaitSeconds`의 50%를 넘으면 TTL/K를 다시 고르거나 실제 승격 간격 기반 추정으로 전환
- 운영에서 hot 표시 누락이 반복되면 판매자 UI, 알림으로 보완
- 여러 hot SKU를 한 번에 사는 흐름이 필요해지면 ticket 목록을 받는 계약으로 확장
- `QUEUE_FULL` 비율이 높으면 K/TTL 상향 또는 입장 전 대기 페이지로 대응
- 50,000명, 2,000/s를 직접 재현하면 이 결정의 수치를 재측정

## 한계

- 측정은 단일 호스트, 축소 동시성(구매자 200명 / PostgreSQL 18.6 Testcontainers), `50,000`명, `2,000/s` 직접 재현은 `추가 검증`(EXP-138 후속)
- 처리량 주장은 하지 않고 행, 트랜잭션, 버퍼 수로만 서술
- `estimatedWaitSeconds`는 상한이지 정확한 예측이 아닌 값. 실제 slot 점유 시간 분포는 `가정`, EXP-138 K=10·구매자 200명 표본 기준
- 판매자가 hot을 켜지 않으면 보호 0건. 자동 재고 기반 라우팅 미적용(결정 1의 이유)
- 한 장바구니에 hot SKU 하나만 허용
- `campaign_id` NULL 허용은 Campaign ticket의 기존 제약을 약화하지 않지만, 되돌리려면 hot ticket 선삭제 필요. 롤백 절차는 migration 주석에 기록
- 429로 shed된 구매자의 재시도 분포와 매출 영향: `설계상 제외`, EXP-138은 단일 창·구매자 200명 조건

## 검증 상태

- 동시 진입 차단 / 초과 판매: `측정`, EXP-138 4회(구매자 200명 / 재고 100 / K=10)
- 대기 위치 질의 비용: `측정`, 50,000 ticket에서 buffer 810 / 중앙값 7.28 ms
- HTTP 계약(429, `Retry-After`, 승격): `측정`, `HotSkuQueueIntegrationTest`
- 50,000명 / 2,000/s 직접 재현: `추가 검증`, EXP-138
- window 이후 구매, shed 재시도, 매출 영향: `설계상 제외`, 단일 창 조건
