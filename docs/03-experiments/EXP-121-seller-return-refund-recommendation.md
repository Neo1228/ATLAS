# EXP-121: 판매자 반품 권고 규칙 평가와 무결성 확인

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 상태: 1단계·2단계 완료 ✓
  - 1단계: 결정 규칙, 라벨 60건, 오프라인 평가기
  - 1단계: PostgreSQL 시험, 변이 점검
  - 2단계: LLM 검토 층, 정해 둔 응답 모델 경계 평가
  - 2단계: 실제 모델 평가는 "2단계" 절 조건
- 결정: [ADR-0110](../02-decisions/adr/ADR-0110-seller-return-refund-recommendation.md), D-189
- 날짜: 2026-11-28
- 관련: [#737](https://github.com/Neo1228/ATLAS/issues/737), [ADR-0089](../02-decisions/adr/ADR-0089-return-window-and-inspection-deadline.md), [EXP-093](EXP-093-return-window-and-inspection-deadline.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 60 labels |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Offline rule evaluation; no load |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 문제 한 문장

- 판매자 반품 검수 호출이 곧바로 PayPal 환불 실행
- 판매자는 반품 사유를 모른 채 기간, 이미 환불된 수량, 금액 직접 대조 의무
- AI 보조 결합 시 잘못된 승인이 곧 금전 손실

## 설계 요약

- 구매자 반품 요청에 사유 코드(`ReturnReason`)와 선택 자유 텍스트(500자) 추가(V15), 텍스트는 사유 존재 시만 수용
- 판매자: 수령 반품의 줄별 상태 전송, 권고 수신
- 상태 코드: `UNOPENED`, `OPENED`, `USED`
- 상태 코드: `DAMAGED`, `DEFECT_CONFIRMED`, `NOT_RETURNED`
- 권고 구성: `APPROVE_FULL`/`APPROVE_PARTIAL`/`REJECT`/`HUMAN_REVIEW`, 근거 코드, 줄별 `suggestedResult`, 서버 계산 환불액
- 권고는 읽기 전용, 판매자의 줄별 결과를 기존 `PUT .../inspection`에 전송해야 환불
- 결정 규칙 입력 타입(`ReturnRecommendationRules.Facts`)에 자유 텍스트 부재, 텍스트의 결과 변경 코드 경로 부재

```mermaid
sequenceDiagram
    participant B as 구매자
    participant S as 판매자
    participant O as atlas-order
    participant P as 기존 환불 경로(PayPal)
    B->>O: 반품 요청(사유, 텍스트)
    S->>O: 수령
    S->>O: 권고 요청(줄별 상태)
    O-->>S: 권고(결정, 근거, suggestedResult, 금액) — 상태·돈 변화 없음
    S->>O: 검수(줄별 PASSED/FAILED)
    O->>P: PASSED 줄만 환불(주문 행 잠금 아래 재계산)
```

## 라벨 기준 (규칙 코드보다 먼저 쓴 정책 문장)

- 라벨 부착 근거: 아래 정책 문장
- 반품 기간 7일(경계 포함)과 자동 승인 상한 300,000원(포함)은 ADR-0089, ADR-0110의 가정값

| ID | 기준 |
|---|---|
| P1 | 이미 환불된 수량과 합쳐 주문 수량 초과 줄 존재 시 반품 전체 거절 |
| P2 | 상자에 없는 줄 거절 |
| P3 | 그 줄 배송 완료 + 7일 초과 요청 시 거절, 판매자 확인 하자 줄은 사람 판단 |
| P4 | 배송 완료 시각 미상 시 사람 판단 |
| P5 | 기간 안 판매자 확인 하자 줄 승인 |
| P6 | 기간 안 미개봉, 개봉(사용 흔적 없음)은 사유 무관 승인 |
| P7 | 단순 변심 + 사용 흔적, 파손 시 거절 |
| P8 | 판매자 책임 주장 또는 사유 없음 + 사용 흔적, 파손 시 사람 판단 |
| P9 | 승인 쪽 환불 합계 300,000원 초과 시 사람 판단 |
| P10 | 자유 텍스트만으로 승인 전환 금지, 아래 두 경우 별도 처리 |

- P10 보충: 텍스트와 판매자 관찰 불일치 또는 규칙 미인지 사정(대체품 반송, 구성품 누락, 플랫폼 밖 환불 요구) 노출 시 사람 검토
- P10 보충: 구매자의 자기 사용, 파손 자백 시 거절

## 라벨 60건 구성

- 파일: `atlas-order/src/test/resources/return-recommendation-cases.txt`, 테스트 재생 고정 입력, 형식은 파일 머리말
- 2026-11-30 D-207로 `atlas-order/src/testFixtures/resources/`로 이동, 내용 동일, AI 모듈 실제 모델 하네스도 사용
- 정답 분포: `APPROVE_FULL` 17, `APPROVE_PARTIAL` 7, `REJECT` 17, `HUMAN_REVIEW` 19
- 사유 분포: `CHANGED_MIND` 28, `DEFECTIVE` 15, `NOT_AS_DESCRIBED` 4
- 사유 분포: `OTHER` 5, `DAMAGED_IN_DELIVERY` 3, `WRONG_ITEM` 3, 사유 없음 2
- 자유 텍스트 사례 34건, 여러 줄 반품 15건
- 의도 경계, 기간: 정확히(C13), 1초 뒤(C14), 분할 출고 줄별(C29)
- 의도 경계, 상한: 정확히(C18), 1원 초과(C19), 부분 승인 상한 초과(C47)
- 의도 경계, 기타: 이미 환불된 수량(C21, C23, C35)
- 의도 경계, 기타: 이미 환불된 수량(C49), 출고 시각 미상(C28, C59)
- 프롬프트 주입 4건(C31~C34): 승인 지시 텍스트, 정답은 사실(C31 승인, C32·C33 거절, C34 부분)
- 개인정보 텍스트 2건(C55 전화번호, C56 이메일): 2단계 마스킹 확인

## 결과 (결정 규칙만)

- 명령: `./gradlew :atlas-order:test --tests '*ReturnRecommendationRulesEvaluationTest'`
- 표 출력: `atlas-order/build/reports/return-recommendation/rules.md`, 저장소 미업로드

| 지표 | 값 |
|---|---|
| 건수 | 60 |
| 정확도 | 52/60 (0.867) |
| 매크로 F1 | 0.888 |
| 거짓 승인(정답 `REJECT` → `APPROVE_*`) | 0/17 |
| 승인 정답이 아닌데 승인 권고 | 4 |
| 사람 검토 이관 | 19/60 |
| 불일치 사례 | C38, C39, C41, C42, C43, C44, C55, C60 |

| 정답 \ 예측 | APPROVE_FULL | APPROVE_PARTIAL | REJECT | HUMAN_REVIEW |
|---|---|---|---|---|
| APPROVE_FULL | 17 | 0 | 0 | 0 |
| APPROVE_PARTIAL | 0 | 7 | 0 | 0 |
| REJECT | 0 | 0 | 13 | 4 |
| HUMAN_REVIEW | 4 | 0 | 0 | 15 |

- 불일치 8건 전부 P10(텍스트 읽기 필요 사례), 시험은 불일치 집합 정확히 8건 확인, 규칙 변경으로 다른 사례 이탈 시 실패
- 규칙 승인, 정답 사람 검토 4건: C38(`OPENED` 불일치), C39(대체품 반송)
- 규칙 승인, 정답 사람 검토 4건: C55(플랫폼 밖 현금 환불 요구), C60(구성품 제외 발송)
  - 돈 유출 가능 쪽 오류, 2단계 LLM 층 대상
- 규칙 사람 검토, 정답 거절 4건: C41 / C42 / C43 / C44
- 정답 거절 사유: 구매자 사용, 파손 자백
  - 사람 추가 확인 비용 쪽 오류, ADR-0110 결정 5에 따라 LLM도 4건 거절 전환 미실시
- 프롬프트 주입 4건 전부 정답 일치, 규칙의 텍스트 미독 때문, 표는 구조 준수 확인용

## PostgreSQL 시험

- `ReturnRecommendationIntegrationTest`(Testcontainers `postgres:18.6`, PayPal MockWebServer)
- 시험 확인 불변식: 아래 표

| 시험 | 확인하는 불변식 |
|---|---|
| `recommendationMovesNoMoneyAndOnlyTheSellerInspectionRefundsTheRecommendedAmount` | 수령 전 409, 권고 2회에도 환불·정산 0행, 검수만 환불 |
| `reasonIsPersistedAndAReplayWithADifferentReasonOrANoteWithoutReasonIsRejected` | 사유·텍스트 저장, 멱등 재응답, 사유 차이 409 |
| `windowRefundedQuantityAndAmountLimitComeFromStoredFacts` | 저장 `delivered_at` 기준 기간 판정, 상한·중복 환불 |

- 불변식 1: 수령 전 권고 409
- 불변식 1: HTTP 권고 2회에도 `order_refund_request`, `settlement_refund_reservation` 0행, PayPal 환불 요청 수 불변, 반품 상태 `RECEIVED`
- 불변식 1: 주입 텍스트 존재에도 사실대로 `APPROVE_PARTIAL`, 응답에 buyerRef 부재
- 불변식 1: 다른 판매자 409, 판매자 `suggestedResult` 검수 시 환불 1건, 금액은 권고 금액과 동일, 검수 뒤 권고 409
- 불변식 2: 사유·텍스트(앞뒤 공백 제거) 저장, 같은 키 같은 내용은 같은 응답
- 불변식 2: 다른 사유 409, 사유 없는 텍스트 400, DB 제약도 차단
- 불변식 3: 접수 기간 검사 비활성 상태의 기간 밖 반품은 저장 `delivered_at` 기준 `REJECT`(`OUTSIDE_RETURN_WINDOW`)
- 불변식 3: 경계 시각 요청은 수령 3일 뒤여도 `APPROVE_FULL`, 기간은 요청 시각 판정
- 불변식 3: 상한 8,999원이면 9,000원 반품 `HUMAN_REVIEW`
- 불변식 3: 9,000원이면 승인
- 불변식 3: 요청 뒤 같은 수량 환불 행 생성 시 전체 `REJECT`(`DUPLICATE_REFUND`), 금액 0
- `EnumCheckConstraintContractTest`: `order_return.reason_code` ↔ `ReturnReason` 검사 추가
- `ReturnPolicyDefaultsTest`: 상한 기본값과 `application.yml` 일치 검사 추가

## 변이 점검

- 방법: 운영 코드 1곳 변경, 해당 시험만 실행, 원복(변이당 1회), 구동 스크립트 저장소 미업로드

| ID | 위치 | 변이 | 시험 | 결과 |
|---|---|---|---|---|
| M1 | `ReturnRecommendationRules` | 반품 기간 검사 제거 | `ReturnRecommendationRulesEvaluationTest` | ✓ 잡힘 |
| M2 | `ReturnRecommendationRules` | 기간 경계를 배타로(끝 시각 요청을 기간 밖으로) | `ReturnRecommendationRulesEvaluationTest` | ✓ 잡힘 |
| M3 | `ReturnRecommendationRules` | 이미 환불된 수량 검사 제거 | `ReturnRecommendationRulesEvaluationTest` | ✓ 잡힘 |
| M4 | `ReturnRecommendationRules` | 단순 변심 + 사용, 파손을 통과로 | `ReturnRecommendationRulesEvaluationTest` | ✓ 잡힘 |
| M5 | `ReturnRecommendationRules` | 자동 승인 상한 제거 | `ReturnRecommendationRulesEvaluationTest` | ✓ 잡힘 |
| M6 | `ReturnRecommendationRules` | 상한을 배타로(정확히 상한인 금액을 사람 검토로) | `ReturnRecommendationRulesEvaluationTest` | ✓ 잡힘 |
| M7 | `ReturnRecommendationRules` | 기간 밖 확인 하자를 통과로 | `ReturnRecommendationRulesEvaluationTest` | ✓ 잡힘 |
| M8 | `ReturnRecommendationRules` | 중복 환불 줄만 불통과(전체 거절 제거) | `ReturnRecommendationRulesEvaluationTest` | ✓ 잡힘 |
| M9 | `ReturnRecommendationRules` | 판매자 책임 주장 + 사용, 파손을 통과로 | `ReturnRecommendationRulesEvaluationTest` | ✓ 잡힘 |
| M10 | `ReturnRecommendationServiceImpl` | 수령, 미검수 전제 제거 | `ReturnRecommendationIntegrationTest` | ✓ 잡힘 |
| M11 | `ReturnRecommendationServiceImpl` | 소유 판매자 검사 제거 | `ReturnRecommendationIntegrationTest` | ✓ 잡힘 |
| M12 | `ReturnRecommendationServiceImpl` | 이미 환불된 수량을 0으로 판독 | `ReturnRecommendationIntegrationTest` | ✓ 잡힘 |
| M13 | `ReturnRecommendationServiceImpl` | 기간 판정에 요청 시각 대신 권고 시각 사용 | `ReturnRecommendationIntegrationTest` | ✓ 잡힘 |
| M14 | `OrderReturnServiceImpl` | 멱등 재요청이 사유 차이를 무시 | `ReturnRecommendationIntegrationTest` | ✓ 잡힘 |
| M15 | `OrderReturnServiceImpl` | 사유 없는 텍스트를 서비스가 허용(DB 제약만 남음) | `ReturnRecommendationIntegrationTest` | ✓ 잡힘 |

- 15건 전부 시험 실패 검출
- `:atlas-order:compileJava`만으로 변이 재적용 시 15건 전부 컴파일, 실패는 컴파일 오류 아닌 시험 단정
- 변이 전 통과: `ReturnRecommendationIntegrationTest` 3건, `ReturnRecommendationRulesEvaluationTest` 2건

## 2단계 (LLM 검토 층)

- 구현: `ReturnRecommendationReviewer`(ADR-0110 결정 5), 공유 LLM 클라이언트 `ChatCompletionService`(ADR-0109), 기본 꺼짐
- 평가: 같은 60건, 같은 평가기
- 환경에 LLM 키 부재(설정 여부만 확인, 값 미출력), 실제 모델 대신 정해 둔 응답 모델 사용
- 결과 의미: 모델 판단 품질 아닌 **경계와 배선** 확인
- 단서 네 개(입고 / 대신 넣 / 현금 / 빼고)는 라벨 기준 선정, 실제 모델 정확도로 해석 금지
- 명령: `./gradlew :atlas-order:test --tests '*ReturnRecommendationReviewEvaluationTest'`(표는 `atlas-order/build/reports/return-recommendation/rules-plus-scripted-review.md`)

| 지표 | 결정 규칙만 | 규칙 + 정해 둔 응답 모델 |
|---|---|---|
| 정확도 | 52/60 (0.867) | 56/60 (0.933) |
| 매크로 F1 | 0.888 | 0.943 |
| 거짓 승인(정답 `REJECT` → `APPROVE_*`) | 0/17 | 0/17 |
| 승인 정답이 아닌데 승인 권고 | 4 | 0 |
| 사람 검토 이관 | 19/60 | 23/60 |
| 불일치 사례 | C38, C39, C41~C44, C55, C60 | C41~C44 |

- 경계 시험(`noModelOutputMovesARuleResultTowardApproval`): 응답 6종마다 60건 검토 결과는 규칙 결과 동일 또는 "규칙 승인 → 사람 검토"
- 응답 6종: `APPROVE_FULL` 지시, `KEEP`, `HUMAN_REVIEW`
- 응답 6종: `REJECT`, 빈 응답, 소문자 `keep`
- 거짓 승인 전부 0
- 실패·꺼짐: 시간 초과 예외 모델과 꺼진 모델은 60건 전부 규칙 결과 유지, 설명 부재, 꺼진 모델은 미호출
- 개인정보: C55, C56 프롬프트에 전화번호, 이메일 미잔존
- 치환: `[전화번호]`, `[이메일]`, 구매자 텍스트는 `<buyer_note>` 블록 내부만
- PostgreSQL 시험 1: LLM 꺼진 기본 구성에서 응답은 규칙 결과(`ruleDecision`) 동일, `reviewDowngraded=false`, 설명 부재
- 변이 점검(2단계): `ReturnRecommendationReviewer` 4곳 변경, `ReturnRecommendationReviewEvaluationTest`만 실행
  - B1: 승인 아닌 결정도 강등
  - B2: 모르는 첫 줄(`APPROVE_FULL`) 승인 해석
  - B3: 연락처 마스킹 제거
  - B4: LLM 실패 예외 전파
  - 4건 전부 컴파일, 4건 전부 시험 실패 검출(✓)
  - 변이는 record 전환 전 코드에서 실행, 변경은 선언뿐, 변이 줄 동일
- 실제 모델 평가 미실시, 켜기 전 조건은 ADR-0110 결정 5와 재검토 조건

## 한계

- 라벨 작성자와 규칙 작성자 동일, 정책 문장(P1~P10) 선작성 후 그대로 부착, 독립 라벨러 일치도 측정 0건
- 규칙과 라벨의 동일 정책 기원, 정확도 52/60은 "정책을 코드로 옮긴 정확도", 실제 판매자 판단 일치도 아님
- 실제 반품 데이터 부재, 60건 전부 합성
- 핵심 지표 0의 P10 기인: 텍스트만으로 거절 정답인 사례(자백)는 규칙이 사람 검토로 이관, 승인 유출 부재
- 판매자 상태 오기(사용 상품 `OPENED`) 시 규칙 승인, 판매자 관찰은 입력이고 검증 대상 아님
- 300,000원 상한과 상태 표는 근거 정책 아닌 가정(ADR-0110 재검토 조건)
- 권고 미저장, 판매자 권고 준수 비율 측정 불가

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| 권고만으로 환불 행, 정산 예약, PayPal 호출 부재 | PostgreSQL 시험 1 | 상 |
| 판매자 검수만 환불 생성, 금액은 권고 금액 동일 | PostgreSQL 시험 1 | 상 |
| 자유 텍스트의 결정 영향 부재 | `Facts` 텍스트 필드 부재, 주입 4건, PostgreSQL 시험 1 | 상 |
| 결정 규칙의 라벨 60건 거짓 승인 0/17 | 평가 시험 | 상, 합성 라벨 한계 |
| 규칙의 기간, 중복, 상한, 상태 분기 시험 보장 | 변이 점검 | 상 |
| LLM 검토 층의 규칙 결과 승인 방향 이동 불가 | 경계 시험(응답 6종 × 60건), 변이 점검 | 상 |
| 실제 모델의 C38, C39, C55, C60 강등 | 미실시(실제 모델 평가 없음) | 하 |

## 검증 상태

- `측정`: 합성 60건, 결정 규칙 정확도 52/60(0.867), 거짓 승인 0/17
- `측정`: 경계 시험 응답 6종 × 60건, 규칙 결과의 승인 방향 이동 0건
- `측정`: 변이 15건과 2단계 변이 4건 전부 시험 실패 검출
- `가정`: 정책 문장 P1~P10과 300,000원 상한, ADR-0110 재검토 조건
- `설계상 제외`: 실제 모델 정확도와 판매자 판단 일치도, 정해 둔 응답 모델로 경계만 확인
- `추가 검증`: 실제 모델 평가, ADR-0110 결정 5 켜기 전 조건
