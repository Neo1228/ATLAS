# ADR-0085: V1 채널, 운영자 역할, 잔여 범위, 지급 일정

- 상태: 채택(제안 PR, 병합은 통합 담당), 문서 결정, 코드 변경 0건
- 날짜: 2026-11-25
- 관련: [ADR-0027](ADR-0027-account-jwt-authentication.md), [ADR-0052](ADR-0052-settlement-fee-reserve-payout.md), [ADR-0057](ADR-0057-financial-operation-outbox-and-payout-reconciliation.md)
- 관련: [ADR-0078](ADR-0078-payout-operator-controls-production-gate.md), [ADR-0083](ADR-0083-admission-operational-values-and-lock-failure.md)
- 추적: [Q-002, Q-007, Q-010, Q-013](../../01-requirements/requirements-index.md#assumptions-and-open-questions), [D-153](../../00-governance/decision-log.md), [D-154](../../00-governance/decision-log.md)
- 추적(계속): [D-155](../../00-governance/decision-log.md), [D-156](../../00-governance/decision-log.md), [Issue #641](https://github.com/Neo1228/ATLAS/issues/641)

## 문제

- 결정 전 질문 4건
  - 채널별 재고 할당(Q-002), 운영자 역할(Q-007)
  - 이커머스 잔여 범위의 V1 cut-line(Q-010), 지급 일정과 maker-checker(Q-013)
- 부작용: 구현 방향 질의마다 같은 질문의 반복
- 공통 성격: 외부 사실(실제 판매 채널 수, 운영 인력, 회계) 부재
- 처리 방침: **가정 명시 + 가장 단순한 값** 결정

## 결정

### Q-002 채널 할당: V1 공유 재고 pool

- **사실(코드 읽기, Q-002 행)**
  - inventory pool key: `(Seller, SKU, location)`, 판매 채널과 무관한 재고 공유
  - 채널별 주문 가능성(D-076/FR-013): 구현 완료, 수량 할당 부재
- **대안**
  - (가) 채널별 수량 쿼터: 채널 둘 이상의 실제 사용, 한 채널의 재고 독점과 타 채널 차단 사례 필요, 현재 근거 부재
  - (나) 채널별 우선순위와 예약: 같은 사유
  - 선택: 현재 구조 유지
- **가정**: 판매 채널은 `ONLINE_STORE`, `CAMPAIGN` 둘, 한 Seller-SKU 수요의 채널 간 경쟁과 한쪽 기아는 V1 규모에서 드묾
- **바꿀 조건**: Campaign 중 같은 SKU 일반 판매의 재고 소진 차단 Seller 신고, Seller의 채널별 안전 재고 요구
- **되돌리기**: 미해당(코드 변경 0건), 도입 시 `inventory_pool` 위 채널 쿼터 추가의 새 변경

### Q-007 운영자 역할: 단일 설정 계정 유지

- **사실**
  - 운영자 인증: `SettlementPayoutOperatorSecurityConfiguration`의 HTTP Basic 단일 설정 자격 증명
  - 사람별 신원, MFA, 운영자 간 maker-checker: 부재(ADR-0078 사실 1)
  - role: `ROLE_SETTLEMENT_PAYOUT_OPERATOR` 하나
- **결정**: V1(Sandbox, feature flag 꺼짐)은 단일 계정 유지
  - 사람별 role 모델: ADR-0078 gate 7(사람별 신원, MFA, 승인자 ≠ 검증자)에 이미 포함 → 새 gate 미생성
  - 사람별 신원 제공자: 앱이 아닌 IdP와 gateway, 앱은 principal 이름의 사람 1명 지시 전제만 사용(ADR-0078 결정 3)
- **constant-time 진술(구분)**
  - **보장**
    - Signup, verification, reset 요청: 계정 존재 여부와 무관하게 같은 HTTP status와 body(ADR-0027)
    - 로그인: 없는 이메일에도 프로세스 생성 더미 hash로 PBKDF2 실행, 응답 시간 차이 축소(`AccountServiceImpl`의 `dummyLoginPasswordHash`, 코드 읽기)
    - 서비스 토큰 비교: constant-time(ADR-0059)
  - **미보장**
    - Signup, verification, reset의 SMTP 전달 여부에 따른 응답 시간 평준화(ADR-0027 명시)
    - 로그인 전체 경로의 모든 입력 동일 시간 주장
    - 존재 계정의 추가 row lock과 token 발급 → 시간 차이 0의 측정 부재
    - **"constant-time 비노출" 주장 배제**
- **바꿀 조건**: Live 지급 승인, 두 번째 운영자 투입
- **되돌리기**: 미해당

### Q-010 잔여 범위 cut-line과 순서

| 항목 | V1 | 결정과 가정 값(feature-config, 코드 기본값 아님) |
|---|---|---|
| Global taxonomy | **제외** | Seller-owned 카테고리 트리(D-077) 유지 |
| Ranking, 추천 | **제외** | 현재 정렬(검색 일치, 생성 순)만 |
| 반품 기간 | **포함, 값 정의** | 수령 후 **7일** 안 return 요청(가정) |
| 검수 기한 | **포함, 값 정의** | Seller 수령 확인 후 **5영업일** 안 검수 완료(가정) |
| write-off | **제외** | 검수 불합격 수량은 "재고 복원 안 함, 환불 안 함"(D-068) |
| 재검수 | **제외** | 이의 제기 절차는 운영 인력 확정 후, V1은 검수 결과 1회 |
| 재입고 통제, 판매 중 capacity 조정 | 포함(구현됨, Q-002) | 변경 0건 |

- **Global taxonomy 제외 근거**
  - 전역 분류: Seller 둘 이상의 동일 상품 판매 전제
  - 가정: V1 Seller 수 적음, 상품 Seller 소유
- **Ranking 제외 근거**: 판매 이력 축적 전 순위 입력 부재
- **반품 기간**
  - 속성 이름(후속): `atlas.order.return.window`(`P7D`)
  - 현재 코드: 반품 요청 기한 미검사(`git grep` 기한 설정 0건)
- **검수 기한**
  - 속성: `atlas.order.return.inspection-deadline`(`P7D`로 달력일 근사)
  - 초과 시: 운영자 알림만(자동 환불 없음)
- **write-off 제외 근거**: 별도 손실 처리와 회계는 Live 정산 gate와 함께
- **순서(구현은 이 ADR 범위 밖)**
  1. 반품 기간, 검수 기한 속성과 기한 검사(상태 전이 테스트)
  2. Live 지급 gate(ADR-0078) 완료 후
  3. 판매량 축적 후 ranking
  4. Seller 둘 이상의 동일 상품 판매 시작 시 global taxonomy
  - 기준: 돈과 재고 관련 항목 선행, 노출 개선 후행
- 7일과 5영업일: 근거 정책이 아닌 가정, 실제 Seller·소비자 정책(법정 청약 철회 기간 등) 확인 0건, feature-config라 코드 변경 없이 조정
- **바꿀 조건**: 법무·정책 확정, 실제 반품 사례의 기한 초과 빈발
- **되돌리기**: 속성 제거 시 기한 검사 부재(현재 동작)

### Q-013 지급 일정과 maker-checker

- **V1 일정**
  - 지급 생성: Seller 요청으로만(Q-013 현재)
  - `@Scheduled` 지급 생성: 부재(ADR-0078 사실 1) → 자동 주기 지급 제외
  - 이유: 승인자와 funding, 보내는 국가 적격성(gate 1, 2, 4)의 폐쇄 전 자동화로 인한 사고 범위 확대
- **Live 가정(Live 개시 시 초안)**
  - 지급 요청 최소 금액: **USD 10**
  - 요청 주기: Seller당 **주 1회 이하**
  - 건당 앱 상한: **USD 5,000**
    - 근거: PayPal 건당 한도 등록 수취인 USD 60,000의 약 1/12
    - 출처: ADR-0078 gate 6 "앱 상한을 둘지, 값"의 초안
  - 성격: 근거 정책이 아닌 **가정**, PayPal 수수료(일반적으로 변동 2%, 상한 있음)와의 비율 미검토
  - 속성 이름(후속): `atlas.settlement.payout.minimum-amount`, `...max-amount-per-payout`, `...min-interval`
- **maker-checker 구현 선행 조건**
  1. 운영자 사람별 신원(IdP 또는 gateway의 principal 1인 보장)
  2. 그 신원의 `verified_by`와 승인자 actor 기록
  3. 이후 `PayoutDispatchApprovalService.approve`의 프로필 `verified_by`와 승인자 비교(같으면 거절)
  - 현재: 신원 1개, 비교 시 모든 승인 거절(ADR-0078 결정 2), 미구현
- **구현 계획(순서)**
  1. IdP/gateway 결정(앱 밖)
  2. 운영자 chain을 JWT/OIDC principal로 전환, `ROLE_SETTLEMENT_PAYOUT_OPERATOR`를 claim에서 판독
  3. 승인 시 `verified_by ≠ approver` 검사와 PostgreSQL 통합 테스트(변경 전 실패, 변경 후 통과)
  4. Live 값 속성 도입
- **바꿀 조건**: Live gate 1, 2 폐쇄
- **되돌리기**: 미해당(코드 변경 0건)

## 한계

- 네 결정 모두 코드와 측정 없이 가정 기반
- 반품 7일, 검수 5영업일, USD 10/5,000
- 주 1회: 외부 정책과 회계 근거 확인 0건
- 보내는 국가 적격성: not confirmed(ADR-0078 gate 2)

## 검증 상태

- `가정`: 반품 7일, 검수 5영업일, 지급 USD 10 / 5,000, 주 1회
- `가정`: V1 채널 둘, Seller-SKU 채널 경쟁 드묾
- `설계상 제외`: 실제 채널 수와 운영 인력, 회계 정책, 외부 사실 부재
- `운영 게이트`: Live 지급, ADR-0078 gate 1, 2, 4 폐쇄 전 차단
- `설계상 제외`: constant-time 로그인 전체 경로, 측정 부재로 주장 배제
