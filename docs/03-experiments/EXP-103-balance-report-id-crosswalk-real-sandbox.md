# EXP-103: 잔액 보고서 ID 대조 규칙의 Sandbox 검증

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 질문 1: Q-006 대사 규칙(`Record ID == provider_capture_id`)의 근거 범위
- 질문 2: 환불 규칙(`Record ID == provider_refund_id`, `Related Record ID == capture_id`)의 근거 범위
- 질문 3: 근거가 공개 문서와 직접 작성 fixture뿐인 규칙의 실제 PayPal Sandbox 거래 ID 일치 여부
- 질문 4: 파서 가정 헤더 이름과 공식 최신 CSV의 일치 여부
- 참조: [D-087](../00-governance/decision-log.md)
- 상태: **완료**
- 사전 등록: 가설/반증 조건/결정 규칙은 실행 전 별도 커밋(마크다운만)으로 확정, 결과는 그 뒤 기재
- 검증 유형 1: Sandbox 거래 기록으로 ID 규칙 교차 검증
- 검증 유형 3: 실제 Balance CSV의 저장소 자격 증명 수신 불가 증명
- 검증 유형 2: [ADR-0095](../02-decisions/adr/ADR-0095-balance-report-id-crosswalk-evidence-and-live-gate.md) Live gate LG-1 담당
- 날짜: 2026-11-26
- 관련: [EXP-081](EXP-081-paypal-double-vs-sandbox.md)(Sandbox 직접 호출 방식), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [D-170](../00-governance/decision-log.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 133 transactions; 39-row CSV |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | No rate/VU; ID crosswalk only |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 검증 상태

- 거래 기록 ID ↔ Payments v2 ID: `측정`(기존 109/109 + 신규 7/7, 재실행 표본 30/30 / 16/16)
- 파서 / 공식 샘플: `측정`(39행 읽기, 변이 6건 실패, 복원 `cmp` 일치)
- Transaction Search 지연: `측정`(102~132분, 재측정 111~121분, 1계정 n=5, 해상도 10분)
- 실제 merchant 보고서 수신과 matcher dry-run: `운영 게이트`(LG-1, PayPal report access 승인, 계정 로그인 필요)
- 실행 시간 / 호스트: `설계상 제외`(공유 머신, 판정은 건수/불변식)

## 문제

- Q-006 상태: "실 merchant report 확인 대기"의 모호한 상태(미결 표기)
- 미기재 1: 확인 가능 범위의 확인 여부
- 미기재 2: 확인 불가 항목의 사유

## 사전 등록에 앞서 이미 읽은 것(측정이 아니라 문서 읽기)

- [공식 Balance Reconciliation report 문서](https://developer.paypal.com/reports/balance) 열람, 열 목록 확인
- `Record ID` 정의: 거래 고유 ID
- `Related Record ID` 정의: "환불이 가리키는 원 판매 거래 ID"
- `Original Record ID` 열: 이 판에 부재
- 금액 열: `Gross Transaction Amount`, `Total Gross Fees`, `Total Net Fees`, `Net Transaction Amount`
- 공식 샘플 CSV(REF-124): 내려받아 열람
- 샘플 행 유형: `Sale`, `Refund/Referenced`, `Refund/Non-Referenced`, `Fees/Scheme Fees`
- 풋터 열: `File Number`, `Total Records`, `Total Files`
- 파서 수수료 헤더: `total_fees_net_billed`
- 파서 순액 헤더: `net_amount`
- 의심: 공식 열과 이름 차이(H6 시험)

## 가설과 반증 조건

| 번호 | 가설 | 반증 조건 | 지표와 기대값 | 결정 |
| --- | --- | --- | --- | --- |
| H1 | 저장소 Sandbox 자격 증명 토큰 발급 뒤 Transaction Search(`GET /v1/reporting/transactions`) 200 | 401/403/404, `NOT_AUTHORIZED` | 상태 코드와 응답 키 집합, 기대 200 | 반증 시 ID 교차 검증을 외부 차단(유형 3)으로 기록, 차단 입력(권한) 명시 |
| H2 | Balance Reconciliation CSV의 REST 수신 불가(portal/SFTP) | 문서나 실제 호출의 CSV 반환 REST 경로 | 문서 열람 결과와 후보 경로 호출 상태 | 참이면 CSV 형식은 공식 문서/샘플 근거, Live gate 설정 |
| H3 | Sandbox capture 건 n≥5별 Transaction Search `transaction_id` == capture `id` | n건 중 1건이라도 capture ID와 같은 `transaction_id` 기록 부재 | 일치 건수/n, 기대 5/5(0건 반증이면 규칙 상한 3/n) | 일치 시 `Sale: Record ID == capture_id` ID 쪽 교차 검증 |
| H4 | 부분/전액 환불 n≥5 각각의 환불 `transaction_id` == 환불 응답 `id`, 원 거래 참조(`paypal_reference_id`, 형식 `TXN`) == capture `id` | 1건이라도 두 값 불일치 또는 참조 부재 | 일치 건수/n, 기대 5/5 | 일치 시 `Refund` 행 규칙(Record ID == refund_id, Related == capture_id) |
| H5 | 음성 통제: 조작 ID(capture ID 마지막 글자 변경)와 Order ID의 `transaction_id` 불일치, 매처 `UNMATCHED` | 조작 ID나 Order ID의 기록 일치 | 일치 건수, 기대 0 | 0이 아니면 탐지기 미탐지로 규칙 수정 |
| H6 | 파서의 공식 샘플 CSV 전체 무오류 파싱, 수수료/순액 열의 값 있는 행 채움 | 파싱 실패 또는 수수료/순액 전 행 null | 읽은 행 수와 수수료/순액 non-null 행 수, 기대: 읽기 성공, non-null > 0 | 거짓이면 헤더 이름 수정, 테스트 + 변이 검증 |
| H7 | 샘플 CSV의 `Refund/Non-Referenced`, `Fees/*` 행의 매처 `MATCHED` 미성립, 이유 있는 `UNMATCHED`(오탐 0) | 이 행 중 1건이라도 `MATCHED` | `MATCHED` 건수, 기대 0 | 0이 아니면 매처 수정 |

## 통제

- 변경 없음 통제: 같은 샘플 CSV를 수정 전 파서로 선행 실행, H6 수치 획득
- 음성 통제 1: H5(조작 ID, Order ID)
- 음성 통제 2: 헤더 이름을 일부러 틀린 CSV로 H6 탐지기의 불일치 검출 확인
- 같은 환경 전후 비교: 같은 CSV, 같은 JVM, 수정 전후

## 표본 크기와 한계

- H3/H4: n=5 이상. 0/n이면 규칙 3으로 상한(3/n) 기록
- 5/5의 의미: "이 Sandbox 계정 5건 전부 일치", 모든 merchant 설정의 증명 아님
- 색인 지연: Sandbox 거래 기록의 Transaction Search 노출 지연 가능(공식 문서 최대 수 시간)
- 지연 처리: 제한 시간 내 재조회, 끝까지 미노출이면 "기록 미노출" 기록
- 해석 금지: 미노출의 일치 해석 배제
- 산출물 차이: Transaction Search와 Balance report는 다른 산출물
- 보장 부재: 같은 거래의 동일 ID 표기, PayPal 문서 보증 부재
- 이 실험의 범위: "ATLAS 저장 capture/refund ID == PayPal 거래 기록 ID"까지

## 결정 규칙(실행 전 확정)

1. H1 참 + H3/H4 참: Q-006 `✓ V1` 전환, ID 대조 규칙 근거를 실제 Sandbox 거래 레코드로 기록
2. H2 참: CSV 형식은 문서/샘플 근거 유지, Live gate 신설. 기준은 첫 실제 merchant 보고서 dry-run 매처 투입, 전 행 `MATCHED` 또는 이유 설명
3. H6/H7 반증: 코드 수정, 변이 검증에서 테스트 실패 요구
4. H1 반증: 필요 외부 입력(권한) 기록, V1은 2의 상태 유지

## 환경과 방법

- 대상: `api-m.sandbox.paypal.com`과 공식 문서 호스트만
- 스크립트 가드: 다른 base URL이면 중단
- Live endpoint: 미호출
- 자격 증명: git 제외 `.env로컬 산출물`에서 프로세스 내부만 읽기, 출력/문서 이전 금지
- 새 Sandbox 결제: `intent=AUTHORIZE` 주문 생성, ATLAS 본문과 같은 `payment_source.paypal.experience_context`
- 승인: Sandbox 구매자 계정 headless Chromium 승인 화면 클릭, `load-tests/paypal-real-fault/real-flow.mjs` 화면 순서
- 결제 흐름 1: authorize
- 결제 흐름 2: capture(`final_capture=true`, `Prefer: return=representation`)
- 결제 흐름 3: refund
- 규모: 결제 7건(금액 7.01~7.67 USD), 환불 8건(전액 4, 부분 4: 1.00 두 건, 0.50과 0.75)
- 응답: 전 호출 2xx(201)
- 스크립트 보관: 1회용으로 미업로드. `real-flow.mjs`는 ATLAS 앱 경유 하네스, 이 실험은 앱 없이 직접 호출
- 거래 기록 조회: `GET /v1/reporting/transactions?fields=all&page_size=100`, 자격 증명 범위 `uri.paypal.com/services/reporting/search/read` 포함
- 응답 필드: `transaction_info.transaction_id`/`transaction_event_code`/`paypal_reference_id`/`paypal_reference_id_type`/`transaction_amount`
- 기존 기록: 같은 Sandbox 앱의 이전 실험(EXP-086, EXP-094 등) 거래 133건, 30일 window 색인
- 기존 대조: `T0006`(결제 수취) 109건과 `T1107`(환불) 5건, 읽기 전용 Payments v2(`GET /v2/payments/captures/{id}`, `GET /v2/payments/refunds/{id}`) 대조
- 보강 성격: 색인 지연 회피 목적의 **사전 등록 뒤 추가** 보강(교란 요인 절)
- 공식 샘플: REF-124 CSV 바이트 수준 확인(UTF-8, BOM 없음, CRLF 43개 = 44행, 행마다 73열)
- 파서 투입: 샘플 그대로, 서비스에는 적대적 후보(모든 ID에 확정 CAPTURE 후보) 제공
- 목적: `MATCHED` 확산 범위 확인
- 새 도구: 미설치
- 사용 도구: node v26.13.1, Playwright 1.64.0(저장소 하네스 의존성), curl 8.7.1, Python 3.15.2 `csv`(읽기 전용)
- 컨테이너: 미생성(PostgreSQL 통합 테스트는 Gradle Testcontainers, 종료 뒤 자동 제거)
- 시간: `설계상 제외`(공유 머신, 판정은 건수/불변식만)

## 결과

### H1, H2: 접근 가능성

| 시도 | 결과 |
| --- | --- |
| 토큰 발급 | 200, 키 `access_token, app_id, expires_in, nonce, scope, token_type`, 범위에 `reporting/search/read` 포함 |
| `GET /v1/reporting/transactions` | 200, 키 `account_number, end_date, last_refreshed_datetime, links, page, start_date, total_items, total_pages, transaction_details`, 항목 키 `auction_info, cart_info, incentive_info, payer_info, shipping_info, store_info, transaction_info` |
| `GET /v1/reporting/balances` | 200, 키 `account_id, as_of_time, balances, last_refresh_time` |
| 후보 경로 4개 | `GET /v1/reporting/reports`, `/v1/reporting/balance-reconciliation`, `/v2/reporting/reports`, `/v1/reports` 모두 **404**, 본문 키 부재(빈 객체) |
| 공식 문서 [balance](https://developer.paypal.com/reports/balance) | 제공 경로는 "PayPal website and the SFTP server", REST 경로 설명 부재 |
| 공식 문서 [access](https://developer.paypal.com/reports/access) | live/sandbox SFTP 수신. 전제는 PayPal 지원 활성화, Secure FTP 사용자 생성 |
| `reports.sandbox.paypal.com:22` | TCP 연결 성공, ssh-rsa 호스트 키 응답. 로그인 시도 미실시(SFTP 사용자 부재) |
| Sandbox 구매자 계정 경로 4개 | 설정 두 경로는 `/myaccount/profile/`로 리다이렉트, `/reports/` 계열은 열림 |

- 로그인 경로 1: `/myaccount/settings/`, `/businessmanage/account/accountAccess`
- 로그인 경로 2: `/reports/`, `/reports/dlog`
- 리다이렉트: 설정 두 경로의 `/myaccount/profile/` 이동
- 본문 길이: 697자와 769자, "reports"/"Secure FTP" 문자열 부재(n=4 경로)
- SFTP 호스트: `reports.sandbox.paypal.com`
- SFTP 사용자 생성 소요: 최대 48시간
- H1 판정: **참**(Transaction Search 200)
- H2 판정: **참**(Balance CSV REST 경로는 문서 부재, 후보 5개 404)
- Balance CSV 수신 전제: merchant 계정 로그인, report access/SFTP 사용자 생성
- 저장소 자격 증명 범위: REST 앱 키와 구매자 계정뿐 → **외부 차단(유형 3)**
- 필요 외부 입력: ADR-0095 LG-1 기록

### H3, H4, H5: 거래 기록 ID와 Payments v2 ID

기존 Sandbox 기록(이 앱이 만든 30일 window, 읽기 전용):

| 측정 | 값 |
| --- | --- |
| 기록 수 | 133건(`T0006` 109, `T1107` 5, 그 외 19: `T0001`, `T1105`, `T1503`, `T1900`) |
| `T0006` 109건: `GET /v2/payments/captures/{transaction_id}` 200 / `id == transaction_id` / 금액, 통화 일치 / 금액 양수 | 109 / 109 / 109 / 109 |
| `T0006`의 `transaction_id`가 서로 다른 값 | 109 / 109 |
| `T1107` 5건: `GET /v2/payments/refunds/{transaction_id}` 200 / `id == transaction_id` | 5 / 5 |
| `T1107`: 절댓값 금액 일치 / 부호 음수 | 5 / 5, 5 / 5 |
| `T1107`: `paypal_reference_id`가 refund의 `up` 링크 capture ID와 같음 / 그 ID가 같은 window의 `T0006` 기록 | 5 / 5, 5 / 5 |
| `paypal_reference_id_type` | 환불 5건과 수취 `T0006` 모두 `TXN` |
| ID 모양 | `[0-9A-Z]{17}` 109 / 109 (`T0006`), 5 / 5 (`T1107`) |
| 음성 통제(마지막 글자를 바꾼 가짜 ID) | 기록 ID 집합과 일치 0 / 114 |

실행 뒤에 새로 만든 Sandbox 결제(7건, 환불 8건):

| 측정 | 값 |
| --- | --- |
| 결제 흐름(생성 200, 승인, authorize 201, capture 201, refund 201) | 7 / 7 |
| 거래 기록이 색인된 뒤 `transaction_id == capture id` (H3) | 7 / 7(`T0006`, 금액, 통화 일치 7 / 7) |
| 환불 기록 `transaction_id == refund id` / `paypal_reference_id == capture id` / 절댓값 금액 일치 (H4) | 8 / 8, 8 / 8, 8 / 8(부호 음수 8 / 8) |
| 음성 통제: 가짜 capture ID 7 + Order ID 7과 일치 (H5) | 0 / 14 |
| authorization ID가 `transaction_id`로 나타남 | 0 / 7(대신 `T0006` 기록의 `paypal_reference_id`가 authorization ID와 7 / 7 같다, 유형 `TXN`) |

- 적대적 후보: 모든 ID에 확정 `CAPTURE` 후보 제공
- 가짜 ID 생성: 무작위 17자리 `[0-9A-Z]` ID 114개, 같은 시드 2회
- H3 판정: **참**(기존 109 / 109 + 새 7 / 7)
- H4 판정: **참**(기존 5 / 5 + 새 8 / 8)
- H5 판정: **참**(0 일치)
- 규칙 3 적용: 0 반증 건수로 109건 전부 일치, 이 Sandbox 앱 1개에서의 관측
- 증명 범위: 모든 merchant 설정의 증명 아님

### H6, H7: 공식 샘플 CSV와 파서

| 측정 | 수정 전 파서 | 수정 후 파서 |
| --- | --- | --- |
| 공식 샘플(39행) 파싱 | **거절**(`INVALID_REQUEST`). 원인은 `Fees/Scheme Fees` 4행의 Record ID와 총액 빈 값 | 39행 전부 파싱 |
| 수수료 non-null 행 / 순액 non-null 행(39행 중) | 미적용(거절). 수정 전 열 이름 2개가 공식 열과 달라 항상 null. 합성 테스트가 은폐 | 35 / 35 |
| Related Record ID 행 / Original Record ID 행 | 미적용 | 3 / 0 (공식 판에 `Original Record ID` 열 부재) |
| 서비스 결과(모든 ID에 확정 CAPTURE 후보를 준 적대적 입력) | 미적용 | `Sale` 18 → `MATCHED` 18. `Refund/Referenced` 3, `Refund/Non-Referenced` 14 → `MISMATCH`(`PROVIDER_ID_TYPE_CONFLICT`). `Fees` 4 → `UNMATCHED`(`UNSUPPORTED_PROVIDER_RECORD_TYPE`). `DUPLICATE` 0 |
| 공식 샘플의 Referenced Refund 3건 | 미적용 | 부모(Related Record ID)가 같은 파일의 `Sale` 3 / 3, 총액 음수 3 / 3 |

- H6 판정: **반증**. 수정 전 샘플 전체 거절, 수수료/순액 열 이름이 공식과 불일치
- H6 기대: 읽기 성공, non-null > 0. 수정 완료
- H7 판정: **참**. 적대적 후보에서도 `Sale`이 아닌 행의 `MATCHED` 미성립(0 / 21)
- `Sale` 18건의 `MATCHED`: 후보 금액을 행 값으로 만든 구성상의 결과

### 수정과 검증

- 코드 1: `CsvPayPalBalanceReportParser`(공식 열 이름 허용, `Sale`/`Refund` 아닌 행의 빈 Record ID와 총액 허용)
- 코드 2: `PayPalBalanceReportReconciliationService`(빈 Record ID의 `DUPLICATE` 묶음 제외, null 총액 비교)
- 코드 3: `PayPalBalanceReportRow`(빈 Record ID 허용, `record_id`는 DB에서 `NOT NULL`이고 빈 문자열 수신)
- 새 테스트 2건. 서비스 단위 테스트는 공식 열 이름과 Sale/Referenced/Non-Referenced/Fees 두 건
- 새 테스트 2건. PostgreSQL 통합 테스트는 빈 Record ID와 총액 행 저장/재업로드 복원
- 수정 전 실패 확인: `PayPalBalanceReportReconciliationServiceTest` 13개 중 새 테스트 1개 실패(수수료 단정, 열 이름 불일치)
- 실패 픽스처: 작성 당시 fixture, Record ID 있는 Fees 행
- 최종 테스트 전체의 수정 전 소스 실행 결과: 아래 "수정 전 소스에 최종 테스트" 항목
- 변이 검증 1: 변이 적용과 대상 테스트 실패 확인
- 변이 검증 2: rollback과 `cmp` 동일 확인, 6회
- 변이 표 마지막 행: 두 변이의 동작 동일로 한 행에 합침

| 변이 | 실패한 테스트 |
| --- | --- |
| 순액 열 별칭 `net transaction amount` 제거 | 서비스 단위 1 |
| 수수료 열 별칭 `total net fees` 제거 | 서비스 단위 1 |
| 빈 Record ID를 `DUPLICATE` 묶음에 포함(`isBlank` 조건을 `true`로) | 서비스 단위 1, 통합 1 |
| `PayPalBalanceReportRow`가 빈 Record ID를 다시 거절 | 통합 1 |
| `Sale`, `Refund` 아닌 행도 ID, 총액 필수(예전 규칙; 두 변이, 2회) | 둘 다 서비스 단위 1, 통합 1 |

- 테스트 구성: 서비스 단위 13, 통합 5, 보안 1, 스키마 2
- 수정 후 `PayPalBalanceReport*` 테스트 실패 0, skipped 0

## 결정 대안 비교

| 대안 | 판단 |
| --- | --- |
| 미조치(미결 표기 유지) | 기각. 확인 항목과 gate 분리 대상 혼재 |
| Transaction Search 교차 검증 + 파서 수정 + Live gate(채택) | ID 규칙 근거를 실제 기록으로 닫고, 확인 전 항목은 `운영 게이트`로 분리 |
| merchant 계정을 만들어 SFTP 보고서 확보 | 이 저장소로 불가(report access 활성화는 PayPal 지원 요청, 계정 로그인 필요) |
| 대사 원천을 Transaction Search로 교체 | 범위 밖. D-085 선택을 뒤집는 새 ADR 필요, 색인 지연이 약 1.7~2.2시간 |

## 사전 부검과 되돌리기 훈련

- 부검 기록: [ADR-0095](../02-decisions/adr/ADR-0095-balance-report-id-crosswalk-evidence-and-live-gate.md)
- 핵심: 실제 ID 불일치 시 결과는 거짓 `MATCHED`가 아닌 `UNMATCHED`
- 되돌리기 훈련(실제 수행): 코드 커밋 임시 브랜치 `git revert` 뒤 `PayPalBalanceReport*` 실행
- 결과 1: 되돌린 테스트 19개 통과
- 결과 2: 공식 샘플 탐침 재실패(거절)
- 복원: 브랜치 삭제, 원래 브랜치 복귀, 변경 유지 확인

## 교란 요인

| 요인 | 영향과 처리 |
| --- | --- |
| Transaction Search 색인 지연 | 처리: 지연을 불일치로 해석하지 않음, 기존 기록(109건) 보강, 15/15 재확인 |
| Sandbox 계정 1개, 앱 1개 | 결과는 이 Sandbox merchant 설정의 관측 |
| 모든 거래가 USD, 카드가 아닌 PayPal 지갑 결제 | Balance report의 카드, 다통화, fee 행은 이 실험 범위 밖 |
| 공식 샘플은 PayPal이 만든 합성 파일 | 열 구성 근거. ID 대조 근거 아님 |
| HTTP 수준 캡처(mitmproxy 등) | 미사용. 필요 정보(상태, 키 집합, 필드 값)는 응답 본문에서 직접 획득, TLS 복호화의 추가 정보 부재 |

- 지연 실측: `last_refreshed_datetime` 102~132분 지연(관측 30여 회, 30분 단위 갱신)
- 새 결제 노출: 00:19~00:20 UTC 결제, 02:17 UTC 최초 조회(갱신 시각 00:29:59Z)
- 지연 구간 조회: 404(`Data for the given start date is not available`) 또는 0건
- 사전 등록 범위: "수 시간 지연 가능"만 등록, 기존 기록 보강은 실행 중 추가

## 주장과 증거 (주장 표)

| 주장 | 증거 | 확신도 |
| --- | --- | --- |
| Sandbox 거래 기록 `transaction_id` == Payments v2 capture ID | 기존 109 / 109 + 새 7 / 7, 가짜 ID 0 / 114 일치 | confirmed |
| 환불 기록 `transaction_id` == refund ID, `paypal_reference_id` == 원 capture ID | 기존 5 / 5 + 새 8 / 8 | confirmed |
| 위 두 줄의 Balance report `Record ID`/`Related Record ID` 적용 | 공식 문서 정의와 ID 모양 일치(35건/3건), PayPal 보증 부재 | decided(LG-1) |
| 파서의 공식 샘플 39행 전체 읽기, `Sale` 외 행 `MATCHED` 미성립 | 파서 수정 후 탐침 39행, 단위 테스트, 변이 6건 | confirmed(로컬, 샘플 1개) |
| Balance Reconciliation CSV의 저장소 자격 증명 수신 불가 | REST 후보 5개 404, 전달 경로 웹/SFTP, Secure FTP 메뉴 부재 | external-blocked(위 표) |
| 실제 merchant 보고서 열 구성의 공식 샘플 동일성 | 공식 문서의 "계정 설정에 따라 다를 수 있다" 명시 | decided(LG-1 기준 1) |
| Transaction Search의 비실시간성 | 지연 102~132분, 관측 30여 회. 재측정 111~121분(10분 해상도) | local-only(원 관측), 재측정 재현 |

## 하지 않은 것

- 실제 merchant Balance report 수신과 매처 dry-run: LG-1(외부 입력 필요)
- Sandbox SFTP 로그인: 사용자 부재, 호스트 키 응답만 확인
- 카드, 다통화, 수수료, 정산 행의 실제 값 확인
- Payments API 호출 중 앱(`PayPalRestClient`) 경유 경로: 이 실험은 직접 호출

## 삭제한 파일의 내용

- 미업로드 스크립트: 1회용 `flow.mjs`, `search.mjs`, `existing.mjs` 등
- 미업로드 원자료: `raw_flow.json`, `raw_search.json`, `raw_existing30.json`
- 위치: `$TMPDIR` 아래 로컬
- 미업로드 사유: 원자료의 거래 ID/구매자 정보 포함
- 집계본: 위 표
- 주문 본문: `{intent: AUTHORIZE, purchase_units: [{reference_id, amount: {currency_code: USD, value}}], payment_source: {paypal: {experience_context: {return_url, cancel_url, user_action: PAY_NOW}}}}`
- authorize 본문: `{}`
- capture 본문: `{amount, final_capture: true}`, 헤더 `Prefer: return=representation`
- refund 본문: `{}`(전액) 또는 `{amount}`(부분)
- 요청 헤더: 호출마다 새 `PayPal-Request-Id`
- 거래 기록 조회: `GET /v1/reporting/transactions?start_date=<ISO>&end_date=<ISO>&fields=all&page_size=100&page=<n>`
- 날짜 형식: `YYYY-MM-DDTHH:MM:SS-0000`
- 샘플 열 분석: `csv.reader`의 `RD` 헤더 `Record Type`/`Record Subtype`별 건수와 Record ID 모양(`[0-9A-Z]{17}`) 카운트
- 출력 1: Sale 18, Refund/Referenced 3, Refund/Non-Referenced 14
- 출력 2: Fees/Scheme Fees 4(Record ID 빈 값)

## 재실행 결과 (2026-11-26)

- 이슈: [Issue #707](https://github.com/Neo1228/ATLAS/issues/707)
- 재실행 대상: 근거가 "에이전트 보고" 또는 로컬 전용이던 주장
- 호출 범위: 같은 Sandbox 앱 1개, 같은 자격 증명(값 미기재), `api-m.sandbox.paypal.com`만
- 재실행 쿼리: 29일 window, `fields=all`, `page_size=100`, 페이지 끝까지 추적
- scope 값: `https://uri.paypal.com/services/reporting/search/read` 포함
- 시험 기준: `origin/main` 커밋 시험, 변이는 1회 1개, 대상 클래스 실행 뒤 rollback
- 동일 확인: `git show origin/main:<경로> | cmp`

| 주장 | 관측(n) | 판정 |
| --- | --- | --- |
| `GET /v1/reporting/transactions` 200, 토큰 scope에 `reporting/search/read` | 3쪽 200(100+100+25=225건), scope 30개 포함 | 재현 ✓ |
| `transaction_id` == capture ID(기존 109/109 + 새 7/7) | 목록 `T0006` 139건 중 무작위 30건, 30/30 200과 `id` 일치 | 재현 ✓(표본 30, 전수 아님) |
| 환불 `transaction_id` == refund ID, `paypal_reference_id` == 원 capture ID | `T1107` 16건 전부 200, `id` 16/16, 참조 16/16, `TXN` 16/16 | 재현 ✓(n=16) |
| 가짜 ID 0/114 | captures 114개: 첫 404 114, 둘째 113 404 + 1 503, 목록 충돌 0/114 | 재현 ✓ |
| Balance Reconciliation CSV의 REST 수신 불가 | 후보 4개 각 2회, 8번 모두 404 | 재현 ✓(경로 4개, 각 n=2) |
| Transaction Search의 비실시간성(지연 102~132분) | 13회 조회, 첫 노출 110.9분 초과 121.1분 이하, `last_refreshed` 30분 단계 3회 | 재현 ✓(5건, 1계정) |
| 거래 수 133건(T0006 109, T1107 5, 그 밖 19) | 현재 225건: `T0006` 139, `T1107` 16, `T0001` 23, `T1105` 23, `T1503` 23, `T1900` 1 | 개수 변동(구조 동일) |
| 샘플 CSV: UTF-8, BOM 없음, CRLF 43, 44행, 73열 | 재확인 동일, SHA-256 앞 16자 `db06835b7aedde87` | 재현 ✓ |
| 파서의 39행 읽기, `Sale` 외 행 `MATCHED` 미성립(수정 전 파서 거절) | 39행, 수수료/순액 non-null 35, Related 3, Original 0 | 재현 ✓ |
| 변이 6건의 대상 시험 실패(서비스 단위 1, 통합 1) | 기준선 22/22 통과, 변이별 실패 1~2건, 복원 `cmp` 일치 | 재현 ✓(8회) |

- Transaction Search 응답 상세: `?transaction_id=<id>`의 가짜 ID는 404가 아니라 200과 빈 목록(114/114), 실제 ID 5개는 항목 1개씩(5/5)
- 가짜 ID 응답 모양: 경로마다 차이
- 재실행 새 데이터: capture 3건(11:46:39~42Z)과 환불 2건(약 11:46:47Z), 10분 간격 13회 조회
- 노출 시각: 13:37:43Z 5건 미노출(`last_refreshed` 11:29:59Z), 13:47:44Z 5/5 노출(`last_refreshed` 11:59:59Z)
- 지연 해상도: 조회 간격 10분. `last_refreshed`는 30분 단계, 각 단계는 그 시각 뒤 약 97~107분 지나 노출(3단계)
- 기존 범위 정합: 지연 범위 안(1회 측정, 5건, 1계정, 하루)
- 근거 등급 변경: "로컬 전용" → "재측정 (111, 121]분, n=5, 해상도 10분"
- 거래 수 해석: 133/109/5는 "그 시점의 값", 구조(T0006, T1107, 그 밖)는 동일
- 파서 상세 1: 현재 파서 39행 읽음, 수수료/순액 non-null 35, 빈 Record ID 4
- 파서 상세 2: `Related Record ID` 3, `Original Record ID` 0, `Record ID` 빈 행 4(`Fees/Scheme Fees`)
- 파서 상세 3: 서비스에서 `Sale` 18 → `MATCHED`
- 파서 상세 4: `Refund/Referenced` 3과 `Refund/Non-Referenced` 14의 `MISMATCH`(`PROVIDER_ID_TYPE_CONFLICT`)
- 파서 상세 5: `Fees/Scheme Fees` 4의 `UNMATCHED`(`UNSUPPORTED_PROVIDER_RECORD_TYPE`)
- 파서 상세 3: `Sale` 아닌 행의 `MATCHED` 0/21
- 되돌린 파서: 샘플 전체를 `SettlementException`("PayPal Balance report is invalid or unsupported")으로 거절, 복원 뒤 `cmp` 일치
- 샘플 파일 자체: `Record ID` 35건과 `Related Record ID` 3건 모두 `[0-9A-Z]{17}`, `Referenced` 환불 3건의 부모가 같은 파일의 `Sale`(3/3), 총액 음수 3/3
- 변이 상세 1: 파서 hunk rollback 2건 실패(`readsOfficialColumnNamesAndLeavesNonReferencedRefundAndFeeRowsUnmatched`, `persistsFeeRowsWithoutRecordIdOrGrossAndRestoresThemOnReplay`)
- 변이 상세 2: 행 hunk(빈 `recordId` 재거절) 1건(통합), 서비스의 빈 ID `DUPLICATE` 묶음 2건
- 변이 상세 3: 순액 열 별칭 제거 1건, 수수료 열 별칭 제거 1건(서비스 단위)
- 변이 상세 4: `reconcilable` 항상 참 2건, 예전 규칙 조건식 2건, #675 운영 코드 hunk 전체 rollback 2건
- 변이 정합: 모든 변이에서 `cmp` 일치
- 개수 차이: 문서의 "19개"는 당시 개수, #695 이후 같은 클래스 묶음은 22개

호출 횟수(Sandbox REST, 이 문서 몫):

- 토큰 요청: 33(모두 200)
- `GET /v1/reporting/transactions`: 139(첫 폴링 1건은 빈 window으로 404 `start_date`, 나머지 200)
- `GET /v2/payments/captures/{id}`: 실제 60, 가짜 228
- `GET /v2/payments/refunds/{id}`: 32
- 경로 탐색: 8
- `POST /v2/checkout/orders`: 6(3개는 미승인·미사용)
- 주문 capture: 3(201)
- 환불: 2(201)
- EXP-102 포함 전체: 526
- 구매자 승인: REST 아닌 헤드리스 브라우저 세션 3번
- 생성 Sandbox 데이터: capture 3건, 환불 2건(각 USD 0.50), 미사용 주문 3건

- 문장 수정: 미실시. 위 표의 모든 판정이 기존 문장과 모순 0
- 개수 해석: 133건 등은 "그 시점의 값"
- 재현 실패: 0건
- 미재실행 1: 처음 109건 전수 조회(이번에는 139건 중 30건 표본)
- 미재실행 2: 지연 분포(이번 1회, 5건)
