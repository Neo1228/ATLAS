# 기능 상세와 운영 가이드

[README](../README.md)에서 옮긴 내용이다. 문장은 그대로 두고 상대 링크의 기준 경로만 `docs/`에 맞췄다. README는 처음 읽는 사람이 실행하는 데 필요한 것만 남긴다.

## 기능 상세

Buyer 주문 내역: `GET /api/buyers/{buyerRef}/orders`는 인증된 Buyer의 Campaign·cart 주문 요약을 keyset cursor로 조회. 기본 limit 10, 최대 100; 상세는 `GET /api/orders/{orderId}`.
Buyer 관심 상품 목록은 `GET /api/buyers/{buyerRef}/wishlist`로 페이지 조회하고, `POST`/`DELETE /api/buyers/{buyerRef}/wishlist/products/{productId}`로 멱등 저장·삭제. 본인 계정만 접근하며 장바구니·재고 예약과 분리됩니다.
Verified buyer 상품 리뷰는 배송 완료된 본인 주문 상품만 작성할 수 있습니다: `POST /api/buyers/{buyerRef}/reviews`; 공개 평점·리뷰 페이지는 `GET /api/products/{productId}/reviews`입니다.
반품은 배송 완료 후 구매자가 요청하고 Seller가 수령·검수합니다. 구매자는 `GET /api/buyers/{buyerRef}/orders/{orderId}/returns`로 자신의 주문에 대한 반품 목록과 단계별 상태를 조회합니다(`returnId` 없이). 단건 조회는 `GET /api/buyers/{buyerRef}/orders/{orderId}/returns/{returnId}`입니다. 다른 구매자의 주문은 `NOT_FOUND`로 응답해 존재 여부를 드러내지 않습니다.
계정 session은 `GET /api/auth/sessions`로 bounded 조회하고 `DELETE /api/auth/sessions/{familyId}`로 본인 family를 종료할 수 있습니다. Logout·비밀번호 재설정 뒤 관련 access JWT는 다음 요청부터 즉시 폐기됩니다.
인증 시도는 주체(이메일)·출처(주소) 두 축으로 제한합니다. PBKDF2 검증 1회가 수십 ms의 CPU를 쓰므로, 실패 한도를 넘으면 **비밀번호 검증 전에** 거절하고 응답은 실제 인증 실패와 동일하게 유지합니다. 실패 기록은 인증 transaction과 분리해 rollback되어도 남으며, 정상 로그인은 카운터를 초기화합니다. MFA 코드 시도와 비밀번호 재설정·이메일 인증 메일 발송도 같은 한도를 공유합니다. 설정과 판단 근거는 [ADR-0048](02-decisions/adr/ADR-0048-authentication-attempt-throttling.md)입니다.
Buyer 상품 목록은 `minPriceWon`/`maxPriceWon`으로 SKU 유효 가격 범위를 필터링하며, 기간 판매가가 활성인 동안에는 effective price 기준으로 cursor 페이지 조회합니다.

## 상품 검색과 쇼핑 비서 (V14, ADR-0109)

- 검색: `GET /api/products/search?q=<1~100자>&minPriceWon=&maxPriceWon=&limit=<1~20, 기본 10>`(공개). 공개 판매 중(`ACTIVE` + `ONLINE_STORE`)인 상품을 관련도 순으로 돌려주고 `nextCursor`는 항상 null이다. LLM 설정과 무관하게 동작한다. 기존 `GET /api/products?query=`(상품명 부분 문자열, 커서 페이지)는 그대로다.
  - 규칙은 V14 함수 두 개다. `catalog_search_grams(text)`는 한글 음절 2-gram과 영숫자 3-gram을 만들고, `catalog_search_terms(text)`는 검색어에서 조사 하나와 요청 동사를 뗀다. 상품의 `search_grams`·`search_name_grams`는 생성 열이라 상품 쓰기 경로를 바꾸지 않아도 같은 규칙으로 갱신된다.
  - 데이터베이스 `LC_CTYPE`과 무관하다(`C`에서도 한국어가 검색된다). `pg_trgm`으로 바꾸면 `C` ctype에서 한글이 사라진다(EXP-120). ctype 확인: `SELECT datctype FROM pg_database WHERE datname = current_database();`(PostgreSQL 18은 `SHOW lc_ctype`이 없다).
  - V14는 `product`에 생성 열 두 개를 더하면서 테이블을 다시 쓰고 GIN 인덱스를 만든다. 그동안 `product` 쓰기와 읽기가 기다린다. 소요 시간은 EXP-120 "지연과 마이그레이션 비용"을 보고 상품 수에 비례해 잡는다.
  - 후보 탐색은 `pg_stats`의 `product.search_grams` 원소 빈도로 가장 드문 n-gram만 GIN에서 찾는다(ADR-0109, EXP-123). 결과는 통계와 무관하고 속도만 통계에 기댄다. 대량 적재 뒤 autovacuum의 ANALYZE를 기다리지 않으려면 `ANALYZE product;`를 실행한다. 통계 확인: `SELECT cardinality(most_common_elems::text::text[]) FROM pg_stats WHERE tablename = 'product' AND attname = 'search_grams';`(NULL이면 아직 ANALYZE 전이라 probe가 이름순으로 고른다).
  - 지연 기준(EXP-123, 합성 30만 개, 데이터베이스 실행 시간): p50 65 ms, p95 475 ms. 다시 잴 때는 `load-tests/catalog-search/product-search-scale.sql`을 쓴다.
- 쇼핑 비서(기본 꺼짐): `ATLAS_LLM_ENABLED=true`, `ATLAS_LLM_BASE_URL`(OpenAI 호환, 예 `https://api.openai.com/v1`), `ATLAS_LLM_MODEL`, `ATLAS_LLM_API_KEY`(필요한 공급자만)를 실행 shell에 export한다. key는 `.env.local`에만 두고 커밋·로그 금지. 켰는데 base URL이나 model이 없으면 기동이 실패한다.
  - 조정 값(기본): `atlas.llm.connect-timeout`(PT2S), `atlas.llm.read-timeout`(PT30S), `atlas.llm.max-attempts`(2, 연결 실패·429·502·503·504만 재시도), `atlas.assistant.conversation-token-budget`(30000, 대화별), `atlas.assistant.max-completion-tokens`(600), `atlas.assistant.max-rounds`(5), `atlas.assistant.max-tool-calls`(8), `atlas.assistant.history-messages`(40). 비용 상한은 토큰 상한 × 모델 단가로 환산한다(대화당 최대 = 예산 + 호출 한 번의 프롬프트).
  - 구매자 API(본인 `buyerRef`만): `PUT /api/buyers/{buyerRef}/assistant/spending-cap` `{"capWon": 1~100000000}`, `GET`·`DELETE` 같은 경로. 상한이 없으면 비서는 checkout을 시작하지 않는다.
  - 대화: `POST /api/buyers/{buyerRef}/assistant/turns` `{"conversationId": null|<uuid>, "message": "...", "confirmedTotalWon": <선택>}`. 응답의 `cart`(서버 계산 장바구니), `paymentApprovalUrl`(PayPal 승인 링크), `toolCalls`(도구별 `EXECUTED`·`REFUSED`·`FAILED`와 사유), `replyReplaced`가 정본이다. 앱은 금액을 `reply` 문장이 아니라 `cart.totalWon`으로 보여 준다.
  - 결제 시작 순서: 비서가 `preview_checkout`으로 합계를 보여 주면 앱이 그 `cart.totalWon`을 구매자에게 확인받고, 다음 차례 요청에 `confirmedTotalWon`으로 보낸다. 서버 합계와 같고 상한 이하일 때만 `start_checkout`이 checkout을 만들고 기존 `POST /api/checkouts/{id}/payment`와 같은 경로로 승인 링크를 받는다. 승인·authorize·capture는 기존 흐름 그대로다. 만든 checkout을 구매자가 승인하지 않으면 기존 checkout 만료(`atlas.checkout-window`)가 재고를 푼다.
  - 오류: `ASSISTANT_DISABLED`(503, LLM 꺼짐), `ASSISTANT_UNAVAILABLE`(503, 공급자 장애·시간 초과), `ASSISTANT_BUDGET_EXHAUSTED`(409, 새 대화 필요), `CONVERSATION_NOT_FOUND`(404, 다른 구매자의 대화도 같은 응답), `SPENDING_CAP_EXCEEDED`(409, checkout 트랜잭션이 상한 초과를 거절).
  - 도구 목록: `GET /api/assistant/tools`(인증 필요)가 MCP `tools/list` 모양으로 도구 6개와 입력 스키마를 돌려준다. MCP 실행 서버는 없다.
  - 확인 SQL: 대화별 토큰 `SELECT conversation_id, tokens_used, updated_at FROM assistant_conversation ORDER BY updated_at DESC LIMIT 20;` 대화 기록에는 구매자가 쓴 문장과 상품 정보가 남으므로 보관 기간 정책을 정하기 전에는 운영 데이터에 켜지 않는다.
- 되돌리기: `ATLAS_LLM_ENABLED=false`로 재시작한다. 검색 API는 남는다. 스키마를 지우려면 ADR-0109 "롤백"의 순서를 따른다.

## 계정 인증·복구

- `POST /api/auth/signup`은 검증 메일 전송 요청을 접수하고 `202` 반환. 이미 사용 중인 이메일에도 같은 HTTP status/body 반환; SMTP delivery timing 평준화는 미지원. 메일 token 검증 후 `POST /api/auth/verify-email`을 호출해야 login 가능.
- `POST /api/auth/email-verification/request`와 `/api/auth/password-reset/request`는 account 존재 여부와 무관하게 같은 accepted 응답 반환. Reset은 `POST /api/auth/password-reset/confirm`에서 수행하며 기존 refresh family와 미소비 MFA login challenge 전체 revoke. Login은 token/challenge 발급 전 account password hash를 row lock 안에서 재검증해 동시 reset에 따른 stale credential 사용 방지.
- Login에서 MFA 미사용 시 `tokens` 반환. MFA 사용 시 5분 유효 challenge만 반환하며, `POST /api/auth/mfa/challenge`의 TOTP 또는 단회 recovery code 확인 뒤 token 발급.
- 선택형 MFA endpoint: 인증된 account에서 `POST /api/auth/mfa/enroll`로 enrollment 시작, `/api/auth/mfa/enable`로 활성화·recovery code 10개 발급, `/api/auth/mfa/disable`로 해제.
- SMTP host·자격 증명과 발신 주소는 [.env.example](../.env.example)의 환경 변수 참조. External `ATLAS_ACCOUNT_MAIL_PUBLIC_BASE_URL`은 HTTPS 필수; HTTP는 loopback 개발 주소만 허용. MFA 설정 전 `ATLAS_ACCOUNT_MFA_ENCRYPTION_KEY`에 `openssl rand -base64 32`로 생성한 32-byte key 설정; 평문 key·메일 token은 로그나 저장소에 기록 금지.
- 사용자용 메일 화면 미구현. Client는 메일의 one-time token을 API 요청 body로 전달; token의 URL·access log 기록 금지.

### 인증 메일 전달 (SMTP timeout, 알림 outbox 기본, ADR-0102)

- SMTP 연결·읽기·쓰기 timeout은 기본 5초(`ATLAS_SMTP_CONNECT_TIMEOUT_MS`, `ATLAS_SMTP_READ_TIMEOUT_MS`, `ATLAS_SMTP_WRITE_TIMEOUT_MS`). 이전에는 설정이 없어 무한 대기였다. 0은 무한이므로 쓰지 않는다.
- 기본(`ATLAS_ACCOUNT_NOTIFICATION_OUTBOX_ENABLED=true`, 설정하지 않아도 켜짐): 요청 transaction이 `account_notification_outbox`(V9)에 (계정, 목적) 행만 기록하고, 전용 scheduler 스레드(`atlas-account-notification-`)의 worker가 1초마다 행을 하나씩 청구해 토큰을 발급하고 보낸다. 토큰·토큰 해시·수신 주소는 outbox에 없다. 같은 목적의 재요청은 대기 행 하나로 합쳐진다. 커밋 직후 종료와 SMTP 오류 30초에서 잃은 메일 0통(EXP-113 C1 0/60, C3 60/60 전달). 비용은 전달 지연(정상 p95 약 2.4초)과, SMTP가 받은 뒤 완료 기록 전에 죽으면 같은 사용자에게 가는 중복 1통이다(앞 메일의 토큰은 무효).
  - 재시도: 실패마다 `ATLAS_ACCOUNT_NOTIFICATION_INITIAL_BACKOFF`(5초)에서 두 배씩, `ATLAS_ACCOUNT_NOTIFICATION_MAX_BACKOFF`(5분)에서 멈춘다. `ATLAS_ACCOUNT_NOTIFICATION_MAX_ATTEMPTS`(10)회 실패하면 `status='FAILED'`로 남고 사용자가 다시 요청하면 대기로 돌아간다.
  - 임대: `ATLAS_ACCOUNT_NOTIFICATION_LEASE_DURATION`(2분)은 메일 한 통의 최대 전송 시간(SMTP timeout 합)보다 길어야 한다. worker가 전송 중 죽으면 임대가 끝난 뒤 다른 worker가 새 토큰으로 다시 보낸다. SMTP가 받은 뒤 완료 기록 전에 죽으면 같은 사용자에게 두 통이 가고 앞 메일의 토큰은 무효다(EXP-113 C5).
  - 지표: `atlas.account.notification.outcomes{outcome=sent|retry_scheduled|failed|skipped|stale_claim|poll_failure}`, `atlas.account.notification.delivery.delay`(요청부터 전송까지), `atlas.account.notification.pending`, `atlas.account.notification.failed`, `atlas.account.notification.oldest_pending_age`(초). `failed`가 0보다 크거나 `oldest_pending_age`가 backoff 상한(5분)을 넘으면 SMTP 장애를 의심한다.
  - FAILED 행 확인: `SELECT purpose, attempts, last_failure, requested_at FROM account_notification_outbox WHERE status = 'FAILED' ORDER BY requested_at;` 다시 보내려면 `UPDATE account_notification_outbox SET status = 'PENDING', attempts = 0, available_at = now() WHERE status = 'FAILED';`(SMTP 복구 뒤).
- 되돌리기(되돌림 스위치 `ATLAS_ACCOUNT_NOTIFICATION_OUTBOX_ENABLED=false`): 재시작하면 커밋 뒤 요청 스레드에서 DB 연결을 돌려준 다음 보내는 경로로 돌아간다(SMTP timeout 5초는 그대로). 이 경로는 실패를 WARN 한 줄(`Account email delivery failed`)로만 남기고 커밋 직후 종료·SMTP 오류에서 메일을 잃는다(EXP-113 A1b C1·C3). 남은 대기 행은 보내지 않고 남는다(다시 켜면 보낸다). 계속 끌 것이면 사용자에게 재요청을 안내하고 `DELETE FROM account_notification_outbox;`로 비운다. 테이블은 남겨 둔다. V9에는 감사 로그도 들어 있으므로 `flyway_schema_history`의 V9 행을 지우면 다음 기동에서 V9가 다시 실행돼 실패한다.
- 끄는 조건: worker가 SMTP 성공 뒤 완료 기록 전에 반복해 죽어 중복 메일이 문의로 이어지거나, 인증 메일 지연(`atlas.account.notification.delivery.delay` p95)이 사용자 흐름의 한도를 넘을 때. 끄기 전에 원인(worker 재시작 반복, SMTP 처리량)을 먼저 본다.

## Seller 계정 정지·폐쇄의 판매·환불·지급 효과 (ADR-0112)

- 정지(`POST /api/internal/accounts/{accountId}/suspension`)나 본인 폐쇄로 Seller에 연결된 계정이 `DISABLED`가 되면 바로 적용된다. 새 checkout은 `409 PRODUCT_NOT_ORDERABLE`, 정지 전에 만든 checkout의 결제 제출은 `409 CONFLICT`다(예약은 checkout 만료 sweep이 푼다). 캠페인 개설·입장도 같은 판정으로 막힌다. 해제하면 다시 팔린다.
- 결제 완료 주문 찾기: `GET /api/internal/accounts/{accountId}/sellers/{sellerId}/orders`(운영자 Basic 인증, `limit`·`cursor`). 환불: `POST .../orders/{orderId}/refund`에 `Idempotency-Key` 헤더. 남은 수량 전부를 Seller 환불과 같은 경로로 돌려주고 PayPal 환불 결과를 응답에 담는다. 같은 key 재시도는 같은 환불을 돌려준다. 계정이 활성이면 409, 출고가 시작된 주문은 409("Refunds not allowed after shipment begins")다. 출고 시작 주문은 아직 운영자 경로가 없다.
- 지급: 승인은 원래 계정 `ACTIVE`를 요구한다. 승인된 지급은 송금 worker가 PayPal을 부르기 전에 다시 확인하고, 막혀 있으면 outbox를 미룬다(보류 계약 `PayoutHoldCheck`, `last_error_code = 'SELLER_ACCOUNT_DISABLED'`, 진행 중 분쟁이면 `OPEN_DISPUTE`(ADR-0115), 지표 `payout.dispatch.outcomes{result=held}`). 보류는 송금 시도로 세지 않으며, 해제되면 다음 확인에서 운영자 조치 없이 나간다(ADR-0118, 아래 "보류된 지급"). 수동 지급 경로는 막지 않는다(운영자 판단 경로).

## Buyer checkout 보유 상한 (ADR-0113, ADR-0117)

한 Buyer가 결제하지 않은 checkout으로 재고를 오래 잡지 못하게 서버가 cart 잠금 아래에서 확인한다. 기본값은 `CartCheckoutServiceImpl` 생성자의 `@Value`에 있고 Compose는 같은 값을 환경 변수로 넘긴다.

| 키 | 기본값 | 환경 변수 | 넘으면 |
|---|---|---|---|
| `atlas.checkout-buyer-limit.open-checkouts` | `1` | `ATLAS_CHECKOUT_BUYER_LIMIT_OPEN_CHECKOUTS` | 409 `CONFLICT`(열린 checkout을 결제하거나 취소하면 다시 된다) |
| `atlas.checkout-buyer-limit.reserved-units` | `50` | `ATLAS_CHECKOUT_BUYER_LIMIT_RESERVED_UNITS` | 400 `INVALID_REQUEST`(미결 checkout 예약 수량 + 이번 cart 수량) |
| `atlas.checkout-buyer-limit.expired-hold-cooldown` | `PT30M` | `ATLAS_CHECKOUT_BUYER_LIMIT_EXPIRED_HOLD_COOLDOWN` | 409 `CONFLICT`(이 구간 안에 만료시킨 hold와 같은 SKU) |
| `atlas.checkout-buyer-limit.cancelled-hold-budget` | `PT5M` | `ATLAS_CHECKOUT_BUYER_LIMIT_CANCELLED_HOLD_BUDGET` | 409 `CONFLICT`(위 구간 안에 취소한 hold들이 같은 SKU를 잡은 시간 합이 이 값 이상, ADR-0115 3절) |
| `atlas.checkout-buyer-limit.sku-hold-budget` | `PT15M` | `ATLAS_CHECKOUT_BUYER_LIMIT_SKU_HOLD_BUDGET` | 409 `CONFLICT`(SKU 미결제 보유 예산, ADR-0117. 아래 설명) |
| `atlas.checkout-buyer-limit.sku-hold-budget-window` | `PT2H` | `ATLAS_CHECKOUT_BUYER_LIMIT_SKU_HOLD_BUDGET_WINDOW` | 예산을 세는 구간. 쿨다운 구간 이하이면 예산 검사가 꺼진다 |

- 같은 Idempotency-Key 재시도는 모든 상한보다 먼저 기존 checkout을 돌려준다.
- 쿨다운 두 계기(만료, 취소 보유 시간 합)는 같은 구간(`expired-hold-cooldown`)을 쓴다. 빠르게 취소하고 다시 사는 흐름은 합이 5분 미만이면 막히지 않는다. PayPal 화면에서 5분 넘게 머문 뒤 취소한 Buyer는 같은 SKU를 30분 동안 다시 잡지 못한다.
- SKU 미결제 보유 예산(ADR-0117): Buyer별 쿨다운은 식별자마다 따로 걸려, 계정 4개가 window(10분)씩 돌아가며 잡으면 쿨다운(30분)이 끝난 첫 계정이 다시 잡는다(EXP-127). 그래서 SKU마다 지난 2시간 동안 결제하지 않고 끝난(만료·취소) hold의 `수량 × 보유 초`를 모든 Buyer에 걸쳐 더하고, 그 합이 `재고 × 15분` 이상이면 그 2시간 안에 그 SKU의 hold를 결제하지 않고 놓은 Buyer(만료 1번, 또는 취소 보유 합 5분 이상)의 새 hold를 409로 막는다. 재고는 지금 판매 가능 수량 + checkout이 잡은 수량이다. 처음 사는 Buyer와 짧게 취소한 Buyer는 막히지 않는다. 재고가 많은 SKU는 같은 보유량이 재고 대비 작아 예산에 닿지 않는다.
- 되돌리기: 상한을 크게 올리면 코드를 되돌리지 않고 검사를 사실상 끈다. 쿨다운은 `expired-hold-cooldown=PT0S`면 만료·취소·SKU 예산 셋 다 꺼지고, 취소만 풀려면 `cancelled-hold-budget`을 크게(예: `PT24H`) 둔다. SKU 예산만 끄려면 `sku-hold-budget-window=PT0S`(쿨다운 구간 이하)로 둔다. V20 인덱스는 남아도 된다. 부하 하네스는 아래 "부하·성능 검증"의 Buyer 미결 checkout 상한 항목대로 값을 올린다(쿨다운 `PT0S`가 예산도 끈다).
- 다시 볼 신호: 409(미결 checkout)가 하루 checkout 시도의 1%를 넘거나 "이전 checkout 때문에 주문할 수 없다"는 민원, 쿨다운 409 민원(만료·취소), SKU 예산 409 민원, 400(수량 상한)이 대량 구매 Buyer에게서 나올 때. 409 수는 `http_server_requests{uri="/api/buyers/{buyerRef}/cart/checkout",status="409"}`로 본다. 응답 본문은 모든 409에 같은 `code`(`CONFLICT`)와 같은 한국어 `detail`을 주고 내부 사유 문장(`OrderException` 메시지)은 응답에도 로그에도 남기지 않는다(`GlobalExceptionHandler`). 그래서 어떤 상한에 걸렸는지는 응답으로 구분할 수 없고, 아래 질의와 Buyer의 최근 checkout 상태로 판단한다.
- 독점 의심 SKU 찾기: 아래 질의는 지난 2시간 동안 결제하지 않고 끝난 hold를 SKU별로 더해 재고 대비 몇 분어치인지 보여 준다(`unpaid_stock_minutes`가 15 이상이면 예산이 걸린 상태, `buyers`는 그 hold를 만든 Buyer 수). 2시간 10분마다 새 계정을 13개 이상 쓰는 hoarder는 이 검사로도 계속 잡을 수 있으므로(계정마다 window 한 번), 그런 SKU는 캠페인 대기열(ADR-0088, 상품 `ONLINE_STORE` 채널 끄기 + SKU admission policy + Campaign)로 옮긴다. 대기열은 구매자당 live ticket 1개, ticket당 1개라 hoarder가 계정 수보다 많이 잡지 못한다(EXP-127 (a)).

```sql
SELECT item.seller_id, item.sku_id, count(DISTINCT checkout.buyer_ref) AS buyers,
       round(sum(item.quantity * extract(epoch FROM CASE WHEN checkout.state = 'CANCELLED'
             THEN coalesce(checkout.cancellation_requested_at, checkout.updated_at)
             ELSE purchase.checkout_expires_at END - checkout.created_at))
             / 60 / greatest(1, max(pool.stock)), 1) AS unpaid_stock_minutes
FROM buyer_checkout checkout
JOIN purchase_order purchase ON purchase.checkout_id = checkout.checkout_id
JOIN order_item item ON item.order_id = purchase.order_id
LEFT JOIN (SELECT seller_id, sku_id, sum(available + reserved) AS stock FROM inventory_pool GROUP BY 1, 2) pool
       ON pool.seller_id = item.seller_id AND pool.sku_id = item.sku_id
WHERE checkout.state IN ('EXPIRED', 'CANCELLED') AND checkout.created_at > now() - interval '130 minutes'
GROUP BY item.seller_id, item.sku_id
ORDER BY unpaid_stock_minutes DESC
LIMIT 20;
```

## 통합 감사·도메인 이벤트 로그 (V9 `domain_audit_event`, ADR-0102)

- 항상 켜져 있다. 운영자 조치 6개 테이블(`account_suspension_action`, `payment_recovery_operator_action`, `paypal_webhook_retry_operator_audit`, `seller_payout_profile_action`, `settlement_payout_operator_action`, `paypal_balance_report_disposition`)에 행이 들어가면 같은 transaction에서 로그에 한 행이 생긴다. 로그는 UPDATE·DELETE·TRUNCATE를 거절한다. 재고 조정·이동(`inventory_capacity_adjustment`, `inventory_transfer`)은 판매자 쓰기 경로라 대상이 아니다(EXP-113 H21: 트리거가 조정 쓰기 p99를 45% 늘림). 재고 이력은 원본 테이블에서 읽는다.
- 예외 하나: 정지 Seller 주문의 운영자 환불은 `order_refund_request`가 Seller 환불과 같은 표라 트리거를 걸지 않고, 환불 예약과 같은 transaction에서 `event_type = 'ORDER_REFUND_BY_OPERATOR'`(`aggregate_type = 'order'`)로 직접 한 행을 쓴다(ADR-0112).
- 열: `occurred_at`(원본 `created_at`), `source_table`·`source_id`(원본 행), `event_type`(예: `ACCOUNT_SUSPEND`, `PAYOUT_<action>`, `BALANCE_REPORT_<disposition>`), `aggregate_type`·`aggregate_id`(예: `payout`/지급 ID, `account`/계정 ID), `actor`(원본에 없으면 NULL), `payload`(원본 행에서 `reason`·`idempotency_key`·`request_facts_sha256`를 뺀 jsonb), `tx_id`.
- 운영자별 조치: `SELECT occurred_at, event_type, aggregate_type, aggregate_id FROM domain_audit_event WHERE actor = '<account id>' ORDER BY occurred_at DESC LIMIT 100;`
- 대상별 이력: `SELECT occurred_at, event_type, actor FROM domain_audit_event WHERE aggregate_type = 'payout' AND aggregate_id = '<payout id>' ORDER BY occurred_at;` 사유 원문은 `source_table`·`source_id`로 원본에서 읽는다.
- 소비자를 붙일 때는 ADR-0067과 같이 `tx_id < pg_snapshot_xmin(pg_current_snapshot())` 범위까지만 읽어 커밋 순서 역전을 피한다.
- 새 감사 테이블을 만들면 `record_domain_audit_event()`의 `CASE`에 매핑을 더하고 `AFTER INSERT` 트리거를 건다. 매핑이 없으면 그 테이블의 INSERT가 실패한다(누락을 조용히 넘기지 않기 위함). 운영자 조치가 아닌 잦은 쓰기 경로(판매자·구매자 요청마다 쓰는 테이블)는 넣기 전에 EXP-113 H21과 같은 방법으로 쓰기 비용을 잰다.
- 되돌리기: 트리거만 끄려면 `DROP TRIGGER <table>_audit ON <table>;`, 전부 없애려면 이어서 `DROP TABLE domain_audit_event; DROP FUNCTION record_domain_audit_event(); DROP FUNCTION reject_domain_audit_event_mutation();`(소유 계정).

## 감사·이벤트 테이블 추가 전용 가드 (V11, ADR-0105)

- 항상 켜져 있다. 운영 코드가 UPDATE·DELETE·TRUNCATE하지 않는(사용처 0건, EXP-116) 감사·이벤트 테이블 8개를 V7 원장과 같은 방식으로 DB가 지킨다. 행 단위 `BEFORE UPDATE OR DELETE`와 문장 단위 `BEFORE TRUNCATE` 트리거가 SQLSTATE `P0001`로 거절한다. 슈퍼유저·소유 계정도 같다.
  - 새로 가드한 6개(`<테이블>_is_append-only`): `inventory_capacity_adjustment`, `account_suspension_action`, `payment_recovery_operator_action`, `seller_payout_profile_action`, `settlement_payout_operator_action`, `order_inventory_event`.
  - V1의 행 가드에 TRUNCATE 가드만 더한 2개(메시지는 V1 그대로): `inventory_transfer`(`inventory transfer audit is append-only`), `paypal_webhook_retry_operator_audit`(`operator retry audit rows are immutable`).
  - `paypal_webhook_retry_attempt_history`는 대상이 아니다. 시도 행이 `CLAIMED`로 들어와 한 번 종결 UPDATE를 받는다(V1 트리거가 그 전이만 허용).
- INSERT 경로에는 발동하지 않는다. 가장 자주 쓰는 `order_inventory_event`(예약 상태 전이마다)의 INSERT 비용은 EXP-116 H4에 있다.
- 적용: 새 이미지를 기동하면 Flyway가 V11을 적용한다. `CREATE TRIGGER`는 테이블마다 `SHARE ROW EXCLUSIVE` 잠금을 잠깐 잡아 그동안 그 테이블의 쓰기가 기다린다. 행을 읽지 않으므로 시간은 행 수와 무관하다. 기존 행은 검사하지 않는다.
- 확인: `SELECT c.relname, t.tgname, t.tgenabled FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid WHERE t.tgfoid = 'reject_append_only_mutation'::regproc OR t.tgname IN ('inventory_transfer_no_truncate', 'paypal_webhook_retry_operator_audit_no_truncate') ORDER BY 1, 2;`가 V11의 트리거 14개를 모두 `O`(켜짐)로 보여 준다.
- 정정(break-glass): 감사 행은 고치지 않는 것이 원칙이다. 꼭 필요하면 소유 계정으로 한 트랜잭션에서 `ALTER TABLE <테이블> DISABLE TRIGGER <테이블>_append_only;` → 수정 → `ENABLE TRIGGER` → `COMMIT`(원장 정정 절과 같은 순서). 사유와 문장을 변경 기록에 남긴다.
- 런타임 역할 분리(옵트인)를 쓰면 V11 적용 뒤 `scripts/db/runtime-role.sql`을 다시 실행한다. 이 스크립트가 원장 3개와 감사·이벤트 12개(위 8개, `domain_audit_event`, `paypal_balance_report_run`·`_row`·`_disposition`)의 UPDATE·DELETE를 런타임 역할에서 회수한다.
- 롤백: `psql -v ON_ERROR_STOP=1 -1 -f scripts/db/rollback/V11__undo_audit_append_only_guards.sql`(소유 계정). V11의 트리거 14개와 함수 1개만 지우고 V1의 행 가드와 데이터는 남긴다. 마지막 줄이 `flyway_schema_history`의 V11 행을 지워 같은 이미지가 다시 V11을 적용한다. 앱을 V11 이전 이미지로 되돌리는 경우에도 이 스크립트를 먼저 돌린다(V7 롤백과 같은 이유). 역할 스크립트의 회수는 되돌리지 않는다(앱이 이 테이블들을 고치지 않는다).
- 시험이 이 테이블을 비울 때는 `AppendOnlyTestReset.clear(jdbc, "<테이블>")`(한 연결에서 `session_replication_role = replica`)을 쓴다. 운영 코드는 쓰지 않는다.

## 판매자 반품 권고 (V15, ADR-0110)

- 구매자는 반품 요청 본문에 `reason`(`CHANGED_MIND`, `DEFECTIVE`, `DAMAGED_IN_DELIVERY`, `WRONG_ITEM`, `NOT_AS_DESCRIBED`, `OTHER`)과 선택 `note`(500자 이하)를 보낼 수 있다. 둘 다 선택이고 `note`는 `reason`이 있을 때만 받는다(없으면 400, DB 제약 `order_return_reason_note_check`도 막는다). 같은 `Idempotency-Key` 재요청은 사유·텍스트까지 같아야 하고 다르면 409다.
- 판매자는 수령한 반품에 `POST /api/sellers/{sellerId}/orders/{orderId}/returns/{returnId}/recommendation`을 줄마다 상태 하나씩(`{"items":[{"orderItemId":"…","condition":"OPENED"}]}`) 보내 권고를 받는다. 상태는 `UNOPENED`, `OPENED`, `USED`, `DAMAGED`, `DEFECT_CONFIRMED`, `NOT_RETURNED`. 수령 전이거나 검수 결과가 이미 있으면 409.
- 응답은 `decision`(`APPROVE_FULL`/`APPROVE_PARTIAL`/`REJECT`/`HUMAN_REVIEW`), 근거 코드 `reasons`, 줄별 `suggestedResult`·`refundAmountWon`·`returnWindowEndsAt`, `PASSED` 권고 줄 합계 `refundAmountWon`, 구매자 `reason`·`reasonNote`다. buyerRef는 내보내지 않는다. `reasonNote`는 구매자 원문이며 결정에 쓰이지 않았다.
- **권고는 돈을 움직이지 않는다.** 따르려면 줄별 `suggestedResult`를 `PUT .../returns/{returnId}/inspection`에 보낸다. 환불은 그 호출만 실행하고, 그 호출이 주문 행 잠금 아래에서 수량과 금액을 다시 계산한다. `HUMAN_REVIEW`이면 판단하지 못한 줄의 `suggestedResult`가 null이므로 판매자가 직접 정한다.
- 설정: `ATLAS_ORDER_RETURN_RECOMMENDATION_REVIEW_AMOUNT_WON`(기본 300000, 원, 포함). 승인 쪽 합계가 넘으면 `HUMAN_REVIEW`. 근거 없는 가정값이다. 반품 기간은 `ATLAS_ORDER_RETURN_WINDOW`를 같이 쓰고, `ATLAS_ORDER_RETURN_WINDOW_ENFORCED=false`로 접수 거절을 꺼도 권고는 기간 밖 줄을 거절로 권고한다.
- 권고는 저장하지 않는다(같은 입력이면 같은 결과). 근거 코드와 판정 표는 ADR-0110, 평가는 EXP-121.
- LLM 검토 층: 쇼핑 비서와 같은 `ATLAS_LLM_*` 연결 설정을 쓰되, 켜는 스위치는 따로 `ATLAS_ORDER_RETURN_RECOMMENDATION_LLM_REVIEW_ENABLED`(기본 false)다([상품 검색과 쇼핑 비서](#상품-검색과-쇼핑-비서-v14-adr-0109)의 쇼핑 비서 항목, ADR-0114). 둘 다 켜면 구매자 글이 있는 권고만 LLM을 한 번 부른다. 라벨 60건 평가(`ReturnRecommendationLiveReviewEvaluation`, EXP-122)의 통과 기준을 넘은 모델에만 켠다. qwen2.5 3b·1.5b는 넘지 못했다. LLM은 승인을 `HUMAN_REVIEW`로 내리거나(`reviewDowngraded=true`) `explanation`을 붙일 수만 있고 `ruleDecision`이 규칙 결과다. 꺼짐·실패·형식 위반이면 규칙 결과만 낸다. 실제 판매자에게 켜기 전에 권고 감사 저장을 먼저 넣는다(ADR-0110 결정 5).
- 롤백: 앱만 이전 버전으로 되돌린다. V15 컬럼은 nullable이고 이전 앱이 무시한다.

## PayPal Balance report 대사

- PayPal merchant portal에서 내려받은 Balance Reconciliation report CSV의 단일 파일 업로드 지원. 공식 [Balance report 문서](https://developer.paypal.com/reports/balance)와 [공개 CSV sample](https://www.paypalobjects.com/ppdevdocs/Sample-Balance%20Report-CCOP.csv) 기준의 header-driven parsing.
- `POST /api/internal/settlement/paypal/balance-report/reconciliation`의 multipart `report` 필드로 업로드. 응답에 report SHA-256, 행별 `MATCHED`·`UNMATCHED`·`DUPLICATE`·`MISMATCH`, PayPal `Transfer ID` 참조 포함. Gross amount와 report에 포함된 fee/net amount도 행 결과에 보존.
- Account-sensitive 결과 보호를 위해 기본 비활성화. 활성화 시 `ATLAS_SETTLEMENT_REPORT_OPERATOR_ENABLED=true`, 전용 `ATLAS_SETTLEMENT_REPORT_OPERATOR_USERNAME`, 최소 32-character `ATLAS_SETTLEMENT_REPORT_OPERATOR_PASSWORD` 설정 필요. Stateless HTTP Basic 인증 사용; 외부 TLS ingress, `Authorization` header log redaction, 전용 secret 저장소와 rotation 정책 필요. Enabled가 true가 아니면 operator API 미등록.
- 단일 파일 최대 10 MiB, detail 행 최대 10,000개. 분할 생성된 report의 일부 파일만으로는 완전 대사가 불가능하므로 `Total files > 1` 입력 거절.
- `Sale`은 report `Record ID == provider_capture_id`, `Refund`는 `Record ID == provider_refund_id` 및 `Related Record ID == refund.capture_id == provider_capture_id` exact equality로만 대조. Capture/refund provider 상태가 confirmed이고 provider currency와 signed gross amount까지 일치할 때만 `MATCHED`; top-level Order ID·fuzzy·amount-only matching 금지. 누락·미확정은 `UNMATCHED`, report/provider facts 충돌 또는 ambiguous ID는 `MISMATCH`, report 내부 동일 ID 반복은 `DUPLICATE`. `Related Record ID`와 `Original Record ID`는 응답에 보존하며 internal attempt/refund ID나 journal 값을 응답하지 않음. `providerIdMappingStatus=EXACT_PROVIDER_ID_WITH_AMOUNT_CURRENCY_VALIDATION`.
- 공식 자료는 각 ID 필드 의미를 설명하지만 보편적인 Balance report `Record ID`와 Orders/Payments API ID crosswalk은 보장하지 않음. Exact equality는 행별 candidate check이며 실제 merchant entitlement·report version·ID 행의 검증은 Live gate LG-1이 맡으며, LG-1이 닫히기 전에는 불확실한 행이 `UNMATCHED`로 남는다. 운영 report를 쓰기 전에 실제 merchant report 한 개를 dry-run으로 확인한다(Live gate LG-1, [ADR-0095](02-decisions/adr/ADR-0095-balance-report-id-crosswalk-evidence-and-live-gate.md)). ID 쪽은 실제 Sandbox 거래 기록으로 교차 검증했다. 미확정 row는 계속 `UNMATCHED`.
- `Transfer ID`는 PayPal 문서상 bank statement line과 대조할 식별자. 은행 거래 내역을 별도로 받지 않는 본 endpoint는 은행 입금 수령을 증명하지 않으며 payout 결과에 `NOT_VERIFIED_FROM_PAYPAL_REPORT_ALONE` 표시.
- 원본 report 저장이나 자동 SFTP 수집 미지원. 결과 응답만으로 감사 기록을 만들 수 있으나 보존 시 report hash와 결과를 접근 통제된 외부 감사 저장소에 보관.

## 선택 구성 실행

### PayPal Payouts Sandbox (opt-in)

PayPal Payouts 자동 송금은 구매자 결제와 별도 경로이며 기본 비활성화. Payouts 권한이 있는 Sandbox 앱, Seller가 연결한 verified account, operator가 검토한 수취 국가(기본 allowlist `US`), USD 지급 스냅샷과 audit reason이 필요하다. API는 임의 receiver email을 받거나 반환하지 않는다.

활성화 전 PayPal Sandbox Business 계정의 Payouts 권한과 recipient profile 적격성을 확인한다. JWT/MFA와 다른 전용 32-byte recipient encryption key를 생성한다. 아래 값을 `.env.local`에 설정하고 현재 shell에만 로드한다.

```sh
ATLAS_PAYPAL_PAYOUTS_ENABLED=true
ATLAS_PAYPAL_PAYOUT_RECIPIENT_ENCRYPTION_KEY=<base64-32-byte-key>
ATLAS_SETTLEMENT_PAYOUT_OPERATOR_ENABLED=true
ATLAS_PAYPAL_PAYOUT_WORKER_ENABLED=false
```

운영자는 사람마다 따로 가진 account다([ADR-0092](02-decisions/adr/ADR-0092-payout-operator-person-identity-and-maker-checker.md)). 일반 signup으로 account를 만들고 이메일을 검증한 뒤 **TOTP MFA를 등록**한다. 첫 운영자와 이후 운영자는 DB 권한자가 `payout_operator_account`에 행을 넣어 부여한다. 이 표에 행이 하나도 없으면 운영자 경로는 모두 403이다. 앱은 부여 API를 일부러 제공하지 않는다(권한을 줄 수 있는 경로가 앱에 생기면 그 경로가 새 관문이 된다).

```sql
-- 부여. granted_by는 부여한 DB 사용자가 자동으로 남는다.
INSERT INTO payout_operator_account (account_id) VALUES ('<operator-account-id>');
-- 해제. 행을 지우지 않고 revoked_at만 채운다. 이미 발급된 access token(10분)에도 다음 요청부터 바로 적용된다.
UPDATE payout_operator_account SET revoked_at = now() WHERE account_id = '<operator-account-id>';
```

운영자 호출은 `Authorization: Bearer <access token>`이고 감사 행의 actor는 account id다. 프로필을 검증한 사람은 그 지급을 승인할 수 없고(403 `SEPARATION_OF_DUTIES`), 수동 지급에서 승인한 사람은 송금을 기록할 수 없으며 송금을 기록한 사람은 확인할 수 없다. 운영자 자신의 account가 수취 account인 프로필은 그 운영자가 검증할 수 없다. 소규모 팀이면 운영자를 최소 두 명 부여해야 지급이 진행된다.

운영자 access token은 **MFA challenge(TOTP 또는 recovery code)를 마친 세션에서 발급된 것만** 받아 준다([ADR-0094](02-decisions/adr/ADR-0094-payout-mfa-session-and-resolution-controls.md)). 비밀번호만으로 만든 세션과 MFA를 다시 등록하기 전에 만든 세션은 403이다. V6를 적용한 직후에는 모든 운영자 세션이 한 번 거절되므로 다시 로그인해 MFA를 거쳐야 한다. 재큐(`requeue`), provider 검토 해소(`resolve-provider-review`), 수동 지급의 송금 없음 확정(`manual-no-transfer`)은 같은 지급의 승인자(또는 송금 기록자)와 다른 운영자만 할 수 있고(403 `SEPARATION_OF_DUTIES`), 취소와 송금 전 실패 기록은 단독으로 할 수 있다.

**되돌리기(rollback):** `ATLAS_SETTLEMENT_PAYOUT_OPERATOR_IDENTITY=shared-credential`로 재기동하면 기존 HTTP Basic 단일 자격 증명 모드로 돌아간다. 이때 `ATLAS_SETTLEMENT_PAYOUT_OPERATOR_USERNAME`(비어 있지 않게)과 32자 이상 `ATLAS_SETTLEMENT_PAYOUT_OPERATOR_PASSWORD`가 필요하고, 감사 actor는 사람을 구분하지 못하며 승인자 분리 규칙은 적용되지 않는다(기동 로그에 WARN). 긴급 우회가 아니라 되돌리기 수단이다.

먼저 worker를 끈 채 profile을 만들고 operator 검토를 통과시킨 다음, 지급 요청·operator 승인을 수행해 immutable outbox intent가 생성되는지 확인한다. Profile·국가·암호화 key·Sandbox entitlement 확인 후에만 `ATLAS_PAYPAL_PAYOUT_WORKER_ENABLED=true`로 전환한다. 적격하지 않은 profile은 자동 전송하지 않으며, 별도 manual route는 외부 증빙과 operator audit을 요구한다. Live credential이나 실계좌를 사용하지 않는다.

#### 보류된 지급 (ADR-0118)

- 보류 사유(`SELLER_ACCOUNT_DISABLED`, `OPEN_DISPUTE`)가 있는 지급은 PayPal을 부르지 않는다. 행은 `PENDING`이고 `last_error_code`에 사유가 남는다. 보류는 `attempt_count`를 올리지 않는다.
- 재확인 간격은 승인 뒤 지난 시간의 10%다. 최소 1분, 최대 `ATLAS_PAYPAL_PAYOUT_WORKER_HOLD_RECHECK_MAX_INTERVAL`(기본 `PT1H`)이고, 지급마다 80~120%로 흩는다. 보류 한 건은 처음 1시간에 약 28번, 10시간이 지나면 시간당 1번 확인된다. 풀린 뒤에는 그 시점 간격(최대 약 72분)과 worker 간격 안에 한 번 송금된다.
- 보류 행 보기: `SELECT last_error_code, count(*), min(first_enqueued_at) FROM settlement_payout_dispatch_outbox WHERE status = 'PENDING' AND last_error_code IN ('OPEN_DISPUTE', 'SELLER_ACCOUNT_DISABLED') GROUP BY 1`. 지표 `payout.dispatch.outcomes{result=held}`는 확인 횟수다.
- PayPal에 한 번도 넘기지 않은 지급(outbox `provider_handoff_at`이 비어 있음, V21)은 승인 뒤 `ATLAS_PAYPAL_PAYOUT_WORKER_MAX_HOLD_AGE`(기본 `P60D`)가 지나면 `NEEDS_REVIEW`(`MAX_HOLD_AGE`)가 된다. worker는 PayPal 생성 요청 직전에 `provider_handoff_at`을 남기므로, 그 값이나 `provider_batch_id`가 있는 지급은 넘긴 적이 있을 수 있고 지금처럼 29일(`MAX_ATTEMPTS_OR_AGE`, `sender_batch_id` 창)이다. 지급 상태(`APPROVED`, `DISPATCHING`)로는 이것을 판단하지 않는다.
- requeue(`POST /api/internal/settlement/payouts/{payoutId}/requeue`)는 `attempt_count`만 0으로 되돌리고 `first_enqueued_at`은 바꾸지 않는다. 넘기기 전 지급에서 그 시각은 승인 때 고정한 환율 스냅샷의 나이이고(ADR-0030), 넘겼을 수 있는 지급에서는 `sender_batch_id` 창의 시작이다(ADR-0118 결정 7).
  - 나이 한도에 이미 닿은 지급의 requeue는 409로 거절되고 행·나이·감사 기록을 바꾸지 않는다. 넘기기 전 지급은 "Payout FX snapshot is older than the unsent payout age limit …", 넘겼을 수 있는 지급은 "Payout may have reached PayPal and is past its age limit …"이다.
  - 이때는 PayPal 지급 내역에서 그 `sender_batch_id`의 배치가 없는지 확인한 뒤 `POST /api/internal/settlement/payouts/{payoutId}/resolve-provider-review`에 `outcome: NOT_PAID`(수수료 0 USD 증거, 4-eyes)로 닫는다. 지급은 `FAILED`(`OPERATOR_CONFIRMED_NO_TRANSFER`)가 되고, 판매자는 보류가 풀린 뒤 다시 지급을 요청한다. 새 지급은 그날 환율과 현재 수취인 프로필로 다시 승인된다. 배치가 있으면 `PAID`·`NOT_PAID` 중 PayPal 결과에 맞는 쪽으로 닫는다.
  - 한도 안에서 검토에 간 넘기기 전 지급(예: #786 이전에 보류가 시도 한도를 써서 `MAX_ATTEMPTS_OR_AGE`가 된 행)은 requeue하면 다시 대기하고, 보류 중이면 60일 한도까지 기다렸다가 풀린 뒤 승인 때의 같은 USD 금액으로 한 번 나간다.
  - 검토 중인 지급이 어느 쪽인지 보기: `SELECT payout_id, last_error_code, provider_batch_id IS NOT NULL OR provider_handoff_at IS NOT NULL AS may_have_reached_paypal, now() - first_enqueued_at AS age FROM settlement_payout_dispatch_outbox WHERE status = 'NEEDS_REVIEW' ORDER BY first_enqueued_at`.
- 보류 행이 100건을 넘으면 worker 청구 자리(기본 시간당 720행)를 나눠 쓰기 시작한다. `ATLAS_PAYPAL_PAYOUT_WORKER_BATCH_SIZE`를 올리거나 간격 상한을 늘린다(ADR-0118 재검토 조건).

### 독립 inventory-location 실행

분리된 inventory runtime은 기존 `atlas-application`과 독립 실행된다. 필요 도구는 JDK 25와 Docker Compose이며, Compose가 `build/libs`의 JAR을 bind mount하므로 아래 `bootJar` 단계를 먼저 실행해야 한다. location A/B는 PostgreSQL을 각각 사용한다. coordinator PostgreSQL과 loopback-only Mailpit SMTP는 추적되는 [`load-tests/compose-order-coordinator.yaml`](../load-tests/compose-order-coordinator.yaml)에서 함께 제공한다. Compose 정의는 저장소에 두고, service token 같은 비밀값을 담는 `inventory.env`만 git-ignore된 `.local`에 둔다. 기존 root `postgres` volume은 사용하지 않으며 internal API와 모든 host port는 loopback에만 bind한다.

```sh
mkdir -p .local/distributed-fulfillment
if [ ! -f .env.local ]; then cp .env.example .env.local; fi
chmod 600 .env.local
set -a
. ./.env.local
set +a
if [ -z "${ATLAS_JWT_SIGNING_SECRET:-}" ]; then
  export ATLAS_JWT_SIGNING_SECRET="$(openssl rand -base64 32)"
fi
export INVENTORY_LOCATION_SERVICE_TOKEN="$(openssl rand -hex 32)"
export ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN="$(openssl rand -hex 32)"
export ATLAS_SERVER_PORT=8082
location_a=00000000-0000-0000-0000-000000000001
location_b=00000000-0000-0000-0000-000000000002
{
  printf 'INVENTORY_LOCATION_SERVICE_TOKEN=%s\n' "$INVENTORY_LOCATION_SERVICE_TOKEN"
  printf 'ATLAS_ORDER_INVENTORY_RESERVATION_ENABLED=true\n'
  printf 'ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN=%s\n' "$ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN"
  printf 'ATLAS_ORDER_INVENTORY_RESERVATION_LOCATION_ENDPOINTS="%s=http://127.0.0.1:8090;%s=http://127.0.0.1:8091"\n' \
    "$location_a" "$location_b"
  printf 'ATLAS_DB_URL=jdbc:postgresql://127.0.0.1:5435/atlas_order\nATLAS_DB_USER=atlas\n'
  printf 'ATLAS_DB_PASSWORD=atlas-order-local-only\nATLAS_ORDER_DB_PASSWORD=atlas-order-local-only\n'
  printf 'SPRING_MAIL_HOST=127.0.0.1\nSPRING_MAIL_PORT=1025\n'
  printf 'ATLAS_SERVER_PORT=%s\nATLAS_JWT_SIGNING_SECRET=%s\n' \
    "$ATLAS_SERVER_PORT" "$ATLAS_JWT_SIGNING_SECRET"
} > .local/distributed-fulfillment/inventory.env
chmod 600 .local/distributed-fulfillment/inventory.env
./gradlew --no-daemon :atlas-inventory-location:bootJar :atlas-application:bootJar
# JAR는 bind mount이므로 다시 빌드한 JAR을 적용하려면 container를 재생성한다(`--force-recreate`). DB volume은 유지된다.
docker compose --env-file .local/distributed-fulfillment/inventory.env \
  -p atlas-inventory -f load-tests/compose-inventory-location.yaml -f load-tests/compose-order-coordinator.yaml up -d --wait --force-recreate
```

분리된 inventory runtime을 사용하는 order-side coordinator API는 선택형이다. Internal service token은 `.local` env에만 보관한다. 기본 feature flag가 꺼져 있으면 Buyer cart checkout은 monolith inventory path를 사용하며, flag를 켜면 아래와 같이 remote reservation workflow에 연결된다. Internal coordinator route는 remote reservation·location별 상태·부분 실패 보상·재조정을 별도로 검증하는 경계다.

```sh
set -a
. ./.local/distributed-fulfillment/inventory.env
set +a
java -jar atlas-application/build/libs/atlas-application.jar
```

`POST /api/internal/order-inventory/reservations`는 `Idempotency-Key`, order UUID와 location별 Seller·SKU allocation을 받는다. `RESERVED`는 모든 원격 예약 응답과 잔여 TTL 확인이 끝났다는 뜻이며, 다음 업무 단계는 각 location의 `expiresAt` 전에 시작해야 한다. `RETRY_PENDING`/`COMPENSATION_REQUIRED`는 `202` 상태 조회 대상으로 응답한다. `GET /api/internal/order-inventory/reservations/{workflowId}`로 복구 상태를 확인한다. `POST /api/internal/order-inventory/reservations/{workflowId}/cancel`은 모든 location을 해제하면 `200`(`CANCELLED`), 결과가 불확실하면 `202`(`CANCEL_PENDING`, recovery worker가 재시도), 자동 해제가 불가능하면 `409`(`NEEDS_REVIEW`)로 응답한다.

같은 flag가 켜지면 Buyer cart checkout도 이 workflow를 사용한다. checkout은 `RESERVATION_PENDING`으로 저장된 뒤 원격 예약이 모두 확인되면 `RESERVED`가 된다. 결제는 PayPal 승인까지만 진행한 뒤 모든 원격 예약을 claim하고 나서 매입한다. claim이 만료·취소로 거절되면 매입하지 않고 승인을 void하며, claim 결과가 불확실하면 승인 상태로 두고 payment recovery가 다시 확인한다. 세부 근거는 [ADR-0060](02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md).

```sh
curl -X POST http://127.0.0.1:8082/api/internal/order-inventory/reservations \
  -H "X-Atlas-Service-Token: $ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN" \
  -H "Idempotency-Key: order-reservation-00000000-0000-0000-0000-000000000101" \
  -H 'Content-Type: application/json' \
  -d '{"orderId":"00000000-0000-0000-0000-000000000101","allocations":[{"fulfillmentLocationId":"00000000-0000-0000-0000-000000000001","items":[{"sellerId":"00000000-0000-0000-0000-000000000011","skuId":"SKU-A","quantity":1}]},{"fulfillmentLocationId":"00000000-0000-0000-0000-000000000002","items":[{"sellerId":"00000000-0000-0000-0000-000000000012","skuId":"SKU-B","quantity":1}]}]}'
```

저장소에 추적되는 [`load-tests/distributed-coordinator.js`](../load-tests/distributed-coordinator.js) profile은 기본값이 `RATE=1000`(order/s), `DURATION=30s`, `LOCATIONS=2`, `MAX_VUS=1000`이다. order당 SKU line 3개를 location 2개에 나누므로 초당 최대 2,000건의 remote reservation call을 만든다. 두 service token은 각각 32자 이상이어야 한다. K6는 unique `RUN_ID`로 seller-scoped stock을 seed하고 HTTP status별 응답, p95/p99, reserved/pending/rejected 수, stock conservation을 기록한다. `DB_CONTAINER`를 설정하면 실제 iteration 수와 DB workflow 수를 대조하고, backlog가 모두 `RESERVED`로 수렴할 때까지 기다린다. Dropped iteration은 별도로 보고하며 `K6_CPUS`·`K6_MEMORY`로 부하 생성기 자원을 제한할 수 있다. 합성 profile이며 production capacity나 SLO가 아니다. 측정 결과는 [EXP-059](03-experiments/EXP-059-order-reservation-load-and-idempotent-replay.md)에 있고, JSON은 `.local/distributed-fulfillment/k6/`에만 남는다.

`TRANSPORT_RETRIES=1`을 별도 실행에 지정하면 HTTP status 0 또는 5xx 뒤에 같은 요청 본문과 `Idempotency-Key`로 최대 한 번 재시도한다. 최대 2회까지 설정할 수 있고 기본값은 0이며, 기본 capacity profile 결과와 분리해 해석한다. 재시도 횟수·회복 여부·status별 응답을 요약에 기록해 응답 유실 후에도 workflow가 단일 건으로 수렴하는지 확인한다.

```sh
set -a
. ./.local/distributed-fulfillment/inventory.env
set +a
DB_CONTAINER=atlas-inventory-order-coordinator-postgres-1 RATE=250 DURATION=30s ./load-tests/run-distributed-coordinator.sh
DB_CONTAINER=atlas-inventory-order-coordinator-postgres-1 RATE=1000 DURATION=30s ./load-tests/run-distributed-coordinator.sh
DB_CONTAINER=atlas-inventory-order-coordinator-postgres-1 RATE=1000 DURATION=30s TRANSPORT_RETRIES=1 ./load-tests/run-distributed-coordinator.sh
```

Location A/B API는 각각 `http://127.0.0.1:8090`·`http://127.0.0.1:8091`이다. K6 scenario·runner와 Compose 정의는 추적되는 `load-tests/`에 두고, 실행 JSON과 service token만 git-ignore된 `.local/distributed-fulfillment/`에 보관한다. Inventory 경계와 수치는 [ADR-0059](02-decisions/adr/ADR-0059-independent-inventory-location-service.md)·[EXP-053](03-experiments/EXP-053-inventory-location-failure-load.md), coordinator/lease 정책은 [ADR-0060](02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md)·[ADR-0064](02-decisions/adr/ADR-0064-order-inventory-just-in-time-lease-claims.md) 참조.

느린 SQL 감지는 Java `DataSource` decorator로 선택 활성화.

- `ATLAS_DB_SLOW_QUERY_THRESHOLD_MS`: 측정 근거가 있는 양의 임계값(ms). 미설정 시 감지기 비활성화.
- 기록 항목: HTTP 요청의 `requestId`, datasource bean 이름, 경과 시간, 성공 여부, statement 수, SHA-256 statement fingerprint. SQL text·literal·bind value 기록 0건.
- 감지기 활성·비활성 상태는 startup INFO 로그로 기록.
- 세부 조건·한계: [EXP-025](03-experiments/EXP-025-slow-query-detection.md)

기본 API 주소: `http://127.0.0.1:8080`. `.env.local`은 Spring 자동 로드 대상이 아니므로 위 예시처럼 shell 환경 변수로 전달. Gradle project path는 [`settings.gradle`](../settings.gradle)에 지정되며 `:atlas-application`의 대상은 `atlas-application/`. 운영 규칙은 [저장소 작업 지침](../AGENTS.md) 참고.

### 부하 측정의 PayPal·ECOS stub

부하 측정에서 `load-tests/` 의 PayPal·ECOS stub 을 쓸 때는 stub 과 애플리케이션이 **같은 네트워크 네임스페이스**에 있어야 한다. 가장 확실한 방법은 **JVM·stub·k6 를 모두 호스트에서** 실행하는 것이다(`k6` 는 `brew install k6`). 그러면 검증이 허용하는 `127.0.0.1` 이 실제 stub 을 가리킨다. PayPal base URL 검증이 `localhost`/`127.0.0.1`/`::1`/sandbox 만 허용하므로, 컨테이너 안의 `127.0.0.1` 이 stub 을 가리켜야 한다. `--network host` 가 호스트 네임스페이스를 공유하지 않는 런타임(예: Colima VM)에서는 컨테이너가 호스트 stub 에 도달하지 못해 연결이 거부된다.

## 부하·성능 검증

- k6 시나리오: [`load-tests/`](../load-tests/)
- PR 관측 근거(지정 commit 스택 기동, 장애 구간 Grafana 주석, 단일 패널 캡처, 로컬 pev2 실행 계획 이미지, `evidence` 브랜치 게시, 기존 PR 본문 덧붙이기): [`load-tests/evidence/`](../load-tests/evidence/README.md). 사고 대시보드는 [`atlas-incident.json`](../grafana/dashboards/atlas-incident.json)
- 기본 동작: 실제 API로 checkout 예약·도메인 상태 검증, 외부 payment provider 호출 0건
- PayPal Sandbox: [buyer-checkout](../load-tests/buyer-checkout.js)의 `paypal-sandbox-order-smoke`는 order 1회 생성, `paypal-sandbox-verify`는 수동 Buyer approval 뒤 `CAPTURED`·`PAID` 확인. Gate4 smoke도 1회만 허용; 기본 부하의 PSP 호출 0건
- Coupon redemption: coupon cap 경합 검증만 수행. 결제 부하와 분리
- 요약은 기본 stdout 출력. 파일 저장 시 `SUMMARY_FILE`을 지정하고 `atlas-application/build/k6-results/` 사용
- 테스트 계정 비밀번호·PayPal credential은 무시 파일 `.env.local`에 보관. 코드·명령 인자·결과 파일에 기록 금지
- Buyer checkout 진단: `K6_DEBUG_ERRORS=true`는 stage·HTTP status·error code만 출력. Response body·token 미출력
- Buyer 미결 checkout 상한: `buyer-checkout.js`·`coupon-redemption.js`는 VU마다 Buyer 하나로 결제하지 않은 checkout을 반복해 만든다. 운영 기본값(Buyer당 미결 checkout 1건, 예약 수량 합 50개, 만료 hold SKU 재checkout 30분 쿨다운, ADR-0113)이면 두 번째 반복부터 409·400이 난다. `coupon-redemption.js` limited 모드는 409를 쿠폰 상한 경합으로 세므로 결과가 조용히 틀린다. 실행 전 `.env.local`에 `ATLAS_CHECKOUT_BUYER_LIMIT_OPEN_CHECKOUTS=1000000`, `ATLAS_CHECKOUT_BUYER_LIMIT_RESERVED_UNITS=2147483647`, `ATLAS_CHECKOUT_BUYER_LIMIT_EXPIRED_HOLD_COOLDOWN=PT0S`을 넣고 application을 다시 띄운다

`ATLAS_PAYMENT_PROVIDER` 기본값은 `disabled`. Compose의 OAuth client ID/secret 기본값도 `disabled`이며, PayPal API 호출 비활성. 실행마다 고유한 `RUN_ID` 사용.

K6 Compose app 준비 (처음 실행·Java 변경 후):

```sh
./gradlew --no-daemon :atlas-application:bootJar
docker compose --env-file .env.local --profile loadtest up -d --build application
```

`Started AtlasApplication` 로그 확인 후 K6 시나리오 실행.

로컬 5초 checkout pilot:

```sh
docker compose --env-file .env.local --profile loadtest run --rm \
  -e RUN_ID=local-pilot-001 \
  -e PROFILE=one-seller \
  -e UNIT_PRICE_WON=1000 \
  -e SESSION_RATE_NUMERATOR=1 \
  -e SESSION_RATE_TIME_UNIT=1s \
  -e DURATION=5s \
  -e FIXED_VUS=1 \
  -e PAYMENT_MODE=checkout-only \
  k6 run /scripts/buyer-checkout.js
```

### PayPal Sandbox

사전 조건:

- Business app credentials, BOK ECOS API key (기본 provider 사용 시) 또는 무가입 Frankfurter provider 선택, Sandbox Buyer 계정.
- `.env.local`: `ATLAS_PAYMENT_PROVIDER=paypal`, Sandbox `PAYPAL_BASE_URL`, `ATLAS_PUBLIC_BASE_URL=http://127.0.0.1:18080`, `ATLAS_PAYMENT_RETURN_PORT=18080`.
- 승인 callback 준비: `docker compose --env-file .env.local up -d --build --wait application` (host `18080` → container `8080`).
- `bootRun` 사용 시 `ATLAS_PUBLIC_BASE_URL`을 실제로 열어 둔 app port와 일치.

회원가입/API key가 없는 FX source가 필요하면 `.env.local`에 `ATLAS_EXCHANGE_RATE_PROVIDER=frankfurter`를 명시한다. ECB 일별 USD/KRW 기준환율을 사용하며 source·기준일을 payment snapshot에 저장한다. 7일 초과·유효하지 않은 값은 거부한다. 실시간 PayPal 환율이나 은행 체결률이 아니므로 local/Sandbox용이며 기본 provider는 BOK ECOS다([ADR-0065](02-decisions/adr/ADR-0065-frankfurter-sandbox-fx-provider.md)).

`paypal-sandbox-order-smoke`는 order를 1회 생성. approval URL은 `PAYPAL_SHOW_APPROVAL_URL=true`일 때만 출력되며, 한 번만 사용하는 민감 링크. 로컬 외부 로그·PR에 복사 금지.

1. 출력된 approval URL을 브라우저에서 열고 Sandbox Buyer로 승인. PayPal return은 loopback `127.0.0.1:18080`의 ATLAS app으로 돌아오며, 실제 Sandbox authorization/capture 진행
2. 출력된 checkout ID를 사용해 capture 결과 확인

PayPal Sandbox order 생성:

```sh
docker compose --env-file .env.local --profile loadtest run --rm \
  -e RUN_ID=paypal-smoke-001 \
  -e PROFILE=one-seller \
  -e UNIT_PRICE_WON=1000 \
  -e FIXED_VUS=1 \
  -e PAYMENT_MODE=paypal-sandbox-order-smoke \
  -e PAYPAL_SHOW_APPROVAL_URL=true \
  k6 run /scripts/buyer-checkout.js
```

Capture·inventory·settlement 확인:

```sh
docker compose --env-file .env.local --profile loadtest run --rm \
  -e RUN_ID=paypal-smoke-001 \
  -e PROFILE=one-seller \
  -e UNIT_PRICE_WON=1000 \
  -e FIXED_VUS=1 \
  -e PAYMENT_MODE=paypal-sandbox-verify \
  -e PAYPAL_CHECKOUT_ID=CHECKOUT_ID_FROM_OUTPUT \
  k6 run /scripts/buyer-checkout.js
```

#### 검증 기록 (2026-11-13)

- KRW 2,000 → PayPal USD 1.50 (BOK 기준환율 1,332.4 KRW/USD, 기준일 2026-11-13).
- Sandbox Buyer 승인·capture 완료. Unknown capture는 PayPal order GET으로 복구; K6 결과 `CAPTURED` · `PAID` · `CLAIMED`.
- Settlement journal: `PSP_CLEARING` debit / `SELLER_PAYABLE` credit, 각각 KRW 2,000. [Issue #254](https://github.com/Neo1228/ATLAS/issues/254).

## 결제·환불 복구 운영

`PaymentAttempt`와 `PaymentRefundOperation`은 주문/checkout/refund 업무 변경과 **같은 transaction**에서 PostgreSQL `payment_recovery_job`에 기록됩니다. job은 `PROVIDER`(PayPal 호출/대조) → `APPLY`(주문·재고·fulfillment·정산 반영) 두 단계로 진행하며, owner 적용과 job 완료가 한 transaction이라 중간 종료 시 둘 다 rollback되어 재전달됩니다. lease 기반 worker가 두 단계를 stage별로 claim해 복구합니다. 외부 message broker를 추가하지 않으며, at-least-once 재실행은 저장된 provider request ID와 상태 검증에 의존합니다. 구매자 승인 redirect 대기 상태는 자동 재요청하지 않고 결제·재고는 provider 결과가 확정될 때까지 해제하지 않습니다. 자세한 상태·장애·절충은 [ADR-0038](02-decisions/adr/ADR-0038-durable-payment-recovery-workflow.md)을 참고하세요.

- Worker 기본 활성화: `ATLAS_PAYMENT_RECOVERY_WORKER_ENABLED=true`. Initial delay 30초, poll 1초, batch 최대 10건(각 작업은 개별 claim), lease 60초, backoff 1초부터 두 배씩 15분 상한, 복구 창 24시간(`ATLAS_PAYMENT_RECOVERY_MAX_AGE`). `ATLAS_PAYMENT_RECOVERY_*` 환경 변수로 조정할 수 있습니다.
- 재시도 한도 두 가지(ADR-0106, EXP-117): 결과를 기록한 재시도(PayPal 503·연결 실패·결과 불명)는 24시간 창이 끝낸다. `ATLAS_PAYMENT_RECOVERY_MAX_ATTEMPTS`(기본 202)는 그 창보다 먼저 닿지 않도록 맞춘 전체 claim 상한이다. 결과를 쓰지 못하고 lease가 만료된 claim(인스턴스 강제 종료, 60초 넘는 정지)은 `ATLAS_PAYMENT_RECOVERY_MAX_ABANDONED_CLAIMS`(기본 8)에서 멈추고 `last_error_code = ABANDONED_CLAIMS`로 `NEEDS_REVIEW`가 된다. 이 코드가 보이면 그 job이 처리 중 프로세스를 죽이는지 로그(`Payment recovery failed`, OOM, 재시작)부터 본다. 운영자 requeue는 두 계수를 모두 0으로 되돌린다.
- 장애 중 PayPal 호출량: 장애가 약 8.5~17분을 넘기면(backoff가 15분 상한에 닿는 시점) job마다 7.5~15분에 한 번 조회한다(1,000건이면 초당 약 1~2회). 상한은 `인스턴스 수 × batch-size ÷ poll-interval × job당 호출 수`다. 기본값과 인스턴스 3개면 3 × 10 ÷ 1초 × 1 = 초당 30회(주문 생성 재시도는 job당 1회, authorize·capture까지 이어지는 job은 최대 3~4회라 그만큼 곱한다). 1,000건이 동시에 미확정이 된 1시간 장애(EXP-117 H10, 시간 12배 압축)에서 최댓값은 초당 18회, 회복 뒤 5분 최댓값 6회, 모두 처리까지 약 15분이었다(잠금 아래 재실행). 시작할 때 `max-attempts`가 창보다 먼저 소진되는 구성이면 `Payment recovery max-attempts=... is exhausted ...` 경고를 남긴다.
- 되돌리기: `ATLAS_PAYMENT_RECOVERY_MAX_ATTEMPTS=8`이면 예전처럼 약 83~116초(가상 시각, EXP-117 H1)에 모든 미확정 결제가 `NEEDS_REVIEW`로 간다. V12 열(`abandoned_claim_count`)은 지우지 않아도 된다(예전 코드는 읽지 않는다).
- 승인 화면 이탈 대비: 승인 대기에 들어가면 `payment_attempt.approval_expires_at`이 기록됩니다(`ATLAS_PAYMENT_APPROVAL_TTL`, 기본 `PT30M`). deadline이 지난 `WAITING_FOR_BUYER` job은 worker가 bounded sweep으로 재개하고, **provider에 실제 상태를 먼저 조회**합니다. 아직 승인 전이면 결제를 닫아 재고 예약과 캠페인 slot을 정리하고, 이미 capture가 확정됐으면 그대로 정상 결제로 수렴합니다. 자세한 판단 근거는 [ADR-0047](02-decisions/adr/ADR-0047-abandoned-approval-deadline.md)입니다.
- `NEEDS_REVIEW`는 `/api/internal/payment/recovery/needs-review?limit=20&offset=0`에서 조회합니다. `/api/internal/payment/recovery/{recoveryJobId}/requeue`는 Idempotency-Key와 검토 사유가 필요하며 task당 최대 3회입니다.
- PayPal 요청 id 보관 기간(ADR-0108, EXP-119): 재시도는 처음 만든 `PayPal-Request-Id`를 다시 보내고, 중복이 흡수되는 것은 PayPal이 그 id를 기억하는 동안뿐이다(환불 45일, Orders v2 주문 생성·authorize 6시간). 다중 인스턴스에서는 같은 결제의 capture가 같은 id로 두 번 나갈 수 있다(EXP-118: 요청 id 100개에 110~126건). 결과 불명 환불은 첫 요청(`payment_refund_operation.created_at`) 뒤 30일이 지나면 다시 보내지 않는다. 로그 `PayPal refund was not resent`가 남고 job은 창 끝에 `NEEDS_REVIEW`가 된다. 이 job은 requeue해도 PayPal을 부르지 않는다. PayPal 대시보드에서 그 capture의 환불 내역을 확인해 결제 담당에게 넘긴다. 그다음 `POST /api/internal/payment/refunds/{refundOperationId}/resolve-expired`로 닫는다(ADR-0115 2절). 환불을 찾았으면 `{"outcome":"COMPLETED","providerRefundId":"<PayPal refund id>"}`, 없으면 `{"outcome":"FAILED","providerRefundNotFound":true}`. 지급 운영자 경계(계정 JWT, `payout_operator_account`, MFA 세션)를 쓰고 `atlas.settlement.payout.operator.enabled`로 켜진다. 완료는 기존 환불 분개를, 실패는 정산 예약 해제와 주문 환불 실패를 남기고 복구 job을 `COMPLETED`로 닫는다. 감사 행 `PAYMENT_REFUND_RESOLVED_BY_OPERATOR`. 30일이 안 됐거나 끝난 작업, 이미 다른 환불·provider 발 환불에 쓰인 refund id는 409, 증거가 없거나 결과와 어긋나면 400. 작업 id는 위 `needs-review` 목록에서 찾는다.
- Operator API는 기본 비활성화(`ATLAS_PAYMENT_RECOVERY_OPERATOR_ENABLED=false`)입니다. 활성화 시 별도 Basic-auth 사용자와 32자 이상의 password가 필요하며, 인증정보는 secret manager/environment에서만 공급합니다.
- PayPal 호출 동시 상한(옵트인): `ATLAS_PAYPAL_BULKHEAD_MAX_CONCURRENT_CALLS`(기본 `0` = 상한 없음). 켜면 서블릿 요청 스레드가 PayPal 응답을 기다리며 동시에 묶일 수 있는 호출 수를 제한하고, 넘는 호출은 기다리지 않고 PayPal에 보내기 전에 거절한다(결제 상태는 `UNKNOWN`, 응답 503, 같은 요청으로 재시도). 복구 worker의 호출은 세지도 거절하지도 않는다. Tomcat 최대 스레드(40)보다 작은 값(20~30)을 쓴다. 거절 수는 Micrometer 계수기 `atlas.payment.paypal.bulkhead.rejected`. 근거와 재검토 조건: [ADR-0098](02-decisions/adr/ADR-0098-paypal-call-bulkhead-opt-in.md), [EXP-108](03-experiments/EXP-108-dependency-slowness-thread-saturation.md).
- 위치 서비스 호출 동시 상한(옵트인): `ATLAS_ORDER_INVENTORY_RESERVATION_BULKHEAD_MAX_CONCURRENT_CALLS`(`atlas.order-inventory-reservation.bulkhead.max-concurrent-calls`, 기본 `0` = 상한 없음). 켜면 서블릿 요청 스레드가 위치 서비스 응답을 기다리며 동시에 묶일 수 있는 호출 수를 제한하고, 넘는 호출은 기다리지 않고 위치 서비스에 보내기 전에 `RETRYABLE_UNKNOWN`(`INVENTORY_BUSY`)으로 거절한다(시간 초과와 같은 경로로 같은 멱등 키 재시도로 수렴). 복구 worker의 호출은 세지도 거절하지도 않는다. 값은 `평상시 도착률 × 평균 지연의 1.5배` 이상, Tomcat 최대 스레드(40)보다 작게 둔다. 거절 수는 Micrometer 계수기 `atlas.inventory.location.bulkhead.rejected`. 근거와 재검토 조건: [ADR-0099](02-decisions/adr/ADR-0099-location-call-bulkhead-opt-in.md), [EXP-109](03-experiments/EXP-109-resilience-reapproach.md).
- Prometheus metric prefix: `atlas.payment.recovery.*` (status별 backlog, stage별 `work_stage`+`status` backlog와 `oldest_due_age_seconds`, operation별 claim/retry/failure/completion, `operation_type`+`work_stage` 처리 duration). `work_stage=APPLY`의 pending count/age가 provider 결과 확정 후 owner 반영까지의 지연을 나타냅니다. `UNKNOWN` 또는 `NEEDS_REVIEW`를 성공/실패로 수동 간주하지 않습니다. 승인 대기 재개는 `atlas.payment.recovery.approval.resumed`로 관측합니다.
- PayPal 쪽에서 시작된 사건(ADR-0111, V16 `payment_provider_adjustment`): 대시보드 환불과 capture 역전은 웹훅과 같은 트랜잭션에서 판매자 원장을 차감하고 `status='POSTED'`가 된다. capture 거절, 여러 판매자 checkout의 환불, capture 남은 금액을 넘는 환불은 돈을 움직이지 않고 `status='REVIEW'`(사유 `review_reason`)로 남는다. 검토 대기열은 `SELECT * FROM payment_provider_adjustment WHERE status = 'REVIEW' ORDER BY updated_at`로 본다. 판매자에게서 뺄 금액을 운영자가 정하면 원장 정정 절차(아래 break-glass)로 남긴다. 우리 operation과 capture 모두 짝이 없는 환불·역전은 예전처럼 웹훅 재시도 뒤 dead letter로 간다.
- 분쟁(ADR-0115 1절, V18): 우리 capture의 분쟁은 진행 중 `status='HOLD'`(`amount_won` = 보류 원화)다. 송금 worker는 그 판매자의 지급 가능액(미확정 지급·환불 예약 차감) + 보류금이 진행 중 분쟁 원화보다 작으면 송금을 미룬다(`last_error_code = 'OPEN_DISPUTE'`, 지표 `payout.dispatch.outcomes{result=held}`). 해결 사건의 결과가 `RESOLVED_BUYER_FAVOUR`면 돌려준 금액(이미 넣은 capture 역전을 뺀 값)을 환불 분개로 차감하고 `POSTED`, 판매자 승소·PayPal 보호(`RESOLVED_WITH_PAYOUT`)·구매자 취소는 `CLOSED`다. 결과 코드가 없거나 `ACCEPTED`면 `REVIEW`(`DISPUTE_OUTCOME_UNKNOWN`), 패소인데 금액을 못 읽으면 `DISPUTE_LOSS_AMOUNT_UNKNOWN`, 차감한 분쟁 뒤 같은 capture 역전은 `DISPUTE_ALREADY_DEBITED`로 검토에 남는다. 진행 중 분쟁 보기: `SELECT * FROM payment_provider_adjustment WHERE status = 'HOLD'`. 분쟁으로 보류된 지급의 재확인 간격과 나이 한도는 아래 "보류된 지급"(ADR-0118)을 본다.
- 차지백 재입금(ADR-0116, V19): 역전(`PAYMENT.CAPTURE.REVERSED`)으로 판매자 몫이 빠진 capture의 분쟁이 판매자 몫을 남기는 결과(`RESOLVED_SELLER_FAVOUR`·`RESOLVED_WITH_PAYOUT`·`CANCELED_BY_BUYER`·`DENIED`)로 끝나면 분쟁 행이 `REVIEW`(`REVERSAL_CREDIT_BACK_CHECK`)가 된다. PayPal REST 웹훅에는 역전 취소 사건이 없으므로 돈은 자동으로 돌아오지 않는다. 운영자는 PayPal 거래 내역에서 그 capture의 돌아온 돈(역전 취소) 거래를 찾고, 같은 결제 시도의 역전 행 id(`SELECT adjustment_id, amount_won FROM payment_provider_adjustment WHERE attempt_id = <분쟁 행의 attempt_id> AND kind = 'REVERSAL' AND status = 'POSTED'`)로 `POST /api/internal/payment/provider-adjustments/{역전 adjustment_id}/credit-back` 본문 `{"providerTransactionId":"<그 거래 id>"}`를 부른다. 지급 운영자 경계(계정 JWT, `payout_operator_account`, MFA 세션)와 `atlas.settlement.payout.operator.enabled`를 쓴다. 역전 분개를 반대 방향으로 옮긴 재입금 분개(`settlement_journal.source_credit_back_id`)가 남고, 판매자 정산서에 `CREDIT_BACK` 행, 감사 행 `PAYMENT_REVERSAL_CREDITED_BACK_BY_OPERATOR`가 생기며, 되돌리지 않은 역전이 남지 않으면 검토 행이 `CLOSED`가 된다. 같은 거래 id 재요청은 같은 결과, 다른 역전에 쓴 거래 id·이미 되돌린 역전·원장에 들어가지 않은 역전은 409다. 역전 전액만 받는다. 일부만 돌아왔거나 돈이 돌아오지 않았으면 검토 행을 그대로 두고 아래 원장 정정 절차로 남긴다.
- 송금 worker 분쟁 보류 판정 비용(ADR-0116 3절): 지급 한 건마다 진행 중 분쟁을 한 번 읽고 주인 판매자를 한 문장으로 거른다. 진행 중 분쟁 10,000건에서 판정 전체 7문장, 분쟁 읽기 한 문장 14~29 ms(합성 데이터, 부하 오염). 진행 중 분쟁 수는 위 `HOLD` 질의로 보고, 10,000건을 넘으면 ADR-0116 재검토 조건을 따른다.
- 자세한 단계·crash window·검증은 [ADR-0046](02-decisions/adr/ADR-0046-order-payment-transactional-outbox.md)에 정리했습니다.

## 결제 DB 복제 (C4, ADR-0106)

결제 시도·복구 job·원장이 있는 DB는 동기 정족수 복제를 전제로 한다(`✓ 결정(가정)`, [ADR-0106](02-decisions/adr/ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md), 측정은 [EXP-117](03-experiments/EXP-117-distributed-upgrade-candidates-reproduction.md) C4 절).

- 구성: standby 2대(`s1`, `s2`), primary에 `synchronous_standby_names = 'ANY 1 (s1, s2)'`, `synchronous_commit = on`. standby 1대가 끊겨도 쓰기는 계속되고, 커밋은 남은 1대가 받은 뒤 확인된다. 커밋 지연은 비동기의 약 1.2~1.9배였다(로컬 컨테이너, 같은 세션 3라운드).
- 단일 노드 개발 구성은 복제 없이(비동기와 같은 내구성) 돈다. 이 구성에서는 primary 디스크를 잃으면 마지막 백업 이후 커밋이 사라진다.
- 금지: `wait_event = 'SyncRep'`으로 기다리는 세션을 `pg_cancel_backend`·`pg_terminate_backend`로 끊지 않는다. 취소된 커밋은 클라이언트에 성공과 경고(`The transaction has already committed locally, but might not have been replicated`)로 돌아오지만 failover 뒤 사라진다(3/3회). `statement_timeout`은 이 대기를 끝내지 않는다. 앱의 JDBC 질의 시간 제한(`setQueryTimeout`, `spring.jdbc.template.query-timeout`, `@Transactional(timeout)`)은 같은 취소를 만들므로 두지 않는다(`SyncReplicationCancelGuardTest`).
- 경보: `SELECT count(*) FROM pg_stat_activity WHERE wait_event = 'SyncRep' AND now() - query_start > interval '5 seconds'`가 0보다 크면 standby 상태부터 본다(`pg_stat_replication.sync_state`). standby가 2대 모두 끊기면 쓰기가 멈추고 앱 연결 풀(10개)이 그대로 묶인다. 이때는 standby를 살리거나, 손실 위험을 받아들이고 `synchronous_standby_names`를 비우는 결정을 기록한 뒤 바꾼다.
- 재검토: 위 경보가 주 1회 이상, standby 1대만 남은 상태가 1시간을 넘김, 커밋 지연이 결제 지연 목표를 깨뜨림.

## 원장 무결성·런타임 역할·백업과 복원 (EXP-111)

원장 테이블(`settlement_journal`, `settlement_entry`, `settlement_seller_allocation`)은 DB가 지킵니다. 측정과 한계는 [EXP-111](03-experiments/EXP-111-ledger-integrity-durability.md), 결정과 재검토 조건은 [ADR-0100](02-decisions/adr/ADR-0100-settlement-ledger-guards.md)입니다.

### 가드 (마이그레이션 V7, 항상 켜짐)

- 추가 전용: 세 테이블의 `UPDATE`·`DELETE`·`TRUNCATE`를 트리거가 거절합니다(`settlement_ledger_is_append-only`). 슈퍼유저·소유 계정도 같은 거절을 받습니다. 우회는 `ALTER TABLE ... DISABLE TRIGGER`(소유자)와 `session_replication_role = replica`(슈퍼유저)뿐이고 둘 다 일부러 해야 하는 문장입니다.
- 균형: 분개를 넣은 트랜잭션은 commit 때 항목이 한 건 이상이고 차변 합 = 대변 합이어야 합니다(`settlement_journal_unbalanced`, SQLSTATE 23000). 분개와 항목은 **같은 트랜잭션**에서 넣어야 합니다. 서비스 흐름(`recordCapture`·`recordCheckoutCapture`·`recordRefund`·지급 확정)은 이미 그렇게 합니다. 시험이나 수동 SQL이 분개만 먼저 commit하면 거절됩니다.
- 기존 행은 검사하지 않습니다. 가드를 켜기 전 데이터는 아래 불변식 점검으로 확인합니다.

### 기존 데이터베이스에 적용하는 순서

1. 백업: `pg_dump -Fc`(아래 백업 절)로 덤프를 만들고 복원이 되는 것까지 확인합니다.
2. 사전 점검: `psql -At -f atlas-settlement/src/main/resources/ledger-audit/ledger-audit.sql`을 돌려 모든 `violations`가 0인지 봅니다(읽기 전용). 0이 아니면 가드를 켜기 전에 위반을 정정합니다(아래 정정 절차). 위반이 있는 채로 V7을 적용해도 마이그레이션은 성공하지만(기존 행은 검사하지 않음) 그 행은 추가 전용에 막혀 앱이 고칠 수 없습니다.
3. 적용: 새 이미지를 기동하면 Flyway가 V7을 적용합니다. `CREATE TRIGGER`는 세 테이블에 `SHARE ROW EXCLUSIVE` 잠금을 잠깐 잡아 그동안 쓰기가 기다립니다(조회는 막지 않음). 행을 읽지 않으므로 시간은 원장 크기와 무관합니다.
4. 확인: `SELECT tgname, tgenabled FROM pg_trigger WHERE tgrelid IN ('settlement_journal'::regclass, 'settlement_entry'::regclass, 'settlement_seller_allocation'::regclass) AND NOT tgisinternal;`가 8개를 `O`(켜짐)로 보여 줍니다.
5. 롤백: `psql -v ON_ERROR_STOP=1 -1 -f scripts/db/rollback/V7__undo_settlement_ledger_guards.sql`. 트리거와 함수만 지우고 데이터는 건드리지 않습니다. 앱을 V7 이전 이미지로 되돌리는 경우 이 스크립트를 먼저 돌립니다(Flyway 11의 기본 `ignoreMigrationPatterns=*:future`가 로컬에 없는 더 높은 버전의 적용 이력을 경고로만 넘깁니다. 이 저장소는 그 값을 바꾸지 않습니다). 같은 이미지를 다시 적용하려면 스크립트 마지막 줄이 `flyway_schema_history`의 V7 행을 지웁니다.

### 원장 정정 (break-glass)

잘못된 항목은 앱이 고치지 못합니다. 소유 계정이 **한 트랜잭션**에서 트리거를 끄고 고친 뒤 켭니다. 한 트랜잭션이라 다른 세션은 꺼진 상태를 볼 수 없고, `DISABLE TRIGGER`가 잡는 `SHARE ROW EXCLUSIVE` 잠금이 commit까지 쓰기를 막으므로 짧게 끝냅니다.

```sql
BEGIN;
ALTER TABLE settlement_entry   DISABLE TRIGGER settlement_entry_append_only;
ALTER TABLE settlement_journal DISABLE TRIGGER settlement_journal_append_only;
-- 정정: 분개당 차변 합 = 대변 합이 되게 항목과 분개의 수수료·보류 스냅샷을 함께 고친다.
UPDATE settlement_entry SET amount_won = 7500 WHERE journal_id = '<journal-id>' AND account_code = 'SELLER_PAYABLE';
ALTER TABLE settlement_journal ENABLE TRIGGER settlement_journal_append_only;
ALTER TABLE settlement_entry   ENABLE TRIGGER settlement_entry_append_only;
COMMIT;
```

정정 전후에 `ledger-audit.sql`을 돌려 위반이 사라졌는지 봅니다. 정정한 사람, 사유, 분개 ID와 전후 금액을 별도 감사 기록에 남깁니다(DB는 정정 이력을 남기지 않습니다). 같은 위반이 반복되면 정정이 아니라 원인(코드 결함)이 문제이므로 ADR-0100의 재검토 조건을 봅니다. 역분개 분개(반대 방향 항목을 새 분개로 기록)는 현재 스키마가 허용하지 않습니다(`PLATFORM_FEE`는 `CREDIT`만 허용하고 분개 종류는 네 가지로 고정).

### 불변식 점검 (옵트인, 기본 꺼짐)

`atlas-settlement/src/main/resources/ledger-audit/ledger-audit.sql`이 읽기 전용 점검 9개를 한 곳에 둡니다(분개 균형, 판매자별 균형, 항목 없는 분개, 분개 없는 항목, capture 수수료·보류 스냅샷, 환불 청산액, 환불 예약과 분개, checkout 할당, 지급 분개와 지급 행). 정상이면 모든 `violations`가 0입니다. 같은 파일을 앱(`SettlementLedgerAuditRepository`)과 운영자가 씁니다.

- 켜기: `ATLAS_SETTLEMENT_LEDGER_AUDIT_ENABLED=true`(기본 `false`). `ATLAS_SETTLEMENT_LEDGER_AUDIT_POLL_INTERVAL`(기본 `PT1H`), `ATLAS_SETTLEMENT_LEDGER_AUDIT_INITIAL_DELAY`(기본 `PT1M`).
- 지표: `settlement_ledger_audit_violations{check}`(점검별 건수), `settlement_ledger_audit_lastrunepochseconds`, 실패 계수기 `settlement_ledger_audit_refreshfailures_total`. 알림 예: `max(settlement_ledger_audit_violations) > 0`, `time() - settlement_ledger_audit_lastrunepochseconds > 7200`.
- 비용: 원장 전체를 읽는 질의라 데이터소스의 `statement_timeout`(기본 URL 30 s)이 적용되고, replica마다 각자 돕니다(읽기 전용). 켜기 전에 운영 크기에서 `psql -f`로 시간을 재고 주기를 정합니다(EXP-111에 합성 원장 크기별 시간).

### 런타임 역할 분리 (옵트인)

앱이 침해돼도 원장을 고치지 못하게 하려면 소유 계정(Flyway)과 런타임 계정을 나눕니다. `scripts/db/runtime-role.sql`이 멱등으로 런타임 역할을 만들고 권한을 줍니다. 런타임 역할은 DML은 받지만 원장 세 테이블의 `UPDATE`·`DELETE`, 모든 테이블의 `TRUNCATE`, Flyway 이력, DDL, 트리거 비활성화, `session_replication_role`은 받지 못합니다.

```bash
# 1) 소유 계정으로 역할 생성(마이그레이션 전, 한 번)
psql -v ON_ERROR_STOP=1 -v runtime_role=atlas_runtime -v runtime_password="$ATLAS_RUNTIME_DB_PASSWORD" \
     -h <host> -U atlas -d atlas -f scripts/db/runtime-role.sql
# 2) 앱 기동: 런타임 데이터소스는 atlas_runtime, Flyway는 소유 계정(데이터소스 URL의 statement_timeout을 물려받지 않음)
ATLAS_DB_USER=atlas_runtime ATLAS_DB_PASSWORD=...  \
SPRING_FLYWAY_URL=jdbc:postgresql://<host>:5432/atlas SPRING_FLYWAY_USER=atlas SPRING_FLYWAY_PASSWORD=... <앱 실행>
# 3) 첫 기동(마이그레이션) 뒤 같은 스크립트를 한 번 더: 원장 회수를 적용한다. 새 마이그레이션이 만든 테이블은 기본 권한으로 DML이 자동 부여된다.
```

- `SPRING_FLYWAY_URL`/`USER`/`PASSWORD`는 함께 줍니다. URL을 생략하고 `USER`만 주면 Spring Boot가 데이터소스 URL(`statement_timeout` 옵션 포함)을 그대로 씁니다. Boot는 URL이 null이 아니면 Flyway 전용 연결을 만들기 때문에 `application.yml`에는 빈 기본값을 두지 않았습니다.
- compose: `app` 서비스 `environment`에 위 변수를 추가하고(`ATLAS_DB_USER=atlas_runtime`), `postgres` 컨테이너에서 `docker compose exec -T postgres psql ... < scripts/db/runtime-role.sql`을 1)과 3)에 돌립니다.
- Testcontainers: `SettlementLedgerRoleSeparationIntegrationTest`가 같은 구성입니다(컨테이너에 스크립트를 복사해 `psql`로 실행, `spring.flyway.*`로 소유 계정 지정).
- 새 추가 전용 테이블을 만들면 스크립트의 `REVOKE UPDATE, DELETE` 목록에 넣고 다시 실행합니다.
- 비밀번호 교체: 스크립트는 역할이 이미 있으면 비밀번호를 바꾸지 않습니다. `ALTER ROLE atlas_runtime PASSWORD '<새 비밀번호>'`로 바꾸고 앱 환경 변수를 같이 바꿉니다.
- 되돌리기: 앱의 `ATLAS_DB_USER`/`PASSWORD`를 소유 계정으로 되돌리고 `SPRING_FLYWAY_*`를 지운 뒤 `DROP OWNED BY atlas_runtime; DROP ROLE atlas_runtime;`을 실행합니다(역할이 가진 권한만 지워지고 데이터는 그대로입니다).

### 백업과 복원

방식별로 주장할 수 있는 목표(EXP-111 측정, 로컬 단일 호스트)는 ADR-0100의 표를 봅니다. 요약: `pg_dump`는 RPO가 덤프 주기(예: 24 h)이고, WAL 아카이브 PITR은 RPO가 `archive_timeout`(훈련에서 60 s)입니다.

```bash
# 논리 백업과 복원 (복원 후 반드시 불변식 점검)
pg_dump -Fc -h <host> -U atlas -d atlas -f atlas.dump
createdb -U atlas atlas_restored && pg_restore -U atlas -d atlas_restored -j 4 --no-owner atlas.dump
psql -At -U atlas -d atlas_restored -f atlas-settlement/src/main/resources/ledger-audit/ledger-audit.sql

# WAL 아카이브 + 시점 복구 (서버 설정)
#   archive_mode=on, archive_command='test ! -f /archive/%f && cp %p /archive/%f', archive_timeout=60
pg_basebackup -D /base/data -Fp -X stream -c fast -U atlas
# 복원: 베이스 백업 복사본에 recovery.signal을 만들고 postgresql.auto.conf에
#   restore_command = 'cp /archive/%f %p'
#   recovery_target_time = '<사고 직전 시각>'   recovery_target_action = 'promote'
```

### 시점 복구(PITR) 뒤 PayPal 대조 (제안 절차, 실제 PayPal과는 대조하지 않았음)

복원 시각 T 이후 PayPal에서 일어난 일은 복원된 DB가 모릅니다. **복원 직후 워커를 모두 끈 채로** 시작하고(`ATLAS_PAYMENT_RECOVERY_WORKER_ENABLED=false`, `ATLAS_PAYPAL_PAYOUT_WORKER_ENABLED=false`, webhook 재시도 worker 끔) 아래를 끝낸 뒤 켭니다.

1. 불변식 점검(`ledger-audit.sql`)이 전부 0인지 확인합니다.
2. T 이후에 만들어진 결제·환불·지급은 DB에 행이 없습니다. PayPal에서 T 이후 구간을 대조합니다.
   - 캡처·환불: PayPal Balance report를 올려 대사합니다(위 "PayPal Balance report 대사"). DB에 없는 캡처·환불은 `UNMATCHED`로 나옵니다. 구매자가 청구됐으나 주문이 없는 경우이므로 환불 또는 수동 반영을 결정합니다.
   - 지급: Balance report는 지급 결과를 증명하지 못합니다(`NOT_VERIFIED_FROM_PAYPAL_REPORT_ALONE`). PayPal 지급 내역에서 T 이후 배치를 모두 열어 복원된 `settlement_payout`/`settlement_payout_dispatch_outbox`와 `sender_batch_id`로 맞춥니다. 복원 DB에 없는 지급은 이미 판매자에게 나간 돈이므로 해당 판매자의 지급 가능 잔액이 부풀어 있습니다. 워커를 켜기 전에 수동 해결 절차로 기록하거나 잔액을 정정합니다.
3. T 이전에 시작해 T 이후 완료된 건은 복원 DB에서 `payment_recovery_job`이 `PENDING`/`WAITING_FOR_BUYER`, `payment_attempt`이 `UNKNOWN`/`CAPTURE_PENDING`, `settlement_payout`이 `DISPATCHING`/`SENT`/`UNKNOWN`으로 보입니다. 이는 기존 복구 흐름이 저장된 요청 ID로 PayPal에 상태를 물어 수렴시키는 상태입니다. 워커를 켜면 수렴하지만, 켜기 전에 지급 대기 건(`DISPATCHING`, `SENT`)의 PayPal 쪽 상태를 사람이 한 번 확인합니다.
4. 결과(건수와 판단)를 감사 기록에 남깁니다.

## 주문 재고 recovery 운영

분산 inventory feature가 활성화된 환경에서는 예약 workflow, checkout 확정, 환불 재입고를 세 worker가 각각 bounded poll한다. 세 worker는 poll 간격(`atlas.order-inventory-reservation.recovery.poll-interval`, 기본 `PT1S`)과 batch 크기(`recovery.batch-size`, 기본 100)를 공유하며 `ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_POLL_INTERVAL`, `ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_BATCH_SIZE`로 조정한다. 이 값을 worker별로 따로 바꾼 실험이 없어 개별 설정은 두지 않았다. 기능은 기본 비활성화(`ATLAS_ORDER_INVENTORY_RESERVATION_ENABLED=false`)이고, worker만 끄려면 `recovery.worker-enabled=false`(기본 `true`)로 설정한다.

> 이 섹션의 설정 키는 Spring 규칙대로 환경 변수로 덮어쓸 수 있다. `.`과 `-`를 `_`로 바꾸고 대문자로 쓴다. 예를 들어 `atlas.order-inventory-reservation.recovery.lease-duration`은 `ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_LEASE_DURATION`이 된다. 그래서 `application.yml`에는 비밀값과 배포마다 달라지는 주소만 `${ENV}`로 두고, 나머지는 기본값을 그대로 적었다.

- `atlas.order.inventory.recovery.polls{stage,result}`와 `atlas.order.inventory.recovery.duration{stage}`는 stage별 poll 성공·실패와 처리 시간을 나타낸다.
- `atlas.order.inventory.recovery.oldest_due_age_seconds{stage}`는 reservation/restock의 due 대기 시간을, `atlas.order.inventory.recovery.oldest_pending_age_seconds{stage="checkout-finalization",state}`는 remote reservation checkout의 대기 연령을 나타낸다. 취소 대기는 재시도마다 갱신되는 `updated_at` 대신 최초 `CANCEL_PENDING` 요청 시각을 사용한다.
- V73 index는 예약 pending bounded poll의 `(state, created_at, checkout_id)` 조회에 쓰인다. V74는 `CANCEL_PENDING` 최초 진입 시각을 `cancellation_requested_at`에 한 번 저장해 재시도로 age가 초기화되지 않게 하고, 기존 행은 `updated_at`으로 근사 backfill한다. `buyer_checkout_cancel_pending_age_idx`는 취소 age query용 sparse partial index다.
- [EXP-057](03-experiments/EXP-057-checkout-recovery-index.md): 합성 checkout 100,000건(`RESERVATION_PENDING` 100, `CANCEL_PENDING` 50,000, `PAID` 49,900)에서 5회 median 기준으로 예약 조회는 4.174 ms에서 0.049 ms로(78.0~85.2배), 취소 age 조회는 20.163 ms에서 19.114 ms로(5.2~12.5% 감소) 바뀌었다. 같은 호스트에서 두 번 실행한 로컬 관측이며 운영 처리량 보장이나 worker 설정 기준이 아니다.

### 예약 NEEDS_REVIEW 운영

보상 재시도를 모두 쓴 예약 workflow(`recovery.max-attempts`, 기본 8회)는 `NEEDS_REVIEW`가 된다. 원격 재고가 `CLAIMED`로 남은 건은 TTL이 풀어 주지 않으므로 아래 gauge로 먼저 본다.

| 지표 | 의미 |
|---|---|
| `atlas.order.inventory.needs_review{stage="reservation"}` | 사람이 봐야 하는 workflow 수 |
| `atlas.order.inventory.needs_review_claimed{stage="reservation"}` | 그중 원격 재고가 `CLAIMED`로 남은 수(자동으로 풀리지 않음) |

내부 API(`X-Atlas-Service-Token` header 필요, 기존 `/api/internal/order-inventory/reservations` 아래):

- `GET /needs-review?limit=50`: 오래된 순으로 조회한다. `limit` 기본값은 50이다.
- `POST /{workflowId}/release`: 보상을 다시 실행해 원격 예약을 해제한다(`CLAIMED`는 복원). 시도 횟수를 0으로 되돌리고, `NEEDS_REVIEW`가 아니면 현재 상태를 그대로 돌려줘 반복 호출해도 안전하다. 원격 재고를 풀기 때문에 주문을 계속 진행하려는 경우에는 쓰지 않는다.

## 핫 SKU admission gate (선택)

한 SKU에 요청이 몰리면 품절 요청도 order DB에 reservation workflow 행을 만들어, 승인될 수 없는 요청이 DB 쓰기와 CPU를 먼저 소모한다. 로컬 격리 측정(재고 100인 SKU 1개, 주문 1건 = SKU 1줄, 측정 20초, 단일 호스트)에서 PostgreSQL만 쓰는 기준선은 500/s까지 dropped 0으로 요청률을 따라갔다. 1,000/s에서는 completed/s가 383.0~525.0(n=3)으로 꺾였고 거절 주문당 order DB transaction은 약 5.6~5.9개였다. 이를 줄이려고 workflow를 만들기 전에 요청을 앞단에서 거절하는 선택 기능을 두었다. 측정 요약은 아래 표에, 조건과 해석 한계는 [EXP-060](03-experiments/EXP-060-hot-sku-admission-gate.md)·[EXP-062](03-experiments/EXP-062-admission-gate-paired-comparison.md)·[EXP-063](03-experiments/EXP-063-redis-gate-failopen-and-paired-rerun.md)에, 결정 근거는 [ADR-0066](02-decisions/adr/ADR-0066-redis-admission-gate.md)에 있다. gate는 거절 비용을 앞으로 옮길 뿐이며 재고 정합성의 정본은 계속 inventory-location의 조건부 UPDATE다. 기본값은 모두 비활성화다.

환경 변수 이름은 `atlas.order-inventory-reservation.admission-gate.*` 속성에서 `.`과 `-`를 `_`로 바꾸고 대문자로 쓴 것이다.

| 환경 변수 | 기본값 | 의미 |
|---|---|---|
| `ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_ENABLED` | `false` | Redis gate 활성화(`RedisStockAdmissionControl`) |
| `ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_REDIS_URI` | 없음(활성화 시 필수) | Redis 접속 URI. 인증 정보는 secret manager나 environment에서만 공급한다 |
| `ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_COMMAND_TIMEOUT` | `PT0.2S` | Redis 명령 timeout |
| `ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_STOCK_TTL` | `PT5S` | SKU별 재고 카운터 key TTL. 만료되면 location의 실제 판매 가능 수량으로 다시 채운다 |
| `ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_DECISION_TTL` | `PT10M` | 요청별 판정 key TTL. 같은 admission key의 재시도는 다시 차감하지 않는다 |
| `ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_BREAKER_COOLDOWN` | `PT2S` | Redis 오류 뒤 gate를 건너뛰는 시간 |
| `ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_PRECHECK_ENABLED` | `false` | Redis 없는 대안 활성화(`PrecheckStockAdmissionControl`) |
| `ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_PRECHECK_SOLD_OUT_TTL` | `PT1S` | precheck가 품절로 판정한 key를 기억하는 시간. `PT0S`이면 캐시를 끈다 |

- Redis 없는 대안은 workflow 행을 만들기 전에 location의 판매 가능 수량을 읽어, 요청 수량보다 적으면 거절한다. 품절로 판정한 key는 `PRECHECK_SOLD_OUT_TTL` 동안 기억하므로 그 시간에는 location을 다시 읽지 않는다. 차감하지 않는 읽기라 동시 요청은 같은 수량을 보고 통과할 수 있으며, 그 요청은 뒤의 정본 경로에서 거절된다. 이 대안은 별도 metric을 내지 않는다.
- 두 gate는 **동시에 켜지 않고** 한 가지만 선택한다. [ADR-0066](02-decisions/adr/ADR-0066-redis-admission-gate.md)은 기본 gate 후보를 precheck로, Redis gate를 location 읽기를 더 줄여야 하는 규모를 위한 옵션으로 둔다.
- **fail-open**: Redis 호출이 실패하거나 재고를 확인하지 못하면 거절하지 않고 정본 경로로 통과시킨다. 실패하면 `BREAKER_COOLDOWN` 동안 Redis를 호출하지 않고 통과시켜 요청마다 timeout을 기다리지 않는다. Redis 연결은 첫 사용 때 만들어, 기동 시점의 Redis 장애가 애플리케이션 기동을 막지 않는다. precheck 대안도 읽기에 실패하면 통과시킨다.
- Metric `atlas.order.admission.gate{result}`의 `result`는 `admitted`, `rejected`, `fail_open`이다. `fail_open`이 늘면 gate가 우회되고 있다는 신호다.

측정 요약(재고 100인 SKU 1개, 주문 1건 = SKU 1줄, location 1개, 단일 호스트, n = 구성당 반복 횟수):

| 구성 | 도착률 | n | completed/s | dropped | 근거 |
|---|---|---|---|---|---|
| gate 끈 기준선 | 1,000/s | 3 | 383.0~525.0 | 7,912~10,239 | EXP-060, 측정 20초 |
| gate 끈 기준선 | 2,000/s | 3 | 456.0~1,041.9 | 17,351~28,498 | EXP-060, 측정 20초 |
| Redis gate | 1,000/s | 2 | 991.3~992.2 | 140~152 | EXP-060, 측정 20초 |
| Redis gate | 2,000/s | 2 | 1,938.1~1,959.2 | 779~1,096 | EXP-060, 측정 20초 |
| Redis 중지, breaker 없음 | 1,000/s | 1 | 355 | 7,299 | EXP-060, 오버셀 없음 |
| Redis 중지, breaker 적용 | 1,000/s | 2 | 707~730 | 3,472~3,774 | EXP-060, 오버셀 없음 |
| precheck | 1,000/s | 6 | 중앙값 988(937~996) | 중앙값 314(95~1,826) | EXP-062, 측정 30초 |
| Redis gate | 1,000/s | 6 | 중앙값 996(982~999) | 중앙값 60(3~448) | EXP-062, 측정 30초 |
| precheck | 2,000/s | 3 | 중앙값 1,964(1,956~1,974) | 중앙값 1,023(727~1,274) | EXP-062, 측정 30초 |
| Redis gate | 2,000/s | 3 | 중앙값 1,683(1,501~1,944) | 중앙값 9,384(1,550~14,864) | EXP-062, 측정 30초, `fail_open` 2회 동반 |
| precheck(보강 jar) | 2,000/s | 4 | 중앙값 1,974(1,965~1,982) | 중앙값 746(497~998) | EXP-063, 측정 30초 |
| Redis gate(보강 jar) | 2,000/s | 4 | 중앙값 1,964(1,931~1,979) | 중앙값 998(510~1,989) | EXP-063, 측정 30초, `fail_open` 0회 |

- 기준선과 gate 실행은 세션이 달라 퍼센트 개선이나 절대 처리량을 근거로 쓰지 않는다. 기준선의 1,000/s 반복 범위 자체가 383.0~525.0이다. 방어 가능한 결론은 "거절 주문이 durable 쓰기를 만든다"와 "그 쓰기를 없애면 포화 지점이 크게 밀린다"는 자릿수 수준이다.
- 같은 세션 교차 비교(EXP-062·063)에서 precheck와 Redis gate의 처리량은 1,000/s와 보강 jar의 2,000/s에서 run 간 잡음(A/A 대조 4.2%) 안이었다. EXP-062의 Redis 팔 2회(1,501/s, 1,683/s)는 `fail_open`을 동반했으나, 보강 jar에서는 13회 모두 `fail_open` 0회라 재현하지 못했다(원인은 확정하지 못했다).
- EXP-062·063은 Apple M3 Pro, Colima VM 8 vCPU에서 컨테이너 CPU 한도 합이 vCPU를 넘는 과할당 조건이다. 모든 구성요소가 한 호스트에 있다.

재현에는 Docker, JDK 25, `python3`가 필요하고 두 JAR을 먼저 만들어야 한다(compose가 `build/libs`의 JAR을 bind mount한다). 스크립트는 격리된 임시 container/network만 쓰며 종료 시 정리한다. 결과는 git-ignore된 `.local/` 아래에만 쓰므로 저장소에서 원본 결과를 내려받을 수는 없다.

```sh
./gradlew --no-daemon :atlas-inventory-location:bootJar :atlas-application:bootJar
# gate를 끈 기준선. 도착률마다 새 compose 프로젝트를 만든다.
load-tests/run-hot-sku-coordinator.sh
# 도착률과 재고를 지정한다.
RATES="500 1000" STOCK=100 load-tests/run-hot-sku-coordinator.sh
# Redis 없는 대안(GATE=precheck)과 Redis gate(GATE=redis). 아래는 EXP-062·063의 2,000/s 조건이다(EXP-063은 K6_CPUS=2를 추가로 지정했다).
GATE=precheck RATES=2000 DURATION=30s LOCATION_CPUS=2 load-tests/run-hot-sku-coordinator.sh
GATE=redis RATES=2000 DURATION=30s LOCATION_CPUS=2 load-tests/run-hot-sku-coordinator.sh
# Redis 장애 주입. GATE=redis에서만 허용되며 측정 시작 <초> 뒤 Redis container를 중지한다.
GATE=redis REDIS_KILL_AFTER=<초> load-tests/run-hot-sku-coordinator.sh
```

| 변수 | 기본값 | 의미 |
|---|---|---|
| `RATES` | `100 300 500 1000 2000` | 도착률(주문/초) 목록. 공백으로 구분하며 값마다 새 compose 스택을 만든다 |
| `DURATION` | `20s` | 측정 구간. `<초>s` 형식만 받는다 |
| `STOCK` | `100` | 시드할 SKU 재고 |
| `GATE` | `off` | `off`, `redis`, `precheck` 중 하나 |
| `REDIS_KILL_AFTER` | 없음 | 측정 시작 뒤 Redis를 중지할 시점(정수 초). `GATE=redis`에서만 허용한다 |
| `K6_CPUS` | `1` | k6 container CPU 한도 |
| `LOCATION_CPUS` | `1` | inventory-location container CPU 한도 |
| `APP_POOL_SIZE` | `10` | 애플리케이션 Hikari 최대 pool 크기(`SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE`) |
| `ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_COMMAND_TIMEOUT`, `ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_BREAKER_COOLDOWN` | 설정하지 않으면 애플리케이션 기본값(`PT0.2S`, `PT2S`) | 환경에 설정하면 Redis gate에 그대로 전달한다 |
| `OUT` | `.local/hot-sku-coordinator/<timestamp>` | 결과 디렉터리 |

위 결과는 모두 **단일 호스트 탐색적 측정**이며 운영 처리량·SLO·용량 보장이 아니다. Redis 지연·장애 격리는 같은 호스트 안 container 사이의 조건에서만 관찰했다.

## 재고가 적은 핫 SKU admission queue (선택)

판매자가 SKU를 hot으로 표시하면 일반 상점 장바구니 checkout도 Campaign과 같은 Seller-SKU FIFO queue·checkout slot을 쓴다. 새 인프라나 새 환경 변수는 없고, K(`max-active-checkouts`)와 ticket TTL은 기존 `atlas.admission.*` 값을 그대로 쓴다([ADR-0124](02-decisions/adr/ADR-0124-hot-sku-admission-queue-and-waiting-ux.md), [EXP-138](03-experiments/EXP-138-hot-sku-admission-queue-and-waiting-ux.md)).

1. 판매자는 기존 정책을 먼저 설정하고 hot을 켠다.

```sh
curl -X PUT "$BASE/api/sellers/$SELLER_ID/skus/$SKU_ID/admission-policy" \
  -H 'Content-Type: application/json' -d '{"maxActiveCheckouts":10}'
curl -X PUT "$BASE/api/sellers/$SELLER_ID/skus/$SKU_ID/admission-policy/hot" \
  -H 'Content-Type: application/json' -d '{"hotSku":true}'
```

1. 구매자는 Seller-SKU queue에 들어간다. `Idempotency-Key`는 같은 구매자·SKU에서 재시도에 같은 ticket을 돌려준다.

```sh
curl -X POST "$BASE/api/skus/$SELLER_ID/$SKU_ID/queue-tickets" \
  -H "Authorization: Bearer $BUYER_TOKEN" -H "Idempotency-Key: $KEY" \
  -H 'Content-Type: application/json' -d '{"buyerRef":"'"$BUYER_REF"'"}'
```

응답은 `ticketId`, `status`, `position`, `waitingAhead`, `estimatedWaitSeconds`, `retryAfterSeconds`다. `estimatedWaitSeconds`는 `ceil(position / K) × TTL` 상한이지 확정 시간이 아니다.

1. `GET /api/skus/{sellerId}/{skuId}/queue-tickets/{ticketId}`로 상태를 확인한다. `retryAfterSeconds`보다 자주 조회하지 않는다. 조회는 상태를 바꾸지 않는다.
1. 장바구니 checkout에 ticket을 넘긴다. `X-Atlas-Queue-Ticket` header가 없으면 `429 QUEUE_REQUIRED`, 아직 대기 중이면 `429 QUEUE_WAITING`(위치·`Retry-After`), slot을 쥐었으면 진행한다.

```sh
curl -X POST "$BASE/api/buyers/$BUYER_REF/cart/checkout" \
  -H "Idempotency-Key: $CHECKOUT_KEY" -H "X-Atlas-Queue-Ticket: $TICKET_ID" \
  -H 'Content-Type: application/json' -d '{}'
```

- TTL 안에 승격될 수 없는 join은 ticket을 만들지 않고 `429 QUEUE_FULL`과 `Retry-After: TTL`을 돌려준다. 대기 ticket은 K개까지만 발급되므로 50,000명이 와도 50,000개 ticket·폴러를 만들지 않는다.
- 한 장바구니에 hot SKU가 둘 이상이면 400이다. checkout이 실패하면 ticket 상태 변경도 같은 트랜잭션에서 롤백돼 slot을 잃지 않는다.
- hot을 끄면 새 join만 막고, 이미 발급된 ticket은 TTL까지 checkout에 쓸 수 있다.

## 이벤트 로그와 Kafka relay (선택)

예약 workflow의 상태 전이는 baseline(`V1__baseline.sql`)의 trigger가 `order_inventory_event`에 남긴다. 외부 consumer가 필요할 때만 relay를 켠다([ADR-0067](02-decisions/adr/ADR-0067-event-log-kafka-relay.md)). 환경 변수 이름은 `atlas.order-inventory-reservation.event-relay.*` 속성에서 위와 같은 규칙으로 만든다.

| 환경 변수 | 기본값 | 의미 |
|---|---|---|
| `ATLAS_ORDER_INVENTORY_RESERVATION_EVENT_RELAY_ENABLED` | `false` | relay 활성화 |
| `ATLAS_ORDER_INVENTORY_RESERVATION_EVENT_RELAY_BOOTSTRAP_SERVERS` | `localhost:9092` | Kafka 주소 |
| `ATLAS_ORDER_INVENTORY_RESERVATION_EVENT_RELAY_TOPIC` | `atlas.order-inventory.events` | Kafka 토픽 |
| `ATLAS_ORDER_INVENTORY_RESERVATION_EVENT_RELAY_BATCH_SIZE` | `100` | 한 번에 보내는 이벤트 수. 전송이 실패하면 같은 묶음을 다시 보내므로 broker가 멈춘 구간의 중복 상한이다([ADR-0082](02-decisions/adr/ADR-0082-relay-batch-size-and-producer-log.md)) |
| `ATLAS_ORDER_INVENTORY_RESERVATION_EVENT_RELAY_POLL_INTERVAL` | `PT0.2S` | relay poll 간격 |
| `ATLAS_ORDER_INVENTORY_RESERVATION_EVENT_RELAY_SEND_TIMEOUT` | `PT10S` | 한 묶음 전송의 한도(1초 이상 5분 이하). 넘기면 cursor를 옮기지 않고 같은 묶음을 다시 보낸다 |
| `ATLAS_ORDER_INVENTORY_RESERVATION_EVENT_RELAY_LEASE_DURATION` | `PT30S` | relay 단일 실행 lease. `SEND_TIMEOUT`의 두 배보다 5초 이상 길어야 한다(묶음이 덩어리로 나뉘어 순서대로 전송되므로 최악 소요가 `SEND_TIMEOUT`의 두 배다, [ADR-0086](02-decisions/adr/ADR-0086-relay-chunked-send-for-first-delivery-order.md)) |

DB 안 consumer는 `tx_id < pg_snapshot_xmin(pg_current_snapshot())` 아래만 읽는 cursor를 쓴다. 장기 트랜잭션이 consumer를 멈추게 하는지는 `atlas.order.inventory.event.relay.stalled_seconds`로 보고, relay 진행은 `atlas.order.inventory.event.relay.lag_events`·`published`·`failed`로 본다. 정확성은 `load-tests/event-log-gap-check.sh`로 확인한다. 쓰기 8개가 400건씩 총 3,200건을 쓴 1회 실행에서 현행 방식(`event_seq > cursor`)은 1,013건을 놓쳤고 xmin 안전 방식은 0건을 놓쳤다([EXP-061](03-experiments/EXP-061-event-log-fanout-and-replay.md)).

측정은 아래 스크립트로 재현한다. 결과는 git-ignore된 `.local/` 아래에만 쓴다.

```sh
# 이벤트 로그 fan-out·replay. 기본값은 RATE=500, DURATION=60(초 단위 정수), CONSUMERS=3, BATCH=500, POLL_MS=200이다.
load-tests/run-event-log-fanout.sh
# EXP-061의 10,000/s·consumer 12개 조건
RATE=10000 CONSUMERS=12 BATCH=5000 POLL_MS=100 DURATION=30 load-tests/run-event-log-fanout.sh
```

이벤트 로그 fan-out 측정은 [EXP-061](03-experiments/EXP-061-event-log-fanout-and-replay.md), 그 결과로 Kafka를 기본 경로에 도입하지 않은 판단은 [ADR-0067](02-decisions/adr/ADR-0067-event-log-kafka-relay.md)에 있다.

### 공개 이벤트 계약 (ADR-0103)

topic payload는 `schemaVersion`(현재 1)을 싣는다. 필드를 더하는 것은 같은 버전이고, 이름·형식·뜻을 바꾸거나 지우면 버전을 올린다. 소비자는 모르는 버전을 건너뛰지 말고 멈춘다(건너뛰면 offset이 지나가 그 이벤트를 잃는다). key는 `workflowId`, 중복 제거 헤더는 `event-id`(`workflowId:aggregateVersion`)다. 필드 집합은 `ReservationEventPayloadContractTest`가 고정한다. relay를 켜기 전에 이미 소비 중인 외부 소비자가 있다면 `schemaVersion` 필드가 추가된 것만 달라졌다(필드 추가).

## EDA 전환 신호 (ADR-0103)

[EXP-114](03-experiments/EXP-114-seller-statement-projection-and-transition-signals.md)에서 정한 신호와 임계값이다. 임계를 넘으면 오른쪽 전환을 **검토**한다(자동 전환 아님). 값은 모두 `✓ 결정(가정)`이며 운영 값을 처음 한 주 모은 뒤 다시 본다.

| 신호 | 지표 | 기본 | 검토 임계 | 검토할 전환 |
|---|---|---|---|---|
| 큐 표 부풀음(T1) | `atlas.db.queue_table.dead_tuples`·`live_tuples`·`total_bytes`·`seconds_since_vacuum{table}` | 꺼짐 | 죽은 튜플 비율 `dead/(dead+live)`가 1시간 넘게 0.2 이상(autovacuum 기본 `scale_factor` 0.2를 넘었는데 정리가 안 됨), 또는 live가 그대로인데 `total_bytes`가 주 단위로 계속 증가 | 먼저 그 표의 `autovacuum_vacuum_scale_factor`·`cost_limit` 조정, 다음 분할·완료분 DROP, 그래도 부족하면 전용 큐 |
| 청구 지연(T1·T2) | `atlas.queue.claim.duration{queue,outcome}` | 켜짐(타이머) | `outcome=empty` p95가 100 ms(폴링 간격 1초의 10%)를 15분 넘게 초과 | 큐 표 정리(위), 배치 청구, LISTEN/NOTIFY 깨우기 |
| relay 정지(T4) | `atlas.order.inventory.event.relay.stalled_seconds`, `lag_events` | relay를 켠 경우 | `stalled_seconds`가 60초(`idle_in_transaction_session_timeout`)를 넘음 | 붙잡은 세션 확인(아래 질의). 반복되면 CDC나 브로커 |
| 락 대기(T6·T7) | `atlas.db.lock_wait.sessions`·`oldest_seconds{wait_event}` | 꺼짐 | `wait_event=advisory`의 `oldest_seconds`가 2.5초(앱 `lock_timeout` 5초의 절반) 이상이 5분에 3번 이상, 또는 55P03 응답 증가 | 판매자 락 안의 작업 줄이기, 예약 원장 분리, 핫 SKU면 Redis gate(ADR-0066) |
| 판매자 이력 조회(3.2) | 정산서·지급 화면 라우트의 `http.server.requests` p95, 환불 라우트 p95, 마감 커서 지연(아래 "판매자 잔액 마감" 질의) | 켜짐 | p95 50 ms 초과, 또는 마감 커서 지연이 10분(안전 지연 5분 + 주기의 여러 배)을 넘음 | 먼저 마감 worker 상태(실패 카운터, 로그)를 본다. 커서가 도는데도 넘으면 정산서 기간 조건·배분 인덱스(V10)의 계획을 `EXPLAIN (ANALYZE, BUFFERS)`로 확인(ADR-0104) |

쓰기 지연이 오르는데 락 대기 게이지가 0이면 락이 아니라 CPU 경합을 먼저 본다. EXP-114에서 정산서 독자 4개가 쓰기 처리량을 약 90% 줄였고 원인은 독자의 병렬 질의였다(독자 쪽 `max_parallel_workers_per_gather = 0`에서 쓰기 처리량 3.4배).

DB 통계 게이지를 켜는 설정(질의 두 개, 둘 다 통계 뷰만 읽는다. EXP-114: 표 통계 19.6 ms, 락 대기 0.3 ms):

| 환경 변수 | 기본값 | 의미 |
|---|---|---|
| `ATLAS_OBSERVABILITY_DATABASE_SIGNALS_ENABLED` | `false` | 켜기 |
| `ATLAS_OBSERVABILITY_DATABASE_SIGNALS_POLL_INTERVAL` | `PT30S` | 표본 주기 |
| `ATLAS_OBSERVABILITY_DATABASE_SIGNALS_QUEUE_TABLES` | `payment_recovery_job,paypal_webhook_retry,settlement_payout_dispatch_outbox,order_inventory_event` | 볼 표 |

advisory 락은 판매자 지급·SKU 재고·구매자 등 7곳이 같은 함수로 잡아 게이지로는 용도를 가를 수 없다. 임계를 넘으면 붙잡은 세션을 찾는다.

```sql
SELECT w.pid AS waiting_pid, now() - w.query_start AS waited, b.pid AS blocking_pid, b.state, left(b.query, 120)
FROM pg_stat_activity w
JOIN LATERAL unnest(pg_blocking_pids(w.pid)) AS bp(pid) ON true
JOIN pg_stat_activity b ON b.pid = bp.pid
WHERE w.wait_event_type = 'Lock';
```

롤백: 게이지는 설정을 `false`로 되돌리면 빈이 생기지 않는다. 청구 타이머는 지표 하나라 끌 설정이 없다(Micrometer `MeterFilter.denyNameStartsWith("atlas.queue.claim")`로 막을 수 있다).

## 판매자 잔액 마감과 정산서 기간 읽기 (V10, ADR-0104)

[EXP-115](03-experiments/EXP-115-seller-ledger-scale-hardening-and-growth-table-sweep.md)에서 판매자 락 안의 환불 분개(보류 잔액)와 지급 예약(지급 가능 잔액), 정산서 잔액, 30초마다 도는 음수 지급 가능 노출 지표가 판매자·플랫폼 원장 이력 전체를 읽던 것을 끊었다.

- **잔액 = 마감 행 + 꼬리.** `settlement_seller_balance_checkpoint`는 마감 커서(`settlement_balance_checkpoint_cursor.entry_id`) 아래 항목의 판매자별 합이다. 잔액 읽기는 마감 행에 커서 이후 항목을 더한다. 항목 기록(capture·checkout·환불·지급)은 이 표를 건드리지 않아 잠금이 V10 전과 같다. 항목 id 기본값만 `settlement_entry_next_id()`(xid를 먼저 받고 UUIDv7 시계를 읽음)로 바뀌었다.
- **마감 worker.** `SettlementBalanceCheckpointWorker`가 10초마다(기본) 커서를 옮긴다. 마감 한 번은 (그 트랜잭션 시작 시각 − 안전 지연, 자기 xid)를 `pending_entry_id`·`pending_xid`로 남기고, 다음 마감은 `pg_snapshot_xmin(pg_current_snapshot())`이 `pending_xid`를 넘었을 때(그보다 먼저 시작한 쓰기 트랜잭션이 어느 DB 역할이든 모두 끝났을 때)만 커서를 `pending_entry_id`까지 옮긴다. 그래서 커서 아래로 늦게 커밋되는 항목이 없다. 마감이 멈춰도 잔액은 정확하고 꼬리를 더 읽을 뿐이다. 배포 직후 커서는 0이라 이력 전체를 따라잡을 때까지(한 주기 최대 batch 20 × 5만 항목) 읽는 양이 V10 전과 같다.
- **긴 쓰기 트랜잭션은 마감을 멈춘다.** 클러스터 안 어느 DB에서든 xid를 가진 채 열려 있는 트랜잭션(유휴 트랜잭션 포함)이 끝날 때까지 커서는 그 앞 pending에 머문다. EXP-142: 119.1초 hold 동안 커서 전진 0회, 그 사이 커밋된 항목 2,320건이 1:1로 꼬리에 쌓였다(꼬리 3,110 → 5,430). REPEATABLE READ 읽기 전용 트랜잭션은 xid를 받지 않아 커서를 멈추지 않았다(62표본 미정착 0, `backend_xid` 없음). 잔액은 정확하지만 꼬리가 쓰기 속도로 자란다. 마감이 pending 미정착으로 멈춘 것은 실패가 아니라 정상 반환이라 `atlas.settlement.balance_checkpoint.failures`가 오르지 않는다. 아래 커서 지연이 커지면 `pg_stat_activity`의 `backend_xid`·`xact_start`(슈퍼유저 또는 `pg_read_all_stats`로 조회)로 그 트랜잭션을 찾는다.
- **커서 지연 지표와 경보.** worker가 매 주기 `atlas.settlement.balance_checkpoint.cursor_lag_seconds`(초)를 낸다. 정상은 안전 지연 근처(EXP-142 측정 301.9초)이고, 정지 동안 자란다. `AtlasSettlementBalanceCheckpointStalled`가 `max by (job) (...)` 600초 초과 15분 지속에서 발화한다(ADR-0104 재검토 조건과 같은 임계. 정지 약 5분에 600초가 되고, 15분 지속이면 정지가 약 20분 이어졌다는 뜻이다). 자동 종료는 하지 않는다. 금전 경로 트랜잭션을 강제 종료하지 말고 소유자와 상의해 끝낸다.
- **마감 worker와 쓰기 경합.** worker는 판매자 advisory 락을 잡지 않고 마감 표와 커서 행만 쓴다. 한 주기가 도는 동안(EXP-115 H12: 초당 항목 1.6만~4.9만 건에서 0.22~0.74초)에는 동시 capture·checkout의 p50이 1.1~2.3배로 오르지만, 10초 주기 안에서 쓰기 p50에 대한 기여는 2.3% 이하였다. 아래 분당 항목 수가 초당 4.9만 건(분당 약 294만 건)을 넘으면 이 측정 범위 밖이므로 ADR-0104 재검토 조건대로 다시 잰다.
- **정산서 기간.** checkout 배분에 분개의 `recorded_at`을 트리거가 채우고(`settlement_seller_allocation.recorded_at`), 배분 인덱스를 `(seller_id, recorded_at, journal_id)`로 바꿨다. 30일 합계의 수수료·보류는 기간 안 판매자 분개에서 `journal_id`로 찾는다.

| 환경 변수(접두 `ATLAS_SETTLEMENT_BALANCE_CHECKPOINT_`) / 속성 | 기본값 | 의미 |
|---|---|---|
| `atlas.settlement.balance-checkpoint.enabled` | `true` | 마감 worker. 끄면 잔액 읽기는 정확하지만 마감 이후 이력을 모두 읽는다 |
| `atlas.settlement.balance-checkpoint.poll-interval` | `PT10S` | 주기 |
| `atlas.settlement.balance-checkpoint.batch-size` | `50000` | 한 트랜잭션이 마감하는 최대 항목 수 |
| `atlas.settlement.balance-checkpoint.max-batches-per-run` | `20` | 한 주기의 최대 batch 수(따라잡기) |
| `atlas.settlement.balance-checkpoint.safety-lag` | `PT5M` | 새 pending을 마감 트랜잭션 시작 시각보다 이만큼 앞에 둔다. 늦은 커밋은 xid 경계가 막고, 이 값은 DB 서버 시계가 뒤로 움직일 때의 여유다 |

상태 확인:

```sql
SELECT now() - uuid_extract_timestamp(entry_id) AS cursor_lag, folded_at,
       now() - uuid_extract_timestamp(pending_entry_id) AS pending_lag,
       pg_snapshot_xmin(pg_current_snapshot()) > pending_xid AS pending_settled
FROM settlement_balance_checkpoint_cursor;
```

분당 원장 항목 수(PK 범위만 읽는다. 경계를 `now()`로 만들어야 계획기가 PK를 쓴다. `uuidv7(interval)`은 volatile이라 원장 전체를 순차 스캔한다. 쓰기가 많을 때는 수 초가 걸리므로 가끔만 돌린다):

```sql
SELECT count(*) AS entries_last_minute
FROM settlement_entry
WHERE entry_id >= (
    SELECT (substr(t, 1, 8) || '-' || substr(t, 9, 4) || '-7000-8000-000000000000')::uuid
    FROM (SELECT lpad(to_hex((extract(epoch FROM now() - interval '1 minute') * 1000)::bigint), 12, '0') AS t) s);
```

원장 정정(break-glass)으로 어느 DB 역할이 항목을 넣든 마감 worker를 끌 필요는 없다(xid 경계가 늦은 커밋을 막는다). 단 `entry_id`를 직접 넘기지 않는다(기본값이 xid를 먼저 받아야 경계 규칙이 선다). 정정 뒤 원장 점검의 `BALANCE_CHECKPOINT_DRIFT`가 0인지 본다. 0이 아니면 마감을 다시 만든다(원장에서 다시 만들 수 있는 표다):

```sql
BEGIN;
TRUNCATE settlement_seller_balance_checkpoint;
UPDATE settlement_balance_checkpoint_cursor SET entry_id = '00000000-0000-0000-0000-000000000000', folded_at = NULL,
    pending_entry_id = NULL, pending_xid = NULL;
COMMIT;
```

V10 적용: 배분 표에 열을 더하고 기존 행을 한 번 채운다(V7 추가 전용 트리거를 그 트랜잭션 안에서만 끈다). 채우는 동안 배분 표에 `ACCESS EXCLUSIVE` 잠금이 걸려 checkout 기록이 기다린다. 롤백: 앱을 V10 이전으로 되돌린 뒤 `scripts/db/rollback/V10__undo_seller_ledger_history_bounded_reads.sql`.

## 분산 이행 단계별 근거

주문·재고·결제를 분산 구성으로 옮기는 8단계(4단계의 hot SKU gate는 4a로 따로 적었다) 각각에 어떤 근거가 있는지와 남은 공백을 적는다. 상태는 `검증됨`(근거 문서와 테스트·실험이 있음), `부분`(일부만 근거가 있음), `미구현`이다. 실험은 모두 로컬 단일 호스트의 탐색적 측정이라 운영 보장이 아니며, 수치는 각 문서에 적힌 조건(workload, n, 환경)과 함께 읽는다.

테스트 baseline은 `./gradlew clean check --no-build-cache --rerun-tasks --no-daemon` 기준 746건이다(skipped 0, failures 0, errors 0, 10분 40초, [ADR-0069](02-decisions/adr/ADR-0069-layered-naming-and-runtime-configuration.md)). 모듈별 건수는 application 507, order 48, payment 38, catalog 37, account 29, settlement 26, inventory-location 20, admission 19, campaign 10, cart 7, inventory 5이며 합계가 746이다. 이 PR에서 신규·변경한 테스트 클래스 19개의 합계는 84건이다. 근거 열의 클래스 옆 숫자는 그 baseline의 클래스별 실행 건수다.

> 위 건수는 ADR-0069 시점의 값이다. 이후 campaign·cart 모듈이 admission·order로 합쳐지고([ADR-0071](02-decisions/adr/ADR-0071-merge-small-campaign-cart-modules.md)) 테스트가 늘어, main `d0790ca2`에서 같은 명령으로 측정한 전체는 955건(skipped 0, failures 0, errors 0, 588초)이었다. 모듈별 건수와 근거 열의 클래스별 건수는 746건 시점의 값이며 다시 세지 않았다.

| 단계 | 상태 | 근거 | 측정값과 조건 | 한계 |
|---|---|---|---|---|
| 1. 단일 모놀리스 기준선 | 검증됨 | [ADR-0058](02-decisions/adr/ADR-0058-distributed-fulfillment-stage-one-baseline.md), `CartCheckoutService`/`CheckoutPaymentService`/`OrderFulfillmentService`, 테스트 6종(`LocationRoutedCheckoutIntegrationTest` 5, `InventoryConcurrencyIntegrationTest` 3, `OrderShipmentIntegrationTest` 5, `OrderRefundLifecycleIntegrationTest` 24, `BuyerFlowIntegrationTest` 50, `PaymentWorkflowCrashWindowIntegrationTest` 3) | 6개 클래스 실행 90건 통과. 성능 수치는 없다. ADR-0058은 2026-11-20 병합 전 83건 통과와 정적 `@Test` 집계 96개를 적었고, 90건과의 차이는 확인하지 못했다 | 기준선은 단일 PostgreSQL 안의 동작 확인이며 분산 장애는 다루지 않는다 |
| 2. 재고 잠금 전략 선택 | 검증됨 | [EXP-055](03-experiments/EXP-055-stock-lock-strategy-comparison.md), `atlas-inventory-location/src/test/java/com/atlas/inventorylocation/InventoryReservationIntegrationTest.java`(13건) | 재고 2,000에 32 스레드가 100회씩(3,200회) 경쟁, 방식별 n=3. 소요 시간은 조건부 UPDATE 690~1,838 ms, 비관적 잠금 7,166~12,447 ms, 낙관적 잠금 4,283~6,109 ms이고 초과 판매는 0이다 | 로컬 합성 workload 비교이며 연결 풀이 없다. 측정 harness를 저장소에 두지 않아 재현할 수 없고 운영 처리량 보장이 아니다 |
| 3. 독립 재고 위치 서비스 | 검증됨 | [ADR-0059](02-decisions/adr/ADR-0059-independent-inventory-location-service.md), [EXP-053](03-experiments/EXP-053-inventory-location-failure-load.md), `InventoryLocationLayerBoundaryTest` 6, `InventoryReservationExpiryWorkerTest` 1 | 1,000/s × 30초, 구성당 1회. location 1개는 24,649건 완료(약 776/s)·dropped 5,352, location 2개·DB 2개는 30,001건 완료(약 1,000/s)·dropped 0 | 같은 호스트의 container와 Toxiproxy 지연·중단 주입만 확인했고 실제 네트워크 분리·다중 호스트는 측정하지 않았다. 두 구성 모두 1회라 방향성 실험이다 |
| 4. 주문 재고 예약 workflow와 복구 | 검증됨 | [ADR-0060](02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md), [ADR-0062](02-decisions/adr/ADR-0062-order-recovery-backlog-observability.md), [ADR-0063](02-decisions/adr/ADR-0063-order-inventory-write-batching.md), [ADR-0064](02-decisions/adr/ADR-0064-order-inventory-just-in-time-lease-claims.md), [EXP-056](03-experiments/EXP-056-order-inventory-recovery-capacity.md), [EXP-057](03-experiments/EXP-057-checkout-recovery-index.md), [EXP-058](03-experiments/EXP-058-order-reservation-submit-capacity.md), [EXP-059](03-experiments/EXP-059-order-reservation-load-and-idempotent-replay.md), `LocationReservationServiceIntegrationTest` 15, `RemoteReservationCheckoutIntegrationTest` 15, `CheckoutCancelWithoutAttemptIntegrationTest` 3, `CheckoutCaptureFencePostgresIntegrationTest` 4, `SellerSkuGlobalFifoMigrationIntegrationTest` 5, [EXP-064](03-experiments/EXP-064-location-fault-convergence.md), [EXP-065](03-experiments/EXP-065-claim-cancel-race.md), [EXP-066](03-experiments/EXP-066-db-outage-convergence.md) | EXP-056: backlog 1,000건을 poller 32개·batch 50으로 1.290초에 처리(775.00 workflow/s). EXP-058: Testcontainers probe 동시 호출 32에서 528.99 workflow/s(p95 95.49 ms). EXP-059: 250/s × 30초·location 2개에서 iteration 7,329건·dropped 172·p95 1,026.77 ms. 셋 모두 구성당 1회 | 단일 호스트 측정이며 worker 설정값의 운영 기준이 아니다. EXP-058은 service 메서드를 직접 호출하는 probe라 HTTP·inventory DB가 빠져 EXP-059 값과 비교할 수 없다. 합성 1,000 order/s 목표는 EXP-056에서 77.5%, EXP-058에서 52.9%였고 EXP-059의 1,000/s 실행은 dropped가 14,806~16,637건이었다 |
| 4a. 핫 SKU admission gate (선택) | 부분 | [ADR-0066](02-decisions/adr/ADR-0066-redis-admission-gate.md), [EXP-060](03-experiments/EXP-060-hot-sku-admission-gate.md), [EXP-062](03-experiments/EXP-062-admission-gate-paired-comparison.md), [EXP-063](03-experiments/EXP-063-redis-gate-failopen-and-paired-rerun.md), `RedisStockAdmissionControlTest` 3, `PrecheckStockAdmissionControlTest` 2 | 재고 100인 SKU 1개, 1,000/s. gate 끈 기준선 completed/s 383.0~525.0(n=3, 20초), Redis gate 991.3~992.2(n=2, 20초). 같은 세션 교차 비교(30초)에서 precheck 중앙값 988(n=6)과 Redis gate 996(n=6)은 잡음 안에서 같다 | 기준선과 gate는 세션이 달라 퍼센트 개선을 근거로 쓰지 않는다. 다수 SKU 분포, 실제 네트워크 지연, Redis 복구 뒤 breaker 동작은 측정하지 않았다 |
| 5. 독립 결제 서비스 | 부분 | `atlas-application/src/test/java/com/atlas/payment/PaymentLifecycleIntegrationTest.java` 22건(provider 결과 유실 후 같은 request ID로 복구), `atlas-application/src/test/java/com/atlas/payment/PaymentRecoveryIntegrationTest.java` 6건(동시 worker claim과 lease fence), `PaymentWorkflowCrashWindowIntegrationTest` 3건, [ADR-0038](02-decisions/adr/ADR-0038-durable-payment-recovery-workflow.md), [ADR-0075](02-decisions/adr/ADR-0075-keep-payment-in-process.md), [EXP-073](03-experiments/EXP-073-paypal-sandbox-payouts-response-shapes.md), [EXP-077](03-experiments/EXP-077-payout-dispatch-provider-integration.md), [EXP-081](03-experiments/EXP-081-paypal-double-vs-sandbox.md) | 위 3개 클래스 31건 통과. 성능 수치는 측정하지 않았다 | PayPal unknown-result 복구와 capture 전 claim은 테스트됐지만 **독립 결제 서비스는 만들지 않았다**. 결제는 여전히 같은 애플리케이션·DB 안에 있다 |
| 6. 이벤트 로그와 broker | 검증됨(옵트인 relay) | [ADR-0067](02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [EXP-061](03-experiments/EXP-061-event-log-fanout-and-replay.md), `ReservationEventKafkaIntegrationTest` 1, `ReservationEventReadIntegrationTest` 1, `ReservationEventTriggerIntegrationTest` 1, [EXP-067](03-experiments/EXP-067-event-consumer-contract.md), [EXP-072](03-experiments/EXP-072-kafka-outage-relay.md), [EXP-078](03-experiments/EXP-078-relay-lease-length.md) | 합성 이벤트, 구성당 1회. 500/s·consumer 3개에서 lag 최대 98건, 10,000/s·consumer 12개(batch 5,000·poll 100 ms)에서 최대 1,229건. cursor 손실 재현은 3,200건 중 현행 방식 1,013건 누락, xmin 안전 방식 0건 | 현재 측정 workload는 PostgreSQL 로그만으로 충분했지만 독립 consumer 경로 검증을 위해 Kafka relay를 옵트인으로 구현했다. 기본 실행에는 Kafka가 필요하지 않고 외부 consumer 요구가 없으면 relay를 켤 이유도 없다. 앱 경로의 trigger 오버헤드와 실제 payload 크기는 측정하지 않았다(조건과 한계는 ADR-0067) |
| 7. 부분 이행·부분 환불 | 부분 | [ADR-0061](02-decisions/adr/ADR-0061-return-restock-source-shipment.md), [EXP-054](03-experiments/EXP-054-location-split-allocation.md), `SplitAllocationCheckoutIntegrationTest` 2, `LocationAllocationPolicyTest` 2, `LocationRestockServiceImplTest` 2, `LocationReservationServiceIntegrationTest` 분할 주문 반품 3건 | location 3곳, SKU A 70·B 65, 주문 70건(결정적 입력 1회). 단일 location만 허용하면 30건, 분할을 허용하면 65건 수락(분할 주문 35건), 초과 판매 0 | 위치 분할 할당과 반품 재입고의 원 shipment 추적까지만 근거가 있다. location별 부분 취소·부분 환불은 근거가 없고 배송비·출고 용량은 입력에 없다 |
| 8. 장애 주입 | 부분 | [EXP-053](03-experiments/EXP-053-inventory-location-failure-load.md), [EXP-059](03-experiments/EXP-059-order-reservation-load-and-idempotent-replay.md), [EXP-060](03-experiments/EXP-060-hot-sku-admission-gate.md), [EXP-063](03-experiments/EXP-063-redis-gate-failopen-and-paired-rerun.md), [EXP-070](03-experiments/EXP-070-real-stack-fault-injection.md), [EXP-071](03-experiments/EXP-071-production-like-fault-injection.md), [EXP-072](03-experiments/EXP-072-kafka-outage-relay.md) | 응답 유실 replay 1회(20 workflow/s × 5초): proxy가 응답을 폐기한 101건을 같은 key로 재전송했고 workflow 101건이 모두 `RESERVED`였다(EXP-059). JVM 강제 종료 뒤 `RESERVED` 수렴은 10초, 1초 해상도, 1회(EXP-053). Redis 중지(1,000/s)에서 breaker가 없으면 355/s(n=1), 있으면 707~730/s(n=2), 오버셀 없음(EXP-060) | Toxiproxy 지연·중단과 Redis 중지를 단일 호스트에서 탐색적으로 주입했다. 정기 자동 회귀나 다중 호스트 카오스 시험은 없고 Redis 복구 뒤 breaker가 닫히는 동작은 측정하지 못했다 |

## 다중 인스턴스·rolling 배포 전제 (EXP-118, ADR-0107)

app을 여러 대 띄울 때(LB 뒤, rolling 배포, 인스턴스 종료) 지켜야 하는 배포 조건과 되돌리는 방법이다. 전수 조사 표와 측정은 [EXP-118](03-experiments/EXP-118-multi-instance-assumption-audit.md)에 있다.

- **JWT 서명 비밀은 모든 인스턴스가 같아야 한다.** `ATLAS_JWT_SIGNING_SECRET`(Base64, 32바이트 이상)을 같은 값으로 준다. `ATLAS_JWT_ALLOW_EPHEMERAL_KEY=true`는 단일 인스턴스 로컬 전용이다(`compose.yaml`의 기본값 true는 로컬 스택 하나를 위한 것). 키가 다르면 다른 인스턴스가 발급한 토큰을 401로 거절한다.
- **transaction mode pooler는 전제 세 개를 지킬 때만 둔다.** 운영 코드의 session advisory lock은 0곳이다(주문·checkout 만료 sweep 잠금 `ExpirySweepLockRepository`는 락 연결의 transaction 안에서 잡는 transaction 범위 lock). 시간 제한 세 개는 기본 `ATLAS_DB_URL`의 `options`로 거는데 PgBouncer는 이 연결을 거절하고 `track_extra_parameters`로도 적용되지 않았으므로, pooler를 넣을 때는 `options`를 뺀 URL을 주고 같은 값을 `ALTER ROLE <user> IN DATABASE <db> SET statement_timeout = '30s'`(`lock_timeout` 5s, `idle_in_transaction_session_timeout` 60s)로 옮긴 뒤 앱 연결에서 `SHOW`로 확인한다. PgBouncer `max_prepared_statements`는 0보다 크게 둔다(0이면 PgJDBC가 `prepared statement "S_1" does not exist`로 실패). 근거와 측정은 [sizing-envelope](02-decisions/sizing-envelope.md) 3.4와 EXP-118 H5.
- **노드 시계는 NTP로 맞춘다.** 표 만료·주문 만료·location 예약·계정 토큰 기한과 location workflow lease는 앱 시계로 쓰고 다른 인스턴스의 앱 시계로 비교한다. 시계 차이만큼 이르거나 늦게 만료된다. location claim이 시계 차이나 프로세스 정지로 lease를 잃어도 기록하지 못한 CLAIMED를 답하지 않는다(EXP-117 G1, ADR-0107). lease(결제 복구·웹훅 재시도·지급 dispatch)는 DB 시계라 영향이 없다.
- **인스턴스별 한도는 클러스터에서 N배다.** `ATLAS_PAYPAL_BULKHEAD_MAX_CONCURRENT_CALLS`, `ATLAS_ORDER_INVENTORY_RESERVATION_BULKHEAD_MAX_CONCURRENT_CALLS`, 품절 음성 캐시, 환율 캐시는 인스턴스마다 따로 센다. 외부 quota를 지키려면 설정값을 전체 ÷ 인스턴스 수로 잡는다.
- **게이지는 `sum`이 아니라 `max`로 본다.** `atlas.account.notification.*`, `atlas.db.*`, `settlement.ledger.audit.*`, 지급 위험·반품 검수 게이지는 인스턴스마다 같은 DB 전체 값을 낸다.
- **rolling 순서.** 새 jar가 기동하며 migration을 적용하는 동안 old jar는 계속 요청을 받는다. Flyway는 old jar가 모르는 새 migration을 무시하므로 old jar 재기동도 된다. 열 이름을 바꾸거나 지우는 변경은 두 번에 나눈다(이번 `auth_subject_bucket.failures`는 의미만 "검증까지 간 시도 수"로 바뀌고 이름은 그대로라 old·new jar가 섞여도 한 시도를 두 번 세지 않는다).
- **되돌리기.** EXP-118의 네 변경(인증 주체 한도 예약, 결제 결과 재조회, lease를 잃은 claim의 결과, 만료 sweep 잠금 범위)은 스키마를 바꾸지 않는다. 이전 jar로 다시 배포하면 된다. 되돌린 동안에는 동시 로그인 시도가 주체 한도를 넘을 수 있고, 인스턴스가 둘 이상이면 오래된 결제 스냅숏이 `PAID`를 되돌릴 수 있으며(순서를 고정한 시험에서 재현, 현행 jar 2대 200회에서는 0회), transaction mode pooler 뒤에서는 만료 sweep이 겹치거나 멈춘다.
- **인증 주체 한도의 동작.** 시도는 비밀번호 검증 전에 주체 칸 하나를 예약하고 성공하면 카운터를 지운다. 한 주체에 동시 시도가 `ATLAS_AUTH_THROTTLE_SUBJECT_LIMIT`(기본 10)을 넘으면 넘는 몫은 비밀번호가 맞아도 401로 거절된다. 이 거절은 한도만큼의 시도가 동시에 검증 중일 때만 생기고, 검증 중이던 시도가 성공하면 카운터가 지워져 재시도는 통과한다(EXP-118 H1f: 15건 동시에 5건 거절, 250 ms 뒤 재시도로 5건 모두 성공). 같은 계정으로 동시에 여러 번 로그인하는 클라이언트(공유 계정 자동화 등)는 401 뒤 잠깐 쉬고 한 번 재시도하게 한다. 인스턴스가 검증 중에 죽으면 그 시도의 예약이 남아 다음 성공 로그인이나 창 끝(`ATLAS_AUTH_THROTTLE_WINDOW`, 기본 15분)까지 한도를 그만큼 줄인다. 운영자가 풀어야 하면 성공 로그인과 같은 효과로 `DELETE FROM auth_subject_bucket WHERE subject_key = encode(sha256(convert_to(lower(trim(<email>)), 'UTF8')), 'hex') AND scope = 'LOGIN'`을 쓴다.

## 만료 sweep 운영

`RESERVED` 주문과 buyer checkout의 만료 처리는 1초 주기 scheduler가 담당합니다. 한 tick은 후보를 최대 `ATLAS_ORDERS_EXPIRY_SWEEP_BATCH_SIZE`(기본 100)건까지만 조회하고, 경과 시간이 `ATLAS_ORDERS_EXPIRY_SWEEP_TIME_BUDGET`(기본 `PT2S`)을 넘으면 남은 후보를 다음 tick으로 넘깁니다. 후보별 개별 transaction·잠금 순서·상태 전이는 기존과 동일합니다.

- 만료가 지연되면 해당 주문의 재고 reservation이 계속 점유되어 다른 구매자에게 품절로 보일 수 있으므로, backlog가 지속되면 batch를 키우거나 [ADR-0039](02-decisions/adr/ADR-0039-bounded-expiry-sweep.md)의 후속 검토를 따릅니다.
- 상한 적용 전후 후보 조회 비용은 [EXP-079](03-experiments/EXP-079-expiry-sweep-bound.md)에 기록했습니다(로컬 합성 데이터, 운영 SLA 아님).

### Admission queue 만료

Admission `WAITING`/`CHECKOUT_ACTIVE` ticket은 1초 poll에서 `(expires_at, ticket_id)` keyset으로 due rows를 이어 읽습니다. `ATLAS_ADMISSION_EXPIRY_SWEEP_BATCH_SIZE`(기본 100, 후보 window 2×)와 `ATLAS_ADMISSION_EXPIRY_SWEEP_TIME_BUDGET`(기본 `PT2S`, 정수초만 허용)으로 batch/work를 제한합니다. Candidate query timeout 후 성공한 page는 deadline이 지나도 첫 pair를 처리/skip해 cursor progress를 보장하며, 이때 pair transaction의 정수초 timeout 때문에 tick은 budget보다 최대 약 1초 더 걸릴 수 있습니다. Query timeout/error는 cursor를 보존해 다음 tick에 재시도하고 WARN은 분당 1회로 제한합니다. Counter가 다른 instance에 잠겨 있으면 `SKIP LOCKED`로 기다리지 않고 cursor를 전진시킵니다. V41 composite index가 first/cursor read를 정렬된 index scan으로 지원합니다. 세부 한계와 측정은 [ADR-0041](02-decisions/adr/ADR-0041-bounded-admission-expiry-sweep.md), [EXP-029](03-experiments/EXP-029-admission-expiry-candidates.md)에 기록했습니다.

## `pg_wal` 볼륨이 가득 찰 때

order DB의 `pg_wal`이 별도 볼륨이고 그 볼륨이 가득 차면 PostgreSQL은 WAL 세그먼트(16MB) 경계를 넘는 쓰기에서 `PANIC: could not write to file "pg_wal/...": No space left on device`로 서버를 종료합니다([EXP-095](03-experiments/EXP-095-fault-injection-deep-cells.md), 로컬 128MiB ext4 볼륨, 경계를 넘은 10/10). 증상은 application의 order DB 연결 실패(5xx)와 DB 로그의 `PANIC`·`No space left`입니다. 복구는 공간 확보뿐입니다: `pg_wal`의 채움 원인을 지우거나 볼륨을 늘리고, 컨테이너가 종료돼 있으면 한 번 시작합니다(`redo`가 끝나고 1~2초 안에 연결을 받았고 `pg_resetwal`은 필요 없었습니다). 재시작 정책(`restart: unless-stopped`)이 있으면 채움이 이어지는 동안 DB가 재시작을 되풀이하며(30초에 8번) 공간을 확보하면 사람 없이 6~9초 안에 복구됩니다. 두 경우 모두 응답받은 예약 유실과 중복 예약은 0이었습니다. 알람은 `pg_wal` 볼륨 사용률(가득 차기 전)과 DB 컨테이너 재시작 횟수에 거는 것이 좋습니다. 이것은 인프라 책임이며 application 설정으로 막을 수 없습니다.

## 운영 경보·복제 장애 조치·원격 PITR 훈련

범위: 로컬/검증 Compose profile의 수치 경보 및 복구 훈련 절차. production SLO로 승인된 값이 아니며, [ADR-0121](02-decisions/adr/ADR-0121-ops-resilience-slos-and-recovery.md)과 [EXP-130](03-experiments/EXP-130-ops-resilience.md)의 acceptance 목표다. production 기본 설정과 환경 변수는 변경하지 않는다.

## 경보 확인

1. `docker compose --profile observability up -d`로 이미 있는 관측 profile을 올린다. 서비스 기본 Compose profile과 application settings는 바꾸지 않는다.
2. Grafana `ATLAS reliability SLO` 대시보드에서 30일 availability(목표 99.9%), 5분 SLI, `ALERTS{alertstate="firing"}`을 본다. 첫 30일 데이터가 없는 SLI는 빈 값이다.
3. `./observability/test-alert-rules.sh`는 실제로 target을 중지하지 않는 deterministic Prometheus rule fixture다. Alert condition은 SLO <99.9% for 2m, app/exporter scrape down for 2m, SyncRep synchronous standby count <2 for 1m, synchronous replication replay lag >1 MiB for 2m이다. Resolve는 rule별 `keep_firing_for`(HTTP 5m, SyncRep 2m)를 거친다.
4. 실제 stack fault injection은 담당자가 공유 측정 잠금을 받은 경우에만 실행한다. fault start/end, alert state timestamp, load1 및 다른 label stack 여부를 기록한다. 사용자에게 영향을 주는 production stack에서는 하지 않는다.

## SyncRep failover drill (측정 승인 필요)

1. 격리된 PostgreSQL 18.6 test stack에서 primary 1개와 synchronous standby 2개를 준비한다. 두 standby가 `pg_stat_replication`에서 `state='streaming'`, `sync_state='sync'`인지 확인한다. 기대 설정은 `synchronous_standby_names='FIRST 2 (standby_a,standby_b)'`, `synchronous_commit=on`이다. PostgreSQL 기본 Compose service는 변경하지 않는다.
2. 1,000건의 고유 ledger marker를 초당 20건으로 쓰고, 클라이언트가 각 commit 성공을 확인한 ID 목록과 기준 timestamp를 보관한다.
3. 공유 measure lock 승인 후 primary를 종료하고 standby를 promote한다. RTO는 primary fault timestamp부터 새 primary에서 첫 성공한 read/write까지다. RPO는 primary가 성공을 응답한 marker 중 승격 후 누락된 marker 수다. 목표는 RTO ≤30s, RPO=0.
4. 승격된 노드와 복제 peer 역할을 확인하고, 새 primary의 ledger를 ID set 및 [ledger audit SQL](../atlas-settlement/src/main/resources/ledger-audit/ledger-audit.sql) 9개 invariant로 검사한다. audit 위반은 0건이어야 한다.
5. replication state가 2로 복귀하는지, 경보가 firing→resolved로 전환하는지 확인한다. 장애 상태를 reset한 뒤에만 다음 run을 시작한다. 미측정 run을 pass로 쓰지 않는다.

## Off-host backup/PITR drill (외부 대상 확인 전 금지)

현재 저장소에 원격 백업 endpoint 설정은 없다. **같은 VM, bind mount, Docker named volume, 같은 host의 MinIO를 off-host라고 부르지 않는다.** 먼저 운영자에게 별도 failure-domain target, endpoint/account/region, 외부 비용/보존 한도, 비밀을 repo에 넣지 않는 workload identity 또는 secret mount 방식을 받아야 한다. 이 입력으로 ADR-0053의 숫자 비용·benefit을 승인하기 전에는 storage provider를 고르거나 stack을 추가하지 않는다.

또한 [ADR-0100](02-decisions/adr/ADR-0100-settlement-ledger-guards.md)은 pgBackRest/WAL-G 도구 비용 비교 시점을 PayPal live 결제 전 또는 원장 분개 2,000,000건 초과로 정했다. EXP-111의 222,000건은 합성 데이터이며 실제 production row count를 조회하지 않았다. 이 사전 gate를 만족했다고 추정하지 말고, target·사용량·비용 근거로 다시 판정한다.

승인된 target을 받은 뒤에만 별도 격리된 backup/restore stack을 만든다.

### 운영자에게 요청할 입력

아래 항목의 **식별자와 정책만** 제공한다. 비밀 값은 채팅·issue·저장소에 보내지 않는다.

- 기존 대상 유형과 endpoint 식별자: managed bucket의 provider/account/region/bucket, 또는 remote POSIX/SSH host와 경로.
- 별도 failure domain 증거: DB VM/계정/region과 backup target이 공유하지 않는 장애 도메인, 그리고 검증 방법.
- 인증 주입 방법: workload identity, 단기 자격 증명 또는 repo 밖 secret mount 중 승인된 수단과 test VM에서의 접근 허가.
- 보존 기간(일), 보존할 base backup 수, 월 저장·요청·egress 비용 상한과 통화, 비용 승인자.
- 현재 workload로 추정한 WAL bytes/day 또는 이를 안전하게 측정할 소유자와 승인된 측정 창.

선택지는 (A) 이미 운영 중인 managed object-storage endpoint를 pgBackRest/WAL-G repository로 쓰는 안, (B) 기존 별도 host의 POSIX/SSH repository를 pgBackRest remote repository로 쓰는 안, (C) 입력·수치 gate 전까지 보류하는 안이다. A/B 어느 쪽도 사전 선택하지 않는다. C는 host loss 보호를 충족하지 않으며 P1-5를 완료로 표시하지 않는다.

1. 대상과 DB가 다른 failure domain임을 증명하고, target 접근·쓰기·읽기 권한을 secret 값 노출 없이 확인한다.
2. 1,000 ledger rows를 20 rows/s로 넣고, base backup과 연속 WAL archive를 target에 전송한다. 목표 archive cadence ≤45s와 전달 지연 ≤15s를 각각 기록한다.
3. 복구 기준 시각 뒤에 합성 데이터 변경과 ledger 손상을 주입하고, primary 복구 절차를 시작한다. RPO = 마지막으로 복구 가능한 ledger write와 fault 사이의 시차. RTO = restore 시작부터 promotion, read/write readiness 및 audit 종료까지다. 목표 RPO ≤60s, RTO ≤120s.
4. 복원 후 ledger audit SQL 9개 invariant 각각 0건, ID/hash와 기준 시각 행 수 일치를 확인한다. audit 실패면 app traffic을 열지 않는다.
5. 원자료는 저장소 밖에 보관하고 집계값만 EXP-130에 남긴다. Target 분리 증거나 실제 archive 전달 시각이 없으면 off-host/PITR 완료로 표시하지 않는다.

## 중단·되돌림

- 실험용 standby/restore container는 전용 Compose project label로만 띄우고, drill 종료 후 해당 project만 내린다. 기존 사용자 stack/container는 이름으로 중지하지 않는다.
- Alert threshold가 가짜 firing 또는 false resolve를 일으키면 sample fixture를 고치고 `promtool test rules`로 재확인한다. 임의로 production 설정을 바꾸지 않는다.
- 원격 backup 비용/retention이 gate를 통과하지 못하면 off-host infra를 만들지 않고 명시적 미완료 상태를 유지한다.
