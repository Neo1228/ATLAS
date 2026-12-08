# EXP-073: PayPal Sandbox Payouts 응답 모양 비교

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 질문
  - 지급 클라이언트와 워커([ADR-0052](../02-decisions/adr/ADR-0052-settlement-fee-reserve-payout.md), [ADR-0057](../02-decisions/adr/ADR-0057-financial-operation-outbox-and-payout-reconciliation.md))의 PayPal Payouts 응답 모양·동작 가정과 실제 Sandbox의 일치 여부
  - 응답 유실 뒤 같은 `sender_batch_id` 재시도 시 provider 동작
- 상태: 탐색 실험
  - **애플리케이션을 거치지 않은 PayPal Sandbox API 직접 호출**
  - 결과 범위는 provider 응답 모양·동작이며 앱 전체 흐름(정산 원장, 운영자 승인, 워커, webhook)의 end-to-end 확인 아님
- 날짜: 2026-11-24
- 관련: Issue #486, [EXP-050](EXP-050-toxiproxy-postgres-fault-probe.md)(같은 Sandbox 결제 쪽 실험)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 6 Sandbox payouts |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Provider probe; no load or timing |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 배경

- 지급 흐름 병합 완료, Sandbox 실서버 확인 미실시(Issue #486)
- 테스트 응답은 `MockWebServer` 생성물, 실제 응답 모양과의 비교 이력 부재

## 환경과 방법

- 대상: `api-m.sandbox.paypal.com`만 허용
  - 다른 호스트에서 스크립트 중단, Live endpoint 호출 0회
- 자격 증명: git 제외 `.env로컬 산출물`에서 프로세스 내부만 읽기, 출력 0건
  - 출력에는 상태 코드와 비밀 아닌 필드만, 문서 응답 예시는 식별자 치환
- 호출 1: 앱 `PayPalPayoutsRestClient`와 같은 요청 모양(`recipient_type=EMAIL`, USD, `PayPal-Request-Id` 헤더)의 Python 직접 호출
  - 지급 1.00 USD 4건 생성, 중복 `sender_batch_id` 재전송 5회 거부
- 호출 2: 실제 Java 클라이언트(`PayPalPayoutsRestClient`)의 Sandbox 직접 연결, 수정 전후 비교
  - 저장소 미반영 임시 테스트로 생성, 같은 요청 재전송, 조회 실행
  - 이 호출로 1.00 USD 지급 2건 추가(수정 후 1건, 수정 전 1건)
- 수취인: Sandbox 개인 계정 1개, PayPal 계정 없는 임의 이메일 1개
- 하네스: 저장소 미반영(Sandbox 자격 증명과 로컬 `.env로컬 산출물` 의존)

## 결과

| 확인 항목 | 결과 |
| --- | --- |
| 지급 권한 | OAuth 토큰 200, Payouts 범위 포함, 생성 `201` |
| 생성 응답 | `201`, `batch_header`에 `payout_batch_id`, `batch_status=PENDING`, `sender_batch_header`, `items` 부재 |
| 항목 전이(Sandbox 계정 수취) | 배치 `PENDING` → `PROCESSING`, 항목은 `PENDING` → `SUCCESS` |
| 항목 상태(PayPal 계정 없는 이메일) | 항목 `UNCLAIMED`(`errors.name=RECEIVER_UNREGISTERED`), 배치 `SUCCESS`에도 항목 `UNCLAIMED` 잔존 |
| 성공 항목 필드 | `payout_item_id`, `payout_item.amount`(USD 1.00), `payout_item.sender_item_id`, `payout_item_fee`(USD 0.02), 배치 `fees` USD 0.02, `currency_conversion` 부재 |
| 같은 `sender_batch_id` 재전송 | 새 `PayPal-Request-Id`와 같은 ID·같은 본문 모두 거부, 멱등 재생 부재 |
| 중복 거부 본문 | HTTP `400`, `name=USER_BUSINESS_ERROR`, 식별 정보는 `details[0]`의 `field=SENDER_BATCH_ID`와 issue, `link`는 원 배치 GET 1개, 최상위 `links` 빈 배열 |
| 조회 `sender_batch_id` 위치 | `batch_header.sender_batch_header.sender_batch_id`, `batch_header` 직하 부재 |

세부 관측:

- 항목 `SUCCESS` 시점에도 배치는 `PROCESSING` 유지
- 거부 `message` 값은 `User business error.`
- 거부 `issue` 값은 `Batch with given sender_batch_id already exists`

## 코드와 어긋난 곳 두 가지

1. **중복 거부 오인**
   - `isDuplicateBatch`는 `text(root, "details", "0", "issue")`로 `details[0].issue`를 읽었고, `JsonNode.path("0")`은 배열 인덱스로 동작하지 않아 항상 빈 값
   - 기존 테스트는 `message`에 "Duplicate sender_batch_id"를 넣어 결함 은폐
   - 실제 응답의 `message`는 `User business error.`, 식별 문구는 `details[0].issue`에만 위치
   - 실제 중복 거부는 `DUPLICATE_BATCH` 대신 `DEFINITIVE_NO_SEND`로 분류(수정 전 테스트에서 `expected: DUPLICATE_BATCH but was: DEFINITIVE_NO_SEND`로 재현)
   - 워커는 `DEFINITIVE_NO_SEND`를 "보내지 않음이 확정"으로 읽어 지급을 `FAILED`(`PROVIDER_REJECTED`)로 처리(코드 읽기, end-to-end 실행 아님)
   - 응답 유실 지급의 재시도 경우에 PayPal 지급 잔존, 장부는 실패 기록이라는 방향
2. **원래 배치 ID 추출 실패**
   - `extractOriginalBatchId`는 최상위 `links`만 읽고, 실제 응답은 이를 비워 두고 `details[].link`에 원래 배치 포함
   - 1번 수정 뒤에도 원래 배치 ID 부재로 워커는 `DUPLICATE_WITHOUT_BATCH_ID` 사람 검토 행

추가 결함:

- `parse`가 `sender_batch_id`를 잘못된 위치에서 읽어 조회 응답의 `senderBatchId`가 항상 `null`
- 워커의 `senderMismatch` 검사는 실제 응답에서 동작 0회

## 실제 Java 클라이언트 수정 전후 비교

- 같은 임시 테스트를 수정 전 소스(main)와 수정 후 소스에서 실제 Sandbox 상대로 각 n=1 실행

| 관찰 | 수정 전 | 수정 후 |
| --- | --- | --- |
| 생성 응답의 `senderBatchId` | 일치(생성 요청 값으로 대체) | 일치 |
| 같은 요청 재전송 | `DEFINITIVE_NO_SEND`, 원래 배치 ID 부재 | `DUPLICATE_BATCH`, 원래 배치 ID는 방금 만든 배치와 동일 |
| 조회 응답의 `senderBatchId`(4회 폴링) | 4회 모두 불일치(`null`) | 4회 모두 일치 |
| 항목 | `SUCCESS`, 수수료 0.02 USD, 금액 1.00 USD, 항목 ID 확인 | 동일 |

- 수정 전 소스에서 실제 Sandbox가 앞서 서술한 오분류를 그대로 재현
- 이 비교는 클라이언트 수준, 워커 이후 상태 전이는 코드 읽기 결과

## 고친 것

- `isDuplicateBatch`: `details` 배열 순회로 `field`와 `issue` 동시 확인
- `extractOriginalBatchId`: 최상위 `links`와 `details[].link`(배열 또는 단일 객체)에서 탐색
  - 제공 URL 추적 없이 경로에서 ID만 추출하는 기존 방침 유지
- `parse`: `batch_header.sender_batch_header.sender_batch_id` 우선, 부재 시 기존 위치 확인
- 테스트: 실제 응답 모양(식별자만 치환)의 클라이언트 테스트 2건 추가
  - 수정 전 소스에서 2건 모두 실패(1번 분류 오류, 2번 `null`), 수정 후 9건 모두 통과
  - 워커 중복 분기 고정 테스트 2건 추가(원 배치 ID 존재 시 `UNKNOWN` 재조회, 부재 시 `FAILED` 대신 검토)
  - 워커 코드 무변경, 이 2건은 기존 동작 고정 특성 테스트

## 성공 기준별 확인 정도

| Issue #486 기준 | 확인 정도 |
| --- | --- |
| 1. 응답 유실 뒤 같은 `sender_batch_id` 재시도, provider 항목 1회 생성 | provider 쪽만 확인, 상세 아래 |
| 2. 배치 `SUCCESS`만으로 journal 확정 없이 항목 상태 구분 | 실제 Sandbox 관측, 상세 아래 |
| 3. 플래그 꺼짐 시 provider 호출 0건, 자격 증명 로그 잔존 0건 | 빈 미등록 확인, 상세 아래 |
| 4. 실행 환경과 결과의 문서 기록 | 이 문서 |

- 기준 1: 같은 `sender_batch_id` 거부와 배치 미생성 확인
  - 앱 응답 유실·재시도 시나리오와 30일 보호 기간 이후 `NEEDS_REVIEW` 격상은 추가 검증(Issue #486)
- 기준 2: `배치 SUCCESS / 항목 UNCLAIMED`와 `항목 SUCCESS / 배치 PROCESSING` 모두 관측
  - 항목 상태 단독 판단은 단위 테스트(`batchSuccessDoesNotOverrideUnclaimedItemStatus`)와 코드로 확인
  - `BLOCKED`와 `RETURNED`와 `FAILED`, 항목 webhook과 poll 재전달은 미생성
- 기준 3: `PayoutsDisabledByDefaultTest`의 기본 상태 지급 빈 미등록을 컨텍스트 러너로 확인
  - 지급 빈 7개: REST client와 worker, 승인 서비스 2개
  - 나머지 빈: 수취인 암호화, 프로필, 운영자 컨트롤러
  - `@ConditionalOnProperty` 제거 변이에서 2건 중 1건 실패
  - 빈 부재로 provider 호출 경로 자체 부재 확인, 앱 전체 기동과 네트워크 호출 계수는 아님
  - 하네스의 자격 증명 출력 0건

## 한계

- 앱 전체 미경유
  - 정산 원장 지급 생성, 운영자 승인, 워커 전송의 전체 경로는 추가 검증(Issue #486)
  - 실제 Java 클라이언트 직접 연결, Spring 앱과 워커와 DB 미경유
- 지급 4건, 수취인 2종, 통화 USD 1개
  - 다른 통화와 수취 국가(대한민국은 통화 변환 제외 대상)의 일반성은 설계상 제외(USD 1개 통화, 수취인 2종만 측정)
  - 수수료 0.02는 1.00 기준 1회 값
- 같은 `sender_batch_id` 거부 기간(30일 보호 기간)은 추가 검증(Issue #486)
- Sandbox와 운영 PayPal 응답 동일성 보장 부재
- `DEFINITIVE_NO_SEND`의 지급 `FAILED` 연결 서술은 워커 코드 읽기 결과

## 후속 제안(미적용)

- 정산 원장부터 워커까지 앱 기동, Sandbox 전송의 end-to-end 실행
  - 응답 유실 조건은 Toxiproxy(EXP-050과 같은 방식)로 주입
- 수취인 `BLOCKED`나 `RETURNED` Sandbox 시나리오 탐색, 워커 분류 확인

## 검증 상태

- `측정`: PayPal Sandbox 직접 호출, 지급 1.00 USD 4건 + Java 클라이언트 2건, 수취인 2종, USD 1개 통화
- `측정`: 수정 전 `DEFINITIVE_NO_SEND` / 조회 `senderBatchId null`, 수정 후 `DUPLICATE_BATCH` / 4회 폴링 일치(각 n=1)
- `추가 검증`: 앱 end-to-end(정산 원장→운영자 승인→워커→Sandbox), 응답 유실 Toxiproxy 주입, 30일 보호 기간 — Issue #486
- `설계상 제외`: 앱 / Spring / DB 미경유 provider 응답만, 다른 통화 / 수취 국가 일반성(USD / 수취인 2종만 측정), Sandbox / 운영 PayPal 동일성
- `가정`: 수수료 0.02 USD는 1.00 기준 1회 값
