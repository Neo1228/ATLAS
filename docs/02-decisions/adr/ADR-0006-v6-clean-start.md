# ADR-0006: V6 새로 시작 migration

- 상태: ✓ 확정
- 날짜: 2026-11-03
- 담당: 프로젝트 책임자
- 관련 결정: [D-055](../../00-governance/decision-log.md). D-049의 Seller-SKU 소유권, 공유 재고, 전역 FIFO/K 유지
- 관련 요구사항: [FR-004](../../01-requirements/requirements-index.md)
- 대체 범위: ADR-0005의 기존 데이터 전환 방법만. 나머지 도메인 결정은 유지

## 배경

- ADR-0005의 초기 데이터 전환안
  - 대상: V1–V5 Campaign 데이터의 Seller-SKU 구조 전환
  - 전제: 소유권 mapping, 재고, K, queue 통합
- 소유자 결정: 기존 데이터 보존 없이 새로 시작
- 추정 mapping이나 자동 병합은 Campaign 오결합, 조용한 초기화는 데이터 손실 유발

## 결정

- V1–V5의 application table에 행 1개 이상 존재 시 V6는 DDL 전 실패
- 실패 시 기존 데이터와 schema 미변경
- 기존 application table 공백 시 V1–V5 schema 제거, 현재 Seller-SKU schema 신규 생성
- 기존 data mapping, aggregate, backfill, 보존 미수행
- 기존 local data 필요 시 애플리케이션 밖에서 명시적 보관, 초기화 후 빈 DB 시작
- 앱은 기존 데이터 자동 삭제나 조용한 초기화 미수행
- D-049의 도메인 결정 유지
  - Seller-SKU 소유권, Campaign 간 공유 재고, 전역 FIFO/K
  - Campaign별 TTL, idempotency 범위 등
  commas 5 → S2. Split:
  - Seller-SKU 소유권과 Campaign 간 공유 재고, 전역 FIFO/K 유지
  - Campaign별 TTL, idempotency 범위 등 D-049의 도메인 결정 유지

## 근거 보강

- **주장**: V1–V5 application table에 행 1개 이상 존재 시 V6는 DDL 전 실패, 공백 시에만 V1–V5 schema 제거와 현재 Seller-SKU schema 신규 생성
- **측정 환경/표본**: `설계상 제외`(정책 결정 문서, 보유 row 수, 대상 table 수, 전환 소요 시간, 적용 시점 DB 규모 기록 부재)
- **가정/가설**: 추정 mapping / 자동 병합의 Campaign 오결합 위험이 데이터 보존 가치보다 크다는 소유자 판단; 기존 local data는 애플리케이션 밖 명시 보관 전제
- **공식/재계산**: 용량 공식 미해당; 가드 조건은 V1–V5 application table별 `count(*) > 0` 검사 1회, 실패 시 schema / data 무변경
- **신뢰도/한계**: 정책 결정 근거; 실제 migration 실행 결과와 운영 DB 적용 사례는 `설계상 제외`(배포 시점), 기존 데이터 보유 DB는 사람의 archival/reset 없이 차단
- **정본 링크**: [capacity-claim-register](../capacity-claim-register.md) §5 용량 주장 미등록, 도메인 결정 유지 [ADR-0005](ADR-0005-seller-sku-inventory-global-admission.md)

## 결과와 한계

- 기존 데이터 보유 DB에서는 사람의 별도 archival/reset 없으면 V6 적용 차단
- 빈 V1–V5 DB만 fresh schema 전환
- 기존 데이터 변환, 복구는 이 migration 범위 외

## 추적

- [D-055](../../00-governance/decision-log.md)
- [FR-004](../../01-requirements/requirements-index.md), [Q-002/Q-003](../../01-requirements/requirements-index.md#assumptions-and-open-questions)
- [ADR-0005](ADR-0005-seller-sku-inventory-global-admission.md) — Seller-SKU 도메인 결정 유지, 기존 데이터 전환 방식만 이 ADR로 대체

## 검증 상태

- 가드 조건: `계산`(V1–V5 application table별 `count(*) > 0` 검사 1회, 실패 시 schema / data 무변경)
- 적용 표본 / 소요 시간: `설계상 제외`(정책 결정 문서, 실행 기록 부재)
- 운영 DB 적용 사례: `설계상 제외`(배포 시점, 기존 데이터 보유 DB는 archival/reset 없이 차단)
- 데이터 보존 가치 판단: `가정`(소유자 판단, 추정 mapping 오결합 위험)
