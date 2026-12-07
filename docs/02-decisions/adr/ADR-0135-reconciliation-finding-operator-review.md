# ADR-0135: 원장 드리프트 finding과 운영자 검토

- 상태: Accepted
- 날짜: 2026-12-07
- 관련:
  - [#1053](https://github.com/Neo1228/ATLAS/issues/1053)
  - [ADR-0116](ADR-0116-provider-refund-and-reversal-reconciliation.md)
  - [ADR-0133](ADR-0133-refund-and-provider-adjustment-shared-lock.md)
  - [ADR-0134](ADR-0134-idempotency-request-facts.md)

## 배경

- 주문, 결제, 정산의 capture, refund 기록 장기 불일치에도 기존 점검은 settlement 내부 불변식과 read-only SQL에 머묾
- 운영자의 PayPal 거래·seller statement 대조가 수동
- 자동 자금 이동은 금전 위험으로 금지

## 결정

**읽기 전용 scanner가 드리프트를 `reconciliation_finding`에 남기고, 운영자는 조회·해결 상태만 바꾼다.**

1. `reconciliation_finding` unique key: `(check_name, source_type, source_id)`
2. scanner check
   - `ORDER_REFUND_PAYMENT_JOURNAL_MISMATCH`
   - `CAPTURE_WITHOUT_SETTLEMENT_JOURNAL`
   - `SETTLEMENT_JOURNAL_WITHOUT_PAYMENT_ATTEMPT`
3. 반복 scan: 같은 key의 `last_seen_at` 갱신, RESOLVED finding이 다시 검출되면 OPEN으로 재개
4. 운영자 API: `GET /api/internal/payment/recovery/reconciliation-findings`, `POST .../{findingId}/resolve`
5. 해결: `resolved_by`, `resolved_at`, `resolution_note`와 `domain_audit_event` 기록
6. 실행: `atlas.reconciliation.scanner.enabled` 기본 `false`, provider 호출 0건, DB read-only query
7. 자금 이동, 자동 재처리, provider 조회 0건

## 결과

- 운영자: OPEN finding 최신순 조회, 사유를 남긴 해결
- 같은 드리프트 재발: RESOLVED finding의 OPEN 재개
- scanner 중복 실행은 unique key로 멱등
- finding은 원장을 바꾸지 않으므로 scanner 장애의 결제, 정산 경로 차단 0건

## 검증

- `PaymentRecoveryIntegrationTest.reconciliationScannerCreatesAnOpenFindingAndReopensAfterAResolvedDriftIsDetectedAgain`
- operator endpoint Basic Auth test
- V35 migration

## 남은 범위

- checkout capture seller split audit
- orphan settlement journal owner audit
- finding resolution 뒤 실제 원장 보정 절차
