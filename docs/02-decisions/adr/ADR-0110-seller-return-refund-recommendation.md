# ADR-0110: 판매자 반품 권고와 환불 승인 경로

- 상태: Accepted — 1단계 규칙 권고와 2단계 LLM 검토 층 구현 완료, 기본값 비활성
  - 이슈 [#737](https://github.com/Neo1228/ATLAS/issues/737): 에이전트 결정
  - 사용자 승인: `운영 게이트`(에이전트 결정, 승인 전 기본값 비활성 유지)
- 날짜: 2026-11-28
- 관련 결정: [ADR-0089](ADR-0089-return-window-and-inspection-deadline.md) 반품 기간과 검수 마감, [ADR-0061](ADR-0061-return-restock-source-shipment.md) 반품 줄의 출고 출처
  - [ADR-0030](ADR-0030-paypal-currency-boundary.md): 환불 금액 경계
- 근거: [EXP-121](../../03-experiments/EXP-121-seller-return-refund-recommendation.md), D-189
- 모듈 병합: 2026-11-30, D-207, [#793](https://github.com/Neo1228/ATLAS/issues/793)
  - 검토 층: LLM 클라이언트 직접 사용 없이 order 소유 계약 `ReturnRecommendationReviewLlm` 사용(`order.service`)
  - 구현: `atlas-ai`의 `ReturnRecommendationReviewLlmImpl`, 구현 빈 부재 시 꺼진 모델
  - 스위치와 프롬프트, 출력 해석: order의 `ReturnRecommendationReviewer` 유지
  - 결정 5: 이 기준으로 수정

## 검증 상태

- 규칙 단독 정확도: `측정`(EXP-121 라벨 60건, 52건 정답, 거짓 승인 0/17)
- 사람 검토 이관: `측정`(60건 중 19건)
- LLM 검토 층 활성화: `운영 게이트`(`ATLAS_LLM_ENABLED=true` 전 감사 이벤트 저장 / 60건 재측정)
- 300,000원 상한: `가정`(근거 없는 가정, 재검토 조건 명시)
- 사용자 승인: `운영 게이트`(에이전트 결정, 승인 전 기본값 비활성)

## 문제

- 원 제목 취지 3건
  - 권고 판정 주체: 결정 규칙
  - 돈의 이동: 0건
  - 환불 실행: 판매자의 기존 검수 호출만
- 판매자 흐름: 반품 수령 뒤 `PUT .../returns/{returnId}/inspection`으로 줄마다 `PASSED`/`FAILED` 지정
- `PASSED` 줄 존재 시: 같은 호출 안에서 기존 환불 경로가 PayPal 환불까지 실행
- 결손 1: `order_return`에 사유 컬럼 부재로 구매자 반품 이유 기록 0건
- 결손 2: 반품 기간과 이미 환불된 수량, 금액의 판매자 직접 대조
- AI 보조 위험 2건
  - 잘못된 승인: 곧 금전 손실
  - 구매자 자유 텍스트: 프롬프트 주입 통로

## 결정

1. **사유 입력(V15)**: 코드와 선택 자유 텍스트
   - `order_return.reason_code`: 값 집합 `ReturnReason`, nullable
     - `CHANGED_MIND` `DEFECTIVE` `DAMAGED_IN_DELIVERY` `WRONG_ITEM` `NOT_AS_DESCRIBED` `OTHER`
   - `reason_note`: 500자 이하, 앞뒤 공백 제거, nullable
   - 사유 선택 이유: 사유 이전 클라이언트와 기존 행 호환
   - 텍스트 조건: 사유 존재 시에만 허용, 서비스와 DB 제약이 함께 차단
   - 멱등: 같은 멱등 키 재요청은 사유와 텍스트까지 일치 요구
2. **권고 주체**: `atlas-order`의 결정 규칙 `ReturnRecommendationRules`
   - 입력 1(DB 사실): 요청 시각, 줄별 출고 `delivered_at`, 주문 수량, 이미 환불된 수량
   - 입력 2(DB 사실): 주문 스냅샷으로 서버가 계산한 줄 환불액
   - 입력 3(판매자): 줄마다 적은 상태 `ReturnItemCondition`
   - 구매자 자유 텍스트: 규칙 입력 타입에 미포함
   - **전체 거절**: 이미 환불 수량과 합쳐 주문 수량 초과 또는 계산 환불액 0 이하 줄 1건 이상
     - 결과: 반품 전체 `REJECT`(`DUPLICATE_REFUND`)
     - 지위: 요청 시점 검사가 먼저 차단, 다른 환불 경로 등장 시 방어선
   - **`NOT_RETURNED`**: 그 줄 불통과
     - 출고 시각 미상(출고 출처 없는 옛 줄): 사람 검토
   - **기간 초과**: 요청 시각이 출고 `delivered_at + window`보다 늦음, 경계 포함, ADR-0089와 같은 계산
     - 결과: 불통과
     - 예외: 판매자가 하자를 확인한 줄(`DEFECT_CONFIRMED`)만 사람 검토
     - `window-enforced=false`로 접수 거절을 꺼도 권고는 기간을 봄
   - **기간 안**: `DEFECT_CONFIRMED`, `UNOPENED`, `OPENED`는 사유 무관 통과
     - `USED`, `DAMAGED`: 단순 변심이면 불통과
     - `USED`, `DAMAGED`와 판매자 책임 주장 또는 사유 없음: 사람 검토(원인 판단 필요)
   - **취합**: 모두 통과 `APPROVE_FULL`, 통과와 불통과 혼합 `APPROVE_PARTIAL`, 모두 불통과 `REJECT`
   - **미판정**: 판단하지 못한 줄 존재 시 `HUMAN_REVIEW`
   - **금액 상한**: 승인 권고 환불 합계가 `atlas.order.return.recommendation.review-amount-won` 초과 시 `HUMAN_REVIEW`(`AMOUNT_ABOVE_REVIEW_LIMIT`)
     - 기준값: 기본 300,000원, 경계 포함
3. **권고는 읽기 전용, 승인은 기존 검수 호출**
   - 엔드포인트: `POST /api/sellers/{sellerId}/orders/{orderId}/returns/{returnId}/recommendation`
   - 응답 조건: 수령 완료와 검수 결과 없는 반품, 그 밖은 409
   - 부작용: 상태와 환불 행, 정산 예약, PayPal 호출 생성 0건
   - 돈의 이동: 응답 줄별 `suggestedResult`를 `PUT .../inspection`에 전송해야 발생
   - 재계산: 그 호출이 주문 행 잠금 아래 수량과 금액을 다시 계산
   - 읽기 특성: 권고는 잠금 없이 읽어 그 사이 상태 변경 여지
   - 정합성: 돈의 정합성은 검수 호출이 보장
4. **권고 미저장(1단계)**
   - 저장 대상: 돈을 움직이는 결정(검수 결과, 환불 행)만
   - 근거: 권고는 저장된 사실과 판매자 상태의 순수 함수
   - 재현성: 같은 입력이면 재계산으로 같은 결과
5. **2단계 LLM 검토 층 `ReturnRecommendationReviewer`: 승인 하향 또는 설명 추가만**
   - 경로: order 소유 계약 `ReturnRecommendationReviewLlm`을 거쳐 공유 LLM 클라이언트 사용(`atlas-ai`, ADR-0109)
     - 갱신: 2026-11-30 D-207
   - 모델 출력: 첫 줄에 `KEEP` 또는 `HUMAN_REVIEW`만
   - 해석 반영: 규칙이 `APPROVE_*`일 때의 `HUMAN_REVIEW`만
   - 폐기 대상: 승인 지시와 형식 위반, 빈 응답 → 규칙 결과 사용
   - 승인 상향 경로: 코드에 0건
   - 금액과 줄 결과: 규칙 값 유지
   - LLM 꺼짐(기본) 또는 실패: 규칙 결과만
   - 호출 위치: 읽기 트랜잭션 밖
   - 프롬프트 입력: 사유 코드와 줄 상태, 규칙 결과, 근거 코드
     - 자유 텍스트: 이메일·전화번호 마스킹 후 포함
   - 프롬프트 제외: buyerRef, 주소, 결제 식별자
   - 응답 필드: `ruleDecision`, `reviewDowngraded`, `explanation`으로 판매자가 둘을 구분
   - 가정: LLM 권고 미저장, 기본 꺼짐, 실제 모델 평가 전
   - 재검토: 실제 판매자 대상 `ATLAS_LLM_ENABLED=true` 활성화 전에 권고 4종의 감사 이벤트 저장
     - 권고 4종: 모델, 규칙 결과, 최종 결과, 설명

## 대안과 기각 이유

| 안 | 근거 | 결정 |
|---|---|---|
| LLM이 처음부터 4분류를 판정 | 주입과 환각이 곧 승인, EXP-121 C31~C33 텍스트 승인 지시에 규칙은 영향 0 | ✗ 기각 |
| 권고 자동 실행(승인이면 즉시 환불) | 판매자 승인 원칙 충돌, 검수 호출이 이미 승인 경로 | ✗ 기각 |
| 상태 저장형 제안 승인 엔드포인트 신설 | 같은 일의 환불 경로 2개(SSOT 위반), 검수 호출의 줄별 결과로 충분 | ✗ 기각 |
| 기존 `PASSED`/`FAILED`만 입력 | 판매자 판정 뒤라 권고 대상 0건, 상태 6종은 판정 전 관찰 | ✗ 기각 |
| 사유 필수 입력 | 사유 이전 클라이언트와 시험 10곳 파손, 사유 없으면 사용과 파손 줄이 사람 검토로 | ✗ 기각 |
| 중복 환불 줄만 불통과(부분 승인 허용) | 이미 나간 돈과 겹치는 반품은 데이터 이상, 정상 줄까지 사람 재확인 대상 | ✗ 기각 |
| 결정 1~5 채택 | EXP-121 라벨 60건에서 거짓 승인 0/17 | ✓ 채택 |

## 결과

- 판매자 화면: 사유와 자유 텍스트, 줄별 기한, 서버 계산 환불액, 근거 코드를 한 번에 표시
- 결정 주체: 여전히 판매자의 검수 호출
- 규칙 단독 정확도: 라벨 60건 중 52건 정답, 거짓 승인 0건
  - 틀린 8건: 모두 자유 텍스트를 읽어야 정답을 아는 사례(EXP-121)
  - 그중 4건: 규칙 승인과 정답 사람 검토 → 2단계 LLM 층 대상
- 사람 검토 이관: 60건 중 19건
  - 판매자 책임 주장과 사용·파손이 겹치면 규칙의 판단 보류

## 롤백

- 범위: 권고 엔드포인트가 읽기 전용이라 앱 롤백으로 충분
- 스키마: V15 컬럼 nullable, 이전 앱이 무시 → 스키마 변경 0건
- 되돌린 동안 사유 입력: 저장되지 않을 뿐 폐기 없음, 요청 본문의 모르는 필드

## 재검토 조건

- 승인 권고 뒤 `FAILED` 비율 10% 초과 시: 상태 표와 상한 재측정
- 다른 환불 경로(배송 뒤 직접 환불, PayPal 분쟁 수용) 등장 시: `DUPLICATE_REFUND`가 실제 경로
  - 재확인: 반품 요청과 같은 주문 행 잠금 아래 계산 여부
- 300,000원 상한: 근거 없는 가정
  - 재검토: 판매자별 평균 객단가 등장 또는 상한 초과 사람 검토가 하루 이관의 절반 초과
- 실제 모델 활성화 시: EXP-121과 같은 60건 재측정(거짓 승인 0/17 유지, 정답 승인 24건의 잘못된 강등 수), 감사 이벤트 저장 동시 도입
