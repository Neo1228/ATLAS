# ADR-0005: Seller-SKU 공유 재고와 전역 FIFO/K

- 상태: ✓ 확정, 일부 대체됨(기존 데이터 전환은 ADR-0006, K policy 소유는 ADR-0008)
- 날짜: 2026-11-03
- 담당: 프로젝트 책임자
- 관련 결정: [D-049](../../00-governance/decision-log.md)
- 관련 요구사항: [FR-001/FR-004](../../01-requirements/requirements-index.md)
- 추적: [Issue #89](https://github.com/Neo1228/ATLAS/issues/89), [PR #90](https://github.com/Neo1228/ATLAS/pull/90)

> 기존 데이터 전환 방식은 [D-055](../../00-governance/decision-log.md), [ADR-0006](ADR-0006-v6-clean-start.md)에서 대체
> Seller-SKU 소유권, 공유 재고, 전역 FIFO/K, Campaign 호환성 결정은 계속 유효
> Catalog, Cart, Order 확장에 따라 모듈 책임과 Seller-SKU 등록 경로 변경
> K policy 소유는 [D-061](../../00-governance/decision-log.md), [ADR-0008](ADR-0008-catalog-cart-order-boundaries.md)에서 대체
> 아래 내용은 D-049 당시 결정 보존, 현재 구현의 모듈 구조 설명 미해당

## 배경

- 초기에는 Campaign마다 같은 SKU의 inventory pool과 admission queue 별도 생성
- Seller 식별자 부재로 Campaign 간 재고 공유와 전역 FIFO 표현 불가
- 소유자 선택: Seller=Tenant, Seller 소유 SKU, Seller-SKU 단위 공유 재고와 전역 FIFO

## 판단 기준·제약

- 로컬 시나리오 한정, Cloud 배포, 운영 처리 용량, 부하 시험 제외
- Seller/SKU 식별자와 재고의 Campaign별 중복 생성 배제
- 재고 보존, 주문 idempotency, 결제 hold, 복구 유지
- 추가 Gradle module, framework, authentication은 현재 대상 외
- 기존 Campaign data migration은 별도 [D-055](../../00-governance/decision-log.md) 결정 따름
- 이 ADR의 당시 migration 금지, 보존 방향은 대체

## 근거와 대안

### A. Campaign별 stock과 queue 유지

- 현재 모델과 변경량 최소
- 같은 실제 Seller-SKU의 다중 Campaign 등록 시 재고 중복·분리, 공유 판매 계약 표현 불가

### B. Seller-SKU stock, Campaign별 queue

- Oversell 차단 가능, Owner 선택 Campaign 간 global FIFO 구현 불가
- 서로 다른 queue의 순서와 active slot은 독립

### C. 공유 stock과 global FIFO — 선택

- 하나의 `(sellerId, skuId)` inventory pool 공유: sequence counter, lock, active K, FIFO
- Campaign은 판매 상태, ticket TTL, ticket attribution 유지

## 결정

- **식별자:** Seller=Tenant
- Seller가 SKU 소유, `(sellerId, skuId)`가 Seller-SKU 식별자
- **Seller API:** 로컬 Seller 등록은 server-generated UUID 반환
- 다른 요청은 `sellerId` 전달, 인증 주체가 아닌 데이터 식별자
- API 소유권 검증은 Account JWT/owner interceptor 경유 ([ADR-0027](ADR-0027-account-jwt-authentication.md))
- 이 ADR은 그 보안 경계 미변경
- **재고:** Seller-SKU 등록 시 `initialStock` 설정, pool 1회 생성
- Campaign 생성은 재고 생성·증가 미수행
- 재고 pool/reservation은 `atlas-inventory` 소유
- **queue:** 모든 Campaign이 Seller-SKU 전역 FIFO와 K 공유
- 새 Seller-SKU 등록 시 `maxActiveCheckouts` 설정
- **K 값:** Seller-SKU 등록 시 새 값 설정
- 과거 Campaign K 합산·보존 배제 ([D-055](../../00-governance/decision-log.md))
- **모듈:** Seller, SKU, Campaign은 기존 `campaign-module` 소유
- 별도 Catalog/Seller module 미추가
- **호환성:** Ticket TTL과 `(campaignId, idempotencyKey)` 재요청 범위는 Campaign별 유지
- `campaignId`는 ticket/order 귀속 정보로 보존
- **종료:** Seller의 Campaign `OPEN`→`CLOSED` 전환 시 신규 join만 차단
- 기존 ticket/checkout/payment 미취소, 동일 key replay는 status gate보다 선행
- **동시성:** Admission join transaction은 ticket 발급 완료까지 Campaign row `PESSIMISTIC_READ` 유지
- open/close는 같은 row `PESSIMISTIC_WRITE` 사용, close commit과 발급 선형화
- row-local barrier는 Seller-SKU counter lock 대체나 다른 Campaign 직렬화 미수행
- **Existing data:** V6 starts from a new database
- V1–V5 application table에 row 존재 시 DDL 전 migration 실패, data/schema 불변
- Empty database에서 migration은 prior schema를 현재 Seller-SKU schema로 교체
- It does not map, aggregate, backfill, or preserve existing data
- Users must save or reset local data outside the application
- Application does not silently delete it ([D-055](../../00-governance/decision-log.md), [ADR-0006](ADR-0006-v6-clean-start.md))
- D-049's shared stock and global FIFO/K remain unchanged

## 흐름 도식

```mermaid
flowchart LR
    Seller[판매자 = Tenant] --> SKU[판매자 소유 SKU]
    SKU --> Stock[공유 재고 pool]
    SKU --> Queue[전역 FIFO + K]
    CampA[Campaign A] --> SKU
    CampB[Campaign B] --> SKU
    TicketA[Ticket A] --> Queue
    TicketB[Ticket B] --> Queue
    TicketA --> CampA
    TicketB --> CampB
    OrderA[Order A] --> Stock
    OrderB[Order B] --> Stock
```

## 결과와 한계

- Campaign 간 동시 주문은 하나의 Seller-SKU 재고 잔량 사용, conditional stock update로 oversell 방지
- Admission counter/sequence/hold slot 수/만료/승격 기준을 Seller-SKU로 통일
- Slot release 시 다음 전역 FIFO ticket 승격
- Campaign별 FIFO보다 transaction lock 범위 확대, 같은 Seller-SKU 진입 직렬화
- 위 직렬화는 correctness test 대상, 처리량·용량 주장 미해당
- 동일 idempotency key 중복 진입은 counter row lock 뒤에도 재조회
- 잠금 전 조회와 잠금 획득 사이 같은 요청 진입 가능성, 재조회 없이는 유니크 제약 위반이 정상 재생 응답 대신 발생 가능성
- 기존 Seller-SKU counter 잠금 재사용, 새 잠금이나 트랜잭션 기법 미추가
- 동시 요청은 하나의 ticket/sequence 반환 요건
- 당시 D-049에서 Campaign.inventoryCapacity와 Campaign maxActiveCheckouts 제거
- Seller-SKU 등록에 initialStock, K 연결
- 현재 K policy 소유는 D-061/ADR-0008에서 Admission으로 조정
- 기존 mapping template 미사용
- V6는 기존 데이터 변환·보존 배제, 새로 시작 조건은 [ADR-0006](ADR-0006-v6-clean-start.md) 따름

## 검증

- PostgreSQL/Testcontainers에서 두 Campaign 동시 진입의 전역 순번/K/FIFO 공유 확인
- Campaign 간 reserve/claim/release 뒤 재고 보존식 유지 확인
- V6 빈 DB 시작과 데이터 보유 DB의 fail-safe는 [D-055](../../00-governance/decision-log.md), [ADR-0006](ADR-0006-v6-clean-start.md) 기준 검증
- 기존 data mapping/aggregate test 미요구
- `./gradlew --no-daemon check :atlas-application:bootJar` 통과
- 부하 시험 미실시

## 재검토 조건

- `sellerId` 의미는 인증, Tenant 격리, Seller membership 요구 승인 시 재검토
- 위치, 채널별 재고, 다수량 구매 승인 시 Inventory model 재검토
- 재입고, 조정, 환불, claim 후 재고 정책 승인 시 Inventory model 재검토
- 측정된 로컬 병목이나 운영 환경 발생 후 queue key/K/lock 재검토
- 현재 결과는 처리 용량 주장 미해당

## 참고 자료

- [REF-023](../../00-governance/reference-register.md): Shopify의 예약, claim 일관성 사례
- MySQL, location, 대규모 운영 구조 그대로 적용 배제
- [REF-101](../../00-governance/reference-register.md): Alibaba Cloud Community의 Redis Snap-Up 사례에서 재고 차감 시점과 timeout release 절충 검토
- Redis 구조, 규모 수치 적용 배제
- [REF-102/103](../../00-governance/reference-register.md): Meituan queue 모델 글에서 순서, 병렬 처리 절충 참고
- Campaign 간 전역 FIFO/K는 외부 권고가 아니라 소유자 결정
