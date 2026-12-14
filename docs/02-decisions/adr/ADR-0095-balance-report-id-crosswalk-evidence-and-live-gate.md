# ADR-0095: 잔액 보고서 ID 규칙 실측과 Live gate

- 상태: 채택(제안 PR, 병합은 통합 담당)
  - 범위: V1 완료
  - Live gate LG-1: 아래 기준으로 폐쇄
- 날짜: 2026-11-26
- 관련: [ADR-0026](ADR-0026-paypal-sandbox-payments.md)(D-085/D-087), [ADR-0033](ADR-0033-paypal-balance-report-reconciliation-history.md)
- 관련: [EXP-103](../../03-experiments/EXP-103-balance-report-id-crosswalk-real-sandbox.md), [EXP-081](../../03-experiments/EXP-081-paypal-double-vs-sandbox.md)
- 추적: [Q-006](../../01-requirements/requirements-index.md#assumptions-and-open-questions), [D-170](../../00-governance/decision-log.md)

## 문제

- Q-006 대사 규칙 근거: 공개 문서와 직접 쓴 fixture 한정
  - `Sale: Record ID == provider_capture_id`
  - `Refund: Record ID == provider_refund_id`, `Related Record ID == capture_id`
- 상태 "실 merchant report 확인 대기(◐)": 확인 범위, 남은 확인 범위, 폐쇄 시점의 미기재

## 결정

1. **ID 규칙 근거: 실제 Sandbox 거래 기록 교차 검증까지로 폐쇄**
   - Transaction Search(`GET /v1/reporting/transactions`)의 `transaction_id`: Payments v2 capture ID, refund ID와 동일
   - 환불 기록 `paypal_reference_id`(`paypal_reference_id_type=TXN`): 원 capture ID와 동일
   - 집계 근거: [EXP-103](../../03-experiments/EXP-103-balance-report-id-crosswalk-real-sandbox.md) 표
   - Balance report `Record ID` 정의 "거래 고유 ID", `Related Record ID` 정의 "환불이 가리키는 원 판매 거래 ID"와 의미 동일
   - 두 산출물 ID 동일성의 PayPal 보증: 부재
   - 이 확인의 범위: 규칙 ID 쪽 근거, 실제 보고서 확인 대체 아님(결정 3)
2. **파서의 공식 열 구성 정합(코드 변경)**
   - 공식 샘플 CSV 전체 투입: 수정 전 보고서 전체 거절
   - 원인 1: `Fees/Scheme Fees` 행의 `Record ID`, `Gross Transaction Amount` 공백
   - 원인 2: 순액과 수수료를 문서에 없는 열 이름(`Net amount`, `Total fees net billed`)에서만 판독, 공식 열(`Net Transaction Amount`, `Total Net Fees`)은 항상 null
   - 수정: 공식 열 이름 병행 판독
   - Record ID와 총액 공백 허용: `Sale`, `Refund` 아닌 종류 한정, 해당 행 `UNMATCHED` 유지
   - 빈 Record ID: 상호 `DUPLICATE` 미분류
   - `Sale`, `Refund`의 ID와 총액 필수 규칙: 유지
3. **실제 merchant Balance report 확인: Live gate LG-1 분리**
   - 이 저장소 Sandbox 자격 증명: Balance Reconciliation CSV 수신 불가 확인(외부 차단, EXP-103 "결과")
   - V1 동작: CSV 없이 exact-ID 규칙(불확실 시 `UNMATCHED`, 충돌 시 `MISMATCH`, fuzzy 매칭 없음)

## Live gate LG-1 (실제 보고서 확인)

| 항목 | 내용 |
| --- | --- |
| 닫는 기준 | 실제 merchant CSV 1개, 매처 dry-run, 아래 조건 충족(결제, 주문, 재고, 정산 0) |
| 기준 1 | 보고서의 `INVALID_REQUEST` 거절 0(파서 통과) |
| 기준 2 | `Sale`, `Refund` 행 전부 `MATCHED`, 또는 provider 기록으로 미생성 거래 설명(`GET /v2/payments/captures/{id}` 404, 다른 merchant 거래) |
| 기준 3 | 나머지 행(`Fees`, `Withdraw money` 등): 사유 코드 `UNSUPPORTED_PROVIDER_RECORD_TYPE`, `BANK_STATEMENT_REQUIRED_FOR_TRANSFER_ID`로 `UNMATCHED`, `MISMATCH`와 `DUPLICATE` 0 |
| 필요한 외부 입력 | (a) Report access 계정 CSV 1개, 같은 기간 ATLAS DB, SFTP, 최대 48시간 |
| 기록 위치 | 결과: 새 EXP 문서에 행 종류별 집계(사유별 건수), 보고서 원본과 계정 식별자 미게시 |
| 닫히기 전 V1 동작 | 불확실 행 `UNMATCHED` 유지, 운영자 판독. 오탐 `MATCHED` 경로 0(정확 ID, 상태, 통화, 부호 총액 일치 필요) |
| 재검토 트리거 | Live 전환 gate([ADR-0078](ADR-0078-payout-operator-controls-production-gate.md)) 또는 Report access 확보 중 빠른 시점. 지급 gate 11개와 별개 |

- LG-1 입력 상세: Live 또는 Sandbox business merchant 계정의 Report access
- LG-1 입력 상세: 기간 내 ATLAS `Sale` 1건 이상과 환불 1건 이상, Secure FTP 사용자 생성(최대 48시간)
- 대안 상세: Sandbox SFTP의 구매자(personal) 자격과 외부 차단
- 대안 상세: Transaction Search의 V1 범위 밖, LG-1 반복 차단 시 새 ADR 재고

## 대안

| 대안 | 판단 |
| --- | --- |
| 아무것도 하지 않고 미결 표기 유지 | 확인과 확인 대기 혼재, 완료 여부 판독 불가. 기각 |
| Sandbox SFTP 보고서 확인 | 구매자 자격 증명만 보유, merchant 로그인, report access, SFTP 사용자 부재 |
| 보고서 대신 Transaction Search를 대사 원천으로 | 저장소 자격 증명으로 동작(범위 `reporting/search/read`), 지연 약 1.7~2.2시간, D-085를 뒤집는 별도 결정 |
| 공식 샘플 CSV의 fixture 복사, CI 확인 | Sale 18건 외 ATLAS 거래 짝 부재, ID 대조 검증 불가. 열 구성만 합성 ID 1건씩 회귀 고정 |

## 사전 부검(이 결정이 실패하는 방법)

- **실제 Balance report `Sale` `Record ID` ≠ capture ID**: 해당 행 `UNMATCHED`(거짓 MATCHED 0), LG-1 기준 2에서 노출
  - 위험: 거짓 확신 아닌 운영자 확인 건수 증가
- **공식 열 이름 재변경**: 필수 열(Record ID, Record Type, 통화와 총액) 부재 시 보고서 전체 거절(`INVALID_REQUEST`), 선택 열 null 유지
  - 열 이름 판독 안내: 문서 기준
- **빈 Record ID 행의 `Sale`, `Refund` 위장**: 두 종류는 ID와 총액 부재 시 보고서 거절(테스트, 변이 고정)

## 되돌리기

- 코드 변경: 커밋 1개(`git revert`)로 복원. rollback 훈련 결과: EXP-103 "되돌리기 훈련"
- DB 스키마 변경: 부재(`record_id` 기존 `NOT NULL`, 빈 문자열 허용, `gross_amount` 기존 nullable)

## 검증 상태

- `측정`: fixture와 공개 문서 기반 ID 규칙, 테스트 / 변이 고정
- `계산`: `Sale: Record ID == provider_capture_id`, `Refund: Record ID == provider_refund_id`
- `설계상 제외`: 실제 merchant report 확인은 Live gate LG-1로 분리
- `운영 게이트`: merchant 로그인, report access, SFTP 사용자(자격 확보가 수용 기준, 실 보고서 확인이 폐쇄 조건)
