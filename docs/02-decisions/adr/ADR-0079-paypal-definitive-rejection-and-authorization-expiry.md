# ADR-0079: PayPal 확정 거절 분류와 만료 기록

- 상태: 채택(제안 PR, 병합은 통합 담당), Sandbox 전용
  - Live 전환 전 아래 가정 표 재확인
- 날짜: 2026-11-25
- 관련: [ADR-0026](ADR-0026-paypal-sandbox-payments.md), [ADR-0030](ADR-0030-paypal-currency-boundary.md), [ADR-0038](ADR-0038-durable-payment-recovery-workflow.md), [ADR-0047](ADR-0047-abandoned-approval-deadline.md)
  - 실험: [EXP-081](../../03-experiments/EXP-081-paypal-double-vs-sandbox.md), [EXP-086](../../03-experiments/EXP-086-admission-k-ttl-and-authorize-window.md), [EXP-088](../../03-experiments/EXP-088-paypal-definitive-rejection-and-authorization-expiry.md)
- 추적: [Q-004](../../01-requirements/requirements-index.md), [D-147](../../00-governance/decision-log.md#d-147), [Issue #639](https://github.com/Neo1228/ATLAS/issues/639)

## 문제

- 운영 클라이언트: PayPal의 모든 HTTP 오류를 장애 예외로 감싸 결제 시도를 결과 불명(UNKNOWN)으로 유지(EXP-081 "바꾸지 않은 것")
- **G1**: "작업 미발생"이 분명한 응답도 UNKNOWN 유지
  - 대상: 요청의 검증 거절, authorization의 기존 void 또는 만료
  - 복구 동작: 같은 Request-Id로 최대 8회 재호출, 운영자 검토 이관
  - 재현(이 저장소 대역): 주문 생성 422 거절 시 PayPal 호출 9회(제출 1회 + 재시도 8회), [EXP-088](../../03-experiments/EXP-088-paypal-definitive-rejection-and-authorization-expiry.md)
- **G2**: authorization `expiration_time` 미독취, void와 만료 authorization의 복구 종결 불가
  - 재현: capture 거절 뒤 주문 조회가 `authorizations[0]=VOIDED` 제시
  - `captureResult`의 `VOIDED` 분기 0건으로 `IllegalStateException: Provider result VOIDED is invalid for CAPTURE`
  - 복구: 예외 재시도 반복
  - `설계상 제외`: 이후 운영자 검토 도달(코드 읽기만, 단정 0건)

## 결정

### G1: 확정 분류 대상 호출 3개

- 원칙: 확정 분류는 **응답이 작업 미발생을 증명하는 경우**만
- 나머지: UNKNOWN 유지(ADR-0030의 "불명확한 결과는 UNKNOWN 유지", "CAPTURED는 조회 결과와 일치할 때만")

| 호출 | 거절 | 추가 확인 | 결과 | 근거 |
| --- | --- | --- | --- | --- |
| 주문 생성 | HTTP 400, 422 + `details[0].issue` | 0건 | DECLINED(주문 FAILED, 재고 반환) | EXP-081 Sandbox n=1 |
| capture | 422 `AUTHORIZATION_VOIDED`(n=1), `AUTHORIZATION_EXPIRED`(예시) | 같은 호출 내 주문 조회 | VOIDED | EXP-081 23번, EXP-086 [P2] |
| void | 422 `PREVIOUSLY_VOIDED` | 0건 | VOIDED(목표 상태 도달) | EXP-081 23번(n=1) |

- 주문 생성 상세
  - 거절 본문: PayPal 오류 `details[0].issue` 보유
  - 결과: DECLINED, 주문·재고는 기존 로직이 FAILED, 반환
  - 422 근거: `DECIMALS_NOT_SUPPORTED`, `CURRENCY_NOT_SUPPORTED`, `CANNOT_BE_ZERO_OR_NEGATIVE`, `DECIMAL_PRECISION`
  - 400 근거: `INVALID_PARAMETER_SYNTAX`, `MISSING_REQUIRED_PARAMETER`
  - 기록된 응답 재생: 0건
- capture 상세
  - 확인 조건: capture 0건, authorization `VOIDED`(만료 거절이면 `CREATED`도)
  - 조회의 capture 존재 시: 그 결과(CAPTURED, DECLINED, UNKNOWN)를 따름
- void 상세
  - 결과: VOIDED, 목표 상태 도달

- 위 세 호출 밖: 전부 UNKNOWN
- UNKNOWN 목록
  - 401, 403, 404, 429
  - 5xx와 연결 실패
  - PayPal 형식 아닌 4xx(프록시 HTML 등)
  - `AUTHORIZATION_ALREADY_CAPTURED`, `ORDER_ALREADY_AUTHORIZED`: 다른 요청의 선행 효과로 "미발생" 아님
    - 복구: 주문 조회 대조(기존 경로)
  - `ORDER_NOT_APPROVED`: 구매자 승인 대기, 거절 아님
  - authorize 거절 전부: Sandbox의 구매자 쪽 결과(카드 거절, `INSTRUMENT_DECLINED`) 생성 불가로 근거 0건
  - capture 거절 본문: "자금 미포착" 단독 증명 0건
    - 조회 불일치 시(거절은 void, 조회는 `CREATED`): UNKNOWN 유지, 복구 재시도

- 구현 위치
  - `PayPalRestClient`: 4xx를 `PayPalRejectedException`(상태, 이슈)으로 throw
    - 예외 계층: 기존 장애 예외의 하위 형식
  - 분류 주체: `PayPalPaymentProvider`, 위 세 호출만
  - **미분류 호출부: 코드 무변경으로 기존 UNKNOWN 처리**(기본값이 안전한 쪽)
  - 상태 기계: `captureResult`에 `VOIDED`(상태 VOIDED, 단계 VOID, authorization 비활성) 1줄 추가
    - 효과: 4xx 분류 없는 "복구 중 주문 조회의 VOIDED 통지" 경우의 `IllegalStateException` 제거

### G2: 만료 시각 기록과 시점 종결

- 기록
  - V3 마이그레이션: `payment_attempt.authorization_expires_at timestamptz`(NULL 허용) 추가
  - 읽기 대상: authorize 응답, 주문 조회의 `authorization.expiration_time`(RFC 3339)
  - 읽기 실패: NULL, 결제 차단 0건
  - **상태 전이 사용: 0건**
- 노출
  - 운영자 검토 목록(`PaymentRecoveryResponse.ReviewItem`)에 `authorizationExpiresAt` 추가
  - EXP-086 질문 "NEEDS_REVIEW로 시도가 honor 넘겼는가"에 운영자 값 답변
- 종결
  - 만료·void authorization: 위 G1 capture 줄로 종결
  - 만료 아닌 경우: 같은 규칙
- 운영 기준(코드 강제 0건)
  - `authorizationExpiresAt` 보유 시도: `authorizationExpiresAt - 26일`(= 생성 + 3일 honor, 가정 A1)까지 capture 확정 또는 취소
  - 복구 window 24시간: 3일의 3분의 1, 운영자 몫 2일

### 하지 않는 것

| 하지 않은 것 | 이유 | 바꿀 조건 |
| --- | --- | --- |
| reauthorize | 새 authorization ID, Request-Id, honor의 새 금전 흐름 | honor 초과 capture 실패 관측 시 |
| 자동 void(방치 시) | UNKNOWN 시도의 유실 capture 은폐 | 방치 빈도 측정과 운영 한계 시 |
| 만료, void webhook 처리 | Sandbox 이벤트 본문 미관측 | 이벤트 본문 관측 뒤 |
| 만료 임박 알림(gauge) | 임계값의 발생 빈도 근거 0건 | 대시보드, 알림 정책 확정 시 |

- reauthorize 상세
  - 이유: 새 authorization ID, 새 Request-Id, 새 honor 기간의 새 금전 흐름
  - 이유: 성공 경로(3일 뒤)의 Sandbox 관측 0건
  - 바꿀 조건: 운영의 honor 초과 capture 실패 관측(NEEDS_REVIEW 체류 시간 분포)
- 자동 void(방치 시) 상세
  - 이유: UNKNOWN 시도의 유실 capture 은폐
  - 이유: ADR-0047의 provider 상태 선조회 지침
  - 이유: 방치 빈도와 운영자 처리 시간 측정 0건
  - 바꿀 조건: 방치 빈도 측정, 운영자 대응 한계 시
  - 전제: order 조회의 capture 부재 확인 후에만
- 만료 webhook(`PAYMENT.AUTHORIZATION.VOIDED`) 상세
  - 이유: Sandbox 이벤트 본문 미관측
  - 이유: 위 종결 경로(capture 거절 + 조회)가 같은 사실을 요청 시점에 확인
  - 바꿀 조건: 이벤트 본문 관측 뒤
  - 전제: webhook의 순서와 중복 보장 0건으로 상태 직접 변경 금지, 복구 기상 용도만
- 만료 임박 알림(gauge) 상세
  - 이유: 임계값의 발생 빈도 근거 0건
  - 이유: 운영자 목록은 NEEDS_REVIEW뿐
  - 이유: 값은 목록에 노출, 임계는 운영 정책
  - 바꿀 조건: 운영 대시보드, 알림 정책 확정 시

## 대안 비교

### G1

| 대안 | 비용 | 위험 | 판정 |
| --- | --- | --- | --- |
| A. 미변경(문서화) | 0 | 호출 8회 낭비, 24시간 지연, 예외 반복 | 기각 |
| B. 4xx 전부 확정 거절 | 소폭 | 429, 401, `ALREADY_CAPTURED`의 오거절, 이중 실행 | 기각 |
| C. 422만 확정 | 소폭 | `AUTHORIZATION_ALREADY_CAPTURED`, `ORDER_NOT_APPROVED` 오분류 | 기각 |
| D. (호출, 상태, 이슈) 쌍 + 조회 중재 | 중간(약 60줄, 예외 1개) | 근거 n=1(EXP-081), 가정 A2~A4 | **채택** |
| E. 거절 뒤 항상 GET 확인 후 분류 | 호출 증가 | 주문 생성은 확인 리소스 0건으로 근거 동일 | capture 한정 |

- A 상세: 재현된 결함, 확정 거절마다 호출 8회 낭비와 24시간 지연, 만료·void authorization의 예외 반복
- D 상세: provider 약 60줄, 예외 1개, 쌍의 근거 n=1(EXP-081), 가정 A2~A4

### G2

| 대안 | 비용 | 위험 | 판정 |
| --- | --- | --- | --- |
| A. 문서화만 | 0 | 운영자의 만료, honor 인지 불가 | 기각 |
| B. 기록 + 목록 노출 + capture 시점 종결 | V3 1건, 열 1개, DTO 필드 1개 | 마이그레이션 되돌리기 불가 | **채택** |
| C. B + gauge + 임계 알림 | 메트릭 스냅샷, 서비스, worker | 임계값의 근거 없는 설정 | 보류 |
| D. B + 자동 void, reauthorize | 큼 | 금전 흐름 추가, Sandbox 미관측 | 기각 |

## 가정 (값, 이유, 바뀌는 조건, 되돌리는 법)

| 번호 | 가정 | 이유 | 바뀌는 조건 | 되돌리는 법 |
| --- | --- | --- | --- | --- |
| A1 | honor 3일 = `expiration_time - 26일` | 문서 P1, P2, Sandbox n=3 `696.00시간` | 만료, honor 정책 변경 | 운영 기준 문장 수정 |
| A2 | 400, 422 거절 시 주문 미생성 | EXP-081 n=1, 리소스 미생성 규약 | 거절 뒤 주문 존재 사례 | 거절 분기 삭제 |
| A3 | VOIDED, EXPIRED 거절 + capture 0건 = 자금 미포착 | EXP-081 23번, OpenAPI 예시 | 만료 authorization의 capture 잔존 | `resolveUnusableAuthorization` 삭제 |
| A4 | `PREVIOUSLY_VOIDED` = 기존 void 완료 | EXP-081 23번, 재생 204 | 다른 의미 사용 응답 | 분기 삭제 |
| A5 | `details[0].issue` = PayPal 발신 증거 | 프록시 HTML은 이슈 0건 | 이슈 없는 PayPal 거절 | 불요(보수적) |

- A1 상세
  - 이유: 문서 P1, P2(3일, 29일), Sandbox n=3에서 696.00시간
  - 이유: honor는 응답 필드 아님
  - 바뀌는 조건: 만료 길이 또는 honor 정책 변경 PayPal 안내, Live 응답
  - 되돌리는 법: 운영 기준 문장 수정(코드 영향 0건)
- A2: 주문 생성이 400, 422(+이슈)로 거절되면 주문 미생성
  - 이유: EXP-081 Sandbox n=1씩, 검증 거절의 리소스 미생성 규약
  - 이유: 같은 요청 재전송도 같은 거절
  - 바뀌는 조건: 거절 뒤 주문 존재 사례
  - 되돌리는 법: `PayPalPaymentProvider.createOrAuthorize`의 거절 분기 삭제(UNKNOWN 복귀)
- A3: capture가 `AUTHORIZATION_VOIDED`, `AUTHORIZATION_EXPIRED`로 거절되고 주문 조회에 capture 0건이면 자금 미포착
  - 이유: EXP-081 23번(Sandbox n=1), OpenAPI 예시
  - 이유: 조회의 capture 존재 시 그쪽 우선으로 경합 안전
  - 미관측: 만료 뒤 조회 모양, 만료 거절이면 `CREATED`도 허용
  - 바뀌는 조건: 만료 authorization의 조회 capture 잔존 관측
  - 되돌리는 법: `resolveUnusableAuthorization` 삭제
- A4: void의 `PREVIOUSLY_VOIDED`는 기존 void 완료
  - 이유: EXP-081 23번(Sandbox n=1), 안정 Request-Id로 정상 경로 재생 204
  - 바뀌는 조건: 이 이슈의 다른 의미 사용 응답
  - 되돌리는 법: void의 `PREVIOUSLY_VOIDED` 분기 삭제
- A5: PayPal 오류 본문의 `details[0].issue`는 PayPal 발신 증거
  - 이유: 프록시 HTML 등은 이슈 0건으로 분류 제외
  - 바뀌는 조건: 이슈 없는 PayPal 거절
  - 되돌리는 법: 불요(보수적 방향)

## 결과와 영향

- 확정 거절: 재시도 없이 DECLINED, VOIDED에 1회 도달
  - 주문 FAILED, 재고 반환 1회(EXP-088, 로컬 대역, n=1)
- 결과 불명(429, `ALREADY_CAPTURED`, 어긋난 조회 등): 이전과 같이 같은 Request-Id 복구(통제 테스트 통과)
- API: 운영자 검토 항목에 필드 1개(`authorizationExpiresAt`, 없으면 null) 추가
  - 결제 응답과 상태 열거: 변경 0건
- 알려진 한계: Sandbox 미호출, 만료 뒤 응답 미관측, 구매자 쪽 거절과 authorize 거절은 분류 밖

## 되돌리기

- 코드: PR revert 시 모든 4xx가 UNKNOWN인 이전 동작
  - A2~A4: 각각 한 분기 삭제로 독립 복귀
- DB: V3은 앞으로만
  - NULL 허용 열 잔존은 무해
  - 열 삭제: 후속 마이그레이션
  - V1, V2: 미수정

## 검증 상태

- G1 확정 거절 분류: `측정`(EXP-088, PayPal 호출 9회 = 제출 1 + 재시도 8)
- G2 만료 기록: `측정`(`authorizations[0]=VOIDED`, `VOIDED` 분기 0건 예외 재현)
- 운영자 검토 도달: `설계상 제외`(코드 읽기만, 단정 0건)
- 실제 PayPal 전 케이스: `가정`(대역 재현, EXP-088 범위)
