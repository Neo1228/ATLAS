# ADR-0077: Reorder 멱등 record 보존과 재검토 조건

- 상태: Accepted
- 날짜: 2026-11-25
- 관련 결정: [ADR-0008](ADR-0008-catalog-cart-order-boundaries.md), [D-063](../../00-governance/decision-log.md), [D-141](../../00-governance/decision-log.md)
- 근거: [EXP-083](../../03-experiments/EXP-083-reorder-idempotency-retention.md), [Issue #620](https://github.com/Neo1228/ATLAS/issues/620)

## 문제

- Reorder 동작
  - terminal Cart Order의 line을 Buyer Cart에 합산
  - 같은 `Idempotency-Key` 재시도의 재합산 방지용 `order_reorder_request` record([Q-012](../../01-requirements/requirements-index.md#assumptions-and-open-questions))
- 결정 전 항목
  - record 보존 기간
  - 정리 job 필요 여부
- 요구사항 색인 지침: storage 영향의 실측 전 운영 규모 해석 배제

## 결정

- record 영구 보존, 정리 job 미도입
- 코드 변경 0건
- 재검토 조건 확인 시 재판단
- 근거: 로컬 측정(PostgreSQL 18.6, 100만 행 이하, 합성 데이터)
  - 조건과 한계: [EXP-083](../../03-experiments/EXP-083-reorder-idempotency-retention.md)

| 항목 | 값 |
| --- | --- |
| 행당 저장(heap + PK index), 100만 행 | typical(UUID 36자 key) 약 310 B, 상한 근처(252자 key) 약 1.58 KB |
| 요청당 증가(typical, 5,000건) | 316 B |
| 운영 코드 SQL | 2문장, seq scan 경로 0건 |
| record 삭제 뒤 같은 key 재요청(통합 테스트 1회) | HTTP 200, 같은 SKU 수량 5에서 7로 중복 합산 |
| `idempotency` 계열 key 컬럼 테이블 | `V1__baseline.sql` 74개 중 18개 |

- 운영 코드 SQL 세부: PK 전체 일치 조회, `INSERT ... ON CONFLICT DO NOTHING` 2문장, seq scan 경로 0건
- `idempotency` 계열 key 컬럼 테이블 세부
  - 이 테이블을 뺀 17개 테이블의 행 삭제 운영 코드: 0건
  - 운영 코드 `DELETE` 범위: 계정 MFA, 인증 throttle, wishlist, PayPal webhook retry
  - `@Modifying` 쿼리: UPDATE만

- 정리 도입 시 최대 위험: 저장 공간이 아니라 정확성
  - Reorder 효과: Cart 수량 합산, 합산은 멱등 아님
  - record 소멸 뒤 같은 key 재시도: 오류 없이 재합산(위 측정)
  - 정리 전제: "만료된 key 재시도는 거절한다"는 규칙
  - 확인 0건: 이 API의 key 유효 기간 계약, 필요한 재시도 window
- 보존 비용: 작고 선형
  - 100만 행 기준 약 0.3 GB(typical)
  - 정리 job과 index 추가 이득: 측정 0건
- 행 증가 요인: Order 수가 아니라 성공한 Reorder 요청 수
  - 같은 Order를 다른 key로 여러 번 Reorder: 각각 1행
  - 상한 결정 요인: 요청률
  - 이 endpoint 빈도 제한: 애플리케이션 코드 0건

### 재검토 조건

- 해당 항목 확인 시 정리 정책(TTL 또는 cascade) 재설계
- 조건 1: `pg_total_relation_size('order_reorder_request')` 1 GiB 도달
  - 성격: 측정값이 아니라 점검 시점 판단값
  - 측정 환산(추정): typical 약 350만 행, 상한 근처 key 약 68만 행
- 조건 2: Order 삭제 또는 Buyer 데이터 삭제 기능 도입
  - 현재 차단: FK `source_order_id`
  - cascade 전제: `source_order_id` index(100만 행 31.6 MB, +10.2%)
- 조건 3: `Idempotency-Key` 유효 기간의 API 계약 확정
- 조건 4: Reorder 효과 변경으로 같은 key 재시도가 Cart 무변경
  - 이때 정리: 정확성 위험 0건
- 확인 쿼리(읽기 전용): `SELECT pg_total_relation_size('order_reorder_request'), (SELECT count(*) FROM order_reorder_request);`

## 대안과 버린 이유

| 대안 | 버린 이유 |
| --- | --- |
| TTL 정리 job(`created_at` 기준 배치 삭제) | seq scan과 index 유지 부담, worker·설정 3종 증가, 만료 규칙 선행 |
| Order 보존에 맞춘 cascade | 삭제할 Order 0건, 재요청 중복 합산 위험, Order 삭제 시 결정 |
| 영구 보존(채택) | 코드·스키마 변경 0건, 점검 시점은 조건 1 |

- TTL 정리 job(`created_at` 기준 배치 삭제): 미채택
  - `created_at` index 부재 시: 500행 배치가 seq scan(100만 행에서 9,181 page)
  - index 존재 시: index 1개 추가 유지(+22.5 B/행, +7.3%)
  - 증가 요소: 새 worker, 설정 3종(보존 기간, 배치 크기, 주기)
  - 실패 차단 전제: 별도 만료 규칙(정리 뒤 재시도 중복 합산)
  - 이득: 행당 310 B 수준 저장 공간, 재시도 window 근거 0건
- Order 보존 cascade: 현재 실행 0건(삭제할 Order 0건)
  - 구현 전제: FK `ON DELETE CASCADE`, `source_order_id` index(+31.6 B/행)
  - 위험: 같은 Order 재요청의 Cart 중복 합산
  - 결정 시점: Order 삭제 도입 시
- 영구 보존(채택): 코드와 스키마 변경 0건, 정리 뒤 중복 합산 경로 0건
  - 대가: 테이블 크기 감소 0건
  - 점검 시점: 조건 1

## 결과와 한계

- 코드 변경 0건
- 측정 범위: 100만 행 이하 합성 데이터
  - 미보장: 운영 규모, 지연, 장애 비용
  - 측정 0건: 100만 행 초과 구간, bloat, 백업 영향
- 확인 0건: 클라이언트 실제 재시도 window, 프록시 계층 빈도 제한 여부
- 관측 수단: 알림과 대시보드 0건
  - 조건 1 확인 주체: 사람, 위 쿼리 사용

## 실패 경로와 되돌리기

- 정리 job 부재: 같은 key 재시도는 항상 record 조회 후 기존 Cart 반환
  - 통합 테스트 `terminalCartOrderCanBeReorderedWithCurrentCatalogAndIdempotentCartMerge`: 같은 key 재시도에서 Cart 수량 5 유지 확인
- record 수동 삭제: 같은 key 재시도 재합산
  - 운영 중 수동 삭제 금지
- 되돌리기: 문서 전용 PR, revert 시 Q-012 결정 전 복귀
  - 이후 정리 도입 시 삭제 행 복구 0건
  - 도입 전 선행: 재시도 window 계약, 만료 규칙

## 후속

- 재검토 조건 확인 시 정리 방식 재결정
- 그 전 확인: 같은 쿼리로 크기와 행 수 재측정

## 검증 상태

- `측정`: 100만 행 이하 합성 데이터, record 보존 비용 약 0.3 GB
- `계산`: 보존 비용의 행 수 선형 비례
- `설계상 제외`: 100만 행 초과 구간, bloat, 백업 영향(측정 0건)
- `운영 게이트`: 클라이언트 실제 재시도 window, 프록시 빈도 제한(계약 확인이 수용 기준)
