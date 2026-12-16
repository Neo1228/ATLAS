# 결정 로그

사용자 승인 전 제안은 미확정

결정 변경 시 새 항목/ADR 생성, 과거 기록 소급 수정 금지

상태 표기:

- `✓ 확정`: 사용자 또는 ADR 승인 기록
- `✓ 결정(가정)`: 근거 일부 가정, 바꿀 조건은 같은 행
- `대체됨`: 새 항목 승계
- `✗`: 기각
- `△`, `◐`, `?` 등 미결 상태 표기 금지

| ID | 상태 | 요약 | 근거/추적 |
|---|---|---|---|
| D-001 | ✓ 확정 | Modular Monolith First 초기 가설 (상태 기록: ADR-0001 근거) | [ADR-0001 상세](#detailed-decision-records) |
| D-002 | ✓ 확정 | A/B/C 세 영역을 장기 범위로 유지하고 순차 진행하는 결정 | [요구사항](../01-requirements/requirements-index.md); 현재 범위는 [README](../../README.md) 참조 |
| D-003 | ✓ 확정 | PayPal Sandbox 결제 provider와 통화 경계 고정 | [D-081](decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [ADR-0029](../02-decisions/adr/ADR-0029-order-payment-recovery-contract.md), [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md) |
| D-004 | 대체됨, D-081 | PayPal Sandbox 연동으로 test-environment 제약 대체 (상태 기록: 역사 기록) | [D-081](decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md) |
| D-005 | ✓ 확정 | Buyer/Seller persona와 공통 목표는 project-owner 가정 | Q-001 해결; [Q-010](../01-requirements/requirements-index.md) |
| D-006 | ✓ 확정 | 장기 다중 판매 유형 탐색, 첫 구현은 수량형 SKU | [Issue #33](https://github.com/Neo1228/ATLAS/issues/33), [Q-002/Q-010](../01-requirements/requirements-index.md) |
| D-007 | ✓ 확정 | 가상 시나리오 모델링은 Buyer/Seller부터 | Q-010 |
| D-008 | ✓ 확정 | 작은 논리 commit과 PR 추적 | [AGENTS.md](../../AGENTS.md) |
| D-009 | ✓ 확정 | PR template·추적 규칙 선행, Gate 0 문서 일괄 게시 금지 | [PR Template](../../.github/PULL_REQUEST_TEMPLATE.md), [AGENTS.md](../../AGENTS.md) |
| D-010 | ✓ 확정 | 첫 시나리오는 재고·예약 경합과 공정 구매 기회 | Q-002/Q-010 |
| D-011 | ✓ 확정 | 계획 작업 Issue-first와 착수 전 범위·완료 기준 기록 | [Issue #2](https://github.com/Neo1228/ATLAS/issues/2), [AGENTS.md](../../AGENTS.md#문서와-git-작업-흐름) |
| D-012 | ✓ 확정 | 공개 이력 수정 원칙 금지와 명시 승인 예외 | [Issue #2](https://github.com/Neo1228/ATLAS/issues/2) |
| D-013 | ✓ 확정 | 관련 Issue,commit 단일 PR, 독립 목적,위험 분리 | [Issue #15](https://github.com/Neo1228/ATLAS/issues/15), [AGENTS.md](../../AGENTS.md#문서와-git-작업-흐름) |
| D-014 | ✓ 확정 | Gate 0 승인과 Gate 1 시작, 이후 단계는 별도 승인 | 2026-10-29; [Issue #19](https://github.com/Neo1228/ATLAS/issues/19) |
| D-015 | ✓ 확정 | 공통 Buyer/Seller 목표와 유형별 차이 탐색 | [Issue #19](https://github.com/Neo1228/ATLAS/issues/19) |
| D-016 | ✓ 확정 | Buyer goal: 공정 구매 기회와 정확한 재고·예약 상태 | [Issue #19](https://github.com/Neo1228/ATLAS/issues/19), Q-010 |
| D-017 | ✓ 확정 | Seller goal: 공정 한정판매와 overselling 방지 | [Issue #19](https://github.com/Neo1228/ATLAS/issues/19), Q-010 |
| D-018 | ✓ 결정(가정) | Gate 2 report-only workload 승인, Gate 3 capacity는 ADR-0001 기록 | [Issue #20](https://github.com/Neo1228/ATLAS/issues/20), Q-008, [D-031~D-039](decision-log.md) [ADR-0001 상세](#detailed-decision-records) |
| D-019 | ✓ 확정 | queue fairness 기준은 buyer-turn class 안의 서버 sequence 오름차순(ADR-0132) (상태 기록: 개정) | [Issue #22](https://github.com/Neo1228/ATLAS/issues/22), Q-003, [ADR-0132](../02-decisions/adr/ADR-0132-admission-buyer-turn-fairness.md) |
| D-020 | ✓ 확정 | 자격 통과 후 queue admission 시 server sequence 발급 | [Issue #24](https://github.com/Neo1228/ATLAS/issues/24), Q-003 |
| D-021 | ✓ 확정 | 같은 논리 요청 retry는 기존 ticket/sequence 재사용, request facts 불일치는 거절(ADR-0134) (상태 기록: 개정) | [Issue #24](https://github.com/Neo1228/ATLAS/issues/24), Q-003, [ADR-0134](../02-decisions/adr/ADR-0134-idempotency-request-facts.md) |
| D-022 | ✓ 확정 | service/worker 재시작 후에도 ticket/sequence 보존 | [Issue #24](https://github.com/Neo1228/ATLAS/issues/24), Q-003 |
| D-023 | ✓ 확정 | 첫 시나리오: Campaign 1개, 수량형 SKU 1종, 독립 재고 pool | [Issue #33](https://github.com/Neo1228/ATLAS/issues/33), [Q-002/Q-010](../01-requirements/requirements-index.md#assumptions-and-open-questions), [REF-023/025](reference-register.md) |
| D-024 | ✓ 확정 | sale open 전 admission 미적용, open 후 자격 요청 FIFO 순번화 | [Issue #33](https://github.com/Neo1228/ATLAS/issues/33), Q-003 |
| D-025 | ✓ 확정 | PSP 요청 전 재고 hold와 capture claim, UNKNOWN 대조 규칙 | [Issue #35](https://github.com/Neo1228/ATLAS/issues/35), [Q-004/Q-005](../01-requirements/requirements-index.md#assumptions-and-open-questions), [REF-023/027~029](reference-register.md) |
| D-026 | ✓ 확정 | 초기 PayPal 흐름 AUTHORIZE→CAPTURE, capture 후 claim | [Issue #37](https://github.com/Neo1228/ATLAS/issues/37), Q-005/Q-009, [FR-002](../01-requirements/requirements-index.md), BR-003/INV-003 |
| D-027 | ✓ 확정 | TTL/cancel 시 capture 확인과 hold claim/void/release | [Issue #42](https://github.com/Neo1228/ATLAS/issues/42), Q-004/Q-005, BR-003/INV-003 |
| D-028 | ✓ 확정 | checkout 시간 제한은 고정 방식, 수요 연동 TTL 제외 | [Issue #44](https://github.com/Neo1228/ATLAS/issues/44), [Q-004/Q-005/Q-008](../01-requirements/requirements-index.md#assumptions-and-open-questions), [REF-039~041](reference-register.md) |
| D-029 | ✓ 확정 | 확인된 hold에서 timer 시작, 만료 시 checkout 종료 | [Issue #46](https://github.com/Neo1228/ATLAS/issues/46), D-027/D-028; Q-004/Q-005; BR-003/INV-003 |
| D-030 | ✓ 확정 | AUTHORIZE 제출까지 10분 test window, 운영 TTL 아님 | [Issue #48](https://github.com/Neo1228/ATLAS/issues/48), D-028/D-029, Q-004/Q-008 |
| D-031 | ✓ 확정 | Gate 2 profile은 판매 시작부터 결제 결과까지 전체 Buyer 흐름 | [Issue #51](https://github.com/Neo1228/ATLAS/issues/51), D-018, Q-008, [NFR-002](../01-requirements/requirements-index.md) |
| D-032 | ✓ 확정 | 부하 기본 단위는 유입 Buyer session/s, report-only | [Issue #54](https://github.com/Neo1228/ATLAS/issues/54), D-018/D-031, Q-008, [NFR-002](../01-requirements/requirements-index.md) |
| D-033 | ✓ 확정 | 10,000 sessions/60m와 2×/4× 부하는 합성 측정 입력 | [Issue #56](https://github.com/Neo1228/ATLAS/issues/56), D-031/D-032, Q-008 |
| D-034 | ✓ 확정 | Queue ticket 수명주기, payload 변경 거절, 재진입 tail 배치 | [Issue #60](https://github.com/Neo1228/ATLAS/issues/60), [PR #61](https://github.com/Neo1228/ATLAS/pull/61), D-019~D-022, Q-003 |
| D-035 | ✓ 확정 | inventory invariant available+reserved+claimed=초기 capacity (상태 기록: 초기 기준) | [Issue #62](https://github.com/Neo1228/ATLAS/issues/62), [PR #63](https://github.com/Neo1228/ATLAS/pull/63), D-017/D-023/D-025~D-030/D-069, Q-002/Q-004, [FR-001](../01-requirements/requirements-index.md) |
| D-036 | ✓ 확정 | Gate 2 검증은 수량형 SKU 1종 Buyer flow부터 (상태 기록: 초기 기준) | [Issue #64](https://github.com/Neo1228/ATLAS/issues/64), [PR #65](https://github.com/Neo1228/ATLAS/pull/65), [Issue #66](https://github.com/Neo1228/ATLAS/issues/66), [PR #67](https://github.com/Neo1228/ATLAS/pull/67), Q-002/Q-010, [FR-001](../01-requirements/requirements-index.md) |
| D-037 | ✓ 확정 | Gate 2 Buyer flow와 modular monolith 승인, PostgreSQL 정본 | [Issue #68](https://github.com/Neo1228/ATLAS/issues/68), [Issue #72](https://github.com/Neo1228/ATLAS/issues/72), [ADR-0001 상세](#detailed-decision-records), [D-038~D-042](decision-log.md), [D-081](decision-log.md) |
| D-038 | ✓ 확정 | modular monolith 선택, module별 write 소유와 공유 schema (상태 기록: 초기 구조) | [Issue #68](https://github.com/Neo1228/ATLAS/issues/68), [설계 근거/선택](https://github.com/Neo1228/ATLAS/issues/68#issuecomment-6566630187), [ADR-0001 상세](#detailed-decision-records), [D-061/D-081/D-082](decision-log.md) |
| D-039 | ✓ 확정 | Admission counter row 증가·초기화와 ticket 동일 transaction | [Issue #68](https://github.com/Neo1228/ATLAS/issues/68), [설계 근거/선택](https://github.com/Neo1228/ATLAS/issues/68#issuecomment-6566630187), [D-019/D-020](decision-log.md), Q-003/Q-008 |
| D-040 | ✓ 확정 | Java 25, Boot 4.1.2, PostgreSQL 18.6, Gradle 9.8.2 | [Issue #72](https://github.com/Neo1228/ATLAS/issues/72), [toolchain rationale](https://github.com/Neo1228/ATLAS/issues/68#issuecomment-6566950387), [ADR-0002 상세](#detailed-decision-records) |
| D-041 | 일부 대체, queue 규칙 유지 | Campaign별 K 필수, queue slot 해제, idempotency 범위 | [Issue #72](https://github.com/Neo1228/ATLAS/issues/72), [D-039/D-049/D-081/D-082](decision-log.md), Q-003/Q-005/Q-007/Q-008 |
| D-042 | ✓ 확정 | 미해결 payment가 있는 같은 Campaign·Buyer의 새 attempt 금지 | [Issue #72](https://github.com/Neo1228/ATLAS/issues/72), [D-025/D-027/D-082](decision-log.md), Q-005, INV-003 |
| D-043 | ✓ 확정 | Java 코드에서 FQCN 대신 import 사용 | [Issue #75](https://github.com/Neo1228/ATLAS/issues/75), [AGENTS.md](../../AGENTS.md) |
| D-044 | ✓ 확정 | D-040 stack 유지와 대안 비교, runtime migration 미실시 | [Issue #68](https://github.com/Neo1228/ATLAS/issues/68), [Issue #78](https://github.com/Neo1228/ATLAS/issues/78), [D-040](decision-log.md), Q-009 [ADR-0002 상세](#detailed-decision-records) |
| D-045 | ✓ 확정 | AdmissionService.find는 저장된 ticket 상태만 반환, sweep은 scheduler | [Issue #78](https://github.com/Neo1228/ATLAS/issues/78), [Issue #268](https://github.com/Neo1228/ATLAS/issues/268), [FR-001](../01-requirements/requirements-index.md), [ADR-0031](../02-decisions/adr/ADR-0031-bounded-application-scheduler.md), ADR-0002 상세의 CQS/RFC 9110 근거 |
| D-046 | ✓ 확정 | RFC 9457 ProblemDetail에 stable code와 request ID 반환 | [Issue #78](https://github.com/Neo1228/ATLAS/issues/78), [ADR-0028](../02-decisions/adr/ADR-0028-http-error-correlation-and-logging.md), ADR-0002의 ProblemDetail 근거 |
| D-047 | ✓ 확정 | module contract 경로와 entity·repository private 경계 | [ADR-0003 상세](#detailed-decision-records), [ADR-0001 상세](#detailed-decision-records) |
| D-048 | ✓ 확정 | CRUD는 JPA, PostgreSQL 특화 경합 경로만 JDBC/native SQL | [ADR-0004 상세](#detailed-decision-records), [ADR-0003 상세](#detailed-decision-records) |
| D-049 | ✓ 확정 | Seller=Tenant, Seller가 SKU 소유, 공유 pool과 전역 FIFO/K | [ADR-0005 상세](#detailed-decision-records), [Issue #89](https://github.com/Neo1228/ATLAS/issues/89), [PR #90](https://github.com/Neo1228/ATLAS/pull/90), Q-002/Q-003/Q-007/Q-010 [D-055](decision-log.md) |
| D-050 | ✓ 확정 | Gradle subproject 물리 디렉터리 변경, project path 유지 | [ADR-0003 상세](#detailed-decision-records), [Issue #89](https://github.com/Neo1228/ATLAS/issues/89), [PR #90](https://github.com/Neo1228/ATLAS/pull/90) |
| D-051 | ✓ 확정 | Repository는 module 내부 .repository, 공통 추상화 금지 | [ADR-0003/0004 상세](#detailed-decision-records), [Issue #89](https://github.com/Neo1228/ATLAS/issues/89), [PR #90](https://github.com/Neo1228/ATLAS/pull/90) |
| D-052 | ✓ 확정 | GitHub·저장소 정책은 AGENTS.md 단일 관리 | [Issue #89](https://github.com/Neo1228/ATLAS/issues/89), [PR #90](https://github.com/Neo1228/ATLAS/pull/90), [AGENTS.md](../../AGENTS.md) |
| D-053 | ✓ 확정 | 모호한 Pool 이름을 InventoryPool로 구체화 | [Issue #89](https://github.com/Neo1228/ATLAS/issues/89), [PR #90](https://github.com/Neo1228/ATLAS/pull/90), [ADR-0003 상세](#detailed-decision-records) |
| D-054 | ✓ 확정 | Seller,Seller-SKU,Campaign은 campaign-module 유지 | [ADR-0003/0005 상세](#detailed-decision-records), [Issue #89](https://github.com/Neo1228/ATLAS/issues/89), [PR #90](https://github.com/Neo1228/ATLAS/pull/90) |
| D-055 | ✓ 확정 | V6는 새 데이터베이스 시작만 지원, legacy backfill 미실시 | 소유자 결정, 2026-11-03; [ADR-0006 상세](#detailed-decision-records), [D-049](decision-log.md), [FR-004](../01-requirements/requirements-index.md), Q-002/Q-003, [Issue #89](https://github.com/Neo1228/ATLAS/issues/89), [PR #90](https://github.com/Neo1228/ATLAS/pull/90) |
| D-056 | ✓ 확정 | PK는 UUIDv7, PaymentAttempt는 Order ID와 UUIDv4 attempt_id | 소유자 결정, 2026-11-03; [ADR-0007 상세](#detailed-decision-records), [EXP-014](../03-experiments/EXP-014-id-strategy-comparison.md) |
| D-057 | ✓ 확정 | Git 자동화는 repo-owned template,wrapper,Actions 유지 | 소유자 결정, 2026-11-03; [Issue #88](https://github.com/Neo1228/ATLAS/issues/88), [D-052](decision-log.md), [AGENTS.md](../../AGENTS.md), [PR template](../../.github/PULL_REQUEST_TEMPLATE.md), [docs-lint workflow](../../.github/workflows/docs-lint.yml) |
| D-058 | ✓ 확정 | 목표는 전체 이커머스 플랫폼, 첫 검증은 Seller-SKU 구매 | 소유자 결정, 2026-11-04; [Issue #109](https://github.com/Neo1228/ATLAS/issues/109), [요구사항 Q-010](../01-requirements/requirements-index.md#assumptions-and-open-questions) |
| D-059 | ✓ 확정 | 기본 기능은 한 작업 단위, 관찰된 한계에서 인프라 고도화 | 소유자 결정, 2026-11-04; [Issue #109](https://github.com/Neo1228/ATLAS/issues/109), [AGENTS.md](../../AGENTS.md), [REF-108](reference-register.md) |
| D-060 | 대체됨, D-071 | 초기 one Seller per Cart/Order 기준, D-071 대체 (상태 기록: 이력, D-071 대체) | [Issue #109](https://github.com/Neo1228/ATLAS/issues/109), [ADR-0008](../02-decisions/adr/ADR-0008-catalog-cart-order-boundaries.md), [D-071](decision-log.md) |
| D-061 | ✓ 확정 | module 소유권 분리와 단일 Spring modular monolith | 소유자 결정, 2026-11-04; [Issue #109](https://github.com/Neo1228/ATLAS/issues/109), [ADR-0008](../02-decisions/adr/ADR-0008-catalog-cart-order-boundaries.md), [D-054](decision-log.md) |
| D-062 | ✓ 확정 | 같은 목적의 코드,테스트,migration,문서는 로컬 완성 후 소수 commit | 소유자 결정, 2026-11-04; [Issue #109](https://github.com/Neo1228/ATLAS/issues/109), [AGENTS.md](../../AGENTS.md) |
| D-063 | ✓ 확정 | Terminal CART Order의 명시적 Reorder만 허용 | 소유자 결정, 2026-11-04; [Issue #113](https://github.com/Neo1228/ATLAS/issues/113), [FR-006/BR-005/INV-005/Q-011/Q-012](../01-requirements/requirements-index.md), [ADR-0008](../02-decisions/adr/ADR-0008-catalog-cart-order-boundaries.md), [REF-109~REF-111](reference-register.md) |
| D-065 | ✓ 이력, D-073 확장 | PAID 주문마다 order-level fulfillment summary 1건 | [Issue #117](https://github.com/Neo1228/ATLAS/issues/117), [FR-007/BR-006/Q-010](../01-requirements/requirements-index.md), [ADR-0010](../02-decisions/adr/ADR-0010-order-fulfillment-lifecycle.md), [D-071/D-073](decision-log.md) |
| D-066 | ✓ 확정 | Capture는 PaymentAttempt 키, gross capture 이중기입 | [Issue #115](https://github.com/Neo1228/ATLAS/issues/115), [ADR-0011](../02-decisions/adr/ADR-0011-gross-capture-settlement-ledger.md), [D-071](decision-log.md) |
| D-067 | ✓ 확정 | 목록·variant 정렬 계약과 keyset pagination | 소유자 결정, 2026-11-05; [Issue #120](https://github.com/Neo1228/ATLAS/issues/120), [Issue #126](https://github.com/Neo1228/ATLAS/issues/126), [ADR-0012](../02-decisions/adr/ADR-0012-catalog-listing-order.md), [FR-005/Q-010](../01-requirements/requirements-index.md), [REF-114/115](reference-register.md) |
| D-068 | ✓ 구현, D-081 갱신 | PAID Seller Order 미이행 item의 부분·전체 환불 기록 | 소유자 결정, 2026-11-04; [Issue #122](https://github.com/Neo1228/ATLAS/issues/122), [FR-008/BR-008/Q-002/Q-006](../01-requirements/requirements-index.md), [ADR-0013](../02-decisions/adr/ADR-0013-pre-shipment-refund-recording.md) [D-081](decision-log.md); [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md) |
| D-069 | ✓ 확정 | Seller capacity는 signed delta 조정, 보존식 유지 | 소유자 결정, 2026-11-05; [Issue #126](https://github.com/Neo1228/ATLAS/issues/126), [FR-009](../01-requirements/requirements-index.md), [ADR-0014](../02-decisions/adr/ADR-0014-seller-inventory-capacity-adjustment.md) |
| D-070 | 대체됨, D-081 | 초기 payment progression은 D-081로 대체 (상태 기록: 역사 기록) | 2026-11-05; [Issue #127](https://github.com/Neo1228/ATLAS/issues/127), [FR-010](../01-requirements/requirements-index.md), [ADR-0015](../02-decisions/adr/ADR-0015-initial-payment-progression.md), [D-081](decision-log.md) |
| D-071 | ✓ 확정 | Buyer-wide Cart와 Seller별 PurchaseOrder, capture 우선 | 소유자 결정, 2026-11-06; [Issue #148](https://github.com/Neo1228/ATLAS/issues/148), [ADR-0016](../02-decisions/adr/ADR-0016-buyer-wide-cart-multi-seller-checkout.md), [D-073](decision-log.md) |
| D-072 | ✓ 확정 | Seller 주문별 단일 active fulfillment location 결정적 선택 | 소유자 결정, 2026-11-07; [Issue #157](https://github.com/Neo1228/ATLAS/issues/157), [PR #158](https://github.com/Neo1228/ATLAS/pull/158), [ADR-0017](../02-decisions/adr/ADR-0017-seller-fulfillment-locations.md), [FR-011/BR-011/INV-008](../01-requirements/requirements-index.md) |
| D-073 | ✓ 확정 | PAID SellerOrder별 fulfillment summary와 Shipment dispatch | 소유자 결정, 2026-11-07; [Issue #159](https://github.com/Neo1228/ATLAS/issues/159), [PR #160](https://github.com/Neo1228/ATLAS/pull/160), [FR-007/BR-006/BR-008/Q-010](../01-requirements/requirements-index.md), [ADR-0018](../02-decisions/adr/ADR-0018-seller-order-shipments.md), [D-065/D-068/D-071/D-072](decision-log.md) |
| D-074 | 대체됨, D-077 | Seller flat ProductCategory, D-077 계층 구조로 대체 | 소유자 결정, 2026-11-07; [Issue #161](https://github.com/Neo1228/ATLAS/issues/161), [PR #162](https://github.com/Neo1228/ATLAS/pull/162), [ADR-0019 이력](../02-decisions/adr/ADR-0019-seller-product-categories.md), [REF-119/120](reference-register.md) [D-077](decision-log.md); [ADR-0022](../02-decisions/adr/ADR-0022-seller-category-hierarchy.md) |
| D-075 | ✓ 확정 | Seller statement는 capture,allocation,refund의 read-only view | 소유자 결정, 2026-11-07; [Issue #163](https://github.com/Neo1228/ATLAS/issues/163), [PR #164](https://github.com/Neo1228/ATLAS/pull/164), [FR-003/Q-006](../01-requirements/requirements-index.md), [ADR-0020](../02-decisions/adr/ADR-0020-seller-settlement-statement.md), [D-066/D-068/D-071](decision-log.md), [REF-121](reference-register.md) |
| D-076 | ✓ 확정 | Product 전역 status와 채널별 가용성 분리, 주문 전 차단 | 소유자 결정, 2026-11-08; [Issue #165](https://github.com/Neo1228/ATLAS/issues/165), [PR #166](https://github.com/Neo1228/ATLAS/pull/166), [FR-013/BR-013/INV-010](../01-requirements/requirements-index.md), [ADR-0021](../02-decisions/adr/ADR-0021-product-orderability-lifecycle.md), [REF-122](reference-register.md) |
| D-077 | ✓ 확정 | Seller-owned single-parent category tree와 subtree CTE (상태 기록: 구현) | 소유자 결정, 2026-11-08; [Issue #168](https://github.com/Neo1228/ATLAS/issues/168), [PR #169](https://github.com/Neo1228/ATLAS/pull/169), [FR-012/BR-012/INV-009/Q-010](../01-requirements/requirements-index.md), [ADR-0022](../02-decisions/adr/ADR-0022-seller-category-hierarchy.md), [REF-119/120](reference-register.md) |
| D-078 | ✓ 확정 | SellerSku 기간 한정 sale price와 checkout snapshot (상태 기록: 구현, 42 suites/207 tests 통과) | 소유자 결정, 2026-11-08; [Issue #183](https://github.com/Neo1228/ATLAS/issues/183), [PR #184](https://github.com/Neo1228/ATLAS/pull/184), [FR-014/BR-014/INV-011](../01-requirements/requirements-index.md), [ADR-0023](../02-decisions/adr/ADR-0023-seller-sku-time-bounded-sale-price.md) [startsAt, endsAt)` 기준 effective price는 ONLINE_STORE/CAMPAIGN에 공통; Checkout은 한 `pricingAt`으로 계산해 OrderItem에 snapshot. Coupon은 D-078에서 제외했으며, SellerOrder fixed coupon은 후속 [D-079](decision-log.md); [ADR-0024](../02-decisions/adr/ADR-0024-seller-coupon-allocation.md) |
| D-079 | ✓ 확정 | Seller fixed coupon의 SellerOrder 단일 적용과 비례 배분 (상태 기록: 구현, 41 suites/212 tests 통과) | 소유자 결정, 2026-11-09; [Issue #186](https://github.com/Neo1228/ATLAS/issues/186), [FR-015/BR-015/INV-012](../01-requirements/requirements-index.md), [ADR-0024](../02-decisions/adr/ADR-0024-seller-coupon-allocation.md) |
| D-080 | ✓ 확정 | Global coupon cap의 checkout 예약과 capture 확정 (상태 기록: 구현, 42 suites/218 tests 통과) | 소유자 결정, 2026-11-09; [Issue #189](https://github.com/Neo1228/ATLAS/issues/189), [FR-016/BR-016/INV-013](../01-requirements/requirements-index.md), [ADR-0025](../02-decisions/adr/ADR-0025-limited-coupon-redemption.md), [EXP-023](../03-experiments/EXP-023-coupon-redemption-capacity.md) |
| D-081 | ✓ 확정 | PayPal Sandbox approval,authorize,capture,void,refund (상태 기록: 구현, 43 suites/230 tests 통과) | 2026-11-09; [Issue #191](https://github.com/Neo1228/ATLAS/issues/191), [FR-002/FR-017/BR-017/INV-014](../01-requirements/requirements-index.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md) |
| D-082 | ✓ 확정 | Buyer account 1개와 Seller profile 다수, JWT 인증 (상태 기록: 구현, 256 tests 통과) | 소유자 결정, 2026-11-10; [Issue #206](https://github.com/Neo1228/ATLAS/issues/206), [FR-018/BR-018/INV-015/Q-007](../01-requirements/requirements-index.md), [ADR-0027](../02-decisions/adr/ADR-0027-account-jwt-authentication.md) |
| D-083 | ✓ 확정 | Product same-Seller Category 다수 연결과 primary 승격 (상태 기록: 코드,migration,PostgreSQL 통합 검증 통과) | 소유자 결정, 2026-11-15; [FR-012/BR-012/INV-009/Q-010](../01-requirements/requirements-index.md), [ADR-0022 후속 결정](../02-decisions/adr/ADR-0022-seller-category-hierarchy.md) |
| D-084 | ✓ PostgreSQL 통합 검증 통과, SMTP 연동 검증 0건 | Email verification,password reset,선택형 TOTP MFA | 소유자 결정, 2026-11-15; [FR-018/BR-018/INV-015/Q-007](../01-requirements/requirements-index.md), [ADR-0027 후속 결정](../02-decisions/adr/ADR-0027-account-jwt-authentication.md) |
| D-085 | ✓ V1 구현, ID 정책 D-087 대체, D-170 검증 | PayPal Balance report 수동 CSV upload, report-only | 소유자 결정, 2026-11-15; [Q-006](../01-requirements/requirements-index.md), [REF-123/124/125](reference-register.md), [PayPal Balance report](https://developer.paypal.com/reports/balance), [PayPal DRR](https://developer.paypal.com/platforms/reports/partner-merchant-reconciliation/disbursement-reconciliation-report/), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md) |
| D-086 | ✓ 확정 | Account-sensitive report는 전용 Basic operator 경로 (상태 기록: operator boundary 구현, focused test 통과) | 소유자 결정, 2026-11-15; [Q-006](../01-requirements/requirements-index.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [Operator controller](../../atlas-application/src/main/java/com/atlas/application/controller/settlement/PayPalBalanceReportController.java) |
| D-087 | ✓ exact provider-ID matching 구현, D-170 검증, LG-1 대기 | PayPal report exact provider-ID matching, read-only | 사용자 요청 및 [REF-123/124/125/126](reference-register.md), 2026-11-16; [D-085](decision-log.md), [Q-006](../01-requirements/requirements-index.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md) |
| D-088 | ✓ 확정 | PayPal webhook at-least-once와 retry queue lease (상태 기록: PostgreSQL 통합 검증 통과) | [#277](https://github.com/Neo1228/ATLAS/issues/277), [ADR-0032](../02-decisions/adr/ADR-0032-paypal-webhook-retry-queue.md) |
| D-089 | ✓ 확정 | EXHAUSTED webhook retry 운영자 조회와 수동 재시도 (상태 기록: 구현, 병합 확인 2026-11-26) | 소유자 결정, 2026-11-16; [Issue #279](https://github.com/Neo1228/ATLAS/issues/279), [ADR-0032](../02-decisions/adr/ADR-0032-paypal-webhook-retry-queue.md) |
| D-090 | ✓ 확정 | webhook 시도 이력과 운영자 read model (상태 기록: 구현, 병합 확인 2026-11-26) | 소유자 결정, 2026-11-16; [#281](https://github.com/Neo1228/ATLAS/issues/281), [D-089](#d-089), [ADR-0032](../02-decisions/adr/ADR-0032-paypal-webhook-retry-queue.md) |
| D-091 | ✓ V1 report-only reconciliation 구현, LG-1 대기 | PayPal report 대사 run 이력과 disposition 감사 | 소유자 결정, 2026-11-16; [#283](https://github.com/Neo1228/ATLAS/issues/283), [ADR-0033](../02-decisions/adr/ADR-0033-paypal-balance-report-reconciliation-history.md) |
| D-092 | ✓ 확정 | buyer wishlist: 공개 상품 ID와 savedAt 멱등 저장 (상태 기록: #285 buyer wishlist 구현, PostgreSQL 통합 검증 통과) | [#285](https://github.com/Neo1228/ATLAS/issues/285), [ADR-0034](../02-decisions/adr/ADR-0034-buyer-product-wishlist.md) |
| D-093 | ✓ 확정 | 배송 완료 구매자의 product review 1회 작성 (상태 기록: #287 배송 완료 구매자 product review 및 PostgreSQL 통합 검증 통과) | [#287](https://github.com/Neo1228/ATLAS/issues/287), [ADR-0035](../02-decisions/adr/ADR-0035-verified-buyer-product-reviews.md) |
| D-094 | ✓ 확정 | Catalog 가격 범위 filter와 cursor v5 (상태 기록: #289 catalog 가격 범위 filter 구현, PostgreSQL 통합 검증 통과) | [#289](https://github.com/Neo1228/ATLAS/issues/289), [ADR-0036](../02-decisions/adr/ADR-0036-catalog-product-price-range-filter.md) |
| D-095 | ✓ 확정 | Refresh family 결속 JWT와 기기별 session 관리 (상태 기록: #291 family-bound JWT, 기기별 session 관리, PostgreSQL 통합 검증 통과) | [#291](https://github.com/Neo1228/ATLAS/issues/291), [ADR-0037](../02-decisions/adr/ADR-0037-refresh-family-bound-access-token-sessions.md) |
| D-096 | ✓ 확정 | PostgreSQL lease 기반 payment/refund 복구 workflow (상태 기록: #293 PostgreSQL lease 기반 payment/refund 복구 workflow) | [#293](https://github.com/Neo1228/ATLAS/issues/293), [ADR-0038](../02-decisions/adr/ADR-0038-durable-payment-recovery-workflow.md) |
| D-097 | ✓ 확정 | 만료 sweep batch와 시간 상한 (상태 기록: #295 만료 sweep batch, 시간 상한) | [#295](https://github.com/Neo1228/ATLAS/issues/295), [ADR-0039](../02-decisions/adr/ADR-0039-bounded-expiry-sweep.md) |
| D-098 | ✓ 확정 | seller 정산 명세 journal index 추가 (상태 기록: #297 구현, 병합 확인 2026-11-26) | [#297](https://github.com/Neo1228/ATLAS/issues/297), [EXP-080](../03-experiments/EXP-080-seller-statement-index.md) |
| D-099 | ✓ 확정 | global catalog listing exact-order expression index (상태 기록: #305 global catalog listing exact-order expression index) | [#305](https://github.com/Neo1228/ATLAS/issues/305), [ADR-0040](../02-decisions/adr/ADR-0040-global-catalog-listing-sort-index.md) |
| D-100 | ✓ 확정 | seller-scoped 상품 목록 access path 회귀 수정 (상태 기록: #307 구현, 병합 확인 2026-11-26) | [#307](https://github.com/Neo1228/ATLAS/issues/307), [ADR-0040](../02-decisions/adr/ADR-0040-global-catalog-listing-sort-index.md) |
| D-101 | ✓ 확정 | admission expiry keyset와 counter SKIP LOCKED (상태 기록: #309 구현, 병합 확인 2026-11-26) | [#309](https://github.com/Neo1228/ATLAS/issues/309), [#315](https://github.com/Neo1228/ATLAS/issues/315), [ADR-0041](../02-decisions/adr/ADR-0041-bounded-admission-expiry-sweep.md) |
| D-102 | ✓ 확정 | 고정 노드 스펙 단일→분산 용량 비교 (상태 기록: #342 구현, 병합 확인 2026-11-26) | [#342](https://github.com/Neo1228/ATLAS/issues/342), [ADR-0042](../02-decisions/adr/ADR-0042-fixed-node-capacity-methodology.md) |
| D-103 | ✓ 확정 | catalog keyword search trigram index (상태 기록: #344 구현, 병합 확인 2026-11-26) | [#344](https://github.com/Neo1228/ATLAS/issues/344), [ADR-0043](../02-decisions/adr/ADR-0043-catalog-keyword-trigram-index.md) |
| D-104 | ✓ 확정 | 커넥션 비용 측정 기준은 획득 횟수×대기 (상태 기록: #373, #375, #376 구현, 병합 확인) | [#376](https://github.com/Neo1228/ATLAS/issues/376), [ADR-0045](../02-decisions/adr/ADR-0045-connection-cost-measurement.md) |
| D-105 | ✓ 확정 | payment recovery intent→provider→owner 단일 workflow (상태 기록: #409 구현, 병합 확인 2026-11-26) | [#409](https://github.com/Neo1228/ATLAS/issues/409), [ADR-0046](../02-decisions/adr/ADR-0046-order-payment-transactional-outbox.md) |
| D-106 | ✓ 확정 | 승인 화면 이탈 결제의 deadline과 provider 우선 확정 (상태 기록: #411 구현, 병합 확인 2026-11-26) | [#411](https://github.com/Neo1228/ATLAS/issues/411), [ADR-0047](../02-decisions/adr/ADR-0047-abandoned-approval-deadline.md) |
| D-107 | ✓ 확정 | 인증 시도 빈도 제한: 주체·출처 고정 window 카운터 (상태 기록: #413 인증 시도 빈도 제한) | [#413](https://github.com/Neo1228/ATLAS/issues/413), [ADR-0048](../02-decisions/adr/ADR-0048-authentication-attempt-throttling.md), [EXP-040](../03-experiments/EXP-040-auth-throttle-cost.md) |
| D-108 | ✓ 확정 | checkout Idempotency-Key 상한 221자 정합 (상태 기록: #418 Idempotency-Key 상한 정합) | [#418](https://github.com/Neo1228/ATLAS/issues/418), [ADR-0050](../02-decisions/adr/ADR-0050-idempotency-key-limit.md) |
| D-109 | ✓ 확정 | 결제 환율 조회 캐시와 single-flight (상태 기록: #420 구현, 병합 확인 2026-11-26) | [#420](https://github.com/Neo1228/ATLAS/issues/420), [ADR-0051](../02-decisions/adr/ADR-0051-payment-fx-cache-single-flight.md), [EXP-041](../03-experiments/EXP-041-payment-external-fx-dependency.md) |
| D-110 | ✓ 확정 | 정산 4계정 복식부기,수수료,보류,지급 상태 기계 (상태 기록: #432 구현, 병합 확인 2026-11-26) | [#432](https://github.com/Neo1228/ATLAS/issues/432), [ADR-0052](../02-decisions/adr/ADR-0052-settlement-fee-reserve-payout.md) |
| D-111 | ✓ 확정 | 공유 캐시,브로커,외부 락 도입 임계값 기록 (상태 기록: #434 구현, 병합 확인 2026-11-26) | [#434](https://github.com/Neo1228/ATLAS/issues/434), [ADR-0053](../02-decisions/adr/ADR-0053-shared-infra-adoption-gates.md), [EXP-043](../03-experiments/EXP-043-settlement-db-failure-atomicity.md) |
| D-112 | ✓ 확정 | flash sale 재고 경합 중복 직렬화 제거 (상태 기록: #434 구현, 병합 확인 2026-11-26) | [#434](https://github.com/Neo1228/ATLAS/issues/434), [ADR-0054](../02-decisions/adr/ADR-0054-flash-sale-contention-removal.md), [EXP-044](../03-experiments/EXP-044-flash-sale-inventory-contention.md) |
| D-113 | ✓ 확정 | 판매자 잔액 전체 스캔 제거 index (상태 기록: #434 구현, 병합 확인 2026-11-26) | [#434](https://github.com/Neo1228/ATLAS/issues/434), [EXP-045](../03-experiments/EXP-045-settlement-balance-index.md) |
| D-114 | ✓ 확정 | 메트릭 스크레이프 전체 스캔 제거 (상태 기록: #434 구현, 병합 확인 2026-11-26) | [#434](https://github.com/Neo1228/ATLAS/issues/434), [EXP-046](../03-experiments/EXP-046-metrics-scrape-full-scan.md) |
| D-115 | ✓ 확정 | 극한 부하 경계: 스레드,대기,timeout 설정 (상태 기록: #434 구현, 병합 확인 2026-11-26) | [#434](https://github.com/Neo1228/ATLAS/issues/434), [ADR-0055](../02-decisions/adr/ADR-0055-extreme-load-boundaries-and-infra-gates.md) |
| D-116 | ✓ 확정 | 웹훅 이력 요약 전체 스캔 제거 (상태 기록: #434 구현, 병합 확인 2026-11-26) | [#434](https://github.com/Neo1228/ATLAS/issues/434), [EXP-047](../03-experiments/EXP-047-webhook-history-scan.md) |
| D-117 | ✓ 확정 | 판매자 이행 식별자 공백 해소 (상태 기록: #437 구현, 병합 확인 2026-11-26) | [#437](https://github.com/Neo1228/ATLAS/issues/437), [ADR-0056](../02-decisions/adr/ADR-0056-seller-fulfillment-identifier-gaps.md) |
| D-118 | ✓ 확정 | 반품 환불 재시도 경로 복구 (상태 기록: #437 구현, 병합 확인 2026-11-26) | [#437](https://github.com/Neo1228/ATLAS/issues/437), [EXP-048](../03-experiments/EXP-048-refund-retry-and-error-details.md) |
| D-119 | ✓ 확정 | 도메인 상태 전이·멱등성 결함 6건 수정 (상태 기록: #440 구현, 병합 확인 2026-11-26) | [#440](https://github.com/Neo1228/ATLAS/issues/440), [EXP-049](../03-experiments/EXP-049-domain-consistency-batch.md) |
| D-120 | ✓ 확정 | 취소 요청 후 새 capture 차단 fence (상태 기록: #442 구현, 병합 확인 2026-11-26) | [#442](https://github.com/Neo1228/ATLAS/issues/442), [EXP-050](../03-experiments/EXP-050-toxiproxy-postgres-fault-probe.md) |
| D-121 | ✓ 확정 | 캠페인 주문 취소 capture 펜스 (상태 기록: #445 구현, 병합 확인 2026-11-26) | [#445](https://github.com/Neo1228/ATLAS/issues/445), [EXP-050](../03-experiments/EXP-050-toxiproxy-postgres-fault-probe.md) |
| D-122 | ✓ 확정 | Toxiproxy는 fault-test 전용 overlay (상태 기록: #434 구현, Toxiproxy fault-test 전용) | [#434](https://github.com/Neo1228/ATLAS/issues/434), [ADR-0053](../02-decisions/adr/ADR-0053-shared-infra-adoption-gates.md), [EXP-050](../03-experiments/EXP-050-toxiproxy-postgres-fault-probe.md), [#448](https://github.com/Neo1228/ATLAS/issues/448) |
| D-123 | ✓ 확정 | provider-aware financial operation control plane (상태 기록: #456 provider-aware financial operation control plane) | [Issue #456](https://github.com/Neo1228/ATLAS/issues/456), [ADR-0057](../02-decisions/adr/ADR-0057-financial-operation-outbox-and-payout-reconciliation.md), [FR-019](../01-requirements/requirements-index.md) |
| D-124 | ✓ 확정 | 분할 출고 반품의 source shipment 보존 (상태 기록: 구현, 통합 검증) | 사용자 요청, 2026-11-22; [ADR-0061](../02-decisions/adr/ADR-0061-return-restock-source-shipment.md) |
| D-125 | ✓ 확정 | order inventory recovery stage별 backlog age 관측 (상태 기록: 측정, 관측 구현) | 사용자 요청, 2026-11-22; [ADR-0062](../02-decisions/adr/ADR-0062-order-recovery-backlog-observability.md), [EXP-056](../03-experiments/EXP-056-order-inventory-recovery-capacity.md), [EXP-057](../03-experiments/EXP-057-checkout-recovery-index.md) |
| D-126 | ✓ 확정 | lease-fenced write batching (상태 기록: write batching 구현, 통합 검증, 528.99 workflow/s) | 사용자 요청, 2026-11-22; [ADR-0063](../02-decisions/adr/ADR-0063-order-inventory-write-batching.md), [EXP-058](../03-experiments/EXP-058-order-reservation-submit-capacity.md) |
| D-127 | ✓ 확정 | just-in-time recovery lease,갱신,timeout guard (상태 기록: JIT lease,갱신,timeout guard 구현, 775.00 workflow/s) | 사용자 요청, 2026-11-22; [ADR-0064](../02-decisions/adr/ADR-0064-order-inventory-just-in-time-lease-claims.md), [EXP-056](../03-experiments/EXP-056-order-inventory-recovery-capacity.md), [EXP-059](../03-experiments/EXP-059-order-reservation-load-and-idempotent-replay.md) |
| D-128 | ✓ Frankfurter provider 선택 가능, live 검증 전 | no-key Frankfurter Sandbox FX provider 선택 | 사용자 요청, 2026-11-22; [ADR-0065](../02-decisions/adr/ADR-0065-frankfurter-sandbox-fx-provider.md), [FR-002](../01-requirements/requirements-index.md), [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md) |
| D-129 | ✓ 확정 | main 통합 뒤 결함 3건 수정 | 사용자 요청, 2026-11-23; [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md) |
| D-130 | ✓ 확정 | 곁가지 NFR 러너·loadtest provider 제거 (상태 기록: 곁가지 제거) | 사용자 요청, 2026-11-23; [NFR-002](../01-requirements/requirements-index.md) |
| D-131 | ✓ 확정 | Redis admission gate 옵트인 구현과 측정 (상태 기록: Redis admission gate 구현, 측정(옵트인)) | 사용자 요청, 2026-11-23; [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md), [EXP-060](../03-experiments/EXP-060-hot-sku-admission-gate.md) |
| D-132 | 대체됨, D-134 | 초기 event log·Kafka 미도입 판단, D-134 대체 (상태 기록: D-134, 역사 기록) | 사용자 요청, 2026-11-23; [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [EXP-061](../03-experiments/EXP-061-event-log-fanout-and-replay.md) |
| D-133 | ✓ 확정 | 외부 조사 기반 방향 점검과 조건부 하향 (상태 기록: 외부 조사로 방향 점검) | 사용자 요청, 2026-11-23; [ADR-0068](../02-decisions/adr/ADR-0068-external-research-direction-review.md) |
| D-134 | ✓ 확정 | xmin 안전 event log,lease Kafka relay,품절 precheck (상태 기록: 약점을 보강해 구현, 측정) | 사용자 요청, 2026-11-23; [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md), [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [EXP-061](../03-experiments/EXP-061-event-log-fanout-and-replay.md), [EXP-062](../03-experiments/EXP-062-admission-gate-paired-comparison.md), [EXP-063](../03-experiments/EXP-063-redis-gate-failopen-and-paired-rerun.md) |
| D-135 | ✓ 확정 | 계층형 명명과 런타임 설정 audit (상태 기록: 계층형 명명과 설정 audit) | 사용자 요청, 2026-11-23; [ADR-0069](../02-decisions/adr/ADR-0069-layered-naming-and-runtime-configuration.md) |
| D-136 | ✓ 확정 | campaign→admission, cart→order 작은 모듈 통합 | 사용자 요청, 2026-11-24; [ADR-0071](../02-decisions/adr/ADR-0071-merge-small-campaign-cart-modules.md), [Issue #526](https://github.com/Neo1228/ATLAS/issues/526) |
| D-137 | ✓ 확정 | shard 의존성 캐시 소유자 복원 | [ADR-0073](../02-decisions/adr/ADR-0073-ci-dependency-cache-warming.md), [EXP-075](../03-experiments/EXP-075-ci-pipeline-reliability.md), [Issue #600](https://github.com/Neo1228/ATLAS/issues/600) |
| D-138 | ✓ 확정 | main push는 verify만 실행 | [ADR-0073](../02-decisions/adr/ADR-0073-ci-dependency-cache-warming.md), [EXP-075](../03-experiments/EXP-075-ci-pipeline-reliability.md) |
| D-139 | ✓ 확정 | PayPal 테스트 대역을 Sandbox 실측 규칙에 정합 (상태 기록: PayPal 테스트 대역 Sandbox 정합) | [EXP-081](../03-experiments/EXP-081-paypal-double-vs-sandbox.md), [EXP-068](../03-experiments/EXP-068-stage-evidence-map.md) |
| D-140 | ✓ 확정 | Kafka consumer 계약은 테스트 전용 참조 consumer로 검증 | [ADR-0076](../02-decisions/adr/ADR-0076-reference-consumer-in-tests-only.md), [EXP-082](../03-experiments/EXP-082-event-consumer-contract.md) |
| D-141 | ✓ 확정 | Reorder idempotency record 영구 보존 | [ADR-0077](../02-decisions/adr/ADR-0077-keep-reorder-idempotency-records.md), [EXP-083](../03-experiments/EXP-083-reorder-idempotency-retention.md), Q-012, [Issue #620](https://github.com/Neo1228/ATLAS/issues/620) |
| D-142 | ✓ 결정(가정) | 운영자 통제는 V1 Sandbox 한계와 Live gate 11개 | [ADR-0078](../02-decisions/adr/ADR-0078-payout-operator-controls-production-gate.md), [Q-013](../01-requirements/requirements-index.md), [Issue #621](https://github.com/Neo1228/ATLAS/issues/621) |
| D-143 | ✓ 확정 | 단일 값 enum 유지와 문자열 닫힌 집합 재감사 | [EXP-084](../03-experiments/EXP-084-test-redundancy-audit.md), [Issue #622](https://github.com/Neo1228/ATLAS/issues/622) |
| D-144 | ✓ 확정 | 장애 주입 하네스 저장소 반영과 이후 기준 (상태 기록: 장애 주입 하네스 저장소 반영과 기준) | [EXP-085](../03-experiments/EXP-085-fault-injection-repeated.md), [EXP-068](../03-experiments/EXP-068-stage-evidence-map.md) |
| D-145 | ✓ 결정(가정) | Admission K/TTL 운영 값 미정, 민감도만 기록 (상태 기록: K/TTL 운영 값 미정, 민감도 기록) | [Q-003, Q-004](../01-requirements/requirements-index.md#assumptions-and-open-questions), D-025~D-030, [EXP-086](../03-experiments/EXP-086-admission-k-ttl-and-authorize-window.md), [Issue #633](https://github.com/Neo1228/ATLAS/issues/633) |
| D-146 | ✓ 확정 | EXP-085 하네스 추가 근거와 lease PT30S 유지 (상태 기록: EXP-085 근거 추가, lease PT30S 유지) | [EXP-087](../03-experiments/EXP-087-fault-injection-network-disk-multi-app.md), [EXP-085](../03-experiments/EXP-085-fault-injection-repeated.md), [EXP-068](../03-experiments/EXP-068-stage-evidence-map.md) |
| D-147 | ✓ 결정(가정) | PayPal 확정 거절은 (호출, 상태, 이슈) 쌍으로 분류 (상태 기록: 확정 거절 3쌍 분류와 만료 시각 기록) | [Q-004](../01-requirements/requirements-index.md#assumptions-and-open-questions), [ADR-0079](../02-decisions/adr/ADR-0079-paypal-definitive-rejection-and-authorization-expiry.md), [EXP-088](../03-experiments/EXP-088-paypal-definitive-rejection-and-authorization-expiry.md), [Issue #639](https://github.com/Neo1228/ATLAS/issues/639) |
| D-148 | ✓ 확정 | Kafka 중단 relay 무손실 확인, batch 기본 100 | [EXP-089](../03-experiments/EXP-089-kafka-outage-repeated.md), [ADR-0082](../02-decisions/adr/ADR-0082-relay-batch-size-and-producer-log.md), [EXP-072](../03-experiments/EXP-072-kafka-outage-relay.md) [#644](https://github.com/Neo1228/ATLAS/issues/644) |
| D-149 | ✓ 결정(가정) | Admission K 50/ticket TTL PT2M 기본값과 상한 (상태 기록: K 50/TTL PT2M 기본값과 상한) | [ADR-0083](../02-decisions/adr/ADR-0083-admission-operational-values-and-lock-failure.md), [Q-003](../01-requirements/requirements-index.md#assumptions-and-open-questions), [EXP-086](../03-experiments/EXP-086-admission-k-ttl-and-authorize-window.md), [Issue #641](https://github.com/Neo1228/ATLAS/issues/641) |
| D-150 | ✓ 확정 | lock_timeout 5초, 503 매핑, tombstone 보존, live ticket 1개 (상태 기록: lock_timeout 5초, 503 매핑, tombstone, live ticket 결정) | [ADR-0083](../02-decisions/adr/ADR-0083-admission-operational-values-and-lock-failure.md), [EXP-090](../03-experiments/EXP-090-admission-lock-failure-and-tombstone-size.md), [Issue #641](https://github.com/Neo1228/ATLAS/issues/641) |
| D-151 | ✓ 결정(가정) | checkout 10분 유지와 AUTHORIZE→capture p50/95/99 목표 (상태 기록: checkout 10분, AUTHORIZE→capture 2/5/10초) | [ADR-0084](../02-decisions/adr/ADR-0084-checkout-ttl-authorize-slo-and-load-contract.md), [Q-004](../01-requirements/requirements-index.md#assumptions-and-open-questions), [EXP-086](../03-experiments/EXP-086-admission-k-ttl-and-authorize-window.md) |
| D-152 | ✓ 결정(가정) | 단일 노드 데모 부하 계약 목표 | [ADR-0084](../02-decisions/adr/ADR-0084-checkout-ttl-authorize-slo-and-load-contract.md), [Q-008](../01-requirements/requirements-index.md#assumptions-and-open-questions) |
| D-153 | ✓ 확정 | V1 재고는 채널 구분 없는 공유 pool, 할당 미적용 | [ADR-0085](../02-decisions/adr/ADR-0085-v1-scope-channel-operator-and-payout-decisions.md), [Q-002](../01-requirements/requirements-index.md#assumptions-and-open-questions) |
| D-154 | ✓ 확정 | V1 운영자 role 단일 계정과 constant-time 범위 (상태 기록: V1 운영자 role 단일 계정, constant-time 범위 분리) | [ADR-0085](../02-decisions/adr/ADR-0085-v1-scope-channel-operator-and-payout-decisions.md), [Q-007](../01-requirements/requirements-index.md#assumptions-and-open-questions), [ADR-0078](../02-decisions/adr/ADR-0078-payout-operator-controls-production-gate.md) |
| D-155 | ✓ 결정(가정) | V1 잔여 범위 cut-line과 반품·검수 기한 (상태 기록: V1 잔여 범위 cut-line, 반품 7일, 검수 5영업일) | [ADR-0085](../02-decisions/adr/ADR-0085-v1-scope-channel-operator-and-payout-decisions.md), [Q-010](../01-requirements/requirements-index.md#assumptions-and-open-questions) |
| D-156 | ✓ 결정(가정) | V1 지급은 Seller 요청만, Live 정책은 가정 | [ADR-0085](../02-decisions/adr/ADR-0085-v1-scope-channel-operator-and-payout-decisions.md), [Q-013](../01-requirements/requirements-index.md#assumptions-and-open-questions), [ADR-0078](../02-decisions/adr/ADR-0078-payout-operator-controls-production-gate.md) |
| D-157 | ✓ 확정 | relay chunk 분할 전송과 consumer aggregateVersion 단조 증가 (상태 기록: relay chunk 분할 전송, consumer aggregateVersion 단조 증가) | [ADR-0086](../02-decisions/adr/ADR-0086-relay-chunked-send-for-first-delivery-order.md), [ADR-0087](../02-decisions/adr/ADR-0087-consumer-contract-first-delivery-order-and-rebalance.md), [EXP-091](../03-experiments/EXP-091-kafka-first-delivery-order.md), [#644](https://github.com/Neo1228/ATLAS/issues/644) |
| D-158 | ✓ 확정 | Admission 종료 ticket 정리와 구매자별 live ticket 1개 | [ADR-0088](../02-decisions/adr/ADR-0088-admission-tombstone-purge-and-live-ticket-limit.md), [EXP-092](../03-experiments/EXP-092-admission-tombstone-purge-and-live-ticket.md), [Q-003](../01-requirements/requirements-index.md#assumptions-and-open-questions), [Issue #648](https://github.com/Neo1228/ATLAS/issues/648) |
| D-159 | ✓ 결정(가정) | 반품 7일·검수 5영업일 기한과 초과 표시 (상태 기록: 반품 7일, 검수 5영업일, 초과 표시) | [ADR-0089](../02-decisions/adr/ADR-0089-return-window-and-inspection-deadline.md), [ADR-0085](../02-decisions/adr/ADR-0085-v1-scope-channel-operator-and-payout-decisions.md), [Q-010](../01-requirements/requirements-index.md#assumptions-and-open-questions), [EXP-093](../03-experiments/EXP-093-return-window-and-inspection-deadline.md), [Issue #649](https://github.com/Neo1228/ATLAS/issues/649) |
| D-160 | ✓ 결정(가정) | PayPal 확정 거절 3규칙,만료 시각 조건,void 미처리 | [ADR-0090](../02-decisions/adr/ADR-0090-paypal-rejection-rules-sandbox-evidence-and-expiry-guard.md), [ADR-0079](../02-decisions/adr/ADR-0079-paypal-definitive-rejection-and-authorization-expiry.md), [EXP-094](../03-experiments/EXP-094-paypal-sandbox-rejection-rules-and-authorization-webhooks.md), [Q-004](../01-requirements/requirements-index.md#assumptions-and-open-questions), [Issue #650](https://github.com/Neo1228/ATLAS/issues/650) |
| D-161 | 대체됨, D-164 | 남은 장애 칸 하네스, lease·DNS 기본값 유지 (상태 기록: D-164, 잔여 장애 칸 하네스, 기본값 유지) | [EXP-095](../03-experiments/EXP-095-fault-injection-deep-cells.md), [EXP-087](../03-experiments/EXP-087-fault-injection-network-disk-multi-app.md), D-146 |
| D-162 | ✓ 확정 | 지급 운영자 사람별 account와 maker-checker DB 강제 (상태 기록: 사람별 account와 maker-checker DB trigger, 동시 승인 1건) | [ADR-0092](../02-decisions/adr/ADR-0092-payout-operator-person-identity-and-maker-checker.md), [EXP-096](../03-experiments/EXP-096-operator-identity-maker-checker.md), [Q-007, Q-013](../01-requirements/requirements-index.md#assumptions-and-open-questions) |
| D-163 | ✓ 결정(가정) | CI 변경 유지와 429 건수 3→6 정정 (상태 기록: CI 변경 유지, 429 3→6 정정) | [EXP-097](../03-experiments/EXP-097-ci-observation.md), [ADR-0073](../02-decisions/adr/ADR-0073-ci-dependency-cache-warming.md), D-137, D-138, [EXP-074](../03-experiments/EXP-074-slow-test-forensics.md), [EXP-075](../03-experiments/EXP-075-ci-pipeline-reliability.md) |
| D-164 | ✓ 결정(가정) | 남은 장애 칸 131회 종결, lease/DNS 기본값 유지 | [EXP-095](../03-experiments/EXP-095-fault-injection-deep-cells.md), [EXP-087](../03-experiments/EXP-087-fault-injection-network-disk-multi-app.md), D-161 |
| D-166 | ✓ 결정(가정) | RedisStockAdmissionControlTest timeout만 30초 (상태 기록: 테스트 timeout 30초, 운영 기본값 유지) | [EXP-099](../03-experiments/EXP-099-redis-admission-control-test-flake.md), [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md), [EXP-063](../03-experiments/EXP-063-redis-gate-failopen-and-paired-rerun.md) |
| D-167 | ✓ 결정(가정) | 첫 전달 순서 수정 유지와 덩어리 상수 불변 (상태 기록: 첫 전달 순서 수정 유지, 덩어리 상수 불변) | [EXP-100](../03-experiments/EXP-100-kafka-first-delivery-fix-real-stack.md), [EXP-091](../03-experiments/EXP-091-kafka-first-delivery-order.md), [ADR-0086](../02-decisions/adr/ADR-0086-relay-chunked-send-for-first-delivery-order.md) |
| D-169 | ✓ 확정 | Sandbox 지급 E2E와 운영자 MFA/4-eyes DB 강제 (상태 기록: Sandbox 지급 E2E, MFA 세션/4-eyes DB 강제) | [EXP-102](../03-experiments/EXP-102-payout-sandbox-e2e-and-q013-closure.md), [ADR-0094](../02-decisions/adr/ADR-0094-payout-mfa-session-and-resolution-controls.md), [ADR-0078](../02-decisions/adr/ADR-0078-payout-operator-controls-production-gate.md), [Q-013](../01-requirements/requirements-index.md), [Issue #671](https://github.com/Neo1228/ATLAS/issues/671) |
| D-170 | ✓ 확정 | Balance report ID 규칙 Sandbox 교차 검증과 LG-1 분리 (상태 기록: Balance report ID 규칙 Sandbox 검증, LG-1 분리) | [Q-006](../01-requirements/requirements-index.md), [ADR-0095](../02-decisions/adr/ADR-0095-balance-report-id-crosswalk-evidence-and-live-gate.md), [EXP-103](../03-experiments/EXP-103-balance-report-id-crosswalk-real-sandbox.md), [D-087](decision-log.md) |
| D-171 | ✓ 결정(가정) | EXP-095 잔여 장애 칸 종결, lease PT30S 유지 | [EXP-104](../03-experiments/EXP-104-fault-injection-closeout.md), [EXP-095](../03-experiments/EXP-095-fault-injection-deep-cells.md), [EXP-099](../03-experiments/EXP-099-redis-admission-control-test-flake.md), [Issue #669](https://github.com/Neo1228/ATLAS/issues/669), [Issue #667](https://github.com/Neo1228/ATLAS/issues/667), [Issue #688](https://github.com/Neo1228/ATLAS/issues/688), [Issue #702](https://github.com/Neo1228/ATLAS/issues/702) |
| D-172 | ✓ 확정 | EXP-081~100 공백 19항목 종결과 모호어 제거 | [EXP-105](../03-experiments/EXP-105-experiment-gap-closeout.md) |
| D-173 | ✓ 확정 | provider 환불 실패 뒤 새 환불 키 생성 | [EXP-093](../03-experiments/EXP-093-return-window-and-inspection-deadline.md) |
| D-174 | ✓ 결정(가정) | 복구 worker 풀,스레드,timeout 변경 미실시 | [EXP-106](../03-experiments/EXP-106-scheduler-hikari-pool-starvation.md), [#693](https://github.com/Neo1228/ATLAS/issues/693) |
| D-175 | ✓ 결정(가정) | Spring Batch 미도입 | [ADR-0096](../02-decisions/adr/ADR-0096-do-not-adopt-spring-batch.md), [EXP-107](../03-experiments/EXP-107-balance-report-import-scale.md), [Issue #689](https://github.com/Neo1228/ATLAS/issues/689) |
| D-176 | ✓ 결정(가정) | PayPal 호출 bulkhead 옵트인 | [ADR-0098](../02-decisions/adr/ADR-0098-paypal-call-bulkhead-opt-in.md), [EXP-108](../03-experiments/EXP-108-dependency-slowness-thread-saturation.md) |
| D-177 | ✓ 결정(가정) | 위치 호출 bulkhead 옵트인, breaker·적응형 미도입 | [ADR-0099](../02-decisions/adr/ADR-0099-location-call-bulkhead-opt-in.md), [EXP-109](../03-experiments/EXP-109-resilience-reapproach.md), [#706](https://github.com/Neo1228/ATLAS/issues/706) |
| D-178 | ✓ 결정(가정) | 복구 worker 자원 변경 미실시, 깨끗한 window 재확인 | [EXP-110](../03-experiments/EXP-110-recovery-worker-pool-clean-rerun.md), [#703](https://github.com/Neo1228/ATLAS/issues/703) [0.947, 1.027](CPU 과부하 1600) |
| D-179 | ✓ 결정(가정) | 원장 추가 전용·분개 균형 DB guard 기본 켜짐 | [ADR-0100](../02-decisions/adr/ADR-0100-settlement-ledger-guards.md), [EXP-111](../03-experiments/EXP-111-ledger-integrity-durability.md) |
| D-180 | ✓ 결정(가정) | 폴링 질의 부분 index 2개와 환불 교착 수정 | [EXP-112](../03-experiments/EXP-112-queue-wakeup-lock-crossdb-alternatives.md), [ADR-0101](../02-decisions/adr/ADR-0101-queue-poll-partial-indexes-and-keep-queue-layout.md), [#715](https://github.com/Neo1228/ATLAS/issues/715) |
| D-181 | ✓ 결정(가정) | 인증 메일은 같은 transaction 알림 outbox 기본 | [ADR-0102](../02-decisions/adr/ADR-0102-account-notification-outbox-and-audit-stream.md), [EXP-113](../03-experiments/EXP-113-account-notification-delivery-and-audit-stream.md), #718 |
| D-182 | ✓ 결정(가정) | 판매자 정산 조회 투영·덮는 index 미도입 | [ADR-0103](../02-decisions/adr/ADR-0103-eda-read-projection-deferred-event-contract-and-signals.md), [EXP-114](../03-experiments/EXP-114-seller-statement-projection-and-transition-signals.md) |
| D-183 | ✓ 결정(가정) | 판매자 잔액은 마감 행+꼬리, 정산서 기간 bounded | [ADR-0104](../02-decisions/adr/ADR-0104-seller-balance-checkpoint-and-bounded-statement-reads.md), [EXP-115](../03-experiments/EXP-115-seller-ledger-scale-hardening-and-growth-table-sweep.md), #723, #727 |
| D-184 | ✓ 결정(가정) | 감사·이벤트 테이블 8개 추가 전용 guard | [ADR-0105](../02-decisions/adr/ADR-0105-audit-table-append-only-guards.md), [EXP-116](../03-experiments/EXP-116-audit-table-append-only-guards.md), [#720](https://github.com/Neo1228/ATLAS/issues/720) |
| D-185 | ✓ 결정(가정) | 결제 복구는 24시간 window 종료와 버려진 claim 계수 | [ADR-0106](../02-decisions/adr/ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md), [EXP-117](../03-experiments/EXP-117-distributed-upgrade-candidates-reproduction.md), #729 |
| D-186 | ✓ 결정(가정) | 다중 인스턴스 공유 상태는 DB 문장,행 잠금,lease fence | [ADR-0107](../02-decisions/adr/ADR-0107-multi-instance-shared-state-guards.md), [EXP-118](../03-experiments/EXP-118-multi-instance-assumption-audit.md), [#730](https://github.com/Neo1228/ATLAS/issues/730) |
| D-187 | ✓ 결정(가정) | PayPal 환불 Request-Id 재사용 30일 한도 | [ADR-0108](../02-decisions/adr/ADR-0108-paypal-request-id-reuse-limit.md), [EXP-119](../03-experiments/EXP-119-paypal-request-id-retention.md), [#735](https://github.com/Neo1228/ATLAS/issues/735) |
| D-188 | ✓ 결정(가정) | 대화형 쇼핑 비서와 n-gram 상품 검색 | [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md), [EXP-120](../03-experiments/EXP-120-shopping-assistant-search-and-tool-safety.md), [#736](https://github.com/Neo1228/ATLAS/issues/736) |
| D-189 | ✓ 결정(가정) | 판매자 반품 권고는 결정 규칙, LLM 층 옵트인 | [ADR-0110](../02-decisions/adr/ADR-0110-seller-return-refund-recommendation.md), [EXP-121](../03-experiments/EXP-121-seller-return-refund-recommendation.md), [#737](https://github.com/Neo1228/ATLAS/issues/737) |
| D-190 | ✓ 결정(가정) | 내부 서비스 토큰은 컨트롤러 경로 판정과 기본 거부 | [#738](https://github.com/Neo1228/ATLAS/issues/738), `InternalApiTokenPathBypassTest`, `InventoryLocationTokenPathBypassTest`, `ApiSecurityConfigurationTest` |
| D-191 | ✓ 결정(가정) | Provider 시작 환불·capture 역전은 기존 환불 분개 | [ADR-0111](../02-decisions/adr/ADR-0111-provider-originated-refunds-and-disputes.md), [#741](https://github.com/Neo1228/ATLAS/issues/741) |
| D-192 | ✓ 결정(가정) | 정지,폐쇄 Seller의 판매,결제 제출,지급 송금 차단 | [ADR-0112](../02-decisions/adr/ADR-0112-seller-suspension-stops-sales-and-holds-payouts.md), [Issue #740](https://github.com/Neo1228/ATLAS/issues/740) |
| D-193 | ✓ 결정(가정) | Buyer 미결 checkout 1건·예약 수량 50개 제한 | [ADR-0113](../02-decisions/adr/ADR-0113-buyer-checkout-hold-limits.md), [Issue #739](https://github.com/Neo1228/ATLAS/issues/739) |
| D-194 | ✓ 결정(가정) | 실제 모델 도구 루프 결함의 서버 차단 | [ADR-0114](../02-decisions/adr/ADR-0114-live-model-findings-tool-loop-and-review-switch.md), [EXP-122](../03-experiments/EXP-122-local-qwen-live-model-evaluation.md), [Issue #752](https://github.com/Neo1228/ATLAS/issues/752) |
| D-195 | ✓ 결정(가정) | 상품 검색은 빈도 낮은 n-gram 후보만 probe | [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md), [EXP-123](../03-experiments/EXP-123-product-search-candidate-pruning-at-scale.md), [Issue #759](https://github.com/Neo1228/ATLAS/issues/759) |
| D-196 | ✓ 결정(가정) | 분쟁 중 송금 보류·30일 초과 환불 운영자 종료 | [ADR-0115](../02-decisions/adr/ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md), [#757](https://github.com/Neo1228/ATLAS/issues/757) |
| D-197 | 대체됨, D-207 | LLM 모듈 이름을 atlas-ai·atlas-agent로 변경 (상태 기록: ✓ 결정(가정), [D-207](decision-log.md)이 두 모듈을 atlas-ai 하나로 통합해 대체) | [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md), [#761](https://github.com/Neo1228/ATLAS/issues/761) [Langfuse](https://langfuse.com/resources/engineering/llm-gateway) |
| D-198 | ✓ 결정(가정) | 차지백 승소 재입금과 환불 경로 잠금 순서 | [ADR-0116](../02-decisions/adr/ADR-0116-chargeback-credit-back-refund-race-and-dispute-hold-read-cost.md), [#766](https://github.com/Neo1228/ATLAS/issues/766) |
| D-199 | ✓ 결정(가정) | 쇼핑 비서 응답 언어 고정과 변경 주장 대체 | [ADR-0114](../02-decisions/adr/ADR-0114-live-model-findings-tool-loop-and-review-switch.md), [EXP-124](../03-experiments/EXP-124-assistant-reply-language-without-extra-generation.md), [Issue #764](https://github.com/Neo1228/ATLAS/issues/764), [Issue #773](https://github.com/Neo1228/ATLAS/issues/773) |
| D-200 | ✓ 결정(가정) | 한국어 담기 요청 보정 미도입 | [ADR-0114](../02-decisions/adr/ADR-0114-live-model-findings-tool-loop-and-review-switch.md) 결정 10, [EXP-125](../03-experiments/EXP-125-assistant-korean-add-request-repair.md), [#775](https://github.com/Neo1228/ATLAS/issues/775) |
| D-201 | ✓ 결정(가정) | 변경 도구 성공 차례에 DB 변경 줄 부착 | [ADR-0114](../02-decisions/adr/ADR-0114-live-model-findings-tool-loop-and-review-switch.md) 결정 11, [EXP-125](../03-experiments/EXP-125-assistant-korean-add-request-repair.md), [#779](https://github.com/Neo1228/ATLAS/issues/779) |
| D-202 | ✓ 결정(가정) | 상품 검색 상위 limit 조기 종료 단계 | [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md) 결정 1, [EXP-126](../03-experiments/EXP-126-product-search-common-gram-top-tier.md), #784 |
| D-204 | ✓ 결정(가정) | 실제 모델 재실행 일치 확인은 끝 상태·도구 기준 | [EXP-122](../03-experiments/EXP-122-local-qwen-live-model-evaluation.md) 재실행 일치 확인, [EXP-124](../03-experiments/EXP-124-assistant-reply-language-without-extra-generation.md), [#781](https://github.com/Neo1228/ATLAS/issues/781) |
| D-205 | ✓ 결정(가정) | 보류 지급은 송금 시도 한도 미소비 | [ADR-0118](../02-decisions/adr/ADR-0118-payout-hold-does-not-consume-dispatch-attempts.md), `HeldPayoutReleaseIntegrationTest`, [#785](https://github.com/Neo1228/ATLAS/issues/785) |
| D-203 | ✓ 결정(가정) | 다중 계정 재고 독점 방지 SKU hold 예산 | [ADR-0117](../02-decisions/adr/ADR-0117-sku-unpaid-hold-budget-across-accounts.md), [EXP-127](../03-experiments/EXP-127-multi-account-low-stock-hoarding-mitigations.md), #783 |
| D-206 | ✓ 결정(가정) | 운영자 requeue는 나이 기준 시각 불변, 한도 도달 409 | [ADR-0118](../02-decisions/adr/ADR-0118-payout-hold-does-not-consume-dispatch-attempts.md) 결정 7, [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md), `HeldPayoutReleaseIntegrationTest`, [#787](https://github.com/Neo1228/ATLAS/issues/787) |
| D-207 | ✓ 결정(가정) | AI 모듈 두 개를 atlas-ai 하나로 통합 | [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md), [ADR-0110](../02-decisions/adr/ADR-0110-seller-return-refund-recommendation.md) 결정 5, [ADR-0114](../02-decisions/adr/ADR-0114-live-model-findings-tool-loop-and-review-switch.md), D-197, `ModuleBoundaryTest`, [#793](https://github.com/Neo1228/ATLAS/issues/793) |
| D-208 | ✓ 결정(가정) | PayPal Transaction Search 읽기 대조와 facts 비교 | [ADR-0119](../02-decisions/adr/ADR-0119-provider-truth-reconciliation-and-pull.md), [EXP-128](../03-experiments/EXP-128-paypal-transaction-and-webhook-pull-reconciliation.md), [#797](https://github.com/Neo1228/ATLAS/issues/797) |
| D-209 | ✓ 결정(가정) | 누락 dispute/refund webhook은 pull로 복구 | [ADR-0119](../02-decisions/adr/ADR-0119-provider-truth-reconciliation-and-pull.md), [EXP-128](../03-experiments/EXP-128-paypal-transaction-and-webhook-pull-reconciliation.md), [#797](https://github.com/Neo1228/ATLAS/issues/797) |
| D-210 | ✓ 결정(가정) | provider phase는 DB-clock claim으로 인스턴스 간 1회 | [ADR-0120](../02-decisions/adr/ADR-0120-provider-phase-claims-across-instances.md), [EXP-129](../03-experiments/EXP-129-payment-provider-phase-claim-multi-instance.md), [#795](https://github.com/Neo1228/ATLAS/issues/795) |
| D-211 | ✓ 결정(가정) | 운영 HTTP SLO 99.9%/30일과 복구 목표 | [ADR-0121](../02-decisions/adr/ADR-0121-ops-resilience-slos-and-recovery.md), [EXP-130](../03-experiments/EXP-130-ops-resilience.md), [운영 절차](../operations-guide.md#운영-경보복제-장애-조치원격-pitr-훈련), [#796](https://github.com/Neo1228/ATLAS/issues/796) |
| D-213 | ✓ 결정(가정) | 정산서 병렬 조회 유지, 판정 기준 미달 | [ADR-0123](../02-decisions/adr/ADR-0123-seller-statement-parallel-query-kept.md), [EXP-137](../03-experiments/EXP-137-statement-parallel-query-vs-writes.md), [#817](https://github.com/Neo1228/ATLAS/issues/817) |
| D-216 | ✗ 기각 | pgvector 의미 검색 미채택, n-gram 유지 | [ADR-0126](../02-decisions/adr/ADR-0126-pgvector-semantic-search-rejection.md), [EXP-140](../03-experiments/EXP-140-pgvector-semantic-search-cost-without-embedding-provider.md), [#818](https://github.com/Neo1228/ATLAS/issues/818) |
| D-214 | ✓ 결정(가정) | 인기 상품 admission queue와 대기 길이 TTL 제한 | [ADR-0124](../02-decisions/adr/ADR-0124-hot-sku-admission-queue-and-waiting-ux.md), [EXP-138](../03-experiments/EXP-138-hot-sku-admission-queue-and-waiting-ux.md), [#819](https://github.com/Neo1228/ATLAS/issues/819) |
| D-217 | ✓ 결정(가정) | 설정 키 relaxed binding 배선과 내부 env 상수화 | [ADR-0127](../02-decisions/adr/ADR-0127-config-keys-must-reach-settings-and-internal-values-are-constants.md), [#821](https://github.com/Neo1228/ATLAS/issues/821) |
| D-215 | ✓ 결정(가정) | 공개 검색 1초 공유 캐시 allowlist | [ADR-0125](../02-decisions/adr/ADR-0125-public-search-shared-cache.md), [EXP-139](../03-experiments/EXP-139-flash-sale-catalog-read-path.md) [#820](https://github.com/Neo1228/ATLAS/issues/820) |
| D-218 | ✗ 기각 | 인기 상품 2,000/s 한계는 재고 행이 아니라 앱 CPU, 버킷·배치와 queue 미채택 | [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md), [EXP-145](../03-experiments/EXP-145-hot-sku-precheck-2000-baseline.md), [#803](https://github.com/Neo1228/ATLAS/issues/803) |
| D-219 | ✓ 확정 | 예약 생성 202와 workflow polling 계약 | [ADR-0129](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md), [#963](https://github.com/Neo1228/ATLAS/issues/963) |
| D-220 | ✓ 확정 | 온라인 마이그레이션 안전성: 직접 lint 채택, Flyway 트랜잭션 밖 실행, NOT VALID/VALIDATE, lock_timeout, V10 전진 수정 | [ADR-0166](../02-decisions/adr/ADR-0166-online-migration-lock-safety.md), [EXP-188](../03-experiments/EXP-188-online-migration-lock-safety.md), [#1233](https://github.com/Neo1228/ATLAS/issues/1233) |
| D-221 | ✓ 결정(가정) | 정산 조회 투영 옵트인 도입(기본 꺼짐): 가정 규모(200만 행, 50건/s)에서 H4b clean 쌍 5개 쓰기 p50 비 중앙값 0.997, 최대 1.103, H1 k6 p95 3.5~14.1 ms, 재실행 3차 1창(항목 1,000만 행, 조회 200건/s, CFS quota 있음)에서 H1 반증이 성립해 ✗로 환원했다가 2창(투영 JVM과 DB 포함 CFS quota 제거)의 CLEAN steady 3개 k6 p95 3.70~7.46 ms, lag p99 화면 값 0.41 s 이하, 정합 drift 0으로 ✓ 복귀, 재실행 4차(#1261)의 항목 1,000만 행과 조회 50건/s 4 run k6 p95 4.92 ms 이하, 항목 200만 행과 조회 200건/s 4 run 2.97 ms 이하(lag p99 0.25 s 이하, 불일치와 drift 0)로 반증 0건이라 상태 유지, 행 수와 조회 rate 요인 분리 이행, 재검토 조건: CFS quota 재도입 또는 항목 1,000만 행과 조회 200건/s 초과 시 CLEAN steady 3개 이상에서 H1(k6 p95 20 ms 이하), H2(lag p99 5 s 이하) 어느 하나라도 반증이면 ✗, ADR-0103 결정 1의 A3 기각을 대체(A1, A2, A4 기각 유지) | [ADR-0167](../02-decisions/adr/ADR-0167-settlement-projection-event-driven.md), [EXP-189](../03-experiments/EXP-189-settlement-projection-distributed.md), [#1250](https://github.com/Neo1228/ATLAS/issues/1250) |
| D-222 | ✗ 기각 | 상품 검색 저장소의 기본 경로 전환: 세 후보 모두 검색 p95 100 ms 초과(후보 C(OpenSearch 단일 노드) 100건/s 149~873 ms), 현행 PostgreSQL 검색 유지 철회(검색 동시 부하에서 쓰기 API p95 25.5 ms에서 4.3~4.7 s), 후보 C(OpenSearch 단일 노드)를 후속 후보로 지정, 재검토 조건 ① 충족(#1255 교정 환경 재실행: C 100건/s p95 18.8, 15.9, 14.8 ms, 나머지 조건과 burst 3배 H2 ✗ 유지로 `✗` 유지; #1257: 관련도 조건 충족(C1 설정, 라벨 nDCG@5 0.7776, 집합 일치 47/64로 비동치 한계 확정), replay H6 ✗(103.5초 대 전체 스캔 42.4초), 전환 `✗` 유지; #1259 공정 대안 비교(같은 데이터, 검색 100건/s와 쓰기 100건/s 동시): 별도 풀 A-P 검색 p95 2,700.9~2,927.1 ms, SQL 축소 A-S 4,388.1~4,551.0 ms(DB 단 속도비 1.04배, 결과 동일 64/64), streaming replica A-R 2,608.6~2,845.1 ms와 `replay_lag` p99 14.5~28.3 s로 내부 개선 3종 모두 ✗, C는 검색 p95 19.5~60.5 ms(2~5회차)이나 쓰기 p95가 W0 대비 1.4~5.6배라 쓰기 10% 규칙 ✗, 현행 기각과 C 후속 지정 유지, 재검토 조건에 쓰기 영향 조건 추가; #1261 검색 전용 JVM 구성(`search-only` 역할 기본 꺼짐, SPLIT 3 run): 검색 1회차 p95 292.5 ms와 쓰기 p95 10.7, 8.8, 11.2 ms 대 기준 8.4 ms로 ✗, refresh 5초, translog `async`, 워밍업 시간은 서로 분리 안 됨, JVM 분리 효과 관측 0.1 ms, 기준선을 후보 C 가동 상태의 검색 0건/s run으로 갱신, 전환 `✗` 유지) | [ADR-0168](../02-decisions/adr/ADR-0168-catalog-search-read-model-event-sync.md), [EXP-190](../03-experiments/EXP-190-catalog-search-read-model.md), [#1251](https://github.com/Neo1228/ATLAS/issues/1251) |
| D-223 | ✗ 기각 | 알림·감사 Kafka consumer group 기본 경로 승격: 재실행 3차(이슈 #1257)에서 같은 도착률(알림 130건/s + 감사 100건/s) DB worker baseline 3 run p99 0.14~0.16초 대 Kafka peak 0.38초로 둘 다 10초 이하(지연 동등), 알림 1,000건당 JVM CPU 합 Kafka 11.3 대 DB worker 2.6~4.8 core-초와 probe p99 79.3 ms 대 15.6~49.6 ms는 Kafka가 높고, 같은 창 thread 3, 6, 12의 처리율 213, 316, 455건/s(효율 0.74, 0.53)로 2차의 산식 101%는 한 점 우연이라 H5 ✓ → ✗ 정정, burst lag 0까지 42.2초(2차)는 충족 유지, 승격 재논의 조건 불충족, 재검토 조건: 같은 창에서 효율 0.8 이상 또는 Kafka JVM CPU 합이 DB worker 이하(감사 소비 비용을 뺀 비교 포함), 옵트인(기본 꺼짐) 유지, 재실행 4차(#1259 1창)에서 DB worker 근거(341건/s, ρ 0.38)는 batch 500, poll 100 ms 설정 한정이고 출하 기본값(batch 20, poll 1초)은 μ 31.8~33.4건/s, ρ 4.1로 알림 130건/s 처리 불가, 감사 제외 비교는 재실행 5차(#1261 같은 창)에서 T2 감사 제외 2 run x 10.32, 6.06 대 DB worker 5.04 core-초/1,000건으로 불충족(감사 몫 3.6~43.4%, 부분 원인), 지연 동등(p99 0.25~0.48초 대 0.19초), probe p99 Kafka 48.5~50.5 ms 대 37.7 ms, T2 relaykill 중복 메일 0건(n=1), 같은 도착률 다중 DB 변형 K-DB(consumer 전용 PostgreSQL)에서 중복 메일 0건, p99 1.08~1.38초이나 DB worker 대비 지연과 CPU 이점 근거 0건이라 승격 ✗ 유지(소유권 분리가 Kafka 정당화 근거로 한정, 1~2 run) | [ADR-0169](../02-decisions/adr/ADR-0169-notification-kafka-consumer-group.md), [EXP-191](../03-experiments/EXP-191-notification-consumer-group-inbox.md), [#1252](https://github.com/Neo1228/ATLAS/issues/1252), [#1255](https://github.com/Neo1228/ATLAS/issues/1255), [#1257](https://github.com/Neo1228/ATLAS/issues/1257), [#1259](https://github.com/Neo1228/ATLAS/issues/1259) |
| D-224 | ✓ 결정(가정) | saga 패턴 3 broker 재판정: ADR-0163 결정 4(DB 오케스트레이션) 유지. clean 창 재측정(#1255, 32 run)에서 choreography X7r, X6 notify 중복 1,128~1,145건(key 무관, c0 1,128~1,149건), burst stuck (c) 2/3 run, (d) 1/2 run이고 (a) 0건, outbox+inbox X3 stuck 520은 3 run 재현 0건(부하 포화로 판단), key=orderId는 (d)의 필수 조건(d0 3/2/3건 대 d 0건), C1은 reservation만 성립. 교정 환경 재실행(#1255, 18 run)은 burst에서 (c)의 p95가 (a)보다 짧아 개정 후보로 올렸으나 #1259 재실행(61 run)에서 철회: 포화 처리율 μ (a) 109.4/104.1, (c) 233.5, (c2) 222.2/150.9, (d) 255.5 saga/s라 앞 burst 300/s의 (a)는 ρ 2.7(포화)이었고, 같은 ρ=0.5 Poisson 도착에서 p95는 (a) 0.092~0.097 s, (c) 0.510~0.570 s, (c2) 0.465~1.303 s로 (a)가 최단. inbox와 notify 자연 키를 넣은 (c2)는 X6, X7r, X3, X9 16 run 모두 중복 0, stuck 0((c) 대조 4 run 중복 1,129~1,141건)이나 X3 `T_conv` p95가 (a)의 2.89배라 규칙 2 불성립, 결정 4 유지. (d) X3 교정 환경 누적 6 run stuck 0, (d0) X7r 중복 3/4 run 대 (d) 0/4 run(Fisher 양측 p=0.143). payment와 ledger를 같은 DB로 합친 변형은 transaction 약 15% 감소, 복구 시간 차이 0건이고 보상이 필요한 경계는 reserve와 capture 사이. 재검토 조건: (c2)가 같은 ρ=0.5에서 지연 p95 (a)의 0.5배 이하이고 X3, X9 `T_conv` p95가 (a)의 1.5배 이내(`session.timeout.ms` 단축 시험 선행)이며 위반 0건이면 결정 4 개정 안건 | [ADR-0170](../02-decisions/adr/ADR-0170-saga-pattern-recheck-3broker.md), [EXP-192](../03-experiments/EXP-192-choreography-3broker-recheck.md), [#1253](https://github.com/Neo1228/ATLAS/issues/1253), [#1255](https://github.com/Neo1228/ATLAS/issues/1255) |
| D-225 | ✓ 확정 | 실제 구매 여정 기반 부하 시나리오: 장바구니 추가 세션의 6%, 체크아웃 시도 장바구니 추가의 25%, 쓰기 직후 read-after-write 검증 | [ADR-0044](../02-decisions/adr/ADR-0044-journey-based-load-scenarios.md), [#346](https://github.com/Neo1228/ATLAS/issues/346) |
| D-226 | ✓ 확정 | Backend CI를 `changes`, `verify`, `app-tests`(4 shard), `backend` 판정 4단계로 분할, `docs/`와 Markdown 전용 PR은 Java 검사 생략 | [ADR-0070](../02-decisions/adr/ADR-0070-parallel-backend-ci.md), [EXP-030](../03-experiments/EXP-030-ci-build-duration.md), [#501](https://github.com/Neo1228/ATLAS/issues/501) |
| D-227 | ✓ 확정 | 인프라 목록 조사 결과 기록과 저장소 반입 기준: 일회성 하네스는 로컬 보관, 재현 절차는 문서에 기록 | [ADR-0072](../02-decisions/adr/ADR-0072-infrastructure-inventory-and-assumptions.md), [EXP-064](../03-experiments/EXP-064-location-fault-convergence.md), [EXP-066](../03-experiments/EXP-066-db-outage-convergence.md) |
| D-228 | ✓ 확정 | shard 가중치를 최근 성공 30회 실행의 클래스별 평균으로 생성, 갱신은 보고서 확인 뒤 수동 `--write`와 일반 PR(자동 커밋 워크플로 없음) | [ADR-0074](../02-decisions/adr/ADR-0074-shard-weights-from-recent-runs.md), [#599](https://github.com/Neo1228/ATLAS/issues/599), [EXP-076](../03-experiments/EXP-076-shard-balance.md), [EXP-069](../03-experiments/EXP-069-ci-shard-imbalance.md) |
| D-229 | ✓ 확정 | 독립 결제 서비스 미생성, `atlas-payment` 모듈 경계 유지, 재검토 조건은 ADR 본문 | [ADR-0075](../02-decisions/adr/ADR-0075-keep-payment-in-process.md), [EXP-050](../03-experiments/EXP-050-toxiproxy-postgres-fault-probe.md), [EXP-068](../03-experiments/EXP-068-stage-evidence-map.md) |
| D-230 | ✓ 확정 | outbox 테이블별 autovacuum과 이벤트·감사 파티션 보류(운영 비율 미확보, 전역 기본값 유지, DDL 변경 0건) | [ADR-0128](../02-decisions/adr/ADR-0128-outbox-autovacuum-and-partition-decision.md), [#970](https://github.com/Neo1228/ATLAS/issues/970), [EXP-147](../03-experiments/EXP-147-outbox-bloat-retention-60m.md) |
| D-231 | ✓ 확정 | claim 거절 보상은 원격 workflow 영구 종결과 모든 location 해제 뒤에만 시작, finalizer lease owner fencing | [ADR-0130](../02-decisions/adr/ADR-0130-checkout-claim-rejection-compensation-and-finalizer-fencing.md), [#1032](https://github.com/Neo1228/ATLAS/issues/1032) |
| D-232 | ✓ 확정 | relay poison 이벤트는 운영자 `quarantine-next`로 격리·재전송, 자동 skip과 cursor 재설정 미도입 | [ADR-0131](../02-decisions/adr/ADR-0131-reservation-event-quarantine.md), [#1051](https://github.com/Neo1228/ATLAS/issues/1051) |
| D-233 | ✓ 확정 | 우리 환불과 provider 조정이 `payment_attempt` 행 잠금을 공유해 capture 잔액 검사 직렬화 | [ADR-0133](../02-decisions/adr/ADR-0133-refund-and-provider-adjustment-shared-lock.md), [#1053](https://github.com/Neo1228/ATLAS/issues/1053) |
| D-234 | ✓ 확정 | 읽기 전용 scanner가 원장 drift를 `reconciliation_finding`에 기록, 운영자는 조회와 해결만 수행(자금 이동 0건, scanner 기본 `false`) | [ADR-0135](../02-decisions/adr/ADR-0135-reconciliation-finding-operator-review.md), [#1053](https://github.com/Neo1228/ATLAS/issues/1053) |
| D-235 | ✓ 확정 | subscription 1단계: plan, lifecycle, invoice 생성, dunning(3회 실패 시 `PAST_DUE`), auto-charge는 후속 | [ADR-0136](../02-decisions/adr/ADR-0136-subscription-lifecycle-and-invoice-dunning.md), [#1074](https://github.com/Neo1228/ATLAS/issues/1074) |
| D-236 | ✓ 확정 | 기존 `seller_coupon`을 자동 promotion까지 확장, 별도 promotion table 미생성 | [ADR-0137](../02-decisions/adr/ADR-0137-seller-coupon-auto-promotion.md), [#1076](https://github.com/Neo1228/ATLAS/issues/1076) |
| D-237 | ✓ 확정 | OpenAI 호환 다중 공급자 failover(`atlas.llm.multi-provider` 기본 `false`), 응답 시간 초과는 failover 제외 | [ADR-0138](../02-decisions/adr/ADR-0138-multi-provider-llm-failover.md), [#1088](https://github.com/Neo1228/ATLAS/issues/1088) |
| D-238 | ✓ 확정 | LLM 공급자별 cooldown circuit(`failure-threshold` 3, `cooldown` 30초, `UNAVAILABLE`·`TIMEOUT`만 집계) | [ADR-0139](../02-decisions/adr/ADR-0139-llm-provider-cooldown-circuit-breaker.md), [#1102](https://github.com/Neo1228/ATLAS/issues/1102) |
| D-239 | ✓ 확정 | JWT 서명 key ring: current·previous key 검증, 새 token은 current key로만 서명 | [ADR-0140](../02-decisions/adr/ADR-0140-jwt-signing-key-rotation.md), [#1105](https://github.com/Neo1228/ATLAS/issues/1105) |
| D-240 | ✓ 확정 | 모듈 table 소유권을 `config/module-table-ownership.txt`에 고정, `ModularDataOwnershipTest`가 CI에서 강제 | [ADR-0141](../02-decisions/adr/ADR-0141-module-table-ownership.md), [#1108](https://github.com/Neo1228/ATLAS/issues/1108) |
| D-241 | ✓ 확정 | inventory-location cell별 호출 격리(`LocationCellGuard`), cell circuit breaker는 옵트인(기본 false) | [ADR-0142](../02-decisions/adr/ADR-0142-location-cell-isolation.md), [#1110](https://github.com/Neo1228/ATLAS/issues/1110) |
| D-242 | ✓ 확정 | Kafka 3-broker HA(replication factor 3, min ISR 2, `acks=all`)와 72시간 event 버퍼, 로컬 HA 구성 | [ADR-0143](../02-decisions/adr/ADR-0143-kafka-ha-and-buffer.md), [#1130](https://github.com/Neo1228/ATLAS/issues/1130), [EXP-161](../03-experiments/EXP-161-catalog-search-redis-cache.md) |
| D-243 | ✓ 확정 | Redis Sentinel admission gate 옵트인(기본 standalone), Redis Cluster 미도입 | [ADR-0144](../02-decisions/adr/ADR-0144-redis-sentinel-admission-gate.md), [#1132](https://github.com/Neo1228/ATLAS/issues/1132), [EXP-162](../03-experiments/EXP-162-capacity-model-validation.md) |
| D-244 | 대체됨, D-246 | 줄 수 기준 service class 분리 4건(`PaymentPhaseExecutor`, `AdmissionExpirySweeper`, `OrderExpirySweeper`와 `OrderCaptureRecorder`, `CheckoutPaymentResultApplier`와 `CheckoutExpirySweeper`)을 ADR-0150이 철회, 승계 D-246 | [ADR-0145](../02-decisions/adr/ADR-0145-payment-phase-executor.md), [ADR-0146](../02-decisions/adr/ADR-0146-admission-expiry-sweeper.md), [ADR-0147](../02-decisions/adr/ADR-0147-order-expiry-and-capture.md), [ADR-0148](../02-decisions/adr/ADR-0148-checkout-result-and-expiry.md), [#1128](https://github.com/Neo1228/ATLAS/issues/1128) |
| D-245 | ✓ 확정 | refund claim 보상, provider adjustment, 확정 원장 반영을 `OrderRefundServiceImpl`의 private static nested class로 분리 | [ADR-0149](../02-decisions/adr/ADR-0149-refund-claim-provider-ledger.md), [#1128](https://github.com/Neo1228/ATLAS/issues/1128) |
| D-246 | ✓ 확정 | Service 분해 경계: top-level 보조 class는 독립 상태, 별도 transaction·lock, module 계약일 때만 허용, 줄 수 기준 분리 revert | [ADR-0150](../02-decisions/adr/ADR-0150-service-decomposition-boundary.md), [#1128](https://github.com/Neo1228/ATLAS/issues/1128) |
| D-247 | ✓ 확정 | payout 승인 가능 상태 판정은 settlement service가 소유(port, adapter, 별도 state machine class 추가 0건) | [ADR-0151](../02-decisions/adr/ADR-0151-payout-approval-state-guard.md), [#1127](https://github.com/Neo1228/ATLAS/issues/1127) |
| D-248 | ✓ 확정 | 외부 adapter는 `application.provider.*`, payout 보조 service는 `settlement.service`로 옮겨 계층 이름 규칙에 정렬 | [ADR-0152](../02-decisions/adr/ADR-0152-layered-provider-and-service-naming.md), [#1127](https://github.com/Neo1228/ATLAS/issues/1127) |
| D-249 | ✓ 확정 | 계층별 허용·금지 의존 계약 고정(Controller의 repository 직접 의존 금지 등) | [ADR-0153](../02-decisions/adr/ADR-0153-service-layer-dependency-contract.md), [#1127](https://github.com/Neo1228/ATLAS/issues/1127) |
| D-250 | ✓ 확정 | service package의 값 타입과 구현 정책을 소속 계층(`model`, `service.impl`)으로 이동 | [ADR-0154](../02-decisions/adr/ADR-0154-service-value-type-boundary.md), [#1127](https://github.com/Neo1228/ATLAS/issues/1127) |
| D-251 | ✓ 확정 | webhook retry batch claim(기본 20), retry budget 비율 0.1, full jitter, 최대 8회 시도 | [ADR-0155](../02-decisions/adr/ADR-0155-paypal-webhook-retry-batch-budget.md), [#1127](https://github.com/Neo1228/ATLAS/issues/1127) |
| D-252 | ✓ 확정 | `model` package 범위를 상태 enum과 계약 값 타입으로 제한 | [ADR-0156](../02-decisions/adr/ADR-0156-model-config-scope.md), [#1127](https://github.com/Neo1228/ATLAS/issues/1127) |
| D-253 | ✓ 확정 | priority 5단계(`CRITICAL`~`BACKGROUND`)별 in-flight 상한, 도달 시 503 `LOAD_SHED`와 `Retry-After` | [ADR-0157](../02-decisions/adr/ADR-0157-prioritized-load-shedding.md), [#1159](https://github.com/Neo1228/ATLAS/issues/1159) |
| D-254 | ✓ 확정 | 출고 전 seller 부분 취소 API(order item·fulfillment location 단위), 지정 location만 재입고 | [ADR-0158](../02-decisions/adr/ADR-0158-location-scoped-seller-cancellation.md), [#1163](https://github.com/Neo1228/ATLAS/issues/1163) |
| D-255 | ✓ 확정 | Redis sorted set 기반 global load shedding gate 선택형(기본 비활성, `CRITICAL`과 `HIGH`만 사용), Redis 오류는 fail-open·fail-closed 설정 준수 | [ADR-0159](../02-decisions/adr/ADR-0159-global-load-shedding-concurrency.md), [#1165](https://github.com/Neo1228/ATLAS/issues/1165) |
| D-256 | ✓ 확정 | 용량 산식 기호와 saga·서비스 분리 경계 정본화, 서비스 분리는 네 조건 중 둘 이상 성립 시에만 후보, 결제 서비스 분리 미승인 | [ADR-0160](../02-decisions/adr/ADR-0160-capacity-model-and-saga-boundaries.md), [#1172](https://github.com/Neo1228/ATLAS/issues/1172) |
| D-257 | ✓ 확정 | keyset 다음 쪽 조건을 튜플 비교로 변경, 환불 부분 인덱스 2개(V39) | [ADR-0161](../02-decisions/adr/ADR-0161-keyset-row-comparison-and-refund-partial-indexes.md), [#1218](https://github.com/Neo1228/ATLAS/issues/1218), [EXP-178](../03-experiments/EXP-178-hot-table-query-plans-at-scale.md) |
| D-258 | ✓ 확정 | capture 환불 합계 상한의 DB 지연 제약 트리거(V40)와 마지막 센트 보존 | [ADR-0162](../02-decisions/adr/ADR-0162-refund-cap-db-guard.md), [#1219](https://github.com/Neo1228/ATLAS/issues/1219), [#1227](https://github.com/Neo1228/ATLAS/issues/1227), [EXP-179](../03-experiments/EXP-179-refund-money-invariants.md) |
| D-259 | ✓ 확정 | drift scan을 기본 키 구간 100,000행 batch로 분할, scanner 기본 비활성 유지 | [ADR-0164](../02-decisions/adr/ADR-0164-drift-scan-key-range-batches.md), [#1231](https://github.com/Neo1228/ATLAS/issues/1231), [EXP-187](../03-experiments/EXP-187-scale-cold-cache-and-partial-index-write-cost.md) |
| D-260 | ✓ 확정 | `Idempotency-Key` 공통 계약: key 선점 뒤 side effect, 사실 불일치는 `409`(`422` 미도입) | [ADR-0165](../02-decisions/adr/ADR-0165-idempotency-key-contract.md), [#1232](https://github.com/Neo1228/ATLAS/issues/1232), [EXP-185](../03-experiments/EXP-185-idempotency-contract-conformance.md) |
| D-261 | ✓ 확정 | 에이전트가 제안한 ADR-0096, 0098, 0099, 0100, 0101, 0102, 0103, 0105, 0106, 0118을 사용자가 전체 승인. 이전 D-175~D-177, D-179~D-182, D-184, D-185, D-205, D-206의 `가정` 중 승인 여부 부분 해소 | 사용자 승인, 2026-12-14; [ADR-0096](../02-decisions/adr/ADR-0096-do-not-adopt-spring-batch.md), [ADR-0118](../02-decisions/adr/ADR-0118-payout-hold-does-not-consume-dispatch-attempts.md) |
| D-262 | ✓ 확정 | Frankfurter 환율 공급자 live 호출 검증 완료: 지급 e2e에서 실제 Frankfurter 1345.4 KRW/USD(기준일 2026-11-25)를 스냅샷에 고정. D-128 "live 검증 전" 해소 | [EXP-102](../03-experiments/EXP-102-payout-sandbox-e2e-and-q013-closure.md), [ADR-0065](../02-decisions/adr/ADR-0065-frankfurter-sandbox-fx-provider.md), [D-128](decision-log.md) |
| D-263 | ✓ 확정 | 계정 인증·재설정 메일의 실제 SMTP 발송 검증 완료(Mailpit): 가입 인증 메일과 재설정 메일 도착, 인증 token으로 `verify-email` 204 뒤 로그인 401에서 200. D-084 "SMTP 연동 검증 0건" 해소 | [EXP-193](../03-experiments/EXP-193-account-mail-real-smtp-mailpit.md), [EXP-101](../03-experiments/EXP-101-account-authentication-promise-matrix.md), [D-084](decision-log.md) |
| D-264 | ✓ 확정 | OpenRTB 광고 입찰·집행 모듈 `atlas-ad` 도입: 모듈 경계, KRW micro-won 예산 조건부 UPDATE, 노출 멱등 과금, OpenRTB 부분집합, 초기 동기 DB | [ADR-0171](../02-decisions/adr/ADR-0171-ad-openrtb-bidding-and-budget-ledger.md), [#1283](https://github.com/Neo1228/ATLAS/issues/1283) |
| D-265 | ✓ 확정 | 광고 일일 예산 버킷을 캠페인, 날짜, 샤드로 분산(기본 8)해 hot row 경합 완화. 예약 행이 샤드 소유, 합계 한도 유지, 지연 버킷 생성 | [ADR-0172](../02-decisions/adr/ADR-0172-ad-budget-bucket-sharding.md), [EXP-195](../03-experiments/EXP-195-ad-budget-hot-row-sharding.md), [#1285](https://github.com/Neo1228/ATLAS/issues/1285) |
| D-266 | ✓ 확정 | 광고 소재를 실제 판매 가능 SKU, 상품에 연결하고 전환을 PAID 주문, 최근 클릭, 상품 일치로 검증. `(request_id, imp_id)` 유일성으로 분산 중복 입찰 멱등 처리 | [ADR-0173](../02-decisions/adr/ADR-0173-ad-retail-media-order-attribution.md), [EXP-196](../03-experiments/EXP-196-ad-retail-media-attribution.md), [#1287](https://github.com/Neo1228/ATLAS/issues/1287) |
| D-267 | ✓ 확정 | 광고 EVEN pacing, Redis sliding window 빈도 제한, 전환 가치와 ROAS 귀속을 추가 | [ADR-0174](../02-decisions/adr/ADR-0174-ad-pacing-frequency-cap-value.md), [EXP-197](../03-experiments/EXP-197-ad-pacing-frequency-cap-load.md), [#1289](https://github.com/Neo1228/ATLAS/issues/1289) |
| D-268 | ✓ 확정 | 광고 클릭 attribution token을 cart·order 범용 슬롯으로 전파하고 서버 reconciliation으로 PAID 주문 전환을 멱등 기록 | [ADR-0175](../02-decisions/adr/ADR-0175-ad-click-attribution-token-reconciliation.md), [EXP-198](../03-experiments/EXP-198-ad-click-token-reconciliation.md), [#1291](https://github.com/Neo1228/ATLAS/issues/1291) |
| D-269 | ✓ 확정 | 요청 경로 meter, hash, mapper 재할당 제거와 Hikari/JUnit/Hibernate 설정 정렬, shard 가중치 보완, 서비스 이름과 nested 구조 및 raw 실험 파일 정리 | [ADR-0176](../02-decisions/adr/ADR-0176-spring-resource-and-code-structure-cleanup.md), [EXP-199](../03-experiments/EXP-199-spring-resource-optimization.md), [#1297](https://github.com/Neo1228/ATLAS/issues/1297) |
| D-270 | ✓ 확정 | Kafka publisher 공통 batch 경계 통합, inbox 경합과 정산 strict parse, audit cursor 단조, webhook outbox lease fencing, controller/DTO/중복 로직 병합 | [ADR-0177](../02-decisions/adr/ADR-0177-event-outbox-fencing-and-over-split-consolidation.md), [#1297](https://github.com/Neo1228/ATLAS/issues/1297) |
| D-271 | ✓ 확정 | 모듈 디렉터리와 Gradle project 이름 `Atlas-*` 통일, 죽은 YAML과 중복 LLM/Ad 설정 제거, 실제 운영 제어 유지 | [ADR-0178](../02-decisions/adr/ADR-0178-module-casing-and-config-cleanup.md), [#1297](https://github.com/Neo1228/ATLAS/issues/1297) |
| D-272 | ✓ 확정 | EDA 전환 근거 5W1H 재조사와 외부 수치 검증, 데이터 소유권 예외 3→1 축소, EDA 메시징 구현 0건 유지 | [ADR-0179](../02-decisions/adr/ADR-0179-eda-transition-preconditions-and-evidence.md), [EXP-200](../03-experiments/EXP-200-eda-boundary-ownership-and-fairness-metric.md), [#1299](https://github.com/Neo1228/ATLAS/issues/1299) |
| D-273 | ✓ 확정 | catalog search cache와 ad frequency cap Redis I/O를 DB transaction 밖으로 분리, release는 commit 뒤 실행 | [ADR-0180](../02-decisions/adr/ADR-0180-external-io-transaction-boundary.md), [EXP-201](../03-experiments/EXP-201-external-io-transaction-boundary.md), [#1301](https://github.com/Neo1228/ATLAS/issues/1301) |
| D-274 | ✓ 확정 | 감사 relay lag, oldest, stalled와 event_inbox claimed, done, expired lease, oldest age gauge, event health alert 2개와 Grafana panel 13~16 추가 | [ADR-0181](../02-decisions/adr/ADR-0181-event-boundary-backlog-inbox-observability.md), [EXP-202](../03-experiments/EXP-202-event-boundary-backlog-inbox-observability.md), [#1303](https://github.com/Neo1228/ATLAS/issues/1303) |
| D-275 | ✓ 확정 | 테스트 PostgreSQL 컨테이너를 JVM 단위로 공유하고 클래스별 database를 migration 템플릿에서 복제; auditCoverage 시각 경계를 Clock으로 고정 | [ADR-0182](../02-decisions/adr/ADR-0182-shared-test-postgres-container.md), [EXP-203](../03-experiments/EXP-203-shared-test-postgres-container.md), [#1297](https://github.com/Neo1228/ATLAS/issues/1297) |
| D-276 | ✓ 확정 | 광고 전환에 주문 항목별 불변 스냅숏과 별도 RETRACT/RESTATE 보정 원장을 추가하고 완료 환불 비동기 대조로 순액 집계 | [ADR-0183](../02-decisions/adr/ADR-0183-ad-conversion-refund-adjustment.md), [EXP-205](../03-experiments/EXP-205-ad-conversion-adjustment.md), [#1308](https://github.com/Neo1228/ATLAS/issues/1308) |
| D-277 | ✓ 확정 | 상품 변경 relay lease fencing과 transaction 밖 publish, Redis 서버 시각 lease, DB 시각 checkout·webhook outbox, BUSY cursor 재시도, 남은 Clock 주입 | [ADR-0184](../02-decisions/adr/ADR-0184-lease-clock-and-relay-fencing.md), [EXP-206](../03-experiments/EXP-206-eda-distributed-hardening.md), [#1297](https://github.com/Neo1228/ATLAS/issues/1297) |
| D-278 | ✓ 확정 | 정산·상품 변경 읽기 불가 이벤트를 DLQ로 보존, Redis/DB 공유 FX quote·backoff, admission JVM cursor 제거 | [ADR-0185](../02-decisions/adr/ADR-0185-event-dlq-shared-fx-and-expiry-cursor.md), [EXP-207](../03-experiments/EXP-207-event-dlq-shared-fx-admission.md), [#1308](https://github.com/Neo1228/ATLAS/issues/1308) |
| D-279 | ✓ 확정 | 광고 전환 분쟁·역전 손실을 주문 항목 잔액 비례 배분으로 멱등 보정하고 일별 스냅숏 table에 순액 고정 | [ADR-0186](../02-decisions/adr/ADR-0186-ad-dispute-allocation-and-daily-snapshot.md), [EXP-208](../03-experiments/EXP-208-remaining-limits-measurement.md), [#1308](https://github.com/Neo1228/ATLAS/issues/1308) |
| D-280 | ✓ 확정 | 모든 이벤트 envelop header, 알림 in-flight DLQ 계약 정합, DLQ inspect·재처리 operator API·14일 보존 계약, application 교차 소유 read 2건 허용 외 제거 | [ADR-0187](../02-decisions/adr/ADR-0187-eda-event-contract-dlq-replay-and-owner-reads.md), [EXP-208](../03-experiments/EXP-208-remaining-limits-measurement.md), [#1312](https://github.com/Neo1228/ATLAS/issues/1312) |
| D-281 | ✓ 확정 | EDA polling xmin-safe 계약, DLQ partition·timestamp 보존, header-payload 계약 검증, rebalance counter와 retry·DLQ 한계 명시 | [ADR-0188](../02-decisions/adr/ADR-0188-eda-polling-ordering-dlq-retry-and-schema-contracts.md), [EXP-209](../03-experiments/EXP-209-eda-research-gap-correction.md), [#1312](https://github.com/Neo1228/ATLAS/issues/1312) |
| D-282 | ✓ 확정 | graceful shutdown·readiness, 알림 outbox lease DB 시각화, 공개 상품 읽기 read pool 기본 routing, scale-out·durability 설계 기준과 외부 shuffle-sharding/queue age/cron ownership 근거 정리 | [ADR-0189](../02-decisions/adr/ADR-0189-scale-out-lifecycle-and-lease-durability.md), [EXP-210](../03-experiments/EXP-210-scale-out-durability-verification.md), [#1316](https://github.com/Neo1228/ATLAS/issues/1316) |
| D-283 | ✓ 확정 | 문서 `hot SKU`를 `인기 상품`으로 정리하고, 도메인별 처리 순서·조회 최신성 계약과 카테고리 outbox·consumer DLQ·read pool routing 제한·알림 토큰 순서 guard를 보강 | [ADR-0190](../02-decisions/adr/ADR-0190-domain-ordering-freshness-and-terminology.md), [도메인별 처리 순서와 조회 최신성](../02-decisions/domain-ordering-and-freshness.md), [EXP-211](../03-experiments/EXP-211-domain-ordering-and-terminology-correction.md), [#1318](https://github.com/Neo1228/ATLAS/issues/1318) |
| D-284 | ✓ 확정 | 지연된 비밀번호 재설정 메일 링크 만료 회귀를 수정. 토큰 요청 순서용 `requested_at`과 실제 발급·만료 시각을 분리하고 `V66` migration·지연 전달 통합 검증 추가 | [ADR-0190](../02-decisions/adr/ADR-0190-domain-ordering-freshness-and-terminology.md), [EXP-211](../03-experiments/EXP-211-domain-ordering-and-terminology-correction.md), [#1320](https://github.com/Neo1228/ATLAS/issues/1320) |
| D-285 | ✓ 확정 | 메일 URL fallback·Compose stop grace·outbox pending 요청 순서 guard·Catalog Redis timeout/재연결·readiness DB 포함·죽은 PgBouncer target 제거 | [ADR-0191](../02-decisions/adr/ADR-0191-platform-config-recovery-and-observability.md), [EXP-212](../03-experiments/EXP-212-platform-config-recovery-verification.md), [#1322](https://github.com/Neo1228/ATLAS/issues/1322) |
| D-286 | ✓ 확정 | Redis pending TTL/삭제와 connect timeout/연결 폐기, Catalog cache version/bad JSON/psetex, Kafka compression/DLQ retention/timeout/max poll interval/DLQ header/partition, SMTP auth/lease, PayPal webhook/payout 경계, LLM circuit, bulkhead 정규화 경로, JDBC keepalive/connectTimeout, PostgreSQL 인덱스 V67 | [ADR-0192](../02-decisions/adr/ADR-0192-infra-data-structures-and-protocol-boundaries.md), [프로토콜·통신 경계](protocol-communication-boundaries.md), [EXP-213](../03-experiments/EXP-213-infra-data-structures-and-protocol-verification.md), [#1326](https://github.com/Neo1228/ATLAS/issues/1326) |
| D-287 | ✓ 확정 | 내부 location HTTP를 HTTP/2 h2c로 협상하고 JDK client를 HTTP/2로 전환. h2c POST 본문 버퍼 2MiB와 stream 실행 40, endpoint 공유 request factory. gRPC와 Protobuf 및 다른 저수준 프로토콜은 측정 트리거, 5W1H, 비용 비교 후 보류 | [ADR-0193](../02-decisions/adr/ADR-0193-low-level-communication-protocols.md), [EXP-214](../03-experiments/EXP-214-low-level-communication-protocol-evaluation.md), [#1327](https://github.com/Neo1228/ATLAS/issues/1327) |
| D-288 | ✓ 확정 | `SimpleClientHttpRequestFactory`를 제거하고 location과 reservation webhook을 JDK HttpClient로 전환, `read-timeout`을 slow trickle까지 차단하는 요청 전체 deadline으로 적용 | [ADR-0194](../02-decisions/adr/ADR-0194-http-request-total-deadline.md), [EXP-215](../03-experiments/EXP-215-http-request-total-deadline.md), [#1327](https://github.com/Neo1228/ATLAS/issues/1327) |

<!-- markdownlint-disable MD033 -->

<!-- style-check: off -->
<a id="d-089"></a>
<a id="d-090"></a>
<a id="d-091"></a>

<a id="d-092"></a>
<a id="d-093"></a>
<a id="d-094"></a>

<a id="d-095"></a>
<a id="d-096"></a>
<a id="d-097"></a>

<a id="d-098"></a>
<a id="d-099"></a>
<a id="d-100"></a>

<a id="d-101"></a>
<a id="d-102"></a>
<a id="d-103"></a>

<a id="d-104"></a>
<a id="d-105"></a>
<a id="d-106"></a>

<a id="d-107"></a>
<a id="d-108"></a>
<a id="d-109"></a>

<a id="d-110"></a>
<a id="d-111"></a>
<a id="d-112"></a>

<a id="d-113"></a>
<a id="d-114"></a>
<a id="d-115"></a>

<a id="d-116"></a>
<a id="d-117"></a>
<a id="d-118"></a>

<a id="d-119"></a>
<a id="d-120"></a>
<a id="d-121"></a>

<a id="d-122"></a>
<a id="d-123"></a>
<a id="d-124"></a>

<a id="d-125"></a>
<a id="d-126"></a>
<a id="d-127"></a>

<a id="d-128"></a>
<a id="d-129"></a>
<a id="d-130"></a>

<a id="d-131"></a>
<a id="d-132"></a>
<a id="d-133"></a>

<a id="d-134"></a>
<a id="d-135"></a>
<a id="d-142"></a>

<a id="d-147"></a>
<a id="d-160"></a>
<!-- style-check: on -->

<a id="detailed-decision-records"></a>

## 상세 결정 기록

결정 로그는 D ID·상태 요약, ADR은 선택 이유와 대안, 영향, 근거 한계 설명

| ADR | 결정 기록 | D ID |
|---|---|---|
| [ADR-0001 — 초기 아키텍처 방향](../02-decisions/adr/ADR-0001-architecture-style.md) | modular monolith, 승인된 stack, 모듈 범위, 보고 전용 처리량 가정 | D-001, D-037–D-042 |
| [ADR-0002 — 기술 선택과 공통 처리 재검토](../02-decisions/adr/ADR-0002-runtime-technology-review.md) | 언어, framework, database, build 대안과 HTTP, transaction 처리 규칙 | D-040, D-044–D-046 |
| [ADR-0003 — 도메인 모듈과 계층 경계](../02-decisions/adr/ADR-0003-gradle-module-boundaries.md) | Gradle 모듈 소유권, package 계층, 재검토 조건 | D-047, D-050, D-053, D-054 |
| [ADR-0004 — JPA CRUD와 PostgreSQL 특화 SQL 경계](../02-decisions/adr/ADR-0004-jpa-and-sql-boundary.md) | JPA CRUD와 PostgreSQL 전용 lock, atomic SQL 범위 | D-048, D-051 |
| [ADR-0005 — Seller-SKU 공유 재고와 전역 FIFO/K](../02-decisions/adr/ADR-0005-seller-sku-inventory-global-admission.md) | 공유 재고와 전역 queue; 데이터 전환 방식은 이후 대체 | D-049 |
| [ADR-0006 — V6 새로 시작 migration](../02-decisions/adr/ADR-0006-v6-clean-start.md) | V1–V5 데이터가 있으면 DDL 전 실패; 데이터, schema 보존 | D-055 |
| [ADR-0007 — UUIDv7 식별자](../02-decisions/adr/ADR-0007-uuidv7-identifiers.md) | UUIDv7 결정, 실측 한계, Hibernate incubating API | D-056 |
| [ADR-0008 — Catalog/Cart/Order 경계](../02-decisions/adr/ADR-0008-catalog-cart-order-boundaries.md) | 일반 구매, 주문 재주문 흐름, 모듈 책임, multi-line checkout 및 idempotency | D-058–D-063 |
| [ADR-0010 — 주문 이행/배송 상태 관리](../02-decisions/adr/ADR-0010-order-fulfillment-lifecycle.md) | 주문/결제와 별도 fulfillment 상태, 전이, transaction 경계 | D-065 |
| [ADR-0011 — 총액 캡처 정산 원장](../02-decisions/adr/ADR-0011-gross-capture-settlement-ledger.md) | Gross capture, PSP clearing, Seller payable 이중기입 | D-066 |
| [ADR-0012 — Catalog 목록의 결정적 순서](../02-decisions/adr/ADR-0012-catalog-listing-order.md) | 전체·Seller별 상품 목록과 variant의 기술적 정렬 계약 | D-067 |
| [ADR-0013 — 배송 전 OrderItem 환불 정책](../02-decisions/adr/ADR-0013-pre-shipment-refund-recording.md) | OrderItem 수량 단위 환불, snapshot 금액, 재고 복원, reversal | D-068 |
| [ADR-0014 — Seller 재고 capacity 조정](../02-decisions/adr/ADR-0014-seller-inventory-capacity-adjustment.md) | Seller capacity signed delta, audit, idempotency, 보존식 | D-069 |
| [ADR-0015 — 초기 payment operation 진행](../02-decisions/adr/ADR-0015-initial-payment-progression.md) | 초기 provider operation durable state, D-081 대체 | D-070 |
| [ADR-0016 — Buyer-wide Cart와 Seller별 주문](../02-decisions/adr/ADR-0016-buyer-wide-cart-multi-seller-checkout.md) | Buyer Cart line, Seller별 주문, settlement, 반품·검수 | D-071 |
| [ADR-0017 — Seller fulfillment locations](../02-decisions/adr/ADR-0017-seller-fulfillment-locations.md) | Seller 주문별 단일 location routing과 atomic transfer | D-072 |
| [ADR-0018 — SellerOrder Shipment과 부분 출고](../02-decisions/adr/ADR-0018-seller-order-shipments.md) | Dispatch-time Shipment, 부분 출고, aggregate status, Return | D-073 |
| [ADR-0019 — Seller 상품 분류와 Catalog filter](../02-decisions/adr/ADR-0019-seller-product-categories.md) | Initial flat category, D-077 계층 구조로 대체 | D-074 |
| [ADR-0020 — Seller 내부 정산 명세 조회](../02-decisions/adr/ADR-0020-seller-settlement-statement.md) | recorded_at 기간, allocation, refund reversal, cursor | D-075 |
| [ADR-0021 — 상품 판매 상태와 채널별 주문 가능성](../02-decisions/adr/ADR-0021-product-orderability-lifecycle.md) | Product 전역 status와 채널별 가용성, 주문 전 검증 | D-076 |
| [ADR-0022 — Seller 상품 분류 계층과 하위 탐색](../02-decisions/adr/ADR-0022-seller-category-hierarchy.md) | 단일 부모 category tree, subtree CTE, cursor v4, V29 | D-077, D-083 |
| [ADR-0023 — Seller SKU 기간 한정 판매가](../02-decisions/adr/ADR-0023-seller-sku-time-bounded-sale-price.md) | Sale-price window, 공통 effective price, checkout snapshot | D-078 |
| [ADR-0024 — Seller coupon 배분과 환불 snapshot](../02-decisions/adr/ADR-0024-seller-coupon-allocation.md) | SellerOrder 정액 coupon, 비례 배분, refund snapshot | D-079 |
| [ADR-0025 — 한정 coupon 발급 수량과 상환 수명주기](../02-decisions/adr/ADR-0025-limited-coupon-redemption.md) | Global coupon cap, checkout 예약, capture 확정, release | D-080 |
| [ADR-0026 — PayPal Sandbox 결제와 내부 정산 원장 연동](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md) | PayPal approval·recovery, KRW 원장, USD 통화 경계 | D-081, D-085, D-087 |
| [ADR-0027 — 계정 인증과 JWT session](../02-decisions/adr/ADR-0027-account-jwt-authentication.md) | Buyer·Seller account, JWT access/refresh, family revoke, MFA | D-082, D-084 |
| [ADR-0032 — PayPal 웹훅 상관관계 재시도 큐](../02-decisions/adr/ADR-0032-paypal-webhook-retry-queue.md) | Webhook 재시도, lease, EXHAUSTED, operator 조회·requeue | D-088, D-089, [D-090](#d-090) |
| [ADR-0033 — PayPal 대사 report 이력과 감사 예외 처리](../02-decisions/adr/ADR-0033-paypal-balance-report-reconciliation-history.md) | report-only 대사 run 지속성과 disposition 감사 | [D-091](#d-091) |
| [ADR-0034 — 구매자 product wishlist](../02-decisions/adr/ADR-0034-buyer-product-wishlist.md) | buyerRef 소유 wishlist, 멱등 저장·삭제, bounded page | [D-092](#d-092) |
| [ADR-0035 — 배송 완료 구매자 상품 리뷰](../02-decisions/adr/ADR-0035-verified-buyer-product-reviews.md) | delivered purchase 검증, 구매자 1회 review, aggregate 조회 | [D-093](#d-093) |
| [ADR-0036 — Catalog 상품 목록의 SKU 유효 가격 범위 필터](../02-decisions/adr/ADR-0036-catalog-product-price-range-filter.md) | SKU effective price filter와 cursor binding | [D-094](#d-094) |
| [ADR-0037 — Refresh family 세션과 token 폐기](../02-decisions/adr/ADR-0037-refresh-family-bound-access-token-sessions.md) | 즉시 family revoke, 기기별 session inventory | [D-095](#d-095) |
| [ADR-0038 — 결제·환불 복구 워크플로우](../02-decisions/adr/ADR-0038-durable-payment-recovery-workflow.md) | 미확정 payment/refund의 durable claim, lease, backoff | [D-096](#d-096) |
| [ADR-0039 — 만료 sweep의 batch·시간 상한](../02-decisions/adr/ADR-0039-bounded-expiry-sweep.md) | 만료 후보 조회 상한과 tick 작업량 제한 | [D-097](#d-097) |
| [ADR-0040 — Global listing UUID 정렬 index](../02-decisions/adr/ADR-0040-global-catalog-listing-sort-index.md) | Global product order·cursor용 expression B-tree | [D-099](#d-099) |
| [ADR-0043 — Catalog keyword trigram index](../02-decisions/adr/ADR-0043-catalog-keyword-trigram-index.md) | LIKE predicate 전환과 pg_trgm GIN index | [D-103](#d-103) |
| [ADR-0042 — 고정 노드 스펙 용량 측정 순서](../02-decisions/adr/ADR-0042-fixed-node-capacity-methodology.md) | 노드 스펙 고정, replica만 변경, 지표별 Grafana 캡처 | [D-102](#d-102) |
| [ADR-0041 — Admission 만료 sweep keyset 상한](../02-decisions/adr/ADR-0041-bounded-admission-expiry-sweep.md) | seller-SKU pair sweep 상한, counter lock skip | [D-101](#d-101) |
| [ADR-0045 — 커넥션 비용의 획득 횟수 기준 측정](../02-decisions/adr/ADR-0045-connection-cost-measurement.md) | 대리 지표 회귀와 쿼리 병합 미채택 기록 | [D-104](#d-104) |
| [ADR-0046 — Payment recovery workflow 확장](../02-decisions/adr/ADR-0046-order-payment-transactional-outbox.md) | 업무 commit·recovery job 원자 기록, 단계별 관측 | [D-105](#d-105) |
| [ADR-0047 — 승인 화면 이탈 결제 deadline 확정](../02-decisions/adr/ADR-0047-abandoned-approval-deadline.md) | approval deadline, WAITING_FOR_BUYER 재개, provider 우선 | [D-106](#d-106) |
| [ADR-0048 — 인증 시도 빈도 제한(고정 window)](../02-decisions/adr/ADR-0048-authentication-attempt-throttling.md) | 주체·출처 고정 window 카운터, 검증 전 차단, MFA 공유 | [D-107](#d-107) |
| [ADR-0050 — Idempotency-Key 상한 221자](../02-decisions/adr/ADR-0050-idempotency-key-limit.md) | checkout 생성,reconcile,cancel 221자 정합 | [D-108](#d-108) |
| [ADR-0051 — 결제 환율 TTL 캐시와 단일 비행](../02-decisions/adr/ADR-0051-payment-fx-cache-single-flight.md) | 외부 환율 동기 의존 제거, staleness 상한, 실패 차단 | [D-109](#d-109) |
| [ADR-0052 — 정산 원장 4계정 구조와 지급 상태 기계](../02-decisions/adr/ADR-0052-settlement-fee-reserve-payout.md) | 4계정 복식부기, 요율 snapshot, 지급 상태 기계 | [D-110](#d-110) |
| [ADR-0053 — 공유 캐시, 브로커, 외부 락 도입 gate](../02-decisions/adr/ADR-0053-shared-infra-adoption-gates.md) | 캐시,MQ,외부 락 측정 임계값과 기각 근거 | [D-111](#d-111) |
| [ADR-0054 — 秒杀 경합 원인은 중복 직렬화](../02-decisions/adr/ADR-0054-flash-sale-contention-removal.md) | 실서비스 경로 실측, 중복 락 제거로 tps +40~175% | [D-112](#d-112) |
| [ADR-0055 — 극한 부하 경계 설정과 인프라 도입 gate](../02-decisions/adr/ADR-0055-extreme-load-boundaries-and-infra-gates.md) | 실패 배출 속도, 스레드,풀,timeout 경계, 인프라 조건 | [D-115](#d-115) |
| [ADR-0056 — 판매자 이행 식별자 공백과 API 계약](../02-decisions/adr/ADR-0056-seller-fulfillment-identifier-gaps.md) | 판매자 주문 목록, orderItemId, 지급 전이, 환불 실패 | [D-117](#d-117) |
| [ADR-0057 — 금융 provider 작업 outbox와 정산 대조](../02-decisions/adr/ADR-0057-financial-operation-outbox-and-payout-reconciliation.md) | Payout outbox, item evidence, seller-lock 중재, key rotation | [D-123](#d-123), [Issue #456](https://github.com/Neo1228/ATLAS/issues/456) |
| [ADR-0058 — 분산 이행 1단계 저장소 기준선](../02-decisions/adr/ADR-0058-distributed-fulfillment-stage-one-baseline.md) | 기존 단일 저장소 테스트 기준선, 실행 전 완료 주장 금지 | - |
| [ADR-0059 — inventory location runtime 분리](../02-decisions/adr/ADR-0059-independent-inventory-location-service.md) | location별 PostgreSQL, 멱등 예약, 만료 sweep, 1,000/s | - |
| [ADR-0060 — 주문 재고 예약 workflow 영속화와 복구](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md) | 부분 실패,응답 유실,TTL 만료의 영속 workflow 복구 | - |
| [ADR-0061 — 반품 재입고 출처의 실제 출고 shipment 결속](../02-decisions/adr/ADR-0061-return-restock-source-shipment.md) | 분할 출고 반품 source ID, 누적 수량 검증, restock | [D-124](#d-124) |
| [ADR-0062 — 주문 재고 recovery backlog age 관측](../02-decisions/adr/ADR-0062-order-recovery-backlog-observability.md) | stage별 age gauge, cancellation timestamp, finalizer 경로 | [D-125](#d-125) |
| [ADR-0063 — 주문 재고 lease-fenced batching](../02-decisions/adr/ADR-0063-order-inventory-write-batching.md) | submit intent, lease 병합, lease-fenced 원자 저장 | [D-126](#d-126) |
| [ADR-0064 — 주문 재고 recovery lease 직전 부여와 연장](../02-decisions/adr/ADR-0064-order-inventory-just-in-time-lease-claims.md) | poll cutoff, SKIP LOCKED claim, token renewal, timeout | [D-127](#d-127) |
| [ADR-0065 — 무가입 Frankfurter FX provider](../02-decisions/adr/ADR-0065-frankfurter-sandbox-fx-provider.md) | BOK ECOS 유지, no-key ECB source, fail-closed 검증 | [D-128](#d-128) |
| [ADR-0066 — 소진 SKU 주문의 Redis gate 거절](../02-decisions/adr/ADR-0066-redis-admission-gate.md) | Redis gate 옵트인,fail-open,breaker, 품절 precheck 후보 | [D-131](#d-131), [D-134](#d-134) |
| [ADR-0067 — xmin 안전 이벤트 로그와 Kafka relay](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md) | xmin event log, cursor 기본, Kafka relay 옵트인 | [D-134](#d-134), [D-132](#d-132)(대체됨) |
| [ADR-0068 — 외부 조사 기반 약점 보강 방향](../02-decisions/adr/ADR-0068-external-research-direction-review.md) | 이벤트 손실·Redis gate 결함 정정, saga 유지 | [D-133](#d-133) |
| [ADR-0069 — 계층형 이름과 런타임 설정 축소](../02-decisions/adr/ADR-0069-layered-naming-and-runtime-configuration.md) | 계층,패키지 규약 준수, 중복 poll,batch 설정 축소 | [D-135](#d-135) |
| [ADR-0083 — Admission K·TTL 기본값, 잠금 실패 규칙](../02-decisions/adr/ADR-0083-admission-operational-values-and-lock-failure.md) | K 50, TTL PT2M, lock_timeout 5초, 503, tombstone | D-149, D-150 |
| [ADR-0088 — Admission live 상한과 정리](../02-decisions/adr/ADR-0088-admission-tombstone-purge-and-live-ticket-limit.md) | 정리 대상,보존,주기,batch, 부분 index, live 검사 | D-158 |
| [ADR-0084 — Checkout TTL과 capture 목표](../02-decisions/adr/ADR-0084-checkout-ttl-authorize-slo-and-load-contract.md) | hold 10분, AUTHORIZE→capture 목표, 단일 노드 부하 | D-151, D-152 |
| [ADR-0085 — V1 채널, 운영자 역할, 잔여 범위, 지급 일정](../02-decisions/adr/ADR-0085-v1-scope-channel-operator-and-payout-decisions.md) | 공유 pool, 단일 운영자, cut-line, 지급 일정, maker-checker | D-153~D-156 |
| [ADR-0089 — 반품 요청 기간과 검수 마감](../02-decisions/adr/ADR-0089-return-window-and-inspection-deadline.md) | 출고별 7일 거절, 5영업일 초과 표시, gauge, 롤백 | D-159 |
| [ADR-0090 — PayPal 거절 규칙과 만료 시각 조건](../02-decisions/adr/ADR-0090-paypal-rejection-rules-sandbox-evidence-and-expiry-guard.md) | Sandbox A2~A5 확인, 만료 조회 시각 조건, webhook 미처리 | D-160 |
| [ADR-0092 — 지급 운영자 신원과 직무 분리 trigger](../02-decisions/adr/ADR-0092-payout-operator-person-identity-and-maker-checker.md) | account JWT, 승인자≠검증자 DB trigger, 동시 승인 1건 | D-162 |
| [ADR-0095 — 잔액 보고서 ID 규칙 실측과 Live gate](../02-decisions/adr/ADR-0095-balance-report-id-crosswalk-evidence-and-live-gate.md) | Sandbox ID 규칙 검증, 공식 열 parser, LG-1 분리 | D-170 |
| [ADR-0098 — PayPal 호출 스레드 bulkhead 옵트인](../02-decisions/adr/ADR-0098-paypal-call-bulkhead-opt-in.md) | 10초 8/s 저하 측정, bulkhead 옵트인, breaker 미도입 | D-176 |
| [ADR-0099 — 위치 서비스 호출 스레드 상한 옵트인](../02-decisions/adr/ADR-0099-location-call-bulkhead-opt-in.md) | 위치 20/s 비포화·40/s 포화, bulkhead 옵트인, breaker 미도입 | D-177 |
| [ADR-0100 — 원장 추가 전용·균형 가드와 옵트인 점검](../02-decisions/adr/ADR-0100-settlement-ledger-guards.md) | 수정,삭제,불균형 수용 측정, V7 guard, 옵트인 점검 | D-179 |
| [ADR-0101 — 폴링 인덱스와 환불 교착 수정](../02-decisions/adr/ADR-0101-queue-poll-partial-indexes-and-keep-queue-layout.md) | 부분 index 2개, 환불 교착 수정, 나머지 현행 유지 | D-180 |
| [ADR-0102 — 알림 outbox와 감사 스트림](../02-decisions/adr/ADR-0102-account-notification-outbox-and-audit-stream.md) | 알림 outbox 기본, SMTP timeout, 운영자 감사 추가 전용 | D-181 |
| [ADR-0103 — 투영 보류와 이벤트 계약 버전](../02-decisions/adr/ADR-0103-eda-read-projection-deferred-event-contract-and-signals.md) | 읽기 투영 보류, 이벤트 계약 버전, EDA 전환 신호 | D-182 |
| [ADR-0104 — 잔액 마감 행과 기간 한정 정산서](../02-decisions/adr/ADR-0104-seller-balance-checkpoint-and-bounded-statement-reads.md) | 잔액 마감 행과 기간 조회 index 한정 | D-183 |
| [ADR-0105 — 감사/이벤트 테이블 추가 전용 가드](../02-decisions/adr/ADR-0105-audit-table-append-only-guards.md) | 감사/이벤트 테이블 추가 전용 trigger | D-184 |
| [ADR-0106 — 결제 복구 window 종료와 분산 후보 보류](../02-decisions/adr/ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md) | 복구 24시간 window, 버려진 claim 지표, 분산 후보 보류 | D-185 |
| [ADR-0107 — 다중 인스턴스 공유 상태 가드](../02-decisions/adr/ADR-0107-multi-instance-shared-state-guards.md) | 공유 상태 DB 원자 연산, 만료 sweep transaction 잠금 | D-186 |
| [ADR-0108 — PayPal 환불 요청 id 재사용 상한 30일](../02-decisions/adr/ADR-0108-paypal-request-id-reuse-limit.md) | PayPal-Request-Id 재사용 30일 한도 | D-187 |
| [ADR-0109 — 쇼핑 비서 도구 6개와 ctype 무관 검색](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md) | n-gram 검색 채택, 공유 LLM client, 도구 정책, 상한 | D-188 |
| [ADR-0110 — 판매자 반품 권고와 환불 승인 경로](../02-decisions/adr/ADR-0110-seller-return-refund-recommendation.md) | 결정 규칙 권고와 옵트인 LLM 검토, 환불은 기존 호출 | D-189 |
| [ADR-0111 — PayPal 기원 환불과 분쟁 기록](../02-decisions/adr/ADR-0111-provider-originated-refunds-and-disputes.md) | Provider 시작 환불은 기존 분개, 분쟁·거절은 미이동 | D-191 |
| [ADR-0112 — 정지 Seller의 판매·송금 차단](../02-decisions/adr/ADR-0112-seller-suspension-stops-sales-and-holds-payouts.md) | 판매,결제 제출,지급 차단, 완료 주문은 운영자 환불 | D-192 |
| [ADR-0113 — Buyer 미결 checkout 1건과 50개 상한](../02-decisions/adr/ADR-0113-buyer-checkout-hold-limits.md) | cart 잠금 아래 미결 checkout·수량 상한 확인 | D-193 |
| [ADR-0114 — 실모델 도구 루프 결함과 반품 검토 스위치](../02-decisions/adr/ADR-0114-live-model-findings-tool-loop-and-review-switch.md) | limit 힌트, 없는 줄 거절, 빈 응답 대체, 별도 스위치 | D-194 |
| [ADR-0115 — 분쟁 송금 보류와 운영자 종료, 취소 쿨다운](../02-decisions/adr/ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md) | 분쟁 보류 빈, 운영자 환불 종료 API, 취소 5분 | D-196 |
| [ADR-0116 — 차지백 재입금과 환불 잠금 순서, 분쟁 조회 비용](../02-decisions/adr/ADR-0116-chargeback-credit-back-refund-race-and-dispute-hold-read-cost.md) | V19 재입금 분개, 환불 잠금 순서, 보류 판정 7문장 | D-198 |
| [ADR-0118 — 보류 지급 재확인 간격과 나이 한도](../02-decisions/adr/ADR-0118-payout-hold-does-not-consume-dispatch-attempts.md) | 보류는 attempt_count 미소비, 나이 10% 간격, 60일 한도 | D-205, D-206 |
| [ADR-0119 — PayPal 대조와 누락 webhook pull 복구](../02-decisions/adr/ADR-0119-provider-truth-reconciliation-and-pull.md) | 정확한 provider ID 읽기 대조, 제한 pull, 자동 posting 금지 | D-208, D-209, [EXP-128](../03-experiments/EXP-128-paypal-transaction-and-webhook-pull-reconciliation.md) |
| [ADR-0120 — 인스턴스 간 provider 단계 claim](../02-decisions/adr/ADR-0120-provider-phase-claims-across-instances.md) | DB-clock claim·token fence, HTTP transaction 밖, 41초 lease | D-210 |
| [ADR-0121 — SLO 경보와 복구 목표, 원격 백업 보류](../02-decisions/adr/ADR-0121-ops-resilience-slos-and-recovery.md) | SLO 경보,대시보드,검증 script, 복구 목표 측정 0건 | D-211 |
| [ADR-0126 — pgvector 의미 검색 미채택](../02-decisions/adr/ADR-0126-pgvector-semantic-search-rejection.md) | pgvector 확장·공급자 부재로 미채택, n-gram 유지 | D-216, [EXP-140](../03-experiments/EXP-140-pgvector-semantic-search-cost-without-embedding-provider.md) |
| [ADR-0124 — 인기 상품 admission queue 편입](../02-decisions/adr/ADR-0124-hot-sku-admission-queue-and-waiting-ux.md) | Seller-SKU ticket, 429,Retry-After, 위치,ETA 계약 | D-214 |
| [ADR-0127 — 설정 키 도달 보장과 상수화](../02-decisions/adr/ADR-0127-config-keys-must-reach-settings-and-internal-values-are-constants.md) | relaxed binding 7개 key 배선, 내부 env 15개 상수화 | D-217 |
| [ADR-0125 — 공개 검색 1초 공유 캐시 채택](../02-decisions/adr/ADR-0125-public-search-shared-cache.md) | 검색 공유 캐시 allowlist, no-store 유지, replica 기각 | D-215 |
| [ADR-0122 — 인기 상품 재고 버킷 분할 기각](../02-decisions/adr/ADR-0122-inventory-stock-buckets.md) | 2,000/s 두 조건 기준 미달, 재고 불변식 통과 | D-212, [EXP-141](../03-experiments/EXP-141-hot-sku-bucket-split.md) |
| [ADR-0129 — 예약 생성 202와 polling 계약](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md) | 202, Location header, terminal 상태, idempotent replay | D-219 |
| [ADR-0166 — 온라인 마이그레이션 잠금 안전성](../02-decisions/adr/ADR-0166-online-migration-lock-safety.md) | 직접 lint, transactional-lock false, NOT VALID/VALIDATE, V10 전진 수정 | D-220, [EXP-188](../03-experiments/EXP-188-online-migration-lock-safety.md) |
| [ADR-0167 — 정산 조회 투영의 JVM과 DB 분리, 옵트인 도입](../02-decisions/adr/ADR-0167-settlement-projection-event-driven.md) | 옵트인 도입(기본 꺼짐) ✓ 결정(가정), ADR-0103 A3 기각 대체 | D-221, [EXP-189](../03-experiments/EXP-189-settlement-projection-distributed.md) |
| [ADR-0168 — 상품 검색 read model 이벤트 동기화](../02-decisions/adr/ADR-0168-catalog-search-read-model-event-sync.md) | 기본 경로 전환 ✗, 후보 C 후속 지정 | D-222, [EXP-190](../03-experiments/EXP-190-catalog-search-read-model.md) |
| [ADR-0169 — 알림·감사 Kafka consumer group](../02-decisions/adr/ADR-0169-notification-kafka-consumer-group.md) | 기본 경로 승격 ✗, 옵트인 유지 | D-223, [EXP-191](../03-experiments/EXP-191-notification-consumer-group-inbox.md) |
| [ADR-0170 — saga 재판정, DB 오케스트레이션 유지](../02-decisions/adr/ADR-0170-saga-pattern-recheck-3broker.md) | DB 오케스트레이션 유지, 재검토 트리거 갱신 (saga 용어 정의: [ADR-0163](../02-decisions/adr/ADR-0163-service-split-scoring-and-saga-pattern.md#saga-용어-정의-1259)) | D-224, [EXP-192](../03-experiments/EXP-192-choreography-3broker-recheck.md) |
| [ADR-0171 — OpenRTB 광고 입찰과 예산 원장](../02-decisions/adr/ADR-0171-ad-openrtb-bidding-and-budget-ledger.md) | `atlas-ad` 모듈, OpenRTB 부분집합, 조건부 UPDATE 예산, 멱등 이벤트, 만료 회수 | D-264 |
| [ADR-0172 — 광고 예산 버킷 hot row 경합과 샤딩](../02-decisions/adr/ADR-0172-ad-budget-bucket-sharding.md) | 예산 샤드 8개, 예약 샤드 기록, 합계 한도 유지, 1샤드 대비 8샤드 shed 3.25% -> 0.25% | D-265 |
| [ADR-0173 — 광고 소재·전환을 실제 판매 상품과 PAID 주문에 연결](../02-decisions/adr/ADR-0173-ad-retail-media-order-attribution.md) | catalog SKU 검증, 실제 상품 랜딩, PAID 주문, 클릭, 상품 일치 전환 귀속, 다중 인스턴스 중복 입찰 멱등성 | D-266 |
| [ADR-0174 — 광고 pacing, 분산 빈도 제한, 전환 가치 귀속](../02-decisions/adr/ADR-0174-ad-pacing-frequency-cap-value.md) | EVEN pacing, Redis sliding window frequency cap, PAID 항목 금액 기반 전환 가치·ROAS | D-267 |
| [ADR-0175 — 광고 클릭 attribution token 전파와 서버 전환 reconciliation](../02-decisions/adr/ADR-0175-ad-click-attribution-token-reconciliation.md) | 불투명 token 전파, 전환 API token 대조, PAID 주문 항목 reconciliation worker | D-268 |
| [ADR-0176 — Spring 자원 효율과 프로덕션 코드 구조 정리](../02-decisions/adr/ADR-0176-spring-resource-and-code-structure-cleanup.md) | 요청 경로 meter, hash, mapper 재사용과 설정 정렬, shard 가중치와 nested 구조 정리 | D-269, [EXP-199](../03-experiments/EXP-199-spring-resource-optimization.md) |
| [ADR-0177 — 이벤트 outbox fencing과 과분리 클래스 병합](../02-decisions/adr/ADR-0177-event-outbox-fencing-and-over-split-consolidation.md) | publisher 공통 batch, inbox와 webhook, audit fencing/검증, controller/DTO/중복 로직 병합 | D-270 |
| [ADR-0178 — 모듈 디렉터리 대소문자 통일과 설정 정리](../02-decisions/adr/ADR-0178-module-casing-and-config-cleanup.md) | `Atlas-*` 모듈명 통일, 죽은 YAML·중복 설정 제거 | D-271 |
| [ADR-0179 — EDA 전환 전제와 도입 근거 재조사](../02-decisions/adr/ADR-0179-eda-transition-preconditions-and-evidence.md) | EDA 5W1H, 외부 검증 수치, application write 예외 3→1 | D-272, [EXP-200](../03-experiments/EXP-200-eda-boundary-ownership-and-fairness-metric.md) |
| [ADR-0180 — Redis 외부 I/O의 DB transaction 경계 분리](../02-decisions/adr/ADR-0180-external-io-transaction-boundary.md) | catalog cache와 ad frequency Redis I/O transaction 밖 분리, release commit 뒤 실행 | D-273, [EXP-201](../03-experiments/EXP-201-external-io-transaction-boundary.md) |
| [ADR-0181 — 이벤트 경계 backlog와 inbox 관측성](../02-decisions/adr/ADR-0181-event-boundary-backlog-inbox-observability.md) | audit relay lag, oldest, stalled와 event_inbox backlog, lease gauge, alert 2개, panel 4개 | D-274, [EXP-202](../03-experiments/EXP-202-event-boundary-backlog-inbox-observability.md) |
| [ADR-0182 — 테스트 PostgreSQL 컨테이너 공유와 템플릿 DB](../02-decisions/adr/ADR-0182-shared-test-postgres-container.md) | 테스트 클래스별 database를 템플릿 clone으로 격리하고 JVM 단위 컨테이너 공유 | D-275, [EXP-203](../03-experiments/EXP-203-shared-test-postgres-container.md) |
| [ADR-0044 — 실제 구매 여정 기반 부하 시나리오](../02-decisions/adr/ADR-0044-journey-based-load-scenarios.md) | 실제 구매 여정 기반 부하 시나리오: 장바구니 추가 세션의 6%, 체크아웃 시도 장바구니 추가의 25%, 쓰기 직후 read-after-write 검증 | D-225 |
| [ADR-0070 — Backend CI 병렬 shard와 문서 검사 제외](../02-decisions/adr/ADR-0070-parallel-backend-ci.md) | Backend CI를 `changes`, `verify`, `app-tests`(4 shard), `backend` 판정 4단계로 분할, `docs/`와 Markdown 전용 PR은 Java 검사 생략 | D-226 |
| [ADR-0072 — 인프라 목록, 문서 근거, 저장소 반입 기준](../02-decisions/adr/ADR-0072-infrastructure-inventory-and-assumptions.md) | 인프라 목록 조사 결과 기록과 저장소 반입 기준: 일회성 하네스는 로컬 보관, 재현 절차는 문서에 기록 | D-227 |
| [ADR-0074 — shard 가중치 자동 생성(최근 30회)](../02-decisions/adr/ADR-0074-shard-weights-from-recent-runs.md) | shard 가중치를 최근 성공 30회 실행의 클래스별 평균으로 생성, 갱신은 보고서 확인 뒤 수동 `--write`와 일반 PR(자동 커밋 워크플로 없음) | D-228 |
| [ADR-0075 — 결제 모듈 경계 유지](../02-decisions/adr/ADR-0075-keep-payment-in-process.md) | 독립 결제 서비스 미생성, `atlas-payment` 모듈 경계 유지, 재검토 조건은 ADR 본문 | D-229 |
| [ADR-0128 — outbox autovacuum과 파티션 보류](../02-decisions/adr/ADR-0128-outbox-autovacuum-and-partition-decision.md) | outbox 테이블별 autovacuum과 이벤트·감사 파티션 보류(운영 비율 미확보, 전역 기본값 유지, DDL 변경 0건) | D-230 |
| [ADR-0130 — claim 거절 보상과 finalizer fencing](../02-decisions/adr/ADR-0130-checkout-claim-rejection-compensation-and-finalizer-fencing.md) | claim 거절 보상은 원격 workflow 영구 종결과 모든 location 해제 뒤에만 시작, finalizer lease owner fencing | D-231 |
| [ADR-0131 — 예약 이벤트 격리와 relay poison 처리](../02-decisions/adr/ADR-0131-reservation-event-quarantine.md) | relay poison 이벤트는 운영자 `quarantine-next`로 격리·재전송, 자동 skip과 cursor 재설정 미도입 | D-232 |
| [ADR-0133 — 환불과 provider 조정의 공유 잠금](../02-decisions/adr/ADR-0133-refund-and-provider-adjustment-shared-lock.md) | 우리 환불과 provider 조정이 `payment_attempt` 행 잠금을 공유해 capture 잔액 검사 직렬화 | D-233 |
| [ADR-0135 — 원장 드리프트 finding과 운영자 검토](../02-decisions/adr/ADR-0135-reconciliation-finding-operator-review.md) | 읽기 전용 scanner가 원장 drift를 `reconciliation_finding`에 기록, 운영자는 조회와 해결만 수행(자금 이동 0건, scanner 기본 `false`) | D-234 |
| [ADR-0136 — subscription billing과 dunning](../02-decisions/adr/ADR-0136-subscription-lifecycle-and-invoice-dunning.md) | subscription 1단계: plan, lifecycle, invoice 생성, dunning(3회 실패 시 `PAST_DUE`), auto-charge는 후속 | D-235 |
| [ADR-0137 — seller coupon 자동 promotion](../02-decisions/adr/ADR-0137-seller-coupon-auto-promotion.md) | 기존 `seller_coupon`을 자동 promotion까지 확장, 별도 promotion table 미생성 | D-236 |
| [ADR-0138 — OpenAI 호환 다중 공급자 failover](../02-decisions/adr/ADR-0138-multi-provider-llm-failover.md) | OpenAI 호환 다중 공급자 failover(`atlas.llm.multi-provider` 기본 `false`), 응답 시간 초과는 failover 제외 | D-237 |
| [ADR-0139 — LLM provider cooldown circuit](../02-decisions/adr/ADR-0139-llm-provider-cooldown-circuit-breaker.md) | LLM 공급자별 cooldown circuit(`failure-threshold` 3, `cooldown` 30초, `UNAVAILABLE`·`TIMEOUT`만 집계) | D-238 |
| [ADR-0140 — JWT 서명 key rotation](../02-decisions/adr/ADR-0140-jwt-signing-key-rotation.md) | JWT 서명 key ring: current·previous key 검증, 새 token은 current key로만 서명 | D-239 |
| [ADR-0141 — 모듈 table 소유권](../02-decisions/adr/ADR-0141-module-table-ownership.md) | 모듈 table 소유권을 `config/module-table-ownership.txt`에 고정, `ModularDataOwnershipTest`가 CI에서 강제 | D-240 |
| [ADR-0142 — inventory-location cell 격리](../02-decisions/adr/ADR-0142-location-cell-isolation.md) | inventory-location cell별 호출 격리(`LocationCellGuard`), cell circuit breaker는 옵트인(기본 false) | D-241 |
| [ADR-0143 — Kafka HA와 72시간 event 버퍼](../02-decisions/adr/ADR-0143-kafka-ha-and-buffer.md) | Kafka 3-broker HA(replication factor 3, min ISR 2, `acks=all`)와 72시간 event 버퍼, 로컬 HA 구성 | D-242 |
| [ADR-0144 — Redis Sentinel admission gate](../02-decisions/adr/ADR-0144-redis-sentinel-admission-gate.md) | Redis Sentinel admission gate 옵트인(기본 standalone), Redis Cluster 미도입 | D-243 |
| [ADR-0149 — Refund claim 보조 분리](../02-decisions/adr/ADR-0149-refund-claim-provider-ledger.md) | refund claim 보상, provider adjustment, 확정 원장 반영을 `OrderRefundServiceImpl`의 private static nested class로 분리 | D-245 |
| [ADR-0150 — Service 분해 경계](../02-decisions/adr/ADR-0150-service-decomposition-boundary.md) | Service 분해 경계: top-level 보조 class는 독립 상태, 별도 transaction·lock, module 계약일 때만 허용, 줄 수 기준 분리 revert | D-246 |
| [ADR-0151 — Payout 승인 상태 guard의 계층 위치](../02-decisions/adr/ADR-0151-payout-approval-state-guard.md) | payout 승인 가능 상태 판정은 settlement service가 소유(port, adapter, 별도 state machine class 추가 0건) | D-247 |
| [ADR-0152 — Layered provider와 service 이름](../02-decisions/adr/ADR-0152-layered-provider-and-service-naming.md) | 외부 adapter는 `application.provider.*`, payout 보조 service는 `settlement.service`로 옮겨 계층 이름 규칙에 정렬 | D-248 |
| [ADR-0153 — Service 계층 의존 계약](../02-decisions/adr/ADR-0153-service-layer-dependency-contract.md) | 계층별 허용·금지 의존 계약 고정(Controller의 repository 직접 의존 금지 등) | D-249 |
| [ADR-0154 — Service package value type 경계](../02-decisions/adr/ADR-0154-service-value-type-boundary.md) | service package의 값 타입과 구현 정책을 소속 계층(`model`, `service.impl`)으로 이동 | D-250 |
| [ADR-0155 — webhook retry batch와 budget](../02-decisions/adr/ADR-0155-paypal-webhook-retry-batch-budget.md) | webhook retry batch claim(기본 20), retry budget 비율 0.1, full jitter, 최대 8회 시도 | D-251 |
| [ADR-0156 — model package 범위](../02-decisions/adr/ADR-0156-model-config-scope.md) | `model` package 범위를 상태 enum과 계약 값 타입으로 제한 | D-252 |
| [ADR-0157 — Priority별 load shedding](../02-decisions/adr/ADR-0157-prioritized-load-shedding.md) | priority 5단계(`CRITICAL`~`BACKGROUND`)별 in-flight 상한, 도달 시 503 `LOAD_SHED`와 `Retry-After` | D-253 |
| [ADR-0158 — 위치별 출고 전 부분 취소](../02-decisions/adr/ADR-0158-location-scoped-seller-cancellation.md) | 출고 전 seller 부분 취소 API(order item·fulfillment location 단위), 지정 location만 재입고 | D-254 |
| [ADR-0159 — Redis global load shedding](../02-decisions/adr/ADR-0159-global-load-shedding-concurrency.md) | Redis sorted set 기반 global load shedding gate 선택형(기본 비활성, `CRITICAL`과 `HIGH`만 사용), Redis 오류는 fail-open·fail-closed 설정 준수 | D-255 |
| [ADR-0160 — 용량 산식과 saga·서비스 분리 경계](../02-decisions/adr/ADR-0160-capacity-model-and-saga-boundaries.md) | 용량 산식 기호와 saga·서비스 분리 경계 정본화, 서비스 분리는 네 조건 중 둘 이상 성립 시에만 후보, 결제 서비스 분리 미승인 | D-256 |
| [ADR-0161 — keyset 튜플 비교와 환불 부분 인덱스](../02-decisions/adr/ADR-0161-keyset-row-comparison-and-refund-partial-indexes.md) | keyset 다음 쪽 조건을 튜플 비교로 변경, 환불 부분 인덱스 2개(V39) | D-257 |
| [ADR-0162 — capture 환불 합계 상한의 DB 최종 가드](../02-decisions/adr/ADR-0162-refund-cap-db-guard.md) | capture 환불 합계 상한의 DB 지연 제약 트리거(V40)와 마지막 센트 보존 | D-258 |
| [ADR-0164 — drift scan 키 구간 batch](../02-decisions/adr/ADR-0164-drift-scan-key-range-batches.md) | drift scan을 기본 키 구간 100,000행 batch로 분할, scanner 기본 비활성 유지 | D-259 |
| [ADR-0165 — Idempotency-Key 공통 계약](../02-decisions/adr/ADR-0165-idempotency-key-contract.md) | `Idempotency-Key` 공통 계약: key 선점 뒤 side effect, 사실 불일치는 `409`(`422` 미도입) | D-260 |
| [ADR-0145 — Payment phase executor 분리](../02-decisions/adr/ADR-0145-payment-phase-executor.md) | 줄 수 기준 분리, ADR-0150이 철회 | D-244 |
| [ADR-0146 — Admission expiry sweeper 분리](../02-decisions/adr/ADR-0146-admission-expiry-sweeper.md) | 줄 수 기준 분리, ADR-0150이 철회 | D-244 |
| [ADR-0147 — Order expiry·capture 분리](../02-decisions/adr/ADR-0147-order-expiry-and-capture.md) | 줄 수 기준 분리, ADR-0150이 철회 | D-244 |
| [ADR-0148 — Checkout result·expiry 분리](../02-decisions/adr/ADR-0148-checkout-result-and-expiry.md) | 줄 수 기준 분리, ADR-0150이 철회 | D-244 |

## 검증 상태

- `측정`: 테스트 수와 통과 기록이 같은 행에 붙은 결정(D-079~D-087 등)
- `가정`: `✓ 결정(가정)` 행, 바꿀 조건은 같은 행
- `운영 게이트`: LG-1 등 외부 자격 / 승인 대기 행(D-087)
- `설계상 제외`: 코드 변경 0건 문서 결정, 근거는 연결 ADR
- `추가 검증`: EXP 링크가 붙은 행
