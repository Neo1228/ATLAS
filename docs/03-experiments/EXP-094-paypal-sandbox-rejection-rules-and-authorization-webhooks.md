# EXP-094: PayPal 거절 규칙과 void·만료 webhook

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 질문: [ADR-0079](../02-decisions/adr/ADR-0079-paypal-definitive-rejection-and-authorization-expiry.md) 3종 확정 거절의 근거는 [EXP-081](EXP-081-paypal-double-vs-sandbox.md) 실제 Sandbox n=1씩
  - 적용 범위: 서로 다른 유발 방법에서도 성립하는가
  - 반례: 4xx인데 작업이 일어난 경우가 있는가
  - webhook: authorization void·만료가 도착하는가
- 상태: **실제 Sandbox 관측 완료**(2026-11-25 07:06Z~08:14Z)
  - 사전 등록: 측정 전 커밋 `docs(exp-094): ... 사전 등록한다`, 등록 문장 무수정
  - 사전 등록 H4 반증 조건: 실제 충족, 결과는 아래 "결과" 절
- 날짜: 2026-11-25
- 관련: [ADR-0079](../02-decisions/adr/ADR-0079-paypal-definitive-rejection-and-authorization-expiry.md), [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md)
- 관련: [EXP-086](EXP-086-admission-k-ttl-and-authorize-window.md), [EXP-088](EXP-088-paypal-definitive-rejection-and-authorization-expiry.md), [Issue #650](https://github.com/Neo1228/ATLAS/issues/650)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | 68 min (07:06-08:14Z) |
| dataset | 15 mutations; 8+ authorizations |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Sandbox probe; no load |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 문제

- 운영 코드: PayPal 4xx 3종을 재시도 없이 종결
- 근거: 규칙별 n=1(실제 Sandbox), "검증 거절은 리소스 미생성" 일반 지식
- 오분류 시: authorize 또는 capture된 결제를 DECLINED나 VOIDED로 종결, 재고 반환, 구매자 돈만 잡힘
- 피해 규모: 가정(Sandbox 전용, Live 결제 부재)
- 만료·void webhook: 본문 확인 불가(운영 게이트: 29일 만료 대기), capture 실패 시점까지 authorization 소멸 인지 불가

## 사전 문서 읽기 (2026-11-25)

가설 수립 전 아래 4건 확인, 가설 모양에 영향

| 자료 | 읽은 것 | 영향 |
| --- | --- | --- |
| `developer.paypal.com/negative-testing/request-headers.md` | `PayPal-Mock-Response` 헤더로 Orders v2, Payments v2 오류 시뮬레이션, 예시 `DUPLICATE_INVOICE_ID` | 29일 대기 없는 `AUTHORIZATION_EXPIRED` 시험 가능성(H6) |
| `developer.paypal.com/api/rest/webhooks/event-names.md` | `PAYMENT.AUTHORIZATION.VOIDED`는 30일 유효 도달 또는 수동 void. `CREATED`도 존재. 만료 전용 이름 부재 | 만료·void 동일 이벤트 주장(H7), 만료는 29일 미대기로 문서 주장만 |
| Orders v2, Payments v2 오류 문서(HTML) | `ORDER_ALREADY_AUTHORIZED`와 `DUPLICATE_INVOICE_ID`는 Orders 목록에 존재. `AUTHORIZATION_VOIDED`, `AUTHORIZATION_EXPIRED`, `PREVIOUSLY_VOIDED`는 두 문서에 부재 | 세 이슈는 문서 계약 밖, Sandbox 관측이 유일 근거 |
| PayPal OpenAPI(`payments_payment_v2.json`, `checkout_orders_v2.json`) | authorization `status` 열거에 EXPIRED 부재. `PREVIOUSLY_CAPTURED`는 Payments 스펙, `AUTHORIZATION_EXPIRED`는 1회 등장 | 만료 authorization의 조회 `status`는 문서로 확인 불가(H6) |

## 가설과 반증 조건

- 측정 환경: 실제 Sandbox(`api-m.sandbox.paypal.com`)만
- "유발 방법": 서로 다른 입력 변이, 같은 변이 반복은 n 미포함

| 번호 | 가설 | 지표 | 기대값 | 반증 조건 | 결정 |
| --- | --- | --- | --- | --- | --- |
| H1 | 400, 422(+이슈) 거절 시 주문 미생성 | 응답 `id` 유무, 교정 호출 `custom_id` | 10개 이상 4xx 전부 `id` 부재, 교정 호출은 교정 값 | 4xx 본문 `id`·승인 링크 확인, 교정 호출이 거절 본문 `custom_id` 반환 | 규칙 유지, 반증 시 허용 목록 축소 |
| H1b | 거절의 Request-Id 결속 | 같은 Request-Id 재전송 응답, 교정 본문 응답 | 동일 거절 재생 또는 새 주문(200/201), 기록만 | 재시도 2xx가 첫 호출 주문과 같은 ID | 재생 확인 시 재시도 낭비 제거 근거 |
| H2 | void된 authorization capture는 422 | 상태와 이슈, 직후 GET 상태·captures 수 | authorization 8개 이상 전부 422 `AUTHORIZATION_VOIDED`, GET `VOIDED`, captures 0 | 2xx, 다른 이슈, GET `CREATED`나 `CAPTURED`, captures 확인 | 규칙 유지, 어긋나면 조회 대조 강화 |
| H3 | `PREVIOUSLY_VOIDED`는 void 완료 | void 재호출 이슈, GET 상태 | 재호출 5회 이상 전부 422, GET `VOIDED` | `PREVIOUSLY_VOIDED`인데 GET이 `VOIDED` 아님 | 규칙 유지, 반증 시 분기 삭제 |
| H4 | "4xx인데 작업 발생" 응답 존재 | 사냥 응답별 GET 실제 상태, 확정 집합 소속 | 3종 존재, 모두 확정 집합 밖 | 확정 집합 안 (상태, 이슈)인데 작업 발생 | 방어선 조건 문서화·테스트 고정 |
| H5 | 4xx 본문 `details[0].issue` 존재 | 4xx(401, 404 포함) `details` 존재율, 다중 위반 순서 | 주문 생성 거절 100%, 다중 위반은 `details[0]` | 주문 생성 400·422 본문에 이슈 부재, `details[1]`만 | 이슈 없는 거절은 UNKNOWN(보수적), 순서만 의미 |
| H6 | 모의 헤더로 만료 거절 생성 | 헤더 응답, 직후 GET, 헤더 없는 capture | GET `CREATED`, 만료 시각 미래, capture 성공 | 모의 무시, 모의 뒤 실제 상태 변경 | 만료 미도달 authorization 종결 위험 분리 |
| H7 | void 시 `PAYMENT.AUTHORIZATION.VOIDED` 도착 | 도착 여부·지연, 본문 키, 서명 검증 | 10분 내 도착, 서명 `SUCCESS` | 10분 미도착, 본문 모양 불일치 | 도착과 모양 확인 시 최소 처리 검토 |
| H8 | 알 수 없는 이벤트는 기록만 | 코드·기존 테스트 | insertReceived 뒤 markProcessed만 | 상태 변경 발생 | 현재 처리 충분, 추가 비용 대비 이득 판단 |

### 유발 방법 (H1, 실행 전 확정)

- 주문 생성 본문: `intent=AUTHORIZE`, `purchase_units[0]`, `custom_id`, `payment_source.paypal.experience_context`
- 변이 15개, 각각 서로 다른 입력 오류
- 2xx 수락 변이도 결과 기록, H1 분모에서는 제외

| 번호 | 변이 |
| --- | --- |
| T01 | 통화 `KRW`(PayPal 미지원) |
| T02 | 통화 `JPY`에 소수 값 |
| T03 | 금액 `0.00` |
| T04 | 금액 `-1.00` |
| T05 | 금액 소수 3자리 `1.001` |
| T06 | 금액 문자열 `abc` |
| T07 | `amount` 누락 |
| T08 | `intent` 값 `STEAL`(열거 외) |
| T09 | `purchase_units` 빈 배열 |
| T10 | 통화 코드 `ZZZ` |
| T11 | 금액 한도 초과 `99999999999.00` |
| T12 | `custom_id` 256자 초과 |
| T13 | `invoice_id` 128자 초과 |
| T14 | `items` 합계와 `amount.breakdown` 불일치 |
| T15 | `PayPal-Mock-Response` `DUPLICATE_INVOICE_ID`(모의, 중복 `invoice_id` 2건은 대조로 별도) |

### 음성 사냥 목록 (H4)

1. 같은 authorization에 다른 Request-Id로 capture 두 번째 호출(`AUTHORIZATION_ALREADY_CAPTURED`)
2. capture된 authorization void(`PREVIOUSLY_CAPTURED`)
3. authorize된 주문에 다른 Request-Id로 authorize(`ORDER_ALREADY_AUTHORIZED`)
4. 일부 capture(`final_capture=false`) 뒤 남은 부분 void, 같은 Request-Id capture 재시도: 재생 여부, 422 시 capture 존재 여부
5. capture·void 동시 호출(레이스): 동시 성공 여부, 실패 속 돈 잡힘 여부
6. void된 authorization capture를 같은 Request-Id로 재시도: 재생 여부

## 통제

| 대조 | 내용 | 증명 대상 |
| --- | --- | --- |
| 변경 부재 | 정상 주문 생성/authorize/capture를 같은 하네스로 실행 | 하네스의 2xx·`id` 판독 |
| 음성(탐지기 반응) | 성공 Request-Id 교정 재전송의 `custom_id` 재생, 두 번째 capture는 `AUTHORIZATION_ALREADY_CAPTURED` | 판별기·감지기 반응 증거, 없으면 H1, H2의 "반례 없음" 무효 |
| 전후 | 분류 변경 시 같은 `responses.json` 재생 테스트를 변경 전·후 실행 | 재생 결과 변화 |

## 표본 크기와 한계

- H1: 유발 방법 15개, 4xx 방법이 분모, 방법당 3회 반복하되 독립 표본은 방법 수
- H1 상한: 반례 0건이면 3/n(규칙 3, 95%)을 방법 수 n으로 표기, n=10이면 30%
- H1 해석: 큰 상한이라 "부재의 증명"이 아니라 "관측 가능한 반례 부재"
- H2: authorization n≥8(구매자 승인 필요, 브라우저 약 30~60초), 변이는 인스턴스에 균등 배정
- H3: void 재호출 ≥5, 인스턴스 n≥5
- 한계: 주문 미생성의 PayPal 측 직접 증명 수단 부재(Orders v2 목록 API 부재, 거래 검색은 capture 거래만)
- 한계 해석: 아래 판별기는 간접 증거, 강한 증명 아님, 결과와 ADR에 동일 기재
- 호스트: 공유 Mac, 시간 값은 맥락으로만, 결론은 개수와 불변식
- 순서: 고정 시드 혼합, 실행 전후 `uptime` 기록

## 교란 요인과 배제 방법

| 교란 요인 | 배제 방법 |
| --- | --- |
| PayPal Sandbox 상태(속도/장애/계정)의 시점별 변동 | 실행 전후 정상 경로 각 1회, 5xx와 429는 기록 후 분모 제외, 개수 기재 |
| 같은 Request-Id 재생의 결과 은폐 | 변이마다 새 Request-Id, 재생은 의도한 대조에서만 |
| 하네스 버그(교정 본문이 거절 본문과 동일 등) | 음성 대조 (a)로 판별기 증명, 요청 본문도 결과 JSON에 보존(비밀 제외) |
| 구매자 승인 자동화 실패(타임아웃)의 거절 오인 | 승인 실패는 별도 표시, 분모 제외·개수 보고 |
| 응답 ID 노출 | 증거 파일 ID는 해시 앞 4자리로 대체 |
| 자격 증명 노출 | 값은 프로세스 내부에서만 읽기, 헤더·토큰 부재를 `grep`으로 확인 |

## 층 이동 계획

- 앱 로그와 상태 응답(HTTP 본문) → 필요 시 조회로 서버 상태 대조
- webhook이면 네트워크(터널·수신)와 PayPal 서명 검증
- DB/런타임/OS 층은 증거가 가리키지 않으면 미이동
- 멈춘 층과 이유는 결과에 기재

## 결정 규칙 (실행 전 확정)

- H1 반증 시(반례 1건 포함): 주문 생성 거절 분류를 허용 목록으로 축소하거나 삭제
- H2, H3 반증 시: 해당 분기 삭제
- H2·H3 무반증 시: 운영 분류 유지, 증거만 추가("규칙을 억지로 바꾸지 않는다")
- H7 도착에도 현재 처리(기록만)가 충분하면 운영 코드 유지
- 최소 처리 범위: "기록과 복구 깨우기까지", 돈 이동 부재(ADR-0030)
- 운영 코드·마이그레이션 변경 시: 되돌리기 1회 실제 실행 후 기록, 변경 없으면 "되돌릴 것 부재"

## 실행 방법 (저장소 포함 여부)

- 재현 도구: 저장소 밖(일회용 구동 스크립트, webhook 관측 도구, 집계 스크립트, 실행별 원본 JSON)
- 요청 본문/호출 순서/판별 방법/옵트인/실행 명령: 아래 "삭제한 파일의 내용"에 기재
- 저장소 밖 기록의 내용: 이 문서의 "저장소 밖 기록의 내용"과 "삭제한 파일의 내용" 표가 대체
- webhook 관측: 이 저장소만으로 재현 불가, 방법은 "webhook 관측 방법"과 "삭제한 파일의 내용"에 기재
- 호출 대상: `api-m.sandbox.paypal.com`만
- 자격 증명: 어디에도 미출력·미저장, 커밋 `responses.json`과 이 문서의 값 대조 일치 0건
- 계정 식별자: 이메일/계정 ID/가맹점 ID/구매자 이름/주소 부재 확인

## 결과

### H1: 주문 생성 4xx는 주문 미생성

- 변이마다 3회, `PayPal-Request-Id` 새 값으로 실제 Sandbox 호출
- 공통 본문은 운영과 같은 모양(`intent=AUTHORIZE` / `reference_id` / `amount` / `custom_id` / `experience_context`), 변이만 교체
- T15 제외 14개 변이 전부 4xx(5xx와 429는 0건)
- 응답 본문 키 집합은 전부 `debug_id, details, links, message, name`(`id`, `status`, 승인 링크 부재)

| 변이 | 본문 변이 내용 | 상태 | `details[0].issue` | n | 같은 Request-Id, 같은 본문 | 같은 Request-Id, 교정 본문 |
| --- | --- | --- | --- | --- | --- | --- |
| T01 | 통화 `KRW` | 422 | `CURRENCY_NOT_SUPPORTED` | 3 | 같은 거절 3/3 | 200 새 주문 3/3 |
| T02 | 통화 `JPY`에 `1.50` | 422 | `DECIMALS_NOT_SUPPORTED` | 3 | 3/3 | 3/3 |
| T03 | 금액 `0.00` | 422 | `CANNOT_BE_ZERO_OR_NEGATIVE` | 3 | 3/3 | 3/3 |
| T04 | 금액 `-1.00` | 422 | `CANNOT_BE_ZERO_OR_NEGATIVE` | 3 | 3/3 | 3/3 |
| T05 | 금액 `1.001` | 422 | `DECIMAL_PRECISION` | 3 | 3/3 | 3/3 |
| T06 | 금액 문자열 `abc` | 400 | `INVALID_PARAMETER_SYNTAX` | 3 | 3/3 | 3/3 |
| T07 | `amount` 누락 | 400 | `MISSING_REQUIRED_PARAMETER` | 3 | 3/3 | 3/3 |
| T08 | `intent=STEAL` | 400 | `INVALID_PARAMETER_VALUE` | 3 | 3/3 | 3/3 |
| T09 | `purchase_units` 빈 배열 | 400 | `INVALID_ARRAY_MIN_ITEMS` | 3 | 3/3 | 3/3 |
| T10 | 통화 `ZZZ` | 422 | `INVALID_CURRENCY_CODE` | 3 | 3/3 | 3/3 |
| T11 | 금액 `99999999999.00` | 422 | `TRANSACTION_LIMIT_EXCEEDED` | 3 | 3/3 | 3/3 |
| T12 | `custom_id` 300자 | 400 | `INVALID_STRING_LENGTH` | 3 | 3/3 | 3/3 |
| T13 | `invoice_id` 200자 | 400 | `INVALID_STRING_LENGTH` | 3 | 3/3 | 3/3 |
| T14 | `items` 합계와 `breakdown.item_total` 불일치(9.00 대 1.00) | 422 | `ITEM_TOTAL_MISMATCH` | 3 | 3/3 | 3/3 |
| T15 | `PayPal-Mock-Response: DUPLICATE_INVOICE_ID`(모의, 분모 제외) | 422 | `DUPLICATE_INVOICE_ID` | 3 | 미해당 | 미해당 |

- 집계: (상태, 이슈) 쌍 12개 / 변이 14개 / 호출 42건 / 400, 422가 각각 6개와 8개 변이
- 판별기: 같은 Request-Id 교정 본문으로 돌아온 주문의 `custom_id`를 거절 본문 값과 교정 본문 값으로 대조
- 판별 결과: 42건 모두 교정 본문 값, 거절 본문 값 0건
- 판별 근거: 거절 호출이 주문을 만들었다면 같은 Request-Id 재전송이 그 주문을 반환(음성 통제로 반응 확인)
- 실제 중복 `invoice_id`: Request-Id만 다른 두 주문 모두 200 수락
- 모의 이슈: 이 계정은 `DUPLICATE_INVOICE_ID`를 실제로 내지 않음, 모의 본문은 재생 테스트에서 제외
- 반례: 0건, 변이 14개 기준 상한 3/14 = 약 21%(95%)
- 분모 제외: 호출 42건은 변이 내부 반복이라 독립 표본 아님
- 미증명: Orders v2 목록 조회 부재로 "PayPal 쪽 주문 0건"은 직접 확인 불가
- 미증명 가정: PayPal이 실패 요청에 Request-Id를 기록하지 않는다, 교정 본문의 새 주문 생성으로 관측
- 판별기 한계: "성공한 첫 호출은 재생된다"에 의존

### H1b: Request-Id 결속

- 같은 Request-Id·같은 본문 재전송: 상태와 이슈가 같은 거절 42/42
- 운영 복구: 같은 Request-Id·같은 본문으로 최대 8회 재시도, 확정 거절에서 결정적 낭비
- 같은 Request-Id·교정 본문: 새 주문 생성 42/42, 거절은 Request-Id 미소비
- 운영 경로: 거절 뒤 본문 미변경(금액은 서버 고정), 이 경로 미사용

### H2: void된 authorization capture

- authorization 8개: 구매자 승인 후 authorize, 만료 시각은 모두 생성 +696.00시간
- void 204 8/8, 이후 capture 변이 2개씩, 변이별 4회

| capture 변이 | n | 상태·이슈 | 직후 `authorizations[0].status` | `captures` 수 | 같은 Request-Id 재전송 |
| --- | --- | --- | --- | --- | --- |
| 전액, `Prefer: return=representation` | 4 | 422 `AUTHORIZATION_VOIDED` | `VOIDED` | 0 | 422 `AUTHORIZATION_VOIDED` 4/4 |
| 부분 0.50, `final_capture=false` | 4 | 422 `AUTHORIZATION_VOIDED` | `VOIDED` | 0 | 422 4/4 |
| 전액, `Prefer` 부재 | 4 | 422 `AUTHORIZATION_VOIDED` | `VOIDED` | 0 | 재전송 안 함 |
| 빈 본문 | 4 | 422 `AUTHORIZATION_VOIDED` | `VOIDED` | 0 | 재전송 안 함 |

- 16건 모두 규칙대로, 오류 본문 키 집합은 `debug_id, details, links, message, name`
- 이슈 설명: "Authorization has been voided."
- 반례: authorization 8개 기준 0건, 상한 3/8 = 37.5%(95%)
- 한계: n이 작아 "지금 운영 반례 부재"은 미주장
- 단독 거짓 사례: H4에서 발견, 아래 참조

### H3: void 재호출 `PREVIOUSLY_VOIDED`

- void 뒤 새 Request-Id로 void 2회: 16/16 422 `PREVIOUSLY_VOIDED`(`field=authorization_id`, `location=path`), 이후 조회 `VOIDED` 8/8
- 같은 Request-Id void 재전송: 204 8/8(재생)
- capture된 authorization void: 422 `PREVIOUSLY_CAPTURED`(n=1), 조회 `CAPTURED`, capture 1개
- `PREVIOUSLY_CAPTURED`는 미확정, 코드는 `PREVIOUSLY_VOIDED`만 완료로 판정

### H4: 4xx인데 작업이 일어난 응답

| 사냥 | 응답 | 조회 실제 상태 | 확정 집합 안 |
| --- | --- | --- | --- |
| capture 성공 뒤 새 Request-Id capture(n=1) | 422 `AUTHORIZATION_ALREADY_CAPTURED` | `CAPTURED`, captures 1 | 아니오(UNKNOWN 유지) |
| 같은 Request-Id 첫 capture 재전송(n=1) | 200(재생, 같은 capture) | captures 1 | 미해당 |
| capture된 authorization void(n=1) | 422 `PREVIOUSLY_CAPTURED` | `CAPTURED`, captures 1 | 아니오 |
| authorize된 주문에 authorize(n=2: 캡처된 주문 1, 새 주문 1) | 422 `ORDER_ALREADY_AUTHORIZED` | authorization 1개(`CREATED`나 `CAPTURED`) | 아니오 |
| 부분 capture(0.50) 후 잔여 void, 같은 Request-Id 재전송(n=1) | 200(재생) | captures 1, authorization `VOIDED` | 미해당 |
| 같은 상태, 새 Request-Id capture(n=1) | **422 `AUTHORIZATION_VOIDED`** | **captures 1(COMPLETED), `VOIDED`** | **예: 확정인데 돈 잡힘** |
| capture·void 동시 호출 3회 | capture 3/3 422, void 3/3 204 | captures 0 | 규칙대로(동시 성공 0) |

- 음성 통제: `AUTHORIZATION_ALREADY_CAPTURED` 422 응답과 captures 1로 감지기 반응 확인
- 결론: `AUTHORIZATION_VOIDED` 단독은 자금 미확보 증명 아님(일부 capture 뒤 void)
- 운영 방어: 거절 뒤 주문 조회의 capture 확인 시 그 결과를 따름, 이 반례에서 VOIDED 종결 부재
- 방어선 고정: 코드 변경 없이 테스트 `recordedVoidedCaptureThatFollowsAPartialCaptureIsNeverVoided`, 변이 M2 확인
- n=1
- 발생 경로: 운영 흐름은 전액 capture 1회, 부분 capture 뒤 void는 운영자의 PayPal 직접 부분 capture 시에만 발생(가정)

### H5: 오류 본문의 이슈

- 주문 생성 400, 422 42/42: `details[0].issue` 확인
- 위반 3개 겹침 400(`intent=STEAL` / `amount.value=abc` / `KRW`): 이슈 2개, 순서는 `INVALID_PARAMETER_VALUE` 뒤 `INVALID_PARAMETER_SYNTAX`(n=1)
- 첫 위반 위치: `details[0]`
- 422 다중 위반: 생성 실패
- 이슈 없는 4xx: Bearer 토큰 오류 401 `{error: invalid_token}`(`details` 부재, n=1), 코드의 확정 제외가 타당
- 404 `RESOURCE_NOT_FOUND`나 `INVALID_RESOURCE_ID`(없는 주문 조회와 authorization capture, n=2씩): `details[0].issue` 확인, 주문 생성 아님, 확정 집합 밖

### H6: 모의 헤더 만료 거절

- 공식 문서 `developer.paypal.com/negative-testing/request-headers.md`와 capture의 `PayPal-Mock-Response: {"mock_application_codes":"AUTHORIZATION_EXPIRED"}` 적용
- 모의 코드: `AUTHORIZATION_EXPIRED`, `AUTHORIZATION_VOIDED`, `AUTHORIZATION_ALREADY_CAPTURED`
- 결과: 422 `AUTHORIZATION_EXPIRED`(n=2 authorization), 설명 "An expired authorization cannot be captured."
- 같은 방식으로 `AUTHORIZATION_VOIDED`와 `AUTHORIZATION_ALREADY_CAPTURED`도 422
- capture에 `PREVIOUSLY_VOIDED`나 `INSTRUMENT_DECLINED`: 403 빈 본문(각 n=2)
- void에 `PREVIOUSLY_VOIDED`: 422
- 상태 불변: 직후 조회 `CREATED`, `expiration_time` 29일 뒤, 헤더 없는 실제 capture 201 성공(2/2)
- 실제 만료 거절: 미관측
- 만료 뒤 조회 모양(`VOIDED` / `CREATED`+과거 시각 / `EXPIRED`)도 확인 불가(운영 게이트: 29일 대기)
- OpenAPI 열거에 `EXPIRED` 부재
- 모의 의미: "만료 거절+조회 `CREATED`" 조합 생성 가능성, ADR-0079의 `expired && CREATED → VOIDED` 분기가 살아 있는 authorization 종결 가능성
- 조치: 이 분기를 조회 `expiration_time` 경과 시로 축소(코드 변경)

### H7·H8: webhook

- 방법: 로컬 수신기와 SSH 역터널(`localhost.run`)로 공개 HTTPS 주소 확보
- 등록: 같은 앱 Sandbox에 `PAYMENT.AUTHORIZATION.CREATED`, `PAYMENT.AUTHORIZATION.VOIDED`, `PAYMENT.CAPTURE.COMPLETED` 구독 webhook, 종료 시 삭제(204)
- 문서: `developer.paypal.com/api/rest/webhooks/event-names.md`
- 실행: `PAYMENT.AUTHORIZATION.CREATED`와 `PAYMENT.AUTHORIZATION.VOIDED` 도착, 실제 void는 `PAYMENT.AUTHORIZATION.VOIDED` 발송
- 실행: authorization A는 void, B는 capture, 시뮬레이터(`simulate-event`)로 `VOIDED` 1회 추가
- 검증: 도착 본문마다 운영 `PayPalRestClient.verifyWebhook`과 같은 모양으로 `verify-webhook-signature`, 한 글자 변조 사본도 호출(음성 통제)
- 하네스 결함 1건: 첫 실행의 터널 주소 정규식이 안내 문구 `admin로컬 산출물host.run`을 포착, PayPal이 엉뚱한 곳으로 전송, 도착 0건
- 결함 처리: 같은 실행의 터널 양성 대조 실패("닿지 않음")로 분모 제외, 정규식 수정과 양성 대조 실패 시 중단 적용 후 3회 실행
- 3회 실행(양성 대조 통과) 관측:

| 실행 | 도착 이벤트(지연) | 서명 검증 | 변조 사본 |
| --- | --- | --- | --- |
| 1 | `CREATED` A 1초 / **`VOIDED` A 7초** / 시뮬레이터 8초 / `CREATED` B 11초 / `CAPTURE` B 21초 | 5/5 `SUCCESS` | 5/5 `FAILURE` |
| 2 | `CREATED` A 1초 / **`VOIDED` A 6초** / 시뮬레이터 12초 / `CAPTURE` B 13초 / `CREATED` B 20초 | 5/5 `SUCCESS` | 5/5 `FAILURE` |
| 3 | 시뮬레이터 36초 1건 / 실제 `VOIDED`/`CAPTURE`/`CREATED`는 244초 미도착 | 1/1 `SUCCESS` | 1/1 `FAILURE` |

- 실제 void의 `VOIDED` 발송: 3회 중 2회 6~7초 도착, 1회 244초 미도착
- 미도착 원인: 미확정(PayPal 지연/유실/무료 터널 중 미분리), 같은 터널의 시뮬레이터는 36초 도착
- 실제 `VOIDED` 본문(2건) `resource` 키: `amount, create_time, custom_id, expiration_time, id, links, payee, seller_protection, status, supplementary_data, update_time`
- 본문 연결: `resource.id`=authorization ID, `resource.status=VOIDED`, `supplementary_data.related_ids.order_id` 확인
- 이벤트 키 집합: `create_time, event_type, event_version, id, links, resource, resource_type, resource_version, summary`(`resource_version=2.0`)
- 순서: 도착 `CREATED`(B)의 `resource.status`는 도착 시점 값 `CAPTURED`(생성 시점 아님)
- 순서 비보장: 실행 1은 `CREATED` 먼저, 실행 2는 `CAPTURE.COMPLETED` 먼저
- 시뮬레이터 `VOIDED`: 2014년 v1 모양 샘플(`state:voided`/`amount.total`/`parent_payment`/`valid_until`/`supplementary_data` 부재), 서명 검증은 `SUCCESS`
- 시뮬레이터 한계: 주문 ID 미확보(운영 파서 `providerOrderId=null`), 실제 본문과 모양 불일치로 재생 테스트 제외
- 만료 전용 이벤트: 부재, 구독 가능 유형 205개 중 authorization 관련은 `CREATED`와 `VOIDED`뿐
- 문서 주장: `VOIDED`는 30일 유효 도달 또는 수동 void, 만료로 오는지는 29일 미대기로 미관측
- 표기 차이: 문서 "30일"과 이 저장소의 "29일 유효"가 다름
- 현재 코드: 서명 검증 통과 `PAYMENT.AUTHORIZATION.VOIDED`는 `PaymentWebhookProcessor`에서 `insertReceived`·`markProcessed`만, 결제 시도/복구/환불 상태 무변경
- 파서 대상: `PAYMENT.AUTHORIZATION.CREATED`와 `PAYMENT.AUTHORIZATION.VOIDED` 이벤트
- 고정 테스트: `recordedAuthorizationVoidedEventIsOnlyRecorded`(H8)
- 운영 파서 판독: `eventType`/`resourceId`/`resourceStatus`/`providerOrderId`, 본문 고정 테스트 `recordedAuthorizationVoidedWebhookIsParsedToTheAuthorizationAndItsOrder`

## 결정 대안 비교 (webhook·분류)

| 대안 | 비용 | 위험 | 근거 | 판정 |
| --- | --- | --- | --- | --- |
| D. 만료 분기 삭제 | 코드 삭제 | 실제 만료는 운영자 검토로 감, 종결 불가 | OpenAPI 예시에만 확인 | 기각: C가 동일 안전성·종결 유지 |
| B. 재생 테스트 보강 | 소규모 | 위 조합 위험 잔존 | 확정 규칙 42/42, 16/16, 16/16 | 부족 |
| C. B + 만료 분기 축소 | 코드 약 10줄, `Clock` 1개 | 만료 시각 부재 시 UNKNOWN, 복구 반복(안전) | H6 | **채택** |
| D. 만료 분기 삭제 | 코드 삭제 | 실제 만료는 운영자 검토로 감, 종결 불가 | OpenAPI 예시에만 존재 | 기각: C가 동일 안전성·종결 유지 |
| E. webhook `VOIDED`로 상태 변경 | 중간 | 순서 비보장, 6~7초 지연, 1회 244초 미도착, 돈 이동 금지(ADR-0030) | H7 | 기각 |
| F. webhook `VOIDED`로 복구 기동 | 중간 | 이득 계산 없음, 3회 중 1회 미도착 | 이득 근거 부재 | 보류 |
| G. 거절 이슈 허용 목록 제한 | 목록 유지 | 12개 쌍 밖 이슈는 UNKNOWN, 갱신 부담 | 변이 14개 성립, 반례 0 | 기각: 복잡도만 증가 |

## 사전 부검 (운영 실패 방식)

| 실패 방식 | 탐지 | 방향 |
| --- | --- | --- |
| 만료 authorization 조회 `CREATED`와 과거 `expiration_time`, 서버 시계 지연으로 미경과 판정 | 검토 목록 `authorizationExpiresAt` 과거 항목이 NEEDS_REVIEW 유지 | 종결 지연, 돈 안전(UNKNOWN 유지) |
| 만료 뒤 조회 `expiration_time` 부재 | 같은 목록 `authorizationExpiresAt` null | UNKNOWN 유지 |
| 만료 뒤 조회 `EXPIRED` 등 새 상태값 | `PayPalAuthorizationStatus.UNKNOWN` 판독, 분기 미충족 | UNKNOWN 유지 |
| `Clock` 빈 부재로 `PayPalPaymentProvider` 기동 실패 | `ClockConfiguration` 제공, `./gradlew check` 컨텍스트 테스트 | 배포 전 CI 탐지 |
| 녹화 응답의 PayPal 변경 미반영 | `paypal-sandbox-contract.yml`은 OAuth와 주문 생성/조회/404만 대조 | CI 미탐지, 재녹화 시 "삭제한 파일의 내용" 호출 재실행 |

## 변이 검증 (규칙 위반 시 실패)

- 절차: 운영 코드에 변이 1개 삽입, 신규 테스트(`PayPalRejectionReplayTest`, `PaymentWebhookProcessorAuthorizationEventTest`) 실행, 원본 복원 후 `cmp` 일치 확인
- 기준선: 변이 전 통과

| 변이 | 실패한 테스트 | 복원(`cmp`) |
| --- | --- | --- |
| M1 만료 거절 시각 확인 삭제 | `expiredRejectionWithALiveAuthorizationIsNotEndedBeforeTheExpiryTime` | 일치 |
| M2 조회 capture 무시·종결 | `recordedVoidedCaptureThatFollowsAPartialCaptureIsNeverVoided` | 일치 |
| M3 `AUTHORIZATION_ALREADY_CAPTURED` 확정 취급 | `recordedAlreadyCapturedIsNotDefinitive` | 일치 |
| M4 `PREVIOUSLY_CAPTURED` void 완료 취급 | `recordedPreviouslyVoidedIsDoneButPreviouslyCapturedIsNot` | 일치 |
| M5 주문 생성 모든 4xx 확정 취급 | 404 기록/429/이슈 없는 400/HTML 422 네 건 | 일치 |
| M5b 이슈 없는 거절도 확정 | 이슈 없는 400·HTML 422 두 건 | 일치 |
| M6 `VOIDED` 조회 조건 무시 | 만료 거절과 `VOIDED` 거절의 조회 종결 방지 테스트 2건 | 일치 |
| M7 webhook `VOIDED` 처리의 결제 시도 조회 | `recordedAuthorizationVoidedEventIsOnlyRecorded` | 일치 |
| M8 파서 `order_id` 미판독 | `recordedAuthorizationVoidedWebhookIsParsedToTheAuthorizationAndItsOrder` | 일치 |

- 하네스 결함 2건: M5는 초기 실패 테스트 0건(비확정 응답 테스트 부재), M6은 `VOIDED` 거절·살아 있는 조회 테스트 부재로 1건만 실패
- 조치: 두 경우 테스트 추가, 위 표 결과 확보
- `responses.json` 추가 범위: 신규 테스트가 재생하는 실제 본문만(`orderCreateError…`/`error422…`/`mockError422AuthorizationExpired`/`getOrder…`/`webhookAuthorizationVoided`)
- 미추가: `AUTHORIZATION.CREATED` 본문 등 미사용 관측

## 되돌리기 훈련

- 변경 구성: 마이그레이션·플래그 부재, rollback은 `git revert <fix 커밋>`
- 실행: 임시 브랜치에서 fix 커밋 revert(`hasExpired` 0건 확인)
- 기존 테스트: `PayPalSandboxResponseReplayTest` 11건, `PayPalPaymentProviderTest` 1건, `PayPalPaymentProviderStatusTest` 2건, 14건 전부 통과
- 컴파일: `atlas-application` 테스트 컴파일 확인, 임시 브랜치 삭제
- 범위: 단위 테스트까지, PostgreSQL 통합 테스트로 되돌린 코드는 설계상 제외(단위 테스트 범위)

## 교란 요인

| 요인 | 대응 | 남은 한계 |
| --- | --- | --- |
| Sandbox 장애·429 | 5xx와 429 0건(주문 42건, void, capture 전부), 정상 대조 200/200 | 호출 사이 지연 측정 없음, 결론은 개수 |
| 호스트 부하(공유 Mac, 5.4~29.9) | 단계 전후 `uptime`: auth 5.4→7.7, hunt 13.8→11.6, webhook 9.6→29.9 | 지연이 아닌 상태·이슈 개수로 판정, 도착 6~36초, 1회 미도착 원인 미분리 |
| Request-Id 재생의 거절 은폐 | 변이·반복마다 새 Request-Id, 재생은 H1b 대조만 | 부재 |
| 조건 순서 효과 | 변이×반복 42건과 authorization 순서를 시드 94로 혼합 | 순서 영향 증거 부재, 재현 순서만 고정 |
| 하네스 결함 | 첫 webhook 실행의 잘못된 터널 주소를 양성 대조로 발견, 분모 제외 | 부재 |
| 승인 자동화 실패 | 대기 중 승인 실패 별도 표시, 이번 실행 0건 | 부재 |
| 자격 증명/식별자 노출 | 값 대조 일치 0건, ID는 해시 4자, 이메일/이름/주소는 `REDACTED` | 0건 |

- 멈춘 층: HTTP 요청/응답 본문/PayPal 상태 조회(앱의 PayPal 호출 층), webhook은 공개 터널·서명 검증까지
- 미이동 이유: 증거가 가리키는 층은 DB/런타임/OS 밖

## 저장소 밖 기록의 내용

사용자 지침에 따라 원본 JSON/집계 파일/webhook 도구는 미커밋, 위 표 외 요약은 아래와 동일

| 실행 | 단계 | 호출 | 내용 |
| --- | --- | --- | --- |
| 주문 생성 | 변이 15개×3 / 중복 `invoice_id` 2 / 판별기 대조 2 / 4xx 형태 4 / 정상 대조 2 | 190 | 42건 거절(상태와 이슈는 H1 표), 정상 200/200, 판별기 대조는 같은 주문·첫 본문 `custom_id` |
| authorization | 8개 | 104 | H2·H3 표, `authorize` 8/8 `CREATED`, 만료 시각 생성 +696.00시간 8/8 |
| 사냥, 모의 | 사냥 6종, 모의 2개 | 59 | H4, H6 표 |
| webhook | 4회(첫 회 터널 결함 제외) | 이벤트 11건 | H7 표, 서명 검증 11/11 `SUCCESS`, 변조 11/11 `FAILURE` |

- 오류 본문 키 집합: 전 4xx(주문 생성 42건, capture·void 거절, 모의 403은 빈 본문)에서 `debug_id, details, links, message, name`
- 예외: 401 토큰 오류만 `{error, error_description}`
- ID 처리: 모든 응답 ID는 기록에서 해시 4자, `responses.json`은 기존 항목과 같은 상수 ID로 치환

## 주장과 증거

| 주장 | 증거 | 확신 |
| --- | --- | --- |
| 주문 생성 400, 422(+이슈)는 주문 ID 미생성(A2) | 변이 14개, 42건 반례 0, 상한 3/14 | 확인(Sandbox, 간접 증거), PayPal 부재 증명 아님 |
| 확정 거절 재시도는 같은 거절 | 42/42 | 확인(Sandbox) |
| void된 authorization capture는 422, 조회 `VOIDED`·capture 0 | authorization 8개, 16건 | 확인(Sandbox n=8) |
| `AUTHORIZATION_VOIDED` 단독은 자금 미확보 아님 | 사냥 1건(captures 1, 422 `AUTHORIZATION_VOIDED`) | 확인(n=1), 조회 대조 근거 |
| `PREVIOUSLY_VOIDED`는 void 완료(A4) | 16/16, 조회 `VOIDED` 8/8 | 확인(Sandbox) |
| 3종 4xx는 작업 발생 뒤 응답 | 각 n=1, 1, 2 | 확인(n 소규모) |
| 400·422 거절은 `details[0].issue` 보유(A5) | 42/42, 다중 위반 400 n=1 | 확인, 422 다중 위반 생성 실패 |
| 모의 헤더 만료 거절은 authorization 미만료 | n=2 | 확인(Sandbox 모의) |
| 실제 만료 capture·조회 모양 | 관측 불가(29일 미대기) | **운영 게이트** |
| 만료·void 시 `PAYMENT.AUTHORIZATION.VOIDED` 도착 | void 3회 중 2회 6~7초, 1회 244초 미도착 | void 확인(n=3, 신뢰성 낮음), 만료 확인 불가 |
| 만료 전용 webhook 이벤트 | 유형 205개에 부재, 문서도 `VOIDED` 통합 | 확인(부재) |
| webhook 순서 비보장 | 두 실행의 `CAPTURE.COMPLETED`·`CREATED` 순서 반대 | 확인(n=2) |
| 도착 `CREATED`의 `status`는 도착 시점 상태 | n=2 모두 `CAPTURED` | 확인(n=2) |
| `VOIDED` 처리는 수신 기록만 | 실제 본문 단위 테스트·변이 M7 | 확인(로컬 테스트) |
| 만료 분기 축소는 살아 있는 authorization 미종결 | 단위 테스트, 변이 M1, M6, 되돌리기 훈련 | 확인(로컬), 실제 만료 모양 가정 |
| 운영 오분류 빈도 | 측정 불가 | 가정 |
| Live 응답 동일성 | Sandbox만 호출 | 운영 게이트(Live 자격·승인 필요) |
| `./gradlew clean check` 통과 | PR 본문 | PR 본문 기재 |

## 식별자와 필드

- 요청: `PayPal-Request-Id`, `purchase_units[0].amount`, `payment_source.paypal.experience_context`
- 식별: `custom_id`, `custom_id`, `<표식>`
- 응답: `details`, `details[0]`, `details[0].issue`, `links[rel=approve]`
- 상태 1: `captures`, `captures`, `CAPTURED`
- 상태 2: `CAPTURED`, `authorizations[0].status=VOIDED`
- 오류: `AUTHORIZATION_VOIDED`, `AUTHORIZATION_VOIDED`, `AUTHORIZATION_VOIDED`
- 오류: `PREVIOUSLY_CAPTURED`, `PREVIOUSLY_CAPTURED`, `ORDER_ALREADY_AUTHORIZED`, `ORDER_ALREADY_AUTHORIZED`
- capture: `Prefer`, `final_capture=false`, `invoice_id`, `amount.breakdown.item_total.value="9.00"`
- webhook: `PAYMENT.AUTHORIZATION.VOIDED`, `resource.id`, `resource.status=VOIDED`, `webhook_events`
- webhook 이벤트: `AUTHORIZATION.CREATED`, `AUTHORIZATION.CREATED`, `AUTHORIZATION.CREATED`
- webhook 이벤트: `AUTHORIZATION.CREATED`, `AUTHORIZATION.CREATED`, `AUTHORIZATION.CREATED`
- webhook 이벤트: `AUTHORIZATION.VOIDED`, `AUTHORIZATION.VOIDED`, `CAPTURE.COMPLETED`, `CAPTURE.COMPLETED`
- webhook 이벤트: `CAPTURE.COMPLETED`, `CAPTURE.COMPLETED`, `status=CAPTURED`, `status=CAPTURED`
- 제외: `IDENTITY.AUTHORIZATION-CONSENT.*`
- 시간: `expiration_time`, `Clock`

## 수치 요약

- H1 4xx: 400, 422가 각각 6개와 8개 변이, 호출 42건
- H1 쌍 12개, 변이 14개, 반례 0건, 상한 3/14
- H2 capture: 422 `AUTHORIZATION_VOIDED`, 16건, void 204 8/8
- H3 재호출: 422 `PREVIOUSLY_VOIDED`, 16건, 재전송 204 8/8
- H3 capture 뒤 void: 422 `PREVIOUSLY_CAPTURED`, 1건
- H4 사냥: 422 `AUTHORIZATION_ALREADY_CAPTURED`, 1건
- H4 사냥: 422 `AUTHORIZATION_VOIDED`, 1건, captures 1
- H6 모의: 422 `AUTHORIZATION_EXPIRED`, 2건
- T15 모의: 422 `DUPLICATE_INVOICE_ID`, 3회, 분모 제외
- 상태 1: 400, 429, 422
- 상태 2: 401, 404, 204
- 응답: 200, 201, 202, 403
- webhook 서명: 5/5와 11/11 `SUCCESS`, 변조 5/5와 11/11 `FAILURE`
- 지연: 1, 6, 7, 8초
- 실행 1 `VOIDED` 7초
- 다른 오류 0건
- 지연: 11, 12, 13, 20초
- 지연: 21, 36, 244초, 1회 미도착
- 해시 4자리, ID 17자, 4xx 42건
- 위반 0/200과 0/100, 상한 3/200
- EXP-081의 n=1

## 하지 않은 것

- 실제 29일 만료와 honor 기간 이후 capture, 만료 거절 실제 본문, 만료 뒤 조회 모양
- authorize 거절(구매자 쪽 거절, `INSTRUMENT_DECLINED`): Sandbox 생성 불가 판단, 근거 부재(ADR-0079 유지)
- 429, 실제 `DUPLICATE_INVOICE_ID`(이 계정은 중복 `invoice_id` 수락), 422 다중 위반 순서
- Live 환경 호출
- webhook 기반 상태 변경과 복구 기동: 이득 측정 근거 부재

## 검증 상태

- 측정: 실제 Sandbox 호출 42건 / authorization 8개 / webhook 4회, 상태와 `details[0].issue` 개수
- 계산: 4xx 반례 0건의 상한 3/14(약 21%), 0/8의 상한 37.5%(95%)
- 운영 게이트: 실제 29일 만료 capture / 조회 모양 — 실제 만료 대기 필요, 모의 헤더로 대체
- 운영 게이트: Live 응답 동일성 — Live 자격 / 승인 필요, Sandbox만 호출
- 가정: 피해 규모와 운영 오분류 빈도 — Sandbox 전용, Live 결제 부재

## 삭제한 파일의 내용

- `load-tests/paypal-real-fault/rejection-rules.mjs`(386줄): 실험 1건용 일회용 구동 도구, PR 제외(로컬 사본 유지)
- 아래 표와 절: 스크립트 수행 내용, 같은 호출 재현에 충분한 수준, 자격 증명 값 부재

### 실행 조건과 명령

- 호출 대상: `https://api-m.sandbox.paypal.com`만, `.env로컬 산출물`의 `PAYPAL_BASE_URL`이 다르면 중단
- 필수 옵트인: `REAL_SANDBOX_OPT_IN=YES`(없으면 중단)
- 자격 증명: `PAYPAL_CLIENT_ID`, `PAYPAL_CLIENT_SECRET`, 구매자 승인용 `PAYPAL_SANDBOX_BUYER_EMAIL`, `PAYPAL_SANDBOX_BUYER_PASSWORD`
- 자격 증명 출처: `.env로컬 산출물` 또는 `ENV_FILE`, 프로세스 내부에서만 읽기, 미출력·미저장
- 구매자 승인: `playwright`(headless Chromium)로 승인 링크 로그인·제출, `return_url`은 `http://127.0.0.1:18981`, 가로채 204 응답(EXP-086 방식)
- 옵션: `PHASES`(`orders`/`auth`/`hunt`/`mock`), `REPS`(주문 변이별 반복 3)
- 옵션: `AUTH_N`(authorization 수 8), `SEED`(순서 시드 94)
- 옵션: `RESULTS_DIR`, `RAW_DIR`
- 실행 명령: `REAL_SANDBOX_OPT_IN=YES PHASES=orders node rejection-rules.mjs`, `PHASES=auth AUTH_N=8`, `PHASES=hunt,mock` 각 1회(단계 전후 `uptime` 기록)
- 순서: 시드 94의 난수 혼합
- Request-Id: 모든 요청에 새 값(재생 대조만 재사용)
- 기록 항목: 상태/`name`/`details[].issue` 순서/본문 키 집합/`id` 유무/승인 링크 유무
- 가림: 모든 17자 PayPal ID는 실행별 해시 4자, 이메일은 고정 문자열

### 기본 요청 본문 (운영과 동일)

- 대상: `POST /v2/checkout/orders`
- 본문: `intent=AUTHORIZE`, `purchase_units=[{reference_id:"h4", custom_id:<표식>, amount:{currency_code:"USD", value:"1.00"}}]`, `payment_source.paypal.experience_context={return_url:"http://127.0.0.1:18981/return", cancel_url:".../cancel", user_action:"PAY_NOW"}`
- 표식: 거절 호출은 `h4-bad-<변이>-<반복>`, 교정 호출은 `h4-fix-<변이>-<반복>`

### H1·H1b: 호출 순서·판별

변이마다 3회, 순서 혼합, 단계는 아래와 동일

1. 변이 본문 `POST /v2/checkout/orders`(새 Request-Id R), 4xx이고 5xx·429 아니면 계속
2. 같은 R·같은 변이 본문 재전송(H1b)
3. 같은 R·교정 본문(기본 본문, `custom_id=h4-fix-...`, 모의 헤더 부재) 재전송
4. 3의 주문 ID로 `GET /v2/checkout/orders/{id}`, `purchase_units[0].custom_id` 판독
5. `custom_id`가 `h4-fix-...`면 "교정 본문의 새 주문", `h4-bad-...`면 "반례(거절 호출의 주문 생성)"로 분류

| 변이 | 바꾼 필드와 값(나머지는 기본 본문) | 결과 (3회 동일) |
| --- | --- | --- |
| T01 | `amount.currency_code="KRW"`, `value="1000"` | 422 `CURRENCY_NOT_SUPPORTED` |
| T02 | `currency_code="JPY"`, `value="1.50"` | 422 `DECIMALS_NOT_SUPPORTED` |
| T03 | `value="0.00"` | 422 `CANNOT_BE_ZERO_OR_NEGATIVE` |
| T04 | `value="-1.00"` | 422 `CANNOT_BE_ZERO_OR_NEGATIVE` |
| T05 | `value="1.001"` | 422 `DECIMAL_PRECISION` |
| T06 | `value="abc"` | 400 `INVALID_PARAMETER_SYNTAX` |
| T07 | `amount` 필드 제거 | 400 `MISSING_REQUIRED_PARAMETER` |
| T08 | `intent="STEAL"` | 400 `INVALID_PARAMETER_VALUE` |
| T09 | `purchase_units=[]` | 400 `INVALID_ARRAY_MIN_ITEMS` |
| T10 | `currency_code="ZZZ"` | 422 `INVALID_CURRENCY_CODE` |
| T11 | `value="99999999999.00"` | 422 `TRANSACTION_LIMIT_EXCEEDED` |
| T12 | `custom_id`를 `x` 300자로 | 400 `INVALID_STRING_LENGTH` |
| T13 | `invoice_id`를 `i` 200자로 | 400 `INVALID_STRING_LENGTH` |
| T14 | `amount.value="5.00"`, `breakdown.item_total.value="9.00"`, `items` 1건(unit 1.00) | 422 `ITEM_TOTAL_MISMATCH` |
| T15 | 기본 본문과 `PayPal-Mock-Response` `DUPLICATE_INVOICE_ID`(재전송 부재, 분모 제외) | 422 `DUPLICATE_INVOICE_ID` |

- 비존재 판별(간접): 4번 `custom_id`가 항상 교정 본문 값이면 거절 호출은 Request-Id R 아래 주문 미생성
- 근거: 생성 시 같은 Request-Id 재전송이 그 주문 반환
- 판별 결과: 42/42 교정 본문 값, 반례 0
- 판별기 양성 통제: `custom_id=h4-neg-first` 새 Request-Id N 호출(200), 같은 N·`custom_id=h4-neg-second` 재전송(200), 같은 주문 ID 반환, 조회 `custom_id` 값은 `h4-neg-first`
- 양성 통제 의미: "먼저 만든 주문의 본문 재생"을 실제 탐지
- 변경 부재 통제: 변이 시작 전·후 기본 본문 각 1회, 둘 다 200 `PAYER_ACTION_REQUIRED`
- 실제 중복 `invoice_id`: 같은 `invoice_id="h4-inv-<실행 표식>"`, Request-Id만 다른 두 주문, 둘 다 200
- H5용 호출: `GET /v2/checkout/orders/0AAAAAAAAAAAAAAAA`(404 `RESOURCE_NOT_FOUND`나 `INVALID_RESOURCE_ID`), `Authorization: Bearer invalid` 같은 조회(401 `{error:"invalid_token"}`, `details` 부재)
- 위반 3개 본문(`intent="STEAL"`/`currency_code="KRW"`/`value="abc"`) 생성: 400 `INVALID_REQUEST`, 이슈 순서는 `INVALID_PARAMETER_VALUE` 뒤 `INVALID_PARAMETER_SYNTAX`
- `POST /v2/payments/authorizations/0AAAAAAAAAAAAAAAA/capture`: 404 `RESOURCE_NOT_FOUND`

### H2·H3: authorization 8개

- 단위: authorization 1개(`AUTHORIZE` 주문 1.00 USD, 구매자 승인, `POST /v2/checkout/orders/{id}/authorize` 201 `CREATED`, 만료 시각 생성 +696.00시간)
- 단위마다 아래 순서 실행:

- 단계 1: `POST /v2/payments/authorizations/{id}/void`(Request-Id V) 204, 직후 `GET /v2/checkout/orders/{order}`로 `authorizations[0].status`와 `captures` 수 기록(전부 `VOIDED`, 0)
- 단계 2: capture 변이 2개(인스턴스 번호로 4개 변이 순환, 변이당 4회)
- 변이 (a): `{amount:{USD,"1.00"}, final_capture:true}`와 `Prefer: return=representation` 헤더
- 변이 (b): `{amount:{USD,"0.50"}, final_capture:false}`와 `Prefer` 헤더
- 변이 (c): 전액 본문, `Prefer` 부재
- 변이 (d): 빈 본문 `{}`와 `Prefer` 헤더
- 공통: 각 호출 직후 주문 조회, (a)와 (b)는 같은 Request-Id 재전송 1회
- 결과: 16/16 422 `AUTHORIZATION_VOIDED`, 조회 `VOIDED`, captures 0, 재전송 8/8 같은 422
- 단계 3: 새 Request-Id void 2회 16/16 422 `PREVIOUSLY_VOIDED`(`field=authorization_id`, `location=path`), 같은 V 재전송 204 8/8, `GET /v2/payments/authorizations/{id}` `VOIDED` 8/8

### H4: 음성 사냥

| 사냥 | 호출 순서 | 결과 |
| --- | --- | --- |
| 1 | capture C1 / 새 capture / C1 재전송 / void / authorize | 201 / 422 `AUTHORIZATION_ALREADY_CAPTURED` / 200 / 422 `PREVIOUSLY_CAPTURED` / 422 `ORDER_ALREADY_AUTHORIZED` |
| 3 | 새 주문 authorize 후 다른 Request-Id authorize / 조회 / void 정리 | 422 `ORDER_ALREADY_AUTHORIZED`, authorization 1개 `CREATED` |
| 4 | 부분 0.50 201 / void 204 / captures 1 / C1 200 / 새 ID capture | 422 `AUTHORIZATION_VOIDED`, 조회 captures 1(반례, 0.50) |
| 5 | capture와 void `Promise.all` 동시 3회 | capture 3/3 422, void 3/3 204, captures 0 |

- 번호 2는 사냥 1의 void 호출, 번호 6은 H2의 같은 Request-Id 재전송이라 별도 호출 0건

### H6: 모의 헤더

- 대상: authorize한 authorization 2개, capture(전액, `Prefer`)에 `PayPal-Mock-Response: {"mock_application_codes":"<코드>"}` 적용
- 422 동일 이슈: `AUTHORIZATION_EXPIRED`, `AUTHORIZATION_VOIDED`, `AUTHORIZATION_ALREADY_CAPTURED`(`AUTHORIZATION_EXPIRED` 설명 "An expired authorization cannot be captured.")
- 403 빈 본문: capture의 `PREVIOUSLY_VOIDED`, `INSTRUMENT_DECLINED`(각 1건)
- 422: void의 `PREVIOUSLY_VOIDED`
- 이후 상태: 주문 조회 authorization `CREATED`, 만료 29일 뒤, 헤더 없는 capture 201 `COMPLETED`(2/2)

### webhook 관측 도구 (저장소 밖)

- 로컬 수신기와 SSH 역터널(`nokey@localhost.run`, 공개 주소는 `*.lhr.life`만 인식)
- 이벤트 유형: `GET /v1/notifications/webhooks-event-types`
- 등록: `POST /v1/notifications/webhooks`(구독 3종), 종료 시 `DELETE`
- 실행: authorization 2개로 void·capture, `POST /v1/notifications/simulate-event`
- 검증: 도착 본문마다 `POST /v1/notifications/verify-webhook-signature`(원본과 한 글자 변조 사본)
- 중단 조건: 터널 양성 대조(공개 주소 직접 POST의 로컬 수신 도달 여부) 실패 시 실행 중단
