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

1. **Fingerprint 단위 멱등성**
   - 업로드 bytes SHA-256: 고유 식별자
   - 같은 fingerprint: 기존 run과 저장 결과 반환, 신규 run 미생성
   - 기존 결과: 현재 provider 상태로 미재계산
2. **안전한 사실만 영속화**
   - 저장: run timestamp/format/집계, 파서 허용 행별 사실
   - 행별 사실: ID/분류/통화/gross/fee/net/transfer ID, 대사 상태, 사유 코드
   - 미저장: 원본 CSV, 파일명, 헤더
   - 미저장: 인증 정보, 고객 PII, 원시 오류
   - 행 결과: 삽입 후 수정, 삭제, truncate 금지
3. **감사 전용 disposition**
   - `CONFIRMED_EXTERNAL`, `DEFERRED`, `NEEDS_REVIEW`: 승인 operator 판단 이력
   - `Idempotency-Key`와 요청 payload 일치 재시도: 기존 결과 반환
   - 키 재사용, payload 불일치: 충돌 반환
   - 이력: append-only
4. **격리된 operator 조회**
   - D-086 기본 비활성 HTTP Basic 경계, `SETTLEMENT_REPORT_OPERATOR` 전용 역할 재사용
   - 조회: 제한 페이지, 허용 목록 DTO
   - report/run/row/disposition API: 원본 파일, provider/payment 상세 미노출
5. **재무 상태 불변**
   - upload, deduplication, read, disposition 경로: settlement journal 미기록
   - payment/refund/order/inventory/FX 상태 미기록
   - `CONFIRMED_EXTERNAL`: 외부 증빙 operator 표기
   - 내부 결제, 원장 posting, bank receipt 증명 미해당
6. **대사 판정 경계 유지**
   - `MATCHED` 근거: D-085/D-087 exact provider-ID mapping, amount/currency 검증
   - Top-level ID, fuzzy, amount-only match: 미허용
   - Q-006 bank reconciliation·ledger 정정 정책: 이 ADR 결정 범위 밖

## 결과

- SHA-256 제약과 DB transaction: 경합 생성 제한
- 미종결 disposition 수: disposition 이력 없는 예외 행 count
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

## 검증 상태

- Disposition 이력 / 멱등성: `측정`(중복 fingerprint replay, 동시 업로드, 충돌 시험)
- SHA-256 제약 / DB transaction: `측정`(경합 생성 제한)
- 재무 상태 write 경로: `설계상 제외`(이 ADR 범위 밖)
- Bank statement 자동 매칭, FX snapshot, journal posting: `설계상 제외`(Q-006 별도 결정 전)
- 미종결 disposition 집계: `계산`(이력 없는 예외 행 count)
