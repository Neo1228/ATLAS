# ADR-0033: PayPal 대사 report 이력과 감사 예외 처리

- 상태: 채택
- 날짜: 2026-11-16
- 관련 이슈: [#283](https://github.com/Neo1228/ATLAS/issues/283)
- 관련 결정: D-085, D-086, D-087, Q-006

## 맥락

- PayPal Balance Reconciliation report: D-085 report-only 계약에 따른 읽기·대사
- 기존 계산: 업로드 요청 동안만 결과 반환, 과거 run·예외 disposition 추적 불가
- report 단독: receipt evidence 확정 불가
- D-087 provider ID와 amount/currency 검증 유지 필수
- 운영자 요구
  - 반복 업로드 중복 식별
  - 이전 결과 재현
  - 예외 검토 의견의 감사 가능 기록
- 목적 분리: 내부 재무 상태 자동 정정, bank settlement 정책(Q-006) 결정과 무관

## 결정

1. **Fingerprint 단위 멱등성**: 업로드 bytes의 SHA-256을 고유 식별자로 쓴다. 같은 fingerprint는 기존 run과 저장된 결과를 반환하며 새로운 run을 만들지 않는다.
   기존 결과는 현재 provider 상태로 재계산하지 않는다.
2. **안전한 사실만 영속화**: run timestamp/format/집계와 파서가 허용한 행별 사실을 저장한다.
   행별 사실은 ID/분류/통화/gross/fee/net/transfer ID, 대사 상태, 사유 코드다.
   원본 CSV와 파일명, 헤더는 저장하지 않는다. 인증 정보와 고객 PII, 원시 오류도 저장하지 않는다. 행 결과는 삽입 후 수정하거나 삭제하지 않으며 truncate도 하지 않는다.
3. **감사 전용 disposition**: `CONFIRMED_EXTERNAL`, `DEFERRED`, `NEEDS_REVIEW`는 승인된 operator의 판단 이력이다. `Idempotency-Key`와 요청 payload가 일치하는 재시도만 기존 결과를 반환한다.
   키 재사용으로 payload가 달라지면 충돌을 반환한다. 이력도 append-only다.
4. **격리된 operator 조회**: D-086의 기본 비활성 HTTP Basic 경계와 `SETTLEMENT_REPORT_OPERATOR` 전용 역할을 재사용한다.
   조회는 제한된 페이지와 허용 목록 DTO를 쓴다. report/run/row/disposition API는 원본 파일이나 provider/payment 상세를 노출하지 않는다.
5. **재무 상태 불변**: upload와 deduplication, read, disposition 경로는 settlement journal을 쓰지 않는다. payment/refund/order/inventory/FX 상태도 쓰지 않는다.
   `CONFIRMED_EXTERNAL`은 외부 증빙에 붙이는 operator 표기일 뿐이다. 내부 결제와 원장 posting, bank receipt의 증명이 아니다.
6. **대사 판정 경계 유지**: D-085/D-087의 exact provider-ID mapping과 amount/currency 검증만 `MATCHED`를 뒷받침한다. Top-level ID, fuzzy, amount-only match는 허용하지 않는다.
   Q-006의 bank reconciliation과 ledger 정정 정책은 이 ADR에서 결정하지 않는다.

## 결과

- SHA-256 제약과 DB transaction: 경합 생성 제한
- 미완료 disposition 수: disposition 이력 없는 예외 행 count
- `DEFERRED`, `NEEDS_REVIEW`: 별도 미해결 disposition 이력 보존
- 추후 새 키의 disposition 이벤트로 상태 변경
- 원본 report 미보존 → 이후 변경으로 과거 행 재해석 불가
- raw financial report 장기 미저장: 최소 보존 선택
- 향후 bank statement 자동 매칭, FX snapshot, journal posting/정정: Q-006 별도 결정 전 미추가

## 데이터 흐름

```mermaid
flowchart LR
    A[PayPal report bytes] --> B[Strict parser and exact-ID read-only match]
    B --> C[SHA-256 unique run and immutable row facts]
    C --> D[Bounded operator read model]
    D --> E[Append-only disposition audit]
    E --> F[Derived pending and trend summary]
    C -. no writes .-> G[Payment/order/ledger/FX state]
    E -. no writes .-> G
```

## 검증

- V34 PostgreSQL 통합 테스트
  - run/count 제약, 행·disposition 외래 키
  - immutable trigger, truncation 방지
- Workflow 테스트
  - 중복 fingerprint replay, 동시 업로드
  - disposition 멱등성/충돌
  - 제한 예외 검색, redaction, operator 인증
- 재무 상태 write 경로: 설계 제외
- Q-006: 명시적 정책 경계로 유지
