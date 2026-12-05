# ADR-0007: UUIDv7 식별자

- 상태: ✓ 확정
- 날짜: 2026-11-03
- 결정 ID: D-056

## 배경

- EXP-014: 격리된 로컬 PostgreSQL 18.6 측정
- 전략별 부모 100,000개와 자식 200,000개로 삽입 및 집합 기반 조회 각 5회 반복
- UUIDv7 부모 PK 인덱스: UUIDv4보다 27.9% 축소 (3178496 대 4407296 bytes)
- 부모 삽입 p50 거의 동일 (211.49 대 212.64 ms)
- 합산 삽입 rows/s p50 거의 동일 (183,503.1 대 184,479.5)
- BIGINT+UUIDv7 조합: UUID 단독 대비 전체 저장 공간, 처리량의 뚜렷한 이점 부재
- ID 생성과 commit 시간은 측정 범위 외

## 결정

- Seller, Campaign, Admission Ticket, and PurchaseOrder primary keys use Hibernate UUIDv7
- PaymentAttempt primary key is `order_id`, referencing the UUIDv7 Order ID. A separate unique non-PK `attempt_id` remains the provider identifier
- UUID column/API/FK formats and the `attempt_id` contract remain unchanged
- No BIGINT internal ID, separate public ID, or external generator dependency
- No custom generator added

## 판단 근거

- 선택은 소유자 결정
- 근거: 로컬 측정의 UUIDv7 PK index 크기 이점, 거의 동일한 insert 결과, BIGINT hybrid의 측정상 이점 부재
- production 성능 우위 증명 미해당

## 근거 보강

- **주장**: Seller / Campaign / Admission Ticket / PurchaseOrder PK는 Hibernate UUIDv7, PaymentAttempt PK는 `order_id`, BIGINT 내부 ID / 별도 public ID / custom generator 미도입
- **측정 환경/표본**: EXP-014, 격리 로컬 PostgreSQL 18.6, 부모 100,000 / 자식 200,000, 전략별 삽입 / 집합 기반 조회 각 5회 반복, 단일 세션
- **가정/가설**: 합성 workload의 삽입 / 조회 분포가 실제 application ID 사용 형태를 대표한다는 가설; ID 생성 / commit 시간은 측정 범위 외
- **공식/재계산**: 부모 PK 인덱스 4,407,296 → 3,178,496 bytes, 차이 1,228,800 bytes = 27.9% 축소; 부모 1건당 44.07 → 31.78 bytes; 삽입 p50 211.49 vs 212.64 ms, rows/s 183,503.1 vs 184,479.5로 차이 1% 미만
- **신뢰도/한계**: 저장 공간은 측정, 처리량 우위는 미입증; point lookup latency, 동시 부하, 큰 working set, WAL/checkpoint 지속 부하, 생성 비용 측정 0건, raw timing 편차와 host Docker contention 불확실성 잔존
- **정본 링크**: [EXP-014](../../03-experiments/EXP-014-id-strategy-comparison.md), [capacity-claim-register](../capacity-claim-register.md) §5 용량 주장 미등록, [capacity-model](../capacity-model.md) §7 저장소 판단 지표

## 결과와 한계

- Hibernate 7.4.13.Final의 UUID `VERSION_7` generation style: `@Incubating`
- Full Testcontainers/PostgreSQL suite에서 version 7 검증
- 검증 대상: Seller/Campaign/Ticket/Order 및 PaymentAttempt `order_id` primary key
- PaymentAttempt의 별도 unique non-PK `attempt_id`는 UUIDv4 유지

- EXP-014는 생성 비용 제외, 단일 세션의 작은 합성 workload
- Raw timing 편차와 같은 host Docker workload resource contention 불확실성 잔존
- Set-based 조회는 parent sequential scan 사용, point lookup latency 입증 미해당
- 동시 부하, 큰 working set, WAL/checkpoint 지속 부하 및 실제 application ID-generation 비용 측정 0건
- 별도 검증 전 production 성능, 용량 주장 배제

## 관련 자료

- 결정 및 실험: [D-056](../../00-governance/decision-log.md), [EXP-014](../../03-experiments/EXP-014-id-strategy-comparison.md)
- 참고: [REF-104~107](../../00-governance/reference-register.md)

## 검증 상태

- 측정: EXP-014 부모 100,000, 자식 200,000, 삽입과 조회 각 5회, PK 인덱스 4,407,296 대 3,178,496 B
- 계산: 1,228,800 B = 27.9% 축소, 부모 1건당 44.07 → 31.78 B, rows/s 차이 1% 미만
- 가정: 합성 workload가 실제 ID 사용 형태 대표, 단일 세션
- 설계상 제외: point lookup latency, 동시 부하, 큰 working set, WAL/checkpoint, ID 생성 비용
- 운영 게이트: production 성능과 용량 주장은 별도 검증 전 배제
