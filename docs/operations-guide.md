# 기능 상세와 운영 가이드

ATLAS의 기능별 API 동작과 설정 키, 장애 대응과 복구 절차를 모은 운영 문서. 로컬 실행이나 운영 중 특정 동작의 확인, 조정 방법을 찾는 독자 기준

표기:

- ADR(설계 결정 기록), EXP(실험 기록), D-번호(결정 로그 항목)
- SLO(서비스 수준 목표), RPO/RTO(복구 시점, 시간 목표)

[README](../README.md)에서 옮긴 기능과 운영 절차 모음. 실행에 필요한 최소 절차는 README에 남기고, 기능별 API 동작과 설정, 장애 대응은 이 문서에 기록하되 상대 링크 기준 경로는 `docs/`.

## 기능 상세 (API 동작)

Buyer, Seller API의 동작과 접근 조건

Buyer 주문 내역: `GET /api/buyers/{buyerRef}/orders`는 인증된 Buyer의 Campaign, cart 주문 요약을 keyset cursor로 조회. 기본 limit 10, 최대 100; 상세는 `GET /api/orders/{orderId}`.

- Buyer 관심 상품 목록은 `GET /api/buyers/{buyerRef}/wishlist`로 페이지 조회하고 `POST`/`DELETE /api/buyers/{buyerRef}/wishlist/products/{productId}`로 멱등 저장, 삭제. 본인 계정만 접근, 장바구니와 재고 예약에서 분리
- Verified buyer 상품 리뷰는 배송 완료된 본인 주문 상품에만 작성 가능: `POST /api/buyers/{buyerRef}/reviews`; 공개 평점, 리뷰 페이지는 `GET /api/products/{productId}/reviews`
- 반품은 배송 완료 후 구매자 요청, Seller 수령, 검수
  - 구매자는 `GET /api/buyers/{buyerRef}/orders/{orderId}/returns`로 자신의 주문 반품 목록, 단계별 상태 조회(`returnId` 없이)
  - 단건 조회는 `GET /api/buyers/{buyerRef}/orders/{orderId}/returns/{returnId}`
  - 다른 구매자의 주문은 `NOT_FOUND` 응답으로 존재 여부 비노출
- 계정 session은 `GET /api/auth/sessions`로 bounded 조회, `DELETE /api/auth/sessions/{familyId}`로 본인 family 종료. Logout, 비밀번호 재설정 뒤 관련 access JWT는 다음 요청부터 즉시 폐기
- 한도: 인증 시도는 주체(이메일), 출처(주소) 두 축으로 제한
- 거절 시점: PBKDF2 검증 1회가 수십 ms CPU를 쓰므로 실패 한도 초과 시 **비밀번호 검증 전에** 거절. 응답은 실제 인증 실패와 동일하게 유지
- 잔존: 실패 기록은 인증 transaction과 분리돼 rollback되어도 잔존. 정상 로그인은 카운터 초기화
- 공유: MFA 코드 시도, 비밀번호 재설정, 이메일 인증 메일 발송도 같은 한도
- 근거: [ADR-0048](02-decisions/adr/ADR-0048-authentication-attempt-throttling.md)
- Buyer 상품 목록은 `minPriceWon`/`maxPriceWon`으로 SKU 유효 가격 범위 필터링, 기간 판매가 활성 동안 effective price 기준 cursor 페이지 조회

## 구독 청구 결과와 건너뛰기 (ADR-0205 제안)

- 기본값: `ATLAS_SUBSCRIPTION_STRICT_TRANSITIONS=false`, 기존 호출 방식과 실패 누계 유지
- 대상: 격리 시험에서만 새 계약 활성화, 외부 수금이나 자동 결제 호출 제외
- 근거: [ADR-0205](02-decisions/adr/ADR-0205-subscription-state-race.md), [EXP-226](03-experiments/EXP-226-subscription-state-race.md)

### 새 계약의 입력과 충돌 처리

| 요청 | 조건 | 응답 유실 시 조치 |
|---|---|---|
| `POST /api/buyers/{buyerRef}/subscriptions/{subscriptionId}/skip` | 조회한 `currentPeriodStart`를 `expectedPeriodStart`로 전달, ISO-8601 Instant | 이전 기간으로 재요청하면 409, 새 기간으로 자동 재요청 금지 |
| 일시정지와 재개 | 본인 구독만 변경, 미해소 FAILED가 있는 정지의 재개는 409 | 목록 재조회 후 사용자 의사 확인 |
| `POST /api/internal/payment/recovery/subscription-invoices/{invoiceId}/paid` | 전용 운영자 인증과 `Idempotency-Key` | 같은 키로만 재전송 |
| 같은 경로의 `/failed` | 동일한 인증과 키, 본문에 공백뿐인 값을 제외한 1~64자 `failureCode` | 같은 키와 같은 실패 코드로만 재전송 |

키는 청구서마다 독립적이다. 공백과 제어 문자를 제외한 1~128자로 정하고 별개 시도마다 새 UUID를 권장한다. 같은 키로 다른 결과를 등록하면 409로 거절한다. 재생 응답은 최초 기록 당시의 값이므로 현재 상태가 필요하면 목록을 다시 조회한다. 해지나 정지 중에도 과거 청구서에는 결과가 남는다.

### 전환과 원상 복구

1. 선행 확인: 전체 호출자의 키 재사용과 기간 전달, [읽기 전용 대조 SQL](plans/issue-1341-subscription-state-race.md) 실행
2. 차단: 구매자 변경과 운영자 종결 경로를 함께 닫고 모든 노드의 발행 중지
   - `ATLAS_SUBSCRIPTION_BILLING_ENABLED=false` 적용 후 진행 중인 트랜잭션 종료 확인
   - 다른 복구 경로에도 영향을 주는 `ATLAS_PAYMENT_RECOVERY_OPERATOR_ENABLED`의 일괄 변경 금지
3. 검토: OPEN 3회 이상, FAILED 3회 미만 또는 초과, 과거 해지 의사가 불분명한 건은 수동 검토
4. 승인 후 전환: V75와 전체 쓰기 노드의 버전 및 설정 일치 확인 후 동시 개방
5. 장애 시 복구: 쓰기 재차단, 미확정 요청과 결과 기록 보전, 호환 버전 복귀 후 읽기 검증
   - 이전 버전은 키를 무시하므로 단순 플래그 복귀나 결과 테이블 삭제 금지

### 관찰과 대응

- `atlas.subscription.transition{operation,outcome}`: 트랜잭션 종료 후 적용, 재생, 롤백, 결과 미확정 구분
- `atlas.subscription.parent.acquire`: 조회 포함 잠금 획득 시간, 발행은 배치 단위
- `atlas.subscription.dunning.mismatch`: 비정상 회차 또는 발행 대상과 미납 상태의 충돌
- 불가능한 전이 한 건이라도 발견하면 쓰기 차단 후 청구 원본 대조
- 잘못된 기간이나 실패 이력이 있으면 해당 발행 배치 전체 롤백
  - 반복되는 선두 오류로 뒤 구독의 발행이 지연되면 청구 중지 후 원본과 상태 대조
- 503은 Retry-After 뒤 같은 키로 최대 두 번 재시도하는 방안 검토(추정), 이후 수동 확인
- 로그와 메트릭에 구매자, 요청 키, 실패 코드 원문 기록 금지

## 상품 검색과 쇼핑 비서 (V14, ADR-0109)

검색은 LLM 없이 동작하고, 쇼핑 비서는 기본 비활성

- 검색: `GET /api/products/search?q=<1~100자>&minPriceWon=&maxPriceWon=&limit=<1~20, 기본 10>`(공개)
  - 공개 판매 중(`ACTIVE` + `ONLINE_STORE`) 상품을 관련도 순으로 반환, `nextCursor`는 항상 null
  - LLM 설정과 무관하게 동작
  - 기존 `GET /api/products?query=`(상품명 부분 문자열, 커서 페이지)는 유지
  - 규칙은 V14 함수 2개
    - `catalog_search_grams(text)`는 한글 음절 2-gram, 영숫자 3-gram 생성, `catalog_search_terms(text)`는 검색어에서 조사 하나와 요청 동사 제거
    - 상품의 `search_grams`, `search_name_grams`는 생성 열이라 상품 쓰기 경로 변경 없이 같은 규칙으로 갱신
  - 데이터베이스 `LC_CTYPE`과 무관(`C`에서도 한국어 검색)
    - `pg_trgm` 전환 시 `C` ctype에서 한글 소실(EXP-120)
    - ctype 확인: `SELECT datctype FROM pg_database WHERE datname = current_database();`(PostgreSQL 18은 `SHOW lc_ctype` 없음)
  - V14는 `product`에 생성 열 2개 추가로 테이블 재작성, GIN 인덱스 생성
    - 그동안 `product` 쓰기, 읽기 대기
    - 소요 시간은 EXP-120 "지연과 마이그레이션 비용" 기준, 상품 수에 비례
  - 후보 탐색: `pg_stats`의 `product.search_grams` 원소 빈도로 최희소 n-gram만 GIN 조회(ADR-0109, EXP-123). 결과는 통계와 무관, 속도만 통계 의존
    - 대량 적재 뒤 autovacuum ANALYZE 대기 회피: `ANALYZE product;` 실행
    - 통계 확인: `SELECT cardinality(most_common_elems::text::text[]) FROM pg_stats WHERE tablename = 'product' AND attname = 'search_grams';`(NULL이면 ANALYZE 전으로 probe가 이름순 선택)
  - 지연 기준(EXP-123, 합성 30만 개, 데이터베이스 실행 시간): p50 65 ms, p95 475 ms. 재측정 시 `load-tests/catalog-search/product-search-scale.sql` 사용
- 쇼핑 비서(기본 꺼짐): 실행 shell에 export
  - 필수: `ATLAS_LLM_ENABLED=true`, `ATLAS_LLM_BASE_URL`(OpenAI 호환, 예 `https://api.openai.com/v1`), `ATLAS_LLM_MODEL`
  - 선택: `ATLAS_LLM_API_KEY`(필요한 공급자만)
  - 다중 공급자(선택): `ATLAS_LLM_MULTI_PROVIDER=true`
    - `atlas.llm.providers` 순서대로 시도. OpenAI는 `OPENAI_API_KEY`와 `ATLAS_LLM_OPENAI_MODEL`, local은 `ATLAS_LLM_LOCAL_BASE_URL`과 `ATLAS_LLM_LOCAL_MODEL`
    - 연결 실패와 429/502/503/504만 다음 공급자로 failover. 응답 시간 초과는 과금 가능성이 있어 failover 제외
    - `model` 또는 `base-url`이 빈 공급자는 건너뜀
    - 계약: [ADR-0138](02-decisions/adr/ADR-0138-multi-provider-llm-failover.md)
    - 계측: `atlas.llm.provider.attempts{provider,outcome}`, `atlas.llm.provider.latency{provider,outcome}`, `atlas.llm.provider.failovers{from,to}`
    - circuit: `ATLAS_LLM_CIRCUIT_BREAKER_ENABLED`(기본 true), `FAILURE_THRESHOLD`(3), `COOLDOWN`(PT30S). `UNAVAILABLE`·`TIMEOUT`만 실패로 세고, cooldown 뒤 probe 한 번([ADR-0139](02-decisions/adr/ADR-0139-llm-provider-cooldown-circuit-breaker.md))
    - dashboard: `ATLAS LLM provider path`(uid `atlas-llm-local`) 패널 1~10. outcome별 호출, 공급자별 성공률, 평균·최대 지연, failover 경로, circuit skip, 선택 구간 합계
    - alert: `AtlasLlmProviderFailureRateHigh`(5분 실패율 20% 초과), `AtlasLlmCircuitOpen`(skip 발생), `AtlasLlmProviderLatencyHigh`(평균 10초 초과), `AtlasLlmFailoverSpike`(0.2회/s 초과). 규칙은 `observability/alerts.yml`, 검증은 `observability/test-alert-rules.sh`
    - 실 호출 증거: `OPENAI_API_KEY`와 `PUSHGATEWAY_URL`을 export한 뒤 `LlmProviderMetricsLiveProbeTest` 실행. key 부재 시 skip, metric 합성 0건
  - key는 `.env.local`에만 두고 커밋, 로그 금지. 활성 상태에서 base URL, model 부재 시 기동 실패
  - 조정 값(기본)
    - 연결: `atlas.llm.connect-timeout`(PT2S) / `atlas.llm.read-timeout`(PT30S) / `atlas.llm.max-attempts`(2, 재시도 대상은 연결 실패와 429/502/503/504). 429 응답 `Retry-After`는 재시도 전 해석과 대기 적용, 5초 초과 시 재시도 중단([ADR-0195](02-decisions/adr/ADR-0195-upstream-retry-after.md))
    - 대화: `atlas.assistant.conversation-token-budget`(30000, 대화별), `atlas.assistant.max-completion-tokens`(600)
    - 실행: `atlas.assistant.max-rounds`(5), `atlas.assistant.max-tool-calls`(8), `atlas.assistant.history-messages`(40)
  - 비용 상한: 토큰 상한 × 모델 단가로 환산(대화당 최대 = 예산 + 호출 1회 프롬프트)
  - 구매자 API(본인 `buyerRef`만): `PUT /api/buyers/{buyerRef}/assistant/spending-cap` `{"capWon": 1~100000000}`, `GET`, `DELETE` 같은 경로. 상한 부재 시 비서의 checkout 미시작
  - 대화: `POST /api/buyers/{buyerRef}/assistant/turns` `{"conversationId": null|<uuid>, "message": "...", "confirmedTotalWon": <선택>}`
    - 응답의 `cart`(서버 계산 장바구니) / `paymentApprovalUrl`(PayPal 승인 링크) / `toolCalls`(도구별 `EXECUTED` / `REFUSED` / `FAILED`와 사유) / `replyReplaced`가 정본
    - 앱은 금액을 `reply` 문장이 아닌 `cart.totalWon`으로 표시
  - 결제 시작 순서: 합계 표시, 구매자 확인, `confirmedTotalWon` 전송, `start_checkout`
    - 구매자 확인: 비서가 `preview_checkout`으로 `cart.totalWon`을 표시하면 앱이 구매자에게 확인받고 다음 차례 요청에 `confirmedTotalWon` 전송
    - 서버 검증: 합계 일치, 상한 이하일 때만 checkout 생성. 기존 `POST /api/checkouts/{id}/payment`와 같은 경로로 승인 링크 수신
    - 이후: 승인, authorize, capture는 기존 흐름 유지. 구매자 미승인 checkout은 기존 만료(`atlas.checkout-window`)가 재고 해제
  - 오류
    - `ASSISTANT_DISABLED`: 503, LLM 비활성
    - `ASSISTANT_UNAVAILABLE`: 503, 공급자 장애, 시간 초과
    - `ASSISTANT_BUDGET_EXHAUSTED`: 409, 대화 한도 소진
    - `CONVERSATION_NOT_FOUND`: 404, 다른 구매자의 대화도 같은 응답
    - `SPENDING_CAP_EXCEEDED`: 409, checkout 트랜잭션이 상한 초과를 거절
  - 도구 목록: `GET /api/assistant/tools`(인증 필요)가 MCP `tools/list` 모양으로 도구 6개와 입력 스키마 반환. MCP 실행 서버 부재
  - 확인 SQL: 대화별 토큰 `SELECT conversation_id, tokens_used, updated_at FROM assistant_conversation ORDER BY updated_at DESC LIMIT 20;` 대화 기록에는 구매자 문장과 상품 정보가 남으므로 보관 기간 정책 확정 전 운영 데이터 활성 금지
- 되돌리기: `ATLAS_LLM_ENABLED=false`로 재시작
  - 검색 API는 유지
  - 스키마 삭제는 ADR-0109 "롤백" 순서 준수

### 쇼핑 비서 실행 예

OpenAI를 첫 공급자로 두고 local OpenAI 호환 endpoint를 fallback으로 두는 실행. API key는 shell 환경 변수로만 넣고 파일과 로그에 남기지 않음

```sh
export OPENAI_API_KEY=...   # shell only
ATLAS_LLM_ENABLED=true ATLAS_LLM_MULTI_PROVIDER=true ATLAS_LLM_OPENAI_MODEL=gpt-4o-mini \
  ATLAS_LLM_OPENAI_BASE_URL=https://api.openai.com/v1 ./gradlew :Atlas-application:bootRun
```

- failover 조건, 계측 이름, circuit 값: 위 "다중 공급자" 항목
- local fallback 변경: `ATLAS_LLM_LOCAL_BASE_URL`, `ATLAS_LLM_LOCAL_MODEL`(둘 중 하나가 비면 해당 공급자 제외)

키 없이 로컬 [Ollama](https://ollama.com)의 Qwen으로 실행: OpenAI 호환 `/v1` endpoint면 어느 모델이든 사용 가능. README "로컬 개발"의 shell에서 이어서 실행하고, `TOKEN`, `BUYER_REF`는 로그인 응답의 `accessToken`, `buyerRef`([계정 인증·복구](#계정-인증복구))

```sh
OLLAMA_HOST=127.0.0.1:11434 ollama serve &   # 이 기기에서만 듣는다
ollama pull qwen2.5:3b
ATLAS_LLM_ENABLED=true ATLAS_LLM_BASE_URL=http://127.0.0.1:11434/v1 ATLAS_LLM_MODEL=qwen2.5:3b \
  ATLAS_LLM_READ_TIMEOUT=PT120S ./gradlew :Atlas-application:bootRun
curl -X PUT "localhost:8080/api/buyers/$BUYER_REF/assistant/spending-cap" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"capWon": 100000}'
curl -X POST "localhost:8080/api/buyers/$BUYER_REF/assistant/turns" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"message": "요가 매트 2개 담아줘"}'
```

- 응답의 `cart`(서버 계산 장바구니)와 `toolCalls`(도구별 실행, 거절과 사유)가 정본
  - 결제는 앱이 보여 준 `cart.totalWon`을 구매자가 확인해 다음 차례에 `"confirmedTotalWon"`으로 보내야 `start_checkout`이 PayPal 승인 링크 생성
  - 상한이 없으면 결제 미시작
- 환율 공급자 기본값 `bok-ecos`는 `BOK_ECOS_API_KEY`가 없으면 환율을 읽지 못해 `start_checkout`이 `PAYMENT_PROVIDER_UNAVAILABLE`로 실패(#748 관측). key 없이 시연하려면 같은 shell에 `ATLAS_EXCHANGE_RATE_PROVIDER=frankfurter` 추가([PayPal Sandbox](#paypal-sandbox))
- 판매자 반품 권고는 LLM 없이 결정 규칙으로 응답하고, 활성 조건과 모델 평가는 [판매자 반품 권고](#판매자-반품-권고-v15-adr-0110)
- 되돌리기: `ATLAS_LLM_ENABLED=false`로 재시작(대화 API는 503 `ASSISTANT_DISABLED`, 검색과 반품 권고는 그대로). 끝나면 `ollama stop qwen2.5:3b`와 `ollama serve` 중지

## 계정 인증·복구

가입부터 MFA, 비밀번호 재설정까지의 API 계약과 시도 한도

- `POST /api/auth/signup`은 검증 메일 전송 요청을 접수하고 `202` 반환
  - 이미 사용 중인 이메일에도 같은 HTTP status/body 반환; SMTP delivery timing 평준화는 미지원
  - 메일 token 검증 후 `POST /api/auth/verify-email`을 호출해야 login 허용
- 같은 응답: `POST /api/auth/email-verification/request`, `/api/auth/password-reset/request`는 account 존재 여부와 무관하게 같은 accepted 응답 반환
- Reset: `POST /api/auth/password-reset/confirm`에서 수행. 기존 refresh family와 미소비 MFA login challenge 전체 revoke
- Login: token/challenge 발급 전 account password hash를 row lock 안에서 재검증. 동시 reset으로 생긴 stale credential 사용 방지
- Login에서 MFA 미사용 시 `tokens` 반환. MFA 사용 시 5분 유효 challenge만 반환하며, `POST /api/auth/mfa/challenge`의 TOTP 또는 단회 recovery code 확인 뒤 token 발급
- 선택형 MFA endpoint: 인증된 account에서 `POST /api/auth/mfa/enroll`로 enrollment 시작, `/api/auth/mfa/enable`로 활성화, recovery code 10개 발급, `/api/auth/mfa/disable`로 해제
- SMTP host, 자격 증명과 발신 주소는 [.env.example](../.env.example)의 환경 변수 참조
  - External `ATLAS_ACCOUNT_MAIL_PUBLIC_BASE_URL`은 HTTPS 필수; HTTP는 loopback 개발 주소만 허용
  - Compose처럼 `ATLAS_ACCOUNT_MAIL_PUBLIC_BASE_URL`을 따로 주지 않으면 `ATLAS_PUBLIC_BASE_URL`을 메일 링크 기준 URL로 사용한다.
  - MFA 설정 전 `ATLAS_ACCOUNT_MFA_ENCRYPTION_KEY`에 `openssl rand -base64 32`로 생성한 32-byte key 설정; 평문 key, 메일 token은 로그나 저장소에 기록 금지
- 사용자용 메일 화면 미구현. Client는 메일의 one-time token을 API 요청 body로 전달; token의 URL, access log 기록 금지

### 인증 메일 전달 (outbox, ADR-0102)

메일 발송은 알림 outbox가 기본, SMTP timeout 5초

- SMTP 연결/읽기/쓰기 timeout은 기본 5초(`ATLAS_SMTP_CONNECT_TIMEOUT_MS`, `ATLAS_SMTP_READ_TIMEOUT_MS`, `ATLAS_SMTP_WRITE_TIMEOUT_MS`)
  - 이전에는 설정 부재로 무한 대기
  - 0은 무한이므로 미사용
- 기본(`ATLAS_ACCOUNT_NOTIFICATION_OUTBOX_ENABLED=true`, 설정하지 않아도 켜짐)
  - 기록: 요청 transaction이 `account_notification_outbox`(V9)에 (계정, 목적) 행만 기록. 토큰, 토큰 해시, 수신 주소는 outbox에 부재
  - 전송: 전용 scheduler 스레드(`atlas-account-notification-`)의 worker가 1초마다 행 하나를 claim하고 토큰을 발급해 전송
  - 합산: 같은 목적의 재요청은 대기 행 하나로
  - 결과: 커밋 직후 종료와 SMTP 오류 30초에서 잃은 메일 0통(EXP-113 C1 0/60, C3 60/60 전달)
  - 비용: 전달 지연(정상 p95 약 2.4초), SMTP 수신 뒤 완료 기록 전 종료 시 같은 사용자에게 중복 1통(앞 메일 토큰 무효)
  - 재시도: 실패마다 `ATLAS_ACCOUNT_NOTIFICATION_INITIAL_BACKOFF`(5초)에서 두 배씩, `ATLAS_ACCOUNT_NOTIFICATION_MAX_BACKOFF`(5분)에서 정지. `ATLAS_ACCOUNT_NOTIFICATION_MAX_ATTEMPTS`(10)회 실패 시 `status='FAILED'`로 잔존, 사용자 재요청 시 대기 복귀
  - 임대: `ATLAS_ACCOUNT_NOTIFICATION_LEASE_DURATION`(2분)은 메일 한 통 최대 전송 시간(SMTP timeout 합)보다 길게 설정
    - worker 전송 중 종료 → 임대 만료 뒤 다른 worker가 새 토큰으로 재전송
    - SMTP 수신 뒤 완료 기록 전 종료 → 같은 사용자에게 2통 전달, 앞 메일 토큰 무효(EXP-113 C5)
  - 지표
    - `atlas.account.notification.outcomes{outcome=sent|retry_scheduled|failed|skipped|stale_claim|poll_failure}`
    - `atlas.account.notification.delivery.delay`(요청부터 전송까지), `atlas.account.notification.pending`, `atlas.account.notification.failed`, `atlas.account.notification.oldest_pending_age`(초)
    - 경보: `failed` 0 초과 또는 `oldest_pending_age`가 backoff 상한(5분) 초과 → SMTP 장애 의심
  - ADR-0128 운영 gate (읽기 전용, DDL 변경 없음)
    - 정의: 인접한 10분 window 3개(총 30분)의 `atlas.account.notification.outbox.dead_live_ratio` 시간평균이 모두 0.2 초과이고, `attempts30m >= 30`, `poll_failure=0`, metrics age `< 120s`일 때
    - 지표: `atlas:notification_outbox_dead_live:ratio10m_w0|w1|w2`, `atlas:notification_outbox_reschedule:ratio10m_w0|w1|w2`, `atlas:notification_outbox_gate:windows_passing`, `attempts30m`, `poll_failures30m`, `metrics_age_seconds`
    - 경보: `AtlasNotificationOutboxGateTriggered`(severity info)는 ADR-0128 재검토 입력이며 DDL, autovacuum, partition 변경 지시가 아님. `AtlasNotificationOutboxGateNotReady`는 metrics age 120초 초과 또는 timestamp 0(worker 비활성) 표시
    - 주의: 0.2는 `n_dead_tup / n_live_tup`(ADR-0128, EXP-147)이고 `atlas.db.queue_table`의 0.2는 `dead/(dead+live)`이므로 같은 값으로 비교 금지
    - dashboard: `grafana/dashboards/atlas-outbox-gate.json` (uid `atlas-outbox-gate`)
    - FAILED 행 확인: `SELECT purpose, attempts, last_failure, requested_at FROM account_notification_outbox WHERE status = 'FAILED' ORDER BY requested_at;` 다시 보내려면 `UPDATE account_notification_outbox SET status = 'PENDING', attempts = 0, available_at = now() WHERE status = 'FAILED';`(SMTP 복구 뒤)
- 되돌리기(rollback 스위치 `ATLAS_ACCOUNT_NOTIFICATION_OUTBOX_ENABLED=false`)
  - 복귀: 재시작하면 커밋 뒤 요청 스레드에서 DB 연결 반환 후 전송하는 경로(SMTP timeout 5초 유지)
  - 손실: 실패를 WARN 한 줄(`Account email delivery failed`)로만 기록. 커밋 직후 종료, SMTP 오류에서 메일 손실(EXP-113 A1b C1, C3)
  - 잔존: 남은 대기 행은 미전송 상태(다시 켜면 전송)
    - 계속 끌 것이면 사용자 재요청 안내 후 `DELETE FROM account_notification_outbox;`로 삭제
    - 테이블은 유지
  - 주의: V9에는 감사 로그도 있으므로 `flyway_schema_history`의 V9 행 삭제 시 다음 기동에서 V9 재실행 → 실패
- 끄는 조건: worker가 SMTP 성공 뒤 완료 기록 전에 반복 종료돼 중복 메일이 문의로 이어지거나, 인증 메일 지연(`atlas.account.notification.delivery.delay` p95)이 흐름 한도 초과 시. 끄기 전에 원인(worker 재시작 반복, SMTP 처리량) 확인

## Seller 계정 정지·폐쇄의 판매·환불·지급 효과 (ADR-0112)

정지와 폐쇄는 판매, 결제 제출과 지급 송금을 막고, 완료 주문은 운영자 환불 경로로 반환

- 정지(`POST /api/internal/accounts/{accountId}/suspension`)나 본인 폐쇄로 Seller에 연결된 계정이 `DISABLED`가 되면 즉시 적용
  - 새 checkout은 `409 PRODUCT_NOT_ORDERABLE`, 정지 전 생성 checkout의 결제 제출은 `409 CONFLICT`(예약은 checkout 만료 sweep이 해제)
  - 캠페인 개설, 입장도 같은 판정으로 차단
  - 해제 시 재판매
- 결제 완료 주문 찾기: `GET /api/internal/accounts/{accountId}/sellers/{sellerId}/orders`(운영자 Basic 인증, `limit`, `cursor`)
- 환불: `POST .../orders/{orderId}/refund`에 `Idempotency-Key` 헤더
  - 범위: 남은 수량 전부를 Seller 환불과 같은 경로로 반환. PayPal 환불 결과를 응답에 포함
  - 멱등: 같은 key 재시도는 같은 환불 반환
  - 거절: 계정 활성 시 409, 출고 시작 주문은 409("Refunds not allowed after shipment begins")
  - 미구현: 출고 시작 주문의 운영자 경로
- 지급 승인: 원래 계정 `ACTIVE` 요구
- 송금 전 재확인: 승인된 지급은 worker가 PayPal 호출 전 재확인. 차단 상태면 outbox 지연
  - 보류 계약: `PayoutHoldCheck`. `last_error_code = 'SELLER_ACCOUNT_DISABLED'`, 진행 중 분쟁이면 `OPEN_DISPUTE`(ADR-0115)
  - 지표: `payout.dispatch.outcomes{result=held}`
- 보류: 송금 시도 미집계. 해제 시 다음 확인에서 운영자 조치 없이 전송(ADR-0118, 아래 "보류된 지급")
- 수동 지급: 미차단(운영자 판단 경로)

## Buyer checkout 보유 상한 (ADR-0113)

한 Buyer의 미결제 checkout 재고 장기 점유 방지를 위해 서버가 cart 잠금 아래에서 확인. 기본값은 `CartCheckoutServiceImpl` 생성자의 `@Value`, Compose는 같은 값을 환경 변수로 전달

| 키 | 기본값 | 환경 변수 | 넘으면 |
|---|---|---|---|
| `atlas.checkout-buyer-limit.open-checkouts` | `1` | `ATLAS_CHECKOUT_BUYER_LIMIT_OPEN_CHECKOUTS` | 409 `CONFLICT`(열린 checkout을 결제하거나 취소하면 다시 된다) |
| `atlas.checkout-buyer-limit.reserved-units` | `50` | `ATLAS_CHECKOUT_BUYER_LIMIT_RESERVED_UNITS` | 400 `INVALID_REQUEST`(미결 예약 + 이번 cart 수량) |
| `atlas.checkout-buyer-limit.expired-hold-cooldown` | `PT30M` | `ATLAS_CHECKOUT_BUYER_LIMIT_EXPIRED_HOLD_COOLDOWN` | 409 `CONFLICT`(이 구간 안에 만료시킨 hold와 같은 SKU) |
| `atlas.checkout-buyer-limit.cancelled-hold-budget` | `PT5M` | `ATLAS_CHECKOUT_BUYER_LIMIT_CANCELLED_HOLD_BUDGET` | 409 `CONFLICT`(같은 SKU 취소 보유 시간 합이 이 값 이상, ADR-0115 3절) |
| `atlas.checkout-buyer-limit.sku-hold-budget` | `PT15M` | `ATLAS_CHECKOUT_BUYER_LIMIT_SKU_HOLD_BUDGET` | 409 `CONFLICT`(SKU 미결제 보유 예산, ADR-0117. 아래 설명) |
| `atlas.checkout-buyer-limit.sku-hold-budget-window` | `PT2H` | `ATLAS_CHECKOUT_BUYER_LIMIT_SKU_HOLD_BUDGET_WINDOW` | 예산 집계 구간. 쿨다운 구간 이하이면 예산 검사 비활성 |

- 같은 Idempotency-Key 재시도는 모든 상한보다 먼저 기존 checkout 반환
- 쿨다운 두 계기(만료, 취소 보유 시간 합)는 같은 구간(`expired-hold-cooldown`) 사용
  - 빠르게 취소하고 다시 사는 흐름은 합 5분 미만이면 미차단
  - PayPal 화면에서 5분 넘게 머문 뒤 취소한 Buyer는 같은 SKU를 30분 동안 재점유 불가
- SKU 미결제 보유 예산(ADR-0117)
  - 동기: Buyer별 쿨다운은 식별자마다 따로 적용. 계정 4개가 window(10분)씩 돌아가며 잡으면 쿨다운(30분)이 끝난 첫 계정이 다시 점유(EXP-127)
  - 계산: SKU마다 지난 2시간 동안 결제 없이 끝난(만료, 취소) hold의 `수량 × 보유 초`를 모든 Buyer에 걸쳐 합산
  - 차단: 위 합이 `재고 × 15분` 이상이면 대상 Buyer의 새 hold를 409로 거절
    - 대상: 그 2시간 안에 그 SKU hold를 결제 없이 놓은 Buyer(만료 1회, 또는 취소 보유 합 5분 이상)
  - 재고 정의: 현재 판매 가능 수량 + checkout 보유 수량
  - 예외: 첫 구매 Buyer와 짧게 취소한 Buyer는 미차단. 재고가 많은 SKU는 같은 보유량의 재고 대비 비중이 작아 예산 미도달
- 되돌리기
  - 상한: 크게 올리면 코드를 되돌리지 않고 검사를 사실상 비활성
  - 전체 해제: `expired-hold-cooldown=PT0S` → 만료, 취소, SKU 예산 셋 다 비활성
  - 취소만 해제: `cancelled-hold-budget`을 크게(예: `PT24H`) 설정
  - SKU 예산만 해제: `sku-hold-budget-window=PT0S`(쿨다운 구간 이하) 설정
  - 잔존: V20 인덱스는 롤백 뒤에도 유지
  - 부하 하네스: 아래 "부하, 성능 검증"의 Buyer 미결 checkout 상한 항목대로 값 상향(쿨다운 `PT0S`가 예산도 비활성)
- 다시 볼 신호
  - 409(미결 checkout)가 하루 checkout 시도의 1% 초과
  - "이전 checkout 때문에 주문할 수 없다"는 민원
  - 쿨다운 409 민원(만료, 취소), SKU 예산 409 민원
  - 대량 구매 Buyer에게서 400(수량 상한)
- 409 수 확인: `http_server_requests{uri="/api/buyers/{buyerRef}/cart/checkout",status="409"}`
- 응답 구분 불가: 모든 409에 같은 `code`(`CONFLICT`)와 같은 한국어 `detail`로 응답. 내부 사유 문장(`OrderException` 메시지)은 응답, 로그에 미기록(`GlobalExceptionHandler`)
  - 따라서 어떤 상한인지는 아래 질의와 Buyer의 최근 checkout 상태로 판단
- 독점 의심 SKU 찾기: 아래 질의는 지난 2시간 동안 결제 없이 끝난 hold를 SKU별로 합산해 재고 대비 몇 분어치인지 표시
  - 판정: `unpaid_stock_minutes` 15 이상이면 예산 적용 상태. `buyers`는 그 hold를 만든 Buyer 수
  - 한계: 2시간 10분마다 새 계정 13개 이상을 쓰는 hoarder는 이 검사로도 계속 포착 가능(계정마다 window 1회)
  - 대안: 그런 SKU는 캠페인 대기열(ADR-0088, 상품 `ONLINE_STORE` 채널 끄기 + SKU admission policy + Campaign)로 이전. 대기열은 구매자당 live ticket 1개, ticket당 1개라 hoarder가 계정 수보다 많이 잡지 못함(EXP-127 (a))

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

## 통합 감사·도메인 이벤트 로그 (V9, ADR-0102)

운영자 조치를 같은 transaction에서 추가 전용 로그로 기록하며 항상 활성

- 항상 활성
  - 생성: 운영자 조치 6개 테이블에 행이 들어가면 같은 transaction에서 로그에 한 행 생성
    - `account_suspension_action`, `payment_recovery_operator_action`, `paypal_webhook_retry_operator_audit`
    - `seller_payout_profile_action`, `settlement_payout_operator_action`, `paypal_balance_report_disposition`
  - 불변: 로그는 UPDATE, DELETE, TRUNCATE 거절
  - 제외: 재고 조정, 이동(`inventory_capacity_adjustment`, `inventory_transfer`)은 판매자 쓰기 경로라 대상 제외(EXP-113 H21: 트리거가 조정 쓰기 p99를 45% 증가). 재고 이력은 원본 테이블에서 조회
- 예외 하나: 정지 Seller 주문의 운영자 환불은 `order_refund_request`가 Seller 환불과 같은 표라 트리거 미적용
  - 기록: 환불 예약과 같은 transaction에서 `event_type = 'ORDER_REFUND_BY_OPERATOR'`(`aggregate_type = 'order'`)로 직접 한 행(ADR-0112)
- 열
  - 시각, 원본: `occurred_at`(원본 `created_at`) / `source_table` / `source_id`(원본 행) / `tx_id`
  - 사건: `event_type`(예: `ACCOUNT_SUSPEND`, `PAYOUT_<action>`, `BALANCE_REPORT_<disposition>`)
  - 대상: `aggregate_type`, `aggregate_id`(예: `payout`/지급 ID, `account`/계정 ID)
  - 행위자, 본문: `actor`(원본에 없으면 NULL) / `payload`(원본 행에서 `reason` / `idempotency_key` / `request_facts_sha256`를 뺀 jsonb)
- 운영자별 조치: `SELECT occurred_at, event_type, aggregate_type, aggregate_id FROM domain_audit_event WHERE actor = '<account id>' ORDER BY occurred_at DESC LIMIT 100;`
- 대상별 이력: `SELECT occurred_at, event_type, actor FROM domain_audit_event WHERE aggregate_type = 'payout' AND aggregate_id = '<payout id>' ORDER BY occurred_at;` 사유 원문은 `source_table`, `source_id`로 원본에서 조회
- consumer 연결 시 ADR-0067과 같이 `tx_id < pg_snapshot_xmin(pg_current_snapshot())` 범위까지만 읽어 커밋 순서 역전 회피
- 새 감사 테이블 생성 시 `record_domain_audit_event()`의 `CASE`에 매핑을 더하고 `AFTER INSERT` 트리거 적용
  - 매핑 부재 시 그 테이블의 INSERT 실패(누락의 조용한 통과 방지)
  - 운영자 조치가 아닌 잦은 쓰기 경로(판매자, 구매자 요청마다 쓰는 테이블)는 넣기 전에 EXP-113 H21과 같은 방법으로 쓰기 비용 측정
- 되돌리기: 트리거만 끄려면 `DROP TRIGGER <table>_audit ON <table>;`, 전부 없애려면 이어서 `DROP TABLE domain_audit_event; DROP FUNCTION record_domain_audit_event(); DROP FUNCTION reject_domain_audit_event_mutation();`(소유 계정)

## 감사·이벤트 테이블 추가 전용 가드 (V11, ADR-0105)

감사, 이벤트 8개 테이블을 DB 트리거가 보호하며 항상 활성

- 항상 활성
  - 운영 코드가 UPDATE/DELETE/TRUNCATE하지 않는(사용처 0건, EXP-116) 감사, 이벤트 테이블 8개를 V7 원장처럼 DB가 보호
  - 행 단위 `BEFORE UPDATE OR DELETE`와 문장 단위 `BEFORE TRUNCATE` 트리거가 SQLSTATE `P0001`로 거절
  - 슈퍼유저, 소유 계정도 동일
  - 새로 가드한 6개(`<테이블>_is_append-only`)
    - `inventory_capacity_adjustment`, `account_suspension_action`, `payment_recovery_operator_action`
    - `seller_payout_profile_action`, `settlement_payout_operator_action`, `order_inventory_event`
  - V1의 행 가드에 TRUNCATE 가드만 더한 2개(메시지는 V1 그대로): `inventory_transfer`(`inventory transfer audit is append-only`), `paypal_webhook_retry_operator_audit`(`operator retry audit rows are immutable`)
  - `paypal_webhook_retry_attempt_history`는 대상 제외. 시도 행이 `CLAIMED`로 들어와 한 번 종결 UPDATE를 수신(V1 트리거가 그 전이만 허용)
- INSERT 경로에는 미발동. 가장 자주 쓰는 `order_inventory_event`(예약 상태 전이마다)의 INSERT 비용은 EXP-116 H4에서 측정
- 적용: 새 이미지를 기동하면 Flyway가 V11을 적용
  - `CREATE TRIGGER`는 테이블마다 `SHARE ROW EXCLUSIVE` 잠금을 잠깐 잡아 그동안 그 테이블의 쓰기가 대기
  - 행을 읽지 않으므로 시간은 행 수와 무관
  - 기존 행은 미검사
- 확인: `SELECT c.relname, t.tgname, t.tgenabled FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid WHERE t.tgfoid = 'reject_append_only_mutation'::regproc OR t.tgname IN ('inventory_transfer_no_truncate', 'paypal_webhook_retry_operator_audit_no_truncate') ORDER BY 1, 2;`가 V11의 트리거 14개를 모두 `O`(켜짐)로 표시
- 정정(break-glass): 감사 행은 고치지 않는 원칙
  - 꼭 필요하면 소유 계정으로 한 트랜잭션에서 `ALTER TABLE <테이블> DISABLE TRIGGER <테이블>_append_only;` 실행, 수정, `ENABLE TRIGGER`, `COMMIT`(원장 정정 절과 같은 순서)
  - 사유와 문장을 변경 기록에 기록
- 런타임 역할 분리(옵트인)를 쓰면 V11 적용 뒤 `scripts/db/runtime-role.sql`을 다시 실행. 이 스크립트가 원장 3개와 감사 및 이벤트 12개(위 8개 / `domain_audit_event` / `paypal_balance_report_run` / `_row` / `_disposition`)의 UPDATE/DELETE를 런타임 역할에서 회수
- 롤백: `psql -v ON_ERROR_STOP=1 -1 -f scripts/db/rollback/V11__undo_audit_append_only_guards.sql`(소유 계정)
  - 범위: V11의 트리거 14개와 함수 1개만 삭제. V1의 행 가드와 데이터는 기록
  - 재적용: 마지막 줄이 `flyway_schema_history`의 V11 행을 지워 같은 이미지가 다시 V11을 적용
  - 앱 롤백: V11 이전 이미지로 되돌리는 경우에도 이 스크립트를 먼저 실행(V7 롤백과 같은 이유)
  - 미롤백: 역할 스크립트의 회수(앱이 이 테이블 미수정)
- 시험이 이 테이블을 비울 때는 `AppendOnlyTestReset.clear(jdbc, "<테이블>")`(한 연결에서 `session_replication_role = replica`)을 사용. 운영 코드는 미사용

## 판매자 반품 권고 (V15, ADR-0110)

권고는 읽기 전용이며 돈 이동과 무관. 기본은 결정 규칙

- 요청 본문
  - `reason`: `CHANGED_MIND` / `DEFECTIVE` / `DAMAGED_IN_DELIVERY` / `WRONG_ITEM` / `NOT_AS_DESCRIBED` / `OTHER` 중 하나
  - `note`: 선택, 500자 이하. `reason`이 있을 때만 수신(없으면 400, DB 제약 `order_return_reason_note_check`도 차단)
- 멱등: 같은 `Idempotency-Key` 재요청은 사유, 텍스트까지 동일 요구. 다르면 409
- 판매자 권고 요청: `POST /api/sellers/{sellerId}/orders/{orderId}/returns/{returnId}/recommendation`에 줄마다 상태 하나씩 전송(`{"items":[{"orderItemId":"…","condition":"OPENED"}]}`)
  - 상태: `UNOPENED` / `OPENED` / `USED` / `DAMAGED` / `DEFECT_CONFIRMED` / `NOT_RETURNED`
  - 거절: 수령 전이거나 검수 결과가 이미 있으면 409
- 응답 필드
  - 결정: `decision`(`APPROVE_FULL`/`APPROVE_PARTIAL`/`REJECT`/`HUMAN_REVIEW`), 근거 코드 `reasons`
  - 줄별: `suggestedResult`, `refundAmountWon`, `returnWindowEndsAt`
  - 합계: `PASSED` 권고 줄의 `refundAmountWon`
  - 구매자 입력: `reason`, `reasonNote`. `reasonNote`는 구매자 원문이며 결정에 미사용
  - 미전송: buyerRef
- **권고는 돈을 움직이지 않는 판정**
  - 따르려면 줄별 `suggestedResult`를 `PUT .../returns/{returnId}/inspection`에 전송
  - 환불은 그 호출만 실행하고, 그 호출이 주문 행 잠금 아래에서 수량과 금액을 다시 계산
  - `HUMAN_REVIEW`이면 판단하지 못한 줄의 `suggestedResult`가 null이므로 판매자가 직접 결정
- 설정: `ATLAS_ORDER_RETURN_RECOMMENDATION_REVIEW_AMOUNT_WON`(기본 300000, 원, 포함)
  - 승인 쪽 합계가 넘으면 `HUMAN_REVIEW`
  - 근거 없는 가정값
  - 반품 기간은 `ATLAS_ORDER_RETURN_WINDOW`를 같이 쓰고, `ATLAS_ORDER_RETURN_WINDOW_ENFORCED=false`로 접수 거절을 꺼도 권고는 기간 밖 줄을 거절로 판정
- 권고는 미저장(같은 입력이면 같은 결과). 근거 코드와 판정 표는 ADR-0110, 평가는 EXP-121
- LLM 검토 층: 쇼핑 비서와 같은 `ATLAS_LLM_*` 연결 설정 사용. 켜는 스위치는 별도 `ATLAS_ORDER_RETURN_RECOMMENDATION_LLM_REVIEW_ENABLED`(기본 false)([상품 검색과 쇼핑 비서](#상품-검색과-쇼핑-비서-v14-adr-0109)의 쇼핑 비서 항목, ADR-0114)
  - 호출: 둘 다 켜면 구매자 글이 있는 권고만 LLM을 한 번 호출
  - 모델: 라벨 60건 평가(`ReturnRecommendationLiveReviewEvaluation`, EXP-122)의 통과 기준을 넘은 모델에만 활성. qwen2.5 3b, 1.5b는 미통과
  - 권한: LLM은 승인을 `HUMAN_REVIEW`로 내리거나(`reviewDowngraded=true`) `explanation`을 붙이기만 가능. `ruleDecision`은 규칙 결과
  - 실패: 꺼짐, 실패, 형식 위반이면 규칙 결과만 반환
  - 선행: 실제 판매자에게 켜기 전 권고 감사 저장(ADR-0110 결정 5)
- 롤백: 앱만 이전 버전으로 롤백. V15 컬럼은 nullable이고 이전 앱이 무시

## PayPal Balance report 대사

CSV 한 파일을 업로드해 report와 capture/refund를 exact ID로 대조하며 기본 비활성

- PayPal merchant portal에서 내려받은 Balance Reconciliation report CSV의 단일 파일 업로드 지원. 공식 [Balance report 문서](https://developer.paypal.com/reports/balance)와 [공개 CSV sample](https://www.paypalobjects.com/ppdevdocs/Sample-Balance%20Report-CCOP.csv) 기준의 header-driven parsing
- `POST /api/internal/settlement/paypal/balance-report/reconciliation`의 multipart `report` 필드로 업로드
  - 응답에 report SHA-256, 행별 `MATCHED` / `UNMATCHED` / `DUPLICATE` / `MISMATCH`, PayPal `Transfer ID` 참조 포함
  - Gross amount와 report에 포함된 fee/net amount도 행 결과에 보존
- 기본 비활성: Account-sensitive 결과 보호
- 활성화 설정: `ATLAS_SETTLEMENT_REPORT_OPERATOR_ENABLED=true`, 전용 `ATLAS_SETTLEMENT_REPORT_OPERATOR_USERNAME`, 최소 32-character `ATLAS_SETTLEMENT_REPORT_OPERATOR_PASSWORD`
- 인증: Stateless HTTP Basic. 외부 TLS ingress, `Authorization` header log redaction, 전용 secret 저장소와 rotation 정책을 적용
- 미등록: Enabled가 true가 아니면 operator API 미등록
- 단일 파일 최대 10 MiB, detail 행 최대 10,000개. 분할 생성된 report의 일부 파일만으로는 완전 대사가 불가능하므로 `Total files > 1` 입력 거절
- 대조 규칙
  - Sale: report `Record ID == provider_capture_id`
  - Refund: `Record ID == provider_refund_id` 및 `Related Record ID == refund.capture_id == provider_capture_id` exact equality
  - 금지: top-level Order ID, fuzzy, amount-only matching
- `MATCHED` 조건: capture/refund provider 상태 confirmed, provider currency와 signed gross amount까지 일치
- 분류: 누락, 미확정은 `UNMATCHED`
  - report/provider facts 충돌 또는 ambiguous ID는 `MISMATCH`
  - report 내부 동일 ID 반복은 `DUPLICATE`
- 응답: `Related Record ID`, `Original Record ID` 보존
  - internal attempt/refund ID와 journal 값은 미응답
  - `providerIdMappingStatus=EXACT_PROVIDER_ID_WITH_AMOUNT_CURRENCY_VALIDATION`
- 미보장: 공식 자료는 각 ID 필드 의미만 설명. 보편적 Balance report `Record ID`와 Orders/Payments API ID crosswalk는 미보장
- 검증 범위: exact equality는 행별 candidate check. 실제 merchant entitlement, report version, ID 행 검증은 Live gate LG-1 담당
  - LG-1이 닫히기 전 불확실한 행은 `UNMATCHED`로 잔존
- 선행: 운영 report를 쓰기 전에 실제 merchant report 한 개를 dry-run 확인(Live gate LG-1, [ADR-0095](02-decisions/adr/ADR-0095-balance-report-id-crosswalk-evidence-and-live-gate.md))
- ID 교차 검증: 실제 Sandbox 거래 기록 사용. 미확정 row는 계속 `UNMATCHED`
- `Transfer ID`는 PayPal 문서상 bank statement line과 대조할 식별자. 은행 거래 내역을 별도로 받지 않는 본 endpoint는 은행 입금 수령을 증명하지 않으며 payout 결과에 `NOT_VERIFIED_FROM_PAYPAL_REPORT_ALONE` 표시
- 원본 report 저장이나 자동 SFTP 수집 미지원. 결과 응답만으로 감사 기록 생성 가능하나 보존 시 report hash와 결과를 접근 통제된 외부 감사 저장소에 보관

## 검증된 거래 정합성

- 한정 판매 재고 행 하나의 처리 한계: 약 772.7/s, offered 1,000/s에서 dropped 4,548건, p95 2.7초. 앱 인스턴스 증가만으로 같은 재고 행 병목이 풀리지 않는 조건은 [EXP-131](03-experiments/EXP-131-hot-sku-order-coordinator-ceiling-baseline.md)
- 2-JVM 동시 PayPal 반환: capture 호출 196건 → 100건, request ID별 중복 호출 96건 → 0건. 조건과 반복 수는 [EXP-132](03-experiments/EXP-132-two-jvm-payment-capture-remeasurement.md)
- Kafka `pause20`: DB event 2,000건, topic distinct 2,000건, lost 0, first-delivery 위반 0
  - 중복 2/8/10 → 108/108/108, reconnect 원인 분리는 후속. [EXP-155](03-experiments/EXP-155-kafka-pause20-before-after.md)
- 주문 환불, capture, 정산 journal 장기 drift: read-only finding과 운영자 조회, 해결 API, 자동 자금 이동 0건([ADR-0135](02-decisions/adr/ADR-0135-reconciliation-finding-operator-review.md))

## DB 스키마 baseline과 마이그레이션

DB 스키마는 `Atlas-application/src/main/resources/db/migration/V1__baseline.sql` 하나로 시작

- 이전 증분 마이그레이션(V1~V75): 배포 전이라 같은 최종 스키마를 만드는 기준 마이그레이션으로 대체
- 이전 버전 로컬 DB: Flyway 이력 불일치 → `docker compose down -v`로 볼륨 삭제 후 재기동
- 이후 변경: 이미 있는 마지막 번호 다음 번호(`V<다음 번호>__...`)로 추가
- 새로 시작: 빈 데이터베이스에서 시작하는 경우만 지원하고 기존 데이터의 자동 변환, backfill은 미지원([ADR-0006](02-decisions/adr/ADR-0006-v6-clean-start.md), 구 V6 결정. 현재 baseline에 기존 행을 검사해 중단하는 guard는 없음)

## 선택 구성 실행

기본 비활성인 선택 구성을 켜는 절차

### PayPal Payouts Sandbox (opt-in)

PayPal Payouts 자동 송금: 구매자 결제와 별도 경로, 기본 비활성

- 전제 조건
  - Payouts 권한이 있는 Sandbox 앱
  - Seller가 연결한 verified account, operator가 검토한 수취 국가(기본 allowlist `US`)
  - USD 지급 스냅샷, audit reason
- 제한: API는 임의 receiver email 미수신, 미반환

활성화 전 PayPal Sandbox Business 계정의 Payouts 권한과 recipient profile 적격성을 확인. JWT/MFA와 다른 전용 32-byte recipient encryption key를 생성. 아래 값을 `.env.local`에 설정하고 현재 shell에만 로드

```sh
ATLAS_PAYPAL_PAYOUTS_ENABLED=true
ATLAS_PAYPAL_PAYOUT_RECIPIENT_ENCRYPTION_KEY=<base64-32-byte-key>
ATLAS_SETTLEMENT_PAYOUT_OPERATOR_ENABLED=true
ATLAS_PAYPAL_PAYOUT_WORKER_ENABLED=false
```

운영자 account: 사람마다 따로 소유([ADR-0092](02-decisions/adr/ADR-0092-payout-operator-person-identity-and-maker-checker.md))

- 생성: 일반 signup, 이메일 검증, **TOTP MFA 등록** 순서
- 부여: DB 권한자가 `payout_operator_account`에 행을 넣어 부여. 첫 운영자와 이후 운영자 모두 동일
- 차단: 이 표에 행이 하나도 없으면 운영자 경로는 모두 403
- 의도: 앱은 부여 API를 미제공(권한 부여 경로가 앱에 생기면 그 경로가 새 관문이 됨)

```sql
-- 부여. granted_by는 부여한 DB 사용자가 자동으로 남는다.
INSERT INTO payout_operator_account (account_id) VALUES ('<operator-account-id>');
-- 해제. 행을 지우지 않고 revoked_at만 채운다. 이미 발급된 access token(10분)에도 다음 요청부터 바로 적용된다.
UPDATE payout_operator_account SET revoked_at = now() WHERE account_id = '<operator-account-id>';
```

- 인증: 운영자 호출은 `Authorization: Bearer <access token>`. 감사 행의 actor는 account id
- 분리 원칙
  - 프로필을 검증한 사람은 그 지급을 승인 불가(403 `SEPARATION_OF_DUTIES`)
  - 수동 지급에서 승인한 사람은 송금 기록 불가
  - 송금을 기록한 사람은 확인 불가
  - 운영자 자신의 account가 수취 account인 프로필은 그 운영자 검증 불가
- 최소 인원: 소규모 팀은 운영자 두 명 이상을 배정

- 수용: 운영자 access token은 **MFA challenge(TOTP 또는 recovery code)를 마친 세션에서 발급된 것만**([ADR-0094](02-decisions/adr/ADR-0094-payout-mfa-session-and-resolution-controls.md))
- 거절: 비밀번호만으로 만든 세션, MFA 재등록 전에 만든 세션은 403
- V6 적용 직후: 모든 운영자 세션이 한 번 거절되므로 재로그인 후 MFA 통과
- 4-eyes: 재큐(`requeue`), provider 검토 해소(`resolve-provider-review`), 수동 지급의 송금 없음 확정(`manual-no-transfer`)은 같은 지급의 승인자(또는 송금 기록자)와 다른 운영자에게만 허용
  - 위반 시 403 `SEPARATION_OF_DUTIES`
- 단독 가능: 취소와 송금 전 실패 기록

**되돌리기(rollback):** `ATLAS_SETTLEMENT_PAYOUT_OPERATOR_IDENTITY=shared-credential`로 재기동하면 기존 HTTP Basic 단일 자격 증명 모드로 복귀. 이때 `ATLAS_SETTLEMENT_PAYOUT_OPERATOR_USERNAME`(비어 있지 않게)과 32자 이상 `ATLAS_SETTLEMENT_PAYOUT_OPERATOR_PASSWORD`가 필요하고, 감사 actor는 사람을 구분하지 못하며 승인자 분리 규칙 미적용(기동 로그에 WARN). 긴급 우회가 아니라 되돌리기 수단

- 순서: worker를 끈 채 profile 생성, operator 검토 통과, 지급 요청, operator 승인. 마지막으로 immutable outbox intent 생성 확인
- 전환: Profile, 국가, 암호화 key, Sandbox entitlement 확인 후에만 `ATLAS_PAYPAL_PAYOUT_WORKER_ENABLED=true`
- 제한: 적격하지 않은 profile은 자동 전송 미실시
  - 별도 manual route는 외부 증빙과 operator audit 요구
  - Live credential과 실계좌는 미사용

#### 보류된 지급 (ADR-0118)

- 보류 사유(`SELLER_ACCOUNT_DISABLED`, `OPEN_DISPUTE`)가 있는 지급은 PayPal 미호출
  - 행은 `PENDING`이고 `last_error_code`에 사유가 잔존
  - 보류는 `attempt_count` 미증가
- 재확인 간격은 승인 뒤 지난 시간의 10%다
  - 최소 1분, 최대 `ATLAS_PAYPAL_PAYOUT_WORKER_HOLD_RECHECK_MAX_INTERVAL`(기본 `PT1H`)이고, 지급마다 80~120% 분포
  - 보류 한 건은 처음 1시간에 약 28번, 10시간이 지나면 시간당 1번 확인
  - 풀린 뒤에는 그 시점 간격(최대 약 72분)과 worker 간격 안에 1회 전송
- 보류 행 보기: `SELECT last_error_code, count(*), min(first_enqueued_at) FROM settlement_payout_dispatch_outbox WHERE status = 'PENDING' AND last_error_code IN ('OPEN_DISPUTE', 'SELLER_ACCOUNT_DISABLED') GROUP BY 1`. 지표 `payout.dispatch.outcomes{result=held}`는 확인 횟수
- 넘기지 않은 지급(outbox `provider_handoff_at`이 비어 있음, V21): 승인 뒤 `ATLAS_PAYPAL_PAYOUT_WORKER_MAX_HOLD_AGE`(기본 `P60D`)가 지나면 `NEEDS_REVIEW`(`MAX_HOLD_AGE`)
- 넘긴 이력이 있는 지급: worker가 PayPal 생성 요청 직전에 `provider_handoff_at` 기록. 그 값이나 `provider_batch_id`가 있으면 지금처럼 29일(`MAX_ATTEMPTS_OR_AGE`, `sender_batch_id` window)
- 판단 기준: 지급 상태(`APPROVED`, `DISPATCHING`)로는 미판단
- requeue(`POST /api/internal/settlement/payouts/{payoutId}/requeue`)는 `attempt_count`만 0으로 되돌리고 `first_enqueued_at` 미변경. 넘기기 전 지급에서 그 시각은 승인 때 고정한 환율 스냅샷의 나이이고(ADR-0030), 넘긴 이력이 있는 지급에서는 `sender_batch_id` window의 시작(ADR-0118 결정 7)
  - 이미 나이 한도에 닿은 지급: requeue는 409로 거절, 행, 나이, 감사 기록 미변경
  - 메시지(넘기기 전): "Payout FX snapshot is older than the unsent payout age limit …"
  - 메시지(넘긴 이력): "Payout may have reached PayPal and is past its age limit …"
  - 확인: PayPal 지급 내역에서 그 `sender_batch_id`의 배치가 없는지 확인
  - 종료: `POST /api/internal/settlement/payouts/{payoutId}/resolve-provider-review`에 `outcome: NOT_PAID`(수수료 0 USD 증거, 4-eyes)
  - 결과: 지급은 `FAILED`(`OPERATOR_CONFIRMED_NO_TRANSFER`)
    - 판매자는 보류가 풀린 뒤 다시 지급 요청
    - 새 지급은 그날 환율과 현재 수취인 프로필로 다시 승인
  - 배치 존재: `PAID`, `NOT_PAID` 중 PayPal 결과에 맞는 쪽으로 종료
  - 한도 안에서 검토로 간 넘기기 전 지급(예: #786 이전에 보류가 시도 한도를 써서 `MAX_ATTEMPTS_OR_AGE`가 된 행)은 requeue하면 다시 대기. 보류 중이면 60일 한도까지 기다렸다가 풀린 뒤 승인 때의 같은 USD 금액으로 1회 전송
  - 검토 중인 지급이 어느 쪽인지 보기: `SELECT payout_id, last_error_code, provider_batch_id IS NOT NULL OR provider_handoff_at IS NOT NULL AS may_have_reached_paypal, now() - first_enqueued_at AS age FROM settlement_payout_dispatch_outbox WHERE status = 'NEEDS_REVIEW' ORDER BY first_enqueued_at`
- 보류 행이 100건을 넘으면 worker claim 자리(기본 시간당 720행)를 나눠 쓰기 시작. `ATLAS_PAYPAL_PAYOUT_WORKER_BATCH_SIZE`를 올리거나 간격 상한을 상향(ADR-0118 재검토 조건)

### 독립 inventory-location 실행

분리된 inventory runtime: 기존 `Atlas-application`과 독립 실행

- 도구: JDK 25, Docker Compose. Compose가 `build/libs`의 JAR을 bind mount하므로 아래 `bootJar` 단계를 먼저 실행
- PostgreSQL: location A/B가 각각 사용
- coordinator: PostgreSQL과 loopback-only Mailpit SMTP는 추적되는 [`load-tests/compose-order-coordinator.yaml`](../load-tests/compose-order-coordinator.yaml)에서 함께 제공
- 파일: Compose 정의는 저장소. service token 같은 비밀값을 담는 `inventory.env`만 git-ignore된 `$ATLAS_LOCAL/out`에 유지
- 네트워크: 기존 root `postgres` volume 미사용. internal API와 모든 host port는 loopback에만 bind

```sh
. load-tests/lib/atlas-local.sh   # ATLAS_LOCAL 정의
mkdir -p "$ATLAS_LOCAL/out/distributed-fulfillment"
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
} > "$ATLAS_LOCAL/out/distributed-fulfillment/inventory.env"
chmod 600 "$ATLAS_LOCAL/out/distributed-fulfillment/inventory.env"
./gradlew --no-daemon :Atlas-inventory-location:bootJar :Atlas-application:bootJar
# JAR는 bind mount이므로 다시 빌드한 JAR을 적용하려면 container를 재생성한다(`--force-recreate`). DB volume은 유지된다.
docker compose --env-file "$ATLAS_LOCAL/out/distributed-fulfillment/inventory.env" \
  -p Atlas-inventory -f load-tests/compose-inventory-location.yaml -f load-tests/compose-order-coordinator.yaml up -d --wait --force-recreate
```

분리된 inventory runtime의 order-side coordinator API: 선택형

- token: Internal service token은 git-ignore된 로컬 env 파일에만 보관
- 기본(flag off): Buyer cart checkout은 monolith inventory path 사용
- flag on: 아래와 같이 remote reservation workflow에 연결
- 경계: Internal coordinator route는 remote reservation, location별 상태, 부분 실패 보상, 재조정을 별도로 검증

```sh
. load-tests/lib/atlas-local.sh
set -a
. "$ATLAS_LOCAL/out/distributed-fulfillment/inventory.env"
set +a
java -jar Atlas-application/build/libs/Atlas-application.jar
```

- 예약 생성: `POST /api/internal/order-inventory/reservations`는 `Idempotency-Key`, order UUID, location별 Seller, SKU allocation 수신
- 기본 응답은 `202 Accepted` + `PENDING` workflow. `Location: /api/internal/order-inventory/reservations/{workflowId}` polling
- `GET /{workflowId}/status`: polling 전용 header 조회
- `POST /statuses`: 최대 100개 workflow 상태 batch 조회. 개별 polling 요청 수 감소
- `X-Reservation-Callback-Url`: terminal 상태를 webhook으로 받을 URL. http/https 공개 host만 허용, loopback, 사설, link-local, local 이름은 400
- callback outbox: 최대 8회 재시도, 실패 시 DEAD, `SENDING` lease는 read timeout × claim size + 10초
- lease 만료 행은 다음 poll에서 재claim; `delivered`/`retry`/`defer`는 `delivery_state=SENDING`일 때만 갱신
- status read는 `ReservationStatusReader` 전용 pool(`status-read.max-pool-size`, 기본 5)로 분리
- `RESERVED`: 모든 원격 예약 응답과 잔여 TTL 확인 완료. 다음 업무 단계는 각 location의 `expiresAt` 전에 시작
- gate 장애: 기본 fail-closed로 `503 INVENTORY_UNAVAILABLE`/retry. `fail-open=true`일 때만 202 통과
- `RETRY_PENDING`/`COMPENSATION_REQUIRED`: `202` 상태 조회 대상. polling 1초 시작, 최대 5초 backoff
- `FAILED`/`NEEDS_REVIEW`: terminal. 409 응답과 `lastErrorCode` 기록, 결제·매입 시작 금지
- 복구 상태: `GET /api/internal/order-inventory/reservations/{workflowId}` (같은 서비스 토큰)
- 취소: `POST /api/internal/order-inventory/reservations/{workflowId}/cancel`
  - 모든 location 해제: `200`(`CANCELLED`)
  - 결과 불확실: `202`(`CANCEL_PENDING`, recovery worker 재시도)
  - 자동 해제 불가: `409`(`NEEDS_REVIEW`)

- 흐름: checkout을 `RESERVATION_PENDING`으로 저장하고 admission gate를 적용, `async-submit=true`(기본)면 원격 예약을 recovery worker에 맡기고 요청은 즉시 반환, `false`면 finalizer가 같은 요청에서 원격 예약을 완료, 모든 원격 예약 확인 시 `RESERVED`
- finalizer 복구: `FOR UPDATE SKIP LOCKED` lease로 오래된 checkout을 회수하고, workflow mapping 없는 checkout은 `FAILED`로 정리, `NEEDS_REVIEW` workflow도 주문을 `FAILED`로 닫아 queue head 점유 방지, 한 checkout의 예외가 같은 poll의 다른 checkout 차단을 방지
- 결제: PayPal 승인까지만 진행한 뒤 모든 원격 예약을 claim하고 매입
- claim 거절: 만료, 취소면 매입하지 않고 승인 void
- claim 불확실: 승인 상태 유지, payment recovery가 다시 확인
- 근거: [ADR-0060](02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md)

```sh
curl -X POST http://127.0.0.1:8082/api/internal/order-inventory/reservations \
  -H "X-Atlas-Service-Token: $ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN" \
  -H "Idempotency-Key: order-reservation-00000000-0000-0000-0000-000000000101" \
  -H 'Content-Type: application/json' \
  -d '{"orderId":"00000000-0000-0000-0000-000000000101","allocations":[{"fulfillmentLocationId":"00000000-0000-0000-0000-000000000001","items":[{"sellerId":"00000000-0000-0000-0000-000000000011","skuId":"SKU-A","quantity":1}]},{"fulfillmentLocationId":"00000000-0000-0000-0000-000000000002","items":[{"sellerId":"00000000-0000-0000-0000-000000000012","skuId":"SKU-B","quantity":1}]}]}'
```

저장소 추적 profile: [`load-tests/distributed-coordinator.js`](../load-tests/distributed-coordinator.js)

- 기본값: `RATE=1000`(order/s), `DURATION=30s`, `LOCATIONS=2`, `MAX_VUS=1000`
- 부하: order당 SKU line 3개를 location 2개에 나눠 초당 최대 2,000건 remote reservation call 생성
- token: 두 service token은 각각 32자 이상
- 기록: K6는 unique `RUN_ID`로 seller-scoped stock을 seed. HTTP status별 응답, p95/p99, reserved/pending/rejected 수, stock conservation 기록
- 대조: `DB_CONTAINER` 설정 시 실제 iteration 수와 DB workflow 수를 대조. backlog가 모두 `RESERVED`로 수렴할 때까지 대기
- 자원: Dropped iteration은 별도 보고. `K6_CPUS`, `K6_MEMORY`로 부하 생성기 자원 제한
- 한계: 합성 profile이며 production capacity, SLO 대상 제외. 측정 결과는 [EXP-059](03-experiments/EXP-059-order-reservation-load-and-idempotent-replay.md)에 있고 JSON은 git-ignore된 로컬 디렉터리에만 잔존

- `TRANSPORT_RETRIES=1`: 별도 실행에서 HTTP status 0 또는 5xx 뒤 같은 요청 본문과 `Idempotency-Key`로 최대 한 번 재시도
- `POLL=0`: 202 접수 처리량만 측정. 기본은 202 workflow를 terminal까지 polling
- `POLL_INTERVAL_MS`/`POLL_TIMEOUT_MS`: polling 간격과 상한(기본 1000/30000ms)
- polling은 `GET /{workflowId}/status`를 사용하고, terminal 뒤 locations가 필요할 때만 full GET을 한 번 호출
- 무거운 gauge는 5초 스냅샷, 알림·PayPal webhook gauge는 15초 주기로 갱신
- `MAX_VUS`: hot-sku k6 최대 VU. 5초 polling처럼 VU를 오래 점유하는 실험은 기본 3000보다 크게 설정
- `K6_MEM_LIMIT`: k6 컨테이너 메모리 상한, `POLL=1`이고 미설정이면 runner가 `6g` 적용, 3g에서는 5초 polling VU가 약 1,400에서 막혀 dropped 증가
- `EVIDENCE=1` 같은 GUI 캡처 절차는 `load-tests/evidence/README.md`의 renderer 경로를 사용
- `hot-sku-coordinator.js`는 기본 submit 처리량 측정이며, `POLL=1`이면 202 workflow를 terminal까지 polling
- 범위: 최대 2회, 기본값 0. 기본 capacity profile 결과와 분리해 해석
- 확인: 재시도 횟수, 회복 여부, status별 응답을 요약에 기록 → 응답 유실 후에도 workflow가 단일 건으로 수렴하는지 확인

```sh
. load-tests/lib/atlas-local.sh
set -a
. "$ATLAS_LOCAL/out/distributed-fulfillment/inventory.env"
set +a
DB_CONTAINER=atlas-inventory-order-coordinator-postgres-1 RATE=250 DURATION=30s ./load-tests/run-distributed-coordinator.sh
DB_CONTAINER=atlas-inventory-order-coordinator-postgres-1 RATE=1000 DURATION=30s ./load-tests/run-distributed-coordinator.sh
DB_CONTAINER=atlas-inventory-order-coordinator-postgres-1 RATE=1000 DURATION=30s TRANSPORT_RETRIES=1 ./load-tests/run-distributed-coordinator.sh
```

- API: Location A/B는 각각 `http://127.0.0.1:8090`, `http://127.0.0.1:8091`
- 저장소: K6 scenario, runner와 Compose 정의는 추적되는 `load-tests/`. 실행 JSON과 service token만 git-ignore된 로컬 디렉터리에 보관
- 근거: Inventory 경계와 수치는 [ADR-0059](02-decisions/adr/ADR-0059-independent-inventory-location-service.md), [EXP-053](03-experiments/EXP-053-inventory-location-failure-load.md). coordinator/lease 정책은 [ADR-0060](02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md), [ADR-0064](02-decisions/adr/ADR-0064-order-inventory-just-in-time-lease-claims.md) 참조

느린 SQL 감지는 Java `DataSource` decorator로 선택 활성화

- `ATLAS_DB_SLOW_QUERY_THRESHOLD_MS`: 측정 근거가 있는 양의 임계값(ms). 미설정 시 감지기 비활성화
- 기록 항목
  - 요청: `requestId`, datasource bean 이름, 경과 시간, 성공 여부
  - SQL: statement 수, SHA-256 statement fingerprint
  - 금지: SQL text, literal, bind value 기록 0건
- 감지기 활성, 비활성 상태는 startup INFO 로그로 기록
- 세부 조건, 한계: [EXP-025](03-experiments/EXP-025-slow-query-detection.md)

기본 API 주소: `http://127.0.0.1:8080`. `.env.local`은 Spring 자동 로드 대상이 아니므로 위 예시처럼 shell 환경 변수로 전달. Gradle project path는 [`settings.gradle`](../settings.gradle)에 지정되며 `:Atlas-application`의 대상은 `Atlas-application/`. 운영 규칙은 [저장소 작업 지침](../AGENTS.md) 참고

### 부하 측정의 PayPal·ECOS stub

- 전제: `load-tests/`의 PayPal, ECOS stub과 애플리케이션은 **같은 네트워크 네임스페이스**
- 권장: **JVM, stub, k6를 모두 호스트에서** 실행(`k6`는 `brew install k6`). 그러면 검증이 허용하는 `127.0.0.1`이 실제 stub 지시
- 이유: PayPal base URL 검증이 `localhost`/`127.0.0.1`/`::1`/sandbox만 허용. 컨테이너 안에서는 `127.0.0.1`을 stub 주소로 지정
- 한계: `--network host`가 호스트 네임스페이스를 공유하지 않는 런타임(예: Colima VM)에서는 컨테이너가 호스트 stub에 도달하지 못해 연결 거부

## 부하·성능 검증

부하 시나리오와 측정 조건, 해석 한계

- k6 시나리오: [`load-tests/`](../load-tests/)
- PR 관측 근거
  - 스택: 지정 commit 스택 기동, 장애 구간 Grafana 주석, 단일 패널 캡처
  - 계획: 로컬 pev2 실행 계획 이미지
  - 게시: `evidence` 브랜치 게시, 기존 PR 본문 덧붙이기
  - 위치: [`load-tests/evidence/`](../load-tests/evidence/README.md)
- 사고 대시보드: [`atlas-incident.json`](../grafana/dashboards/atlas-incident.json)
- 사고 대시보드: [`atlas-incident.json`](../grafana/dashboards/atlas-incident.json)
- 기본 동작: 실제 API로 checkout 예약, 도메인 상태 검증, 외부 payment provider 호출 0건
- PayPal Sandbox: [buyer-checkout](../load-tests/buyer-checkout.js)의 `paypal-sandbox-order-smoke`는 order 1회 생성, `paypal-sandbox-verify`는 수동 Buyer approval 뒤 `CAPTURED`, `PAID` 확인. Gate4 smoke도 1회만 허용; 기본 부하의 PSP 호출 0건
- Coupon redemption: coupon cap 경합 검증만 수행. 결제 부하와 분리
- 요약은 기본 stdout 출력. 파일 저장 시 `SUMMARY_FILE`을 지정하고 `Atlas-application/build/k6-results/` 사용
- 테스트 계정 비밀번호, PayPal credential은 무시 파일 `.env.local`에 보관. 코드, 명령 인자, 결과 파일에 기록 금지
- Buyer checkout 진단: `K6_DEBUG_ERRORS=true`는 stage, HTTP status, error code만 출력. Response body, token 미출력
- Buyer 미결 checkout 상한: `buyer-checkout.js`, `coupon-redemption.js`는 VU마다 Buyer 하나로 결제하지 않은 checkout을 반복 생성
  - 영향: 운영 기본값이면 두 번째 반복부터 409, 400 발생
    - 기본값: Buyer당 미결 checkout 1건, 예약 수량 합 50개, 만료 hold SKU 재checkout 30분 쿨다운(ADR-0113)
  - 주의: `coupon-redemption.js` limited 모드는 409를 쿠폰 상한 경합으로 세므로 결과의 조용한 오류
  - 실행 전 `.env.local` 설정 후 application 재기동
    - `ATLAS_CHECKOUT_BUYER_LIMIT_OPEN_CHECKOUTS=1000000`
    - `ATLAS_CHECKOUT_BUYER_LIMIT_RESERVED_UNITS=2147483647`
    - `ATLAS_CHECKOUT_BUYER_LIMIT_EXPIRED_HOLD_COOLDOWN=PT0S`

`ATLAS_PAYMENT_PROVIDER`와 Compose OAuth client ID/secret 기본값은 `disabled`라 PayPal API 호출 비활성. 실행마다 고유한 `RUN_ID` 사용

K6 Compose app 준비 (처음 실행, Java 변경 후):

```sh
./gradlew --no-daemon :Atlas-application:bootJar
docker compose --env-file .env.local --profile loadtest up -d --build application
```

`Started AtlasApplication` 로그 확인 후 K6 시나리오 실행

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

- Business app credentials, BOK ECOS API key(기본 provider 사용 시) 또는 무가입 Frankfurter provider
- Sandbox Buyer 계정
- `.env.local`: `ATLAS_PAYMENT_PROVIDER=paypal`, Sandbox `PAYPAL_BASE_URL`, `ATLAS_PUBLIC_BASE_URL=http://127.0.0.1:18080`, `ATLAS_PAYMENT_RETURN_PORT=18080`
- 승인 callback 준비: `docker compose --env-file .env.local up -d --build --wait application` (host `18080` → container `8080`)
- `bootRun` 사용 시 `ATLAS_PUBLIC_BASE_URL`을 실제로 열어 둔 app port와 일치

- 무가입 FX source: `.env.local`에 `ATLAS_EXCHANGE_RATE_PROVIDER=frankfurter` 명시
  - 사용: ECB 일별 USD/KRW 기준환율. source, 기준일을 payment snapshot에 저장
  - 거부: 7일 초과, 유효하지 않은 값
  - 한계: 실시간 PayPal 환율이나 은행 체결률 미해당
    - local/Sandbox용
    - 기본 provider는 BOK ECOS([ADR-0065](02-decisions/adr/ADR-0065-frankfurter-sandbox-fx-provider.md))

`paypal-sandbox-order-smoke`는 order를 1회 생성. approval URL은 `PAYPAL_SHOW_APPROVAL_URL=true`일 때만 출력되는 일회용 민감 링크라 로컬 외부 로그, PR에 복사 금지

1. 출력된 approval URL을 브라우저에서 열고 Sandbox Buyer로 승인. PayPal return은 loopback `127.0.0.1:18080`의 ATLAS app으로 돌아오며, 실제 Sandbox authorization/capture 단계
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

Capture, inventory, settlement 확인:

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

- KRW 2,000 → PayPal USD 1.50 (BOK 기준환율 1,332.4 KRW/USD, 기준일 2026-11-13)
- Sandbox Buyer 승인, capture 완료. Unknown capture는 PayPal order GET으로 복구; K6 결과 `CAPTURED` ,  `PAID` ,  `CLAIMED`
- Settlement journal: `PSP_CLEARING` debit / `SELLER_PAYABLE` credit, 각각 KRW 2,000. [Issue #254](https://github.com/Neo1228/ATLAS/issues/254)

## 환율 인계와 신규 결제 차단

- 적용 범위: [#1344](https://github.com/Neo1228/ATLAS/issues/1344) 후보의 신규 금액 고정, 기존 승인과 환불 금액은 변경 금지
- 기한: 정상 적중 60초 미만, 외부 장애 시 마지막 성공 후 600초 이하
- 오류 계약: 유효한 값이 없으면 503과 `PAYMENT_PROVIDER_UNAVAILABLE`, `Retry-After` 1~3초
- 주의: 캐시의 외부 재조회 대기 15초±20%와 구매자의 재시도 안내는 서로 다른 기준

### 최초 전환

1. 구버전의 신규 요청 차단 후 진행 중인 요청과 마지막 공유 쓰기 종료 확인
2. 전 노드 `ATLAS_PAYMENT_FX_SHARED_MODE=local-only` 기동, 노드별 외부 조회 증가 확인
3. 마지막 구버전 쓰기 뒤 600초 초과 및 기존 행 만료 확인, 미래 시각이면 원인 조사
4. 한 노드만 `verified`로 전환 후 정상 조회 1회와 다른 검증 노드의 동일 세대 인계 확인
5. 기존 고정 금액 유지와 신규 차단율 확인 후 나머지 노드 전환

```sql
SELECT fetched_at, clock_timestamp() AS observed_at,
       clock_timestamp() - fetched_at AS age, retry_not_before
FROM payment_fx_quote WHERE id = 1;
```

### 장애 진단과 복구

- 신규 차단 경보: 최근 5분 고정과 차단 합계 100건 이상, 차단 비율 5% 초과 시 확인
- 쓰기 경보: 5분 연속 공유 쓰기 오류 발생 시 DB 시계와 잠금 대기부터 확인
- 지표: `atlas.payment.fx.decisions`, `atlas.payment.fx.age`, `atlas.payment.fx.shared.write`
- 대기 분리: `atlas.payment.fx.wait`의 `refresh_lock`, `db`, `delegate`, `attempt_lock`
- 분모: `atlas.payment.fx.snapshot`의 `fixed`와 `blocked`만 합산, 기존 고정 재사용 `reused` 제외
- 긴급 복구: 신규 시도 차단 후 전 노드 `local-only`로 재기동, 근거 없는 환율은 계속 거절
- 커밋 응답 유실: 주문의 결제 시도 재조회 후 같은 요청 재개, 저장 금액과 외부 주문 ID 유지
- 금지: 공유 행 삭제, 복구 작업 초기화, 구버전 공유 쓰기 재활성화, 기존 금액 재환산
- 재개 조건: [EXP-229](03-experiments/EXP-229-fx-freshness-handoff.md)의 F02, F06, F10 및 최초 고정 시각 대조

## 결제·환불 복구 운영

복구 job은 PROVIDER → APPLY 2단계이며 lease worker가 claim

- 기록: `PaymentAttempt`와 `PaymentRefundOperation`은 주문/checkout/refund 업무 변경과 **같은 transaction**에서 PostgreSQL `payment_recovery_job`에 기록
- 단계: `PROVIDER`(PayPal 호출/대조) → `APPLY`(주문, 재고, fulfillment, 정산 반영)
- 원자성: owner 적용과 job 완료가 한 transaction. 중간 종료 시 둘 다 rollback되어 재전달
- 복구: lease 기반 worker가 두 단계를 stage별로 claim
- 경계: 외부 message broker 미추가. at-least-once 재실행은 저장된 provider request ID와 상태 검증에 의존
- 승인 대기: 구매자 승인 redirect 대기 상태는 자동 재요청 미실시. 결제, 재고는 provider 결과 확정까지 미해제
- 상세: [ADR-0038](02-decisions/adr/ADR-0038-durable-payment-recovery-workflow.md) 참고

- Worker 기본 활성화: `ATLAS_PAYMENT_RECOVERY_WORKER_ENABLED=true`
  - 기동 후 첫 poll: 2초(`ATLAS_PAYMENT_RECOVERY_INITIAL_POLL_DELAY`), 이후 직전 poll 종료부터 1초 간격
  - 신규 작업의 초기 가용 지연: 30초(`ATLAS_PAYMENT_RECOVERY_INITIAL_DELAY`). 배치당 최대 10건, 건별 선점, lease 60초
  - backoff: 1초부터 두 배씩, 15분 상한
  - 복구 window: 24시간(`ATLAS_PAYMENT_RECOVERY_MAX_AGE`)
  - 조정: `ATLAS_PAYMENT_RECOVERY_*` 환경 변수
- 재시도 한도(ADR-0106, EXP-117)
  - 결과 기록 재시도(PayPal 503, 연결 실패, 결과 불명): 24시간 window 종료
  - 전체 claim 상한: `ATLAS_PAYMENT_RECOVERY_MAX_ATTEMPTS`(기본 202). 그 window보다 먼저 닿지 않도록 맞춘 값
  - 폐기 claim: 결과를 쓰지 못하고 lease가 만료된 claim(인스턴스 강제 종료, 60초 넘는 정지)은 `ATLAS_PAYMENT_RECOVERY_MAX_ABANDONED_CLAIMS`(기본 8)에서 멈추고 `last_error_code = ABANDONED_CLAIMS`로 `NEEDS_REVIEW` 상태
  - 확인: 이 코드가 보이면 그 job이 처리 중 프로세스를 죽이는지 로그(`Payment recovery failed`, OOM, 재시작)부터 확인
  - 롤백: 운영자 requeue는 두 계수를 모두 0으로
- 장애 중 PayPal 호출량
  - 빈도: 장애가 약 8.5~17분을 넘기면(backoff가 15분 상한에 닿는 시점) job마다 7.5~15분에 한 번 조회. 1,000건이면 초당 약 1~2회
  - 상한: `인스턴스 수 × batch-size ÷ poll-interval × job당 호출 수`
    - 기본값, 인스턴스 3개: 3 × 10 ÷ 1초 × 1 = 초당 30회
    - 주문 생성 재시도는 job당 1회, authorize, capture까지 이어지는 job은 최대 3~4회이므로 그만큼 배수 적용
  - 측정: 1,000건이 동시에 미확정이 된 1시간 장애(EXP-117 H10, 시간 12배 압축)에서 최댓값 초당 18회
    - 회복 뒤 5분 최댓값 6회. 모두 처리까지 약 15분(잠금 아래 재실행)
  - 경고: 시작할 때 `max-attempts`가 window보다 먼저 소진되는 구성이면 `Payment recovery max-attempts=... is exhausted ...` 기록
- 되돌리기: `ATLAS_PAYMENT_RECOVERY_MAX_ATTEMPTS=8`이면 예전처럼 약 83~116초(가상 시각, EXP-117 H1)에 모든 미확정 결제가 `NEEDS_REVIEW`로 이동. V12 열(`abandoned_claim_count`)은 지우지 않아도 (예전 코드는 읽지 않는다)
- 승인 화면 이탈 대비
  - 기록: 승인 대기 진입 시 `payment_attempt.approval_expires_at` 기록(`ATLAS_PAYMENT_APPROVAL_TTL`, 기본 `PT30M`)
  - 재개: deadline이 지난 `WAITING_FOR_BUYER` job은 worker가 bounded sweep으로 재개. **provider에 실제 상태를 먼저 조회**
  - 판정: 유효한 외부 호출 점유 동안 대기, 최신 조회로 미승인 확인 시에만 종결, 매입 확정 시 원장·주문 대조
  - 관측: `atlas.payment.approval.claim{result}`의 `BUSY`, `TAKEN_OVER`, `FENCED` 빈도, `atlas.payment.approval.dispatch{path,outcome}`의 `UNKNOWN` 비율과 `atlas.payment.approval.settle{path}` 시간
  - 대응: `NEEDS_REVIEW`에서 `work_stage`와 `last_error_code` 확인, 주문, 재고, 원장과 조회 결과 대조
  - 금지: 기한 경과만을 근거로 한 재고 해제, 수동 결제·환불, 점유 일괄 삭제
  - 근거: [ADR-0047](02-decisions/adr/ADR-0047-abandoned-approval-deadline.md), [ADR-0120 정정](02-decisions/adr/ADR-0120-provider-phase-claims-across-instances.md), [EXP-227](03-experiments/EXP-227-approval-reentry.md)
- `NEEDS_REVIEW`는 `/api/internal/payment/recovery/needs-review?limit=20&offset=0`에서 조회. `/api/internal/payment/recovery/{recoveryJobId}/requeue`는 Idempotency-Key와 검토 사유가 필요하며 task당 최대 3회
- 원장 드리프트 finding
  - 기록: `atlas.reconciliation.scanner.enabled=true`일 때 `reconciliation_finding`에 OPEN 행
  - 조회: `/api/internal/payment/recovery/reconciliation-findings?limit=20&offset=0`
  - 해결: `/api/internal/payment/recovery/reconciliation-findings/{findingId}/resolve`에 `{"note":"..."}`
  - 자동 수정: 결제·정산 원장 변경 0건
- id 보관 기간(ADR-0108, EXP-119)
  - 재시도: 처음 만든 `PayPal-Request-Id`로 다시 전송. 중복 흡수는 PayPal의 id 기억 기간뿐(환불 45일, Orders v2 주문 생성, authorize 6시간)
  - 다중 인스턴스: 같은 결제의 capture가 같은 id로 두 번 나갈 가능성(EXP-118: 요청 id 100개에 110~126건)
  - 장기 미해결 환불: 첫 요청(`payment_refund_operation.created_at`) 뒤 30일이 지나면 재전송 대상 제외. 로그 `PayPal refund was not resent`, job은 window 끝에 `NEEDS_REVIEW`
    - requeue해도 PayPal 미호출. PayPal 대시보드에서 그 capture의 환불 내역을 확인해 결제 담당에게 전달
    - 종료: `POST /api/internal/payment/refunds/{refundOperationId}/resolve-expired`(ADR-0115 2절). 찾으면 `{"outcome":"COMPLETED","providerRefundId":"<PayPal refund id>"}`, 없으면 `{"outcome":"FAILED","providerRefundNotFound":true}`
    - 경계: 지급 운영자 경계(계정 JWT, `payout_operator_account`, MFA 세션) 사용, `atlas.settlement.payout.operator.enabled`로 활성
    - 결과: 완료는 기존 환불 분개, 실패는 정산 예약 해제와 주문 환불 실패를 남기고 복구 job을 `COMPLETED`로 종료. 감사 행 `PAYMENT_REFUND_RESOLVED_BY_OPERATOR`
    - 거절: 30일 미경과, 끝난 작업, 이미 다른 환불이나 provider 발 환불에 쓰인 refund id는 409. 증거가 없거나 결과와 어긋나면 400
    - 탐색: 작업 id는 위 `needs-review` 목록
- Operator API는 기본 비활성화(`ATLAS_PAYMENT_RECOVERY_OPERATOR_ENABLED=false`). 활성화 시 별도 Basic-auth 사용자와 32자 이상의 password가 필요하며, 인증정보는 secret manager/environment에서만 공급
- PayPal 호출 동시 상한(옵트인): `ATLAS_PAYPAL_BULKHEAD_MAX_CONCURRENT_CALLS`(기본 `0` = 상한 없음)
  - 동작: 서블릿 요청 스레드가 PayPal 응답을 기다리며 동시 결속 가능한 호출 수를 제한. 넘는 호출은 기다리지 않고 PayPal 전송 전에 거절(결제 상태 `UNKNOWN`, 응답 503, 같은 요청으로 재시도)
  - 제외: 복구 worker의 호출은 집계, 거절 대상 제외
  - 값: Tomcat 최대 스레드(40)보다 작은 20~30
  - 지표: `atlas.payment.paypal.bulkhead.rejected`
  - 근거: [ADR-0098](02-decisions/adr/ADR-0098-paypal-call-bulkhead-opt-in.md), [EXP-108](03-experiments/EXP-108-dependency-slowness-thread-saturation.md)
- 위치 서비스 cell 격리(옵트인): `ATLAS_ORDER_INVENTORY_RESERVATION_LOCATION_BULKHEAD_MAX_CONCURRENT_CALLS`(`atlas.order-inventory-reservation.bulkhead.max-concurrent-calls`, 기본 `0` = 상한 없음)
  - 동작: `locationId`별 permit
  - 공유: 요청 스레드와 복구 worker가 같은 cell의 permit을 공유, 느린 cell 하나의 다른 cell permit 소진 0
  - 거절: 넘는 호출은 전송 전에 `RETRYABLE_UNKNOWN`(`INVENTORY_BUSY`)으로 거절
  - 포함: 예약 조회/예약/취소/claim/release/restore/restock 호출
  - 값: cell별 `평상시 도착률 × 평균 지연의 1.5배` 이상, Tomcat 최대 스레드(40)보다 작게
  - circuit(옵트인): `ATLAS_ORDER_INVENTORY_RESERVATION_LOCATION_CIRCUIT_ENABLED`(기본 false), `...FAILURE_THRESHOLD`(3), `...OPEN_DURATION`(PT10S)
  - circuit 동작: 연속 `RETRYABLE_UNKNOWN` 뒤 open, cooldown 뒤 probe 1회
  - 지표: `atlas.inventory.location.bulkhead.rejected{location}`, `atlas.inventory.location.circuit.rejected{location}`, `atlas.inventory.location.circuit.open{location}`, `atlas.inventory.location.calls{location,outcome}`
  - 경계: cell circuit은 로컬 row lock·예약 정본 변경 0건
  - 경계: 거절은 기존 멱등 키 재시도 경로로 수렴, cell 간 transaction 0건
  - 근거: [ADR-0099](02-decisions/adr/ADR-0099-location-call-bulkhead-opt-in.md), [ADR-0142](02-decisions/adr/ADR-0142-location-cell-isolation.md), [EXP-109](03-experiments/EXP-109-resilience-reapproach.md)
- 지표 prefix: `atlas.payment.recovery.*`
  - status별 backlog
  - stage별 `work_stage`+`status` backlog와 `oldest_due_age_seconds`
  - operation별 claim/retry/failure/completion, `operation_type`+`work_stage` 처리 duration
  - `work_stage=APPLY`의 pending count/age: provider 결과 확정 후 owner 반영까지의 지연
  - 승인 대기 재개: `atlas.payment.recovery.approval.resumed`
- 판정: `UNKNOWN` 또는 `NEEDS_REVIEW`를 성공/실패로 수동 미판정
- PayPal 발 사건(ADR-0111, V16 `payment_provider_adjustment`)
  - 자동: 대시보드 환불과 capture 역전은 웹훅과 같은 트랜잭션에서 판매자 원장을 차감, `status='POSTED'`
  - 검토: capture 거절, 여러 판매자 checkout의 환불, capture 남은 금액을 넘는 환불은 돈을 움직이지 않고 `status='REVIEW'`(사유 `review_reason`)로 잔존
  - 검토 queue: `SELECT * FROM payment_provider_adjustment WHERE status = 'REVIEW' ORDER BY updated_at`
  - 수동 정정: 판매자에게서 뺄 금액을 운영자가 정하면 원장 정정 절차(아래 break-glass)로 기록
  - 짝 없음: 우리 operation과 capture 모두 짝이 없는 환불, 역전은 예전처럼 웹훅 재시도 뒤 dead letter로 이동
- 분쟁(ADR-0115 1절, V18)
  - 보류: 우리 capture의 분쟁은 진행 중 `status='HOLD'`(`amount_won` = 보류 원화)
  - 송금 중지: 판매자의 지급 가능액(미확정 지급, 환불 예약 차감) + 보류금이 진행 중 분쟁 원화보다 작으면 송금 보류(`last_error_code = 'OPEN_DISPUTE'`, 지표 `payout.dispatch.outcomes{result=held}`)
  - 해결: `RESOLVED_BUYER_FAVOUR`면 돌려준 금액(이미 넣은 capture 역전을 뺀 값)을 환불 분개로 차감하고 `POSTED`
  - 종료: 판매자 승소, PayPal 보호(`RESOLVED_WITH_PAYOUT`), 구매자 취소는 `CLOSED`
  - 검토: 결과 코드가 없거나 `ACCEPTED`면 `REVIEW`(`DISPUTE_OUTCOME_UNKNOWN`)
    - 패소인데 금액을 못 읽으면 `DISPUTE_LOSS_AMOUNT_UNKNOWN`
    - 차감한 분쟁 뒤 같은 capture 역전은 `DISPUTE_ALREADY_DEBITED`
  - 조회: `SELECT * FROM payment_provider_adjustment WHERE status = 'HOLD'`
  - 재확인: 분쟁으로 보류된 지급의 간격과 나이 한도는 아래 "보류된 지급"(ADR-0118) 참조
- 차지백 재입금 처리(ADR-0116, V19)
  - 트리거: 역전(`PAYMENT.CAPTURE.REVERSED`)으로 판매자 몫이 빠진 capture의 분쟁이 판매자 몫을 남기는 결과로 끝나면(`RESOLVED_SELLER_FAVOUR`, `RESOLVED_WITH_PAYOUT`, `CANCELED_BY_BUYER`, `DENIED`) 분쟁 행 `REVIEW`(`REVERSAL_CREDIT_BACK_CHECK`)
  - 자동 미반환: PayPal REST 웹훅에는 역전 취소 사건 부재
  - 절차
    1. PayPal 거래 내역에서 그 capture의 돌아온 돈(역전 취소) 거래 탐색
    2. 같은 결제 시도의 역전 행 id를 조회한다: `SELECT adjustment_id, amount_won FROM payment_provider_adjustment WHERE attempt_id = <분쟁 행의 attempt_id> AND kind = 'REVERSAL' AND status = 'POSTED'`.
    3. `POST /api/internal/payment/provider-adjustments/{역전 adjustment_id}/credit-back` 본문 `{"providerTransactionId":"<그 거래 id>"}` 호출
  - 경계: 지급 운영자 경계(계정 JWT, `payout_operator_account`, MFA 세션)와 `atlas.settlement.payout.operator.enabled`
  - 결과: 재입금 분개(`settlement_journal.source_credit_back_id`), 판매자 정산서 `CREDIT_BACK` 행, 감사 행 `PAYMENT_REVERSAL_CREDITED_BACK_BY_OPERATOR`. 되돌리지 않은 역전이 남지 않으면 검토 행 `CLOSED`
  - 멱등: 같은 거래 id 재요청은 같은 결과. 다른 역전에 쓴 거래 id, 이미 되돌린 역전, 원장에 들어가지 않은 역전은 409
  - 범위: 역전 전액만 수신. 일부만 돌아왔거나 돈이 돌아오지 않았으면 검토 행을 그대로 두고 아래 원장 정정 절차로 기록
- 분쟁 보류 판정 비용(ADR-0116 3절)
  - 비용: 지급 한 건마다 진행 중 분쟁을 한 번 읽고 주인 판매자를 한 문장으로 필터
  - 측정: 진행 중 분쟁 10,000건에서 판정 전체 7문장, 분쟁 읽기 한 문장 14~29 ms(합성 데이터, 부하 오염)
  - 보고: 진행 중 분쟁 수는 위 `HOLD` 질의로 확인. 10,000건 초과 시 ADR-0116 재검토 조건 준수
- 자세한 단계, crash window, 검증은 [ADR-0046](02-decisions/adr/ADR-0046-order-payment-transactional-outbox.md)에 정리

### 서버 교체 중 결제 인계

1. 생존 서버의 `/actuator/health/readiness`와 실제 구매자 업무 조회 확인. 두 경로 중 하나라도 실패하면 다음 교체 보류
2. 신규 요청을 생존 서버로 전환한 뒤 기존 연결의 다음 요청도 들어오는지 순번과 `X-Request-ID`로 대조
3. 종료 신호 이후 진행 요청의 응답 본문 수신과 복구 작업의 선점·종료 확인. 수신 제외는 선점 중단의 증거가 아니므로 별도 확인
4. 응답 유실이나 추가 점유, 강제 종료 또는 데이터 불일치 발견 시 다음 교체 중단
   - 생존 서버 유지 및 기존 결제 시도와 외부 결과 대조
   - lease 만료 시각과 주문 상태, 재고 수량, 분개 대조
5. 금액을 확인하지 못한 거래는 기존 운영 검토 절차로 이관하고, 새 결제 생성과 원장 수동 보정 및 lease 강제 해제 금지
6. 직전 검증 빌드로 기동한 새 서버의 준비 상태와 업무 경로 확인 후 단계별 재합류

[EXP-222](03-experiments/EXP-222-payment-drain-handoff.md)의 3초 간격 연속 2회 확인, 종료 45초·회복 60초는 **추정 시험 조건**이다. 운영 보장 시간이 아니다. 공유 DB의 복구 건수는 노드별 합이 아니라 최댓값으로 읽고, 재기동 전후의 실패 증가량은 구간별로 구분한다.

## 결제 DB 복제 (C4, ADR-0106)

결제 시도와 복구 job, 원장이 있는 DB는 동기 정족수 복제를 전제(`✓ 결정(가정)`, [ADR-0106](02-decisions/adr/ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md), 측정은 [EXP-117](03-experiments/EXP-117-distributed-upgrade-candidates-reproduction.md) C4 절)

- 구성: standby 2대(`s1`, `s2`). primary에 `synchronous_standby_names = 'ANY 1 (s1, s2)'`, `synchronous_commit = on`
- 가용성: standby 1대가 끊겨도 쓰기 계속. 커밋은 남은 1대가 받은 뒤 확인
- 지연: 비동기의 약 1.2~1.9배(로컬 컨테이너, 같은 세션 3라운드)
- 단일 노드 개발 구성은 복제 없이(비동기와 같은 내구성) 동작. 이 구성에서는 primary 디스크를 잃으면 마지막 백업 이후 커밋 소실
- 금지: `wait_event = 'SyncRep'`으로 기다리는 세션을 `pg_cancel_backend`, `pg_terminate_backend`로 미분리
  - 취소된 커밋은 클라이언트에 성공과 경고(`The transaction has already committed locally, but might not have been replicated`)로 돌아오지만 failover 뒤 소실(3/3회)
  - `statement_timeout`은 이 대기 미종료
  - 앱의 JDBC 질의 시간 제한(`setQueryTimeout`, `spring.jdbc.template.query-timeout`, `@Transactional(timeout)`)은 같은 취소를 만들므로 미도입(`SyncReplicationCancelGuardTest`)
- 경보: `SELECT count(*) FROM pg_stat_activity WHERE wait_event = 'SyncRep' AND now() - query_start > interval '5 seconds'`가 0보다 크면 standby 상태부터 확인(`pg_stat_replication.sync_state`)
  - standby가 2대 모두 끊기면 쓰기가 멈추고 앱 connection pool(10개)이 그대로 결속
  - 이때는 standby를 살리거나, 손실 위험을 받아들이고 `synchronous_standby_names`를 비우는 결정을 기록한 뒤 변경
- 재검토: 위 경보가 주 1회 이상, standby 1대만 남은 상태가 1시간을 넘김, 커밋 지연이 결제 지연 목표 위반

## 원장 무결성·런타임 역할·백업과 복원 (EXP-111)

원장 테이블(`settlement_journal`, `settlement_entry`, `settlement_seller_allocation`)은 DB 보호. 측정과 한계는 [EXP-111](03-experiments/EXP-111-ledger-integrity-durability.md), 결정과 재검토 조건은 [ADR-0100](02-decisions/adr/ADR-0100-settlement-ledger-guards.md)

### 가드 (마이그레이션 V7, 항상 켜짐)

V7 가드는 세 원장 테이블의 변경을 DB에서 차단

- 추가 전용: 세 테이블의 `UPDATE`, `DELETE`, `TRUNCATE`를 트리거가 거절(`settlement_ledger_is_append-only`)
  - 슈퍼유저, 소유 계정도 같은 거절을 수신
  - 우회는 `ALTER TABLE ... DISABLE TRIGGER`(소유자)와 `session_replication_role = replica`(슈퍼유저)뿐이고 둘 다 일부러 해야 하는 문장
- 균형: 분개를 넣은 트랜잭션은 commit 때 항목이 한 건 이상이고 차변 합 = 대변 합 필수(`settlement_journal_unbalanced`, SQLSTATE 23000)
- 원자성: 분개와 항목은 **같은 트랜잭션**에서 기록. 서비스 흐름(`recordCapture`, `recordCheckoutCapture`, `recordRefund`, 지급 확정)은 이미 그렇게 기록
- 거절: 시험이나 수동 SQL이 분개만 먼저 commit하면 거절
- 기존 행은 미검사. 가드를 켜기 전 데이터는 아래 불변식 점검으로 확인

### 기존 데이터베이스에 적용하는 순서

적용은 백업, 마이그레이션, 검증 순서

1. 백업: `pg_dump -Fc`(아래 백업 절)로 덤프를 만들고 복원이 되는 것까지 확인
2. 사전 점검: `psql -At -f Atlas-settlement/src/main/resources/ledger-audit/ledger-audit.sql`을 돌려 모든 `violations`가 0인지 확인(읽기 전용). 0이 아니면 가드를 켜기 전에 위반을 정정(아래 정정 절차). 위반이 있는 채로 V7을 적용해도 마이그레이션은 성공하지만(기존 행은 검사하지 않음) 그 행은 추가 전용에 막혀 앱 수정 불가
3. 적용: 새 이미지를 기동하면 Flyway가 V7을 적용. `CREATE TRIGGER`는 세 테이블에 `SHARE ROW EXCLUSIVE` 잠금을 잠깐 잡아 그동안 쓰기 대기(조회는 미차단). 행을 읽지 않으므로 시간은 원장 크기와 무관
4. 확인: `SELECT tgname, tgenabled FROM pg_trigger WHERE tgrelid IN ('settlement_journal'::regclass, 'settlement_entry'::regclass, 'settlement_seller_allocation'::regclass) AND NOT tgisinternal;`가 8개를 `O`(켜짐)로 보여 제공
5. 롤백: `psql -v ON_ERROR_STOP=1 -1 -f scripts/db/rollback/V7__undo_settlement_ledger_guards.sql`.
   - 범위: 트리거와 함수만 삭제, 데이터 미변경
   - 앱 롤백: V7 이전 이미지로 되돌리는 경우 이 스크립트를 먼저 실행
     - Flyway 11 기본 `ignoreMigrationPatterns=*:future`가 로컬에 없는 더 높은 버전의 적용 이력을 경고로만 이월. 이 저장소는 그 값 미변경
   - 재적용: 같은 이미지를 다시 적용하려면 스크립트 마지막 줄이 `flyway_schema_history`의 V7 행 삭제

### 원장 정정 (break-glass)

잘못된 항목은 앱 수정 범위 밖. 소유 계정이 **한 트랜잭션**에서 트리거를 끄고 고친 뒤 재활성. 한 트랜잭션이라 다른 세션은 꺼진 상태 비가시, `DISABLE TRIGGER`가 잡는 `SHARE ROW EXCLUSIVE` 잠금이 commit까지 쓰기를 막으므로 짧게 종료

```sql
BEGIN;
ALTER TABLE settlement_entry   DISABLE TRIGGER settlement_entry_append_only;
ALTER TABLE settlement_journal DISABLE TRIGGER settlement_journal_append_only;
-- 정정: 분개당 차변 합 = 대변 합이 되게 항목과 분개의 수수료, 보류 스냅샷을 함께 고친다.
UPDATE settlement_entry SET amount_won = 7500 WHERE journal_id = '<journal-id>' AND account_code = 'SELLER_PAYABLE';
ALTER TABLE settlement_journal ENABLE TRIGGER settlement_journal_append_only;
ALTER TABLE settlement_entry   ENABLE TRIGGER settlement_entry_append_only;
COMMIT;
```

- 확인: 정정 전후에 `ledger-audit.sql`을 돌려 위반이 사라졌는지 확인
- 기록: 정정한 사람, 사유, 분개 ID와 전후 금액을 별도 감사 기록에(DB는 정정 이력 미기록)
- 반복: 같은 위반이 반복되면 정정이 아니라 원인(코드 결함)이 문제. ADR-0100의 재검토 조건 확인
- 금지: 역분개 분개(반대 방향 항목을 새 분개로 기록)는 현재 스키마 비허용(`PLATFORM_FEE`는 `CREDIT`만 허용, 분개 종류는 네 가지로 고정)

### 불변식 점검 (옵트인, 기본 꺼짐)

18개 invariant를 읽기 전용 SQL로 점검

- 점검 파일: `Atlas-settlement/src/main/resources/ledger-audit/ledger-audit.sql`이 읽기 전용 점검 18개를 한 곳에 집약
  - 항목: 분개 균형, 판매자별 균형, 항목 없는 분개, 분개 없는 항목
  - 항목(계속)
    - capture 수수료, 보류 스냅샷, 환불 청산액
    - 환불 예약과 분개, checkout 할당, 지급 분개와 지급 행
    - 주문 환불의 payment refund 완료와 settlement journal source 일치
    - capture 환불 합계 상한(원화와 PayPal 센트), 주문 항목 환불 수량 상한, 주문 환불 금액과 줄 합계의 반올림 잔차
    - 주문 환불과 결제 환불 작업의 금액 일치, capture 분개 총액과 결제 시도 확정 금액 일치(EXP-179)
- 정상: 모든 `violations` 0
- 사용: 앱(`SettlementLedgerAuditRepository`)과 운영자가 같은 파일

- 켜기: `ATLAS_SETTLEMENT_LEDGER_AUDIT_ENABLED=true`(기본 `false`). `ATLAS_SETTLEMENT_LEDGER_AUDIT_POLL_INTERVAL`(기본 `PT1H`), `ATLAS_SETTLEMENT_LEDGER_AUDIT_INITIAL_DELAY`(기본 `PT1M`)
- 지표: `settlement_ledger_audit_violations{check}`(점검별 건수), `settlement_ledger_audit_lastrunepochseconds`, 실패 계수기 `settlement_ledger_audit_refreshfailures_total`. 알림 예: `max(settlement_ledger_audit_violations) > 0`, `time() - settlement_ledger_audit_lastrunepochseconds > 7200`
- 비용: 원장 전체를 읽는 질의라 데이터소스의 `statement_timeout`(기본 URL 30 s)이 적용되고, replica마다 개별 동작(읽기 전용). 켜기 전에 운영 크기에서 `psql -f`로 시간을 재고 주기를 정(EXP-111에 합성 원장 크기별 시간)

#### 결과의 완전성과 장애 판독

- [EXP-228](03-experiments/EXP-228-ledger-audit-contention.md) 기준: 점검 등록 도중 예외가 나면 부분 결과를 게시하지 않는 방식. `settlement_ledger_audit_generation`은 프로세스 안의 성공 회차로만 사용
- 첫 성공 전: 마지막 성공 시각 또는 세대 0, 일부 게이지 누락·`NaN`은 미확정. 이상 0건과 구분

**수집:** 여러 게이지를 직접 읽을 때는 읽기 전후 세대가 같은지 확인하고 18개 값을 대조하며, 세대가 다르면 다시 수집한다. Prometheus 스크레이프 전체가 한 시점의 결과를 읽었다는 보장은 없으므로 의심 건은 쓰기를 멈춘 사본에서 다시 확인한다.

**경보 전제:** 앱과 별개로 관리하는 기대 대상 목록 `atlas_ledger_audit_expected{job,instance,ledger}=1`은 활성 대상별로 한 번만 등록한다. 비활성값은 0이며 목록 자체가 없으면 경보가 동작하지 않는다. `job`과 `instance`는 앱의 `up`과, `ledger`는 공동 원장과 일치하도록 설정한다.

- [경보 규칙](../observability/alerts.yml): 수집 대상 소실과 첫 완전 결과 지연은 각 2분, 최근 5분 내 실패 증가, 성공 후 7,200초 초과 또는 30초 초과 미래 시각, 검사별 양수 값 구분. 단축 주기 사용 시 기한 재검토

**양수 발생:** 같은 원장의 같은 검사에는 인스턴스 합계 대신 최댓값을 쓰며, 다른 서버의 정상값만으로 이전 위반을 해제하지 않는다. 실패 직전 결과와 최근 시도, 재기동 시점을 원장 원천과 대조한다.

**복구:** 이전 활성값과 초기 지연, 점검 간격으로 복귀한 뒤 다음 회차의 새 세대에서 18개 값을 확인한다. 원장은 자동 수정하지 않으며, 비활성으로 돌아갈 때는 수동 점검 담당자를 지정한다.

### 환불 합계 상한 가드 (V40, ADR-0162)

한 capture의 환불 합계(우리 환불 작업, provider 발 환불, 역전, 분쟁 차감을 더하고 재입금을 뺀 값)가 capture 원화와 PayPal 센트를 넘으면 DB가 commit에서 거절

- 대상: `payment_refund_operation` INSERT, `payment_provider_adjustment` INSERT와 `POSTING`/`POSTED` 전이(지연 제약 트리거 3개)
- 거절: `payment_refund_exceeds_capture`(SQLSTATE 23000). 앱 경로는 `payment_attempt` 행 잠금 아래에서 먼저 같은 상한을 검사하므로 정상 흐름에서 발동 0건
- 응답: HTTP 409 `REFUND_EXCEEDS_CAPTURE`(돈 이동 0건, 같은 Idempotency-Key 재시도는 400에 수렴), ERROR 로그, counter `atlas.payment.refund.cap.guard.violations`, 알림 `AtlasRefundCapGuardTriggered`(page). counter가 0을 넘으면 앱 잠금 누락이나 합계 정의 불일치 사고(ADR-0162 부록)
- 잠금: 트리거는 `payment_attempt` 행에 `FOR NO KEY UPDATE`. 외래 키 검사의 `FOR KEY SHARE`와 충돌 0건, 교착(40P01) 0건
- 기존 행은 미검사. 적용 전 `ledger-audit.sql`의 `PAYMENT_REFUND_EXCEEDS_CAPTURE`가 0인지 확인
- 롤백: `psql -v ON_ERROR_STOP=1 -1 -f scripts/db/rollback/V40__undo_payment_refund_cap_guard.sql`(소유 계정). 트리거 3개와 함수 2개만 삭제, 데이터 미변경
- 앱 롤백: V40 이전 이미지로 되돌리는 경우에도 이 스크립트를 먼저 실행(V7 롤백과 같은 이유)
- 운영 중 위반 행 정정: V7 정정 절차와 같은 break-glass(트리거 비활성화는 소유 계정만)

### 런타임 역할 분리 (옵트인)

앱이 침해돼도 원장을 고치지 못하게 하려면 소유 계정(Flyway)과 런타임 계정을 분리

- 생성: `scripts/db/runtime-role.sql`이 멱등으로 런타임 역할을 만들고 권한을 제공
- 허용: DML
- 금지: 원장 세 테이블의 `UPDATE`, `DELETE`, 모든 테이블의 `TRUNCATE`, Flyway 이력
- 금지(계속): DDL, 트리거 비활성화, `session_replication_role`

```bash
# 1) 소유 계정으로 역할 생성(마이그레이션 전, 한 번)
psql -v ON_ERROR_STOP=1 -v runtime_role=atlas_runtime -v runtime_password="$ATLAS_RUNTIME_DB_PASSWORD" \
     -h <host> -U atlas -d atlas -f scripts/db/runtime-role.sql
# 2) 앱 기동: 런타임 데이터소스는 atlas_runtime, Flyway는 소유 계정(데이터소스 URL의 statement_timeout을 물려받지 않음)
ATLAS_DB_USER=atlas_runtime ATLAS_DB_PASSWORD=...  \
SPRING_FLYWAY_URL=jdbc:postgresql://<host>:5432/atlas SPRING_FLYWAY_USER=atlas SPRING_FLYWAY_PASSWORD=... <앱 실행>
# 3) 첫 기동(마이그레이션) 뒤 같은 스크립트를 한 번 더: 원장 회수를 적용한다. 새 마이그레이션이 만든 테이블은 기본 권한으로 DML이 자동 부여된다.
```

- `SPRING_FLYWAY_URL`/`USER`/`PASSWORD`는 함께 제공
  - URL을 생략하고 `USER`만 주면 Spring Boot가 데이터소스 URL(`statement_timeout` 옵션 포함)을 그대로 사용
  - Boot는 URL이 null이 아니면 Flyway 전용 연결을 만들기 때문에 `application.yml`에는 빈 기본값 미설정
- compose: `app` 서비스 `environment`에 위 변수를 추가하고(`ATLAS_DB_USER=atlas_runtime`), `postgres` 컨테이너에서 `docker compose exec -T postgres psql ... < scripts/db/runtime-role.sql`을 1)과 3)에 실행
- Testcontainers: `SettlementLedgerRoleSeparationIntegrationTest`가 같은 구성(컨테이너에 스크립트를 복사해 `psql`로 실행, `spring.flyway.*`로 소유 계정 지정)
- 새 추가 전용 테이블을 만들면 스크립트의 `REVOKE UPDATE, DELETE` 목록에 넣고 다시 실행
- 비밀번호 교체: 스크립트는 역할이 이미 있으면 비밀번호 미변경. `ALTER ROLE atlas_runtime PASSWORD '<새 비밀번호>'`로 바꾸고 앱 환경 변수를 같이 변경
- 되돌리기: 앱의 `ATLAS_DB_USER`/`PASSWORD`를 소유 계정으로 되돌리고 `SPRING_FLYWAY_*`를 지운 뒤 `DROP OWNED BY atlas_runtime; DROP ROLE atlas_runtime;`을 실행(역할이 가진 권한만 삭제, 데이터는 그대로)

### 백업과 복원

방식별로 주장 가능한 목표(EXP-111 측정, 로컬 단일 호스트)는 ADR-0100의 표를 확인. 요약: `pg_dump`는 RPO가 덤프 주기(예: 24 h)이고, WAL 아카이브 PITR은 RPO가 `archive_timeout`(훈련에서 60 s)

```bash
# 논리 백업과 복원 (복원 후 반드시 불변식 점검)
pg_dump -Fc -h <host> -U atlas -d atlas -f atlas.dump
createdb -U atlas atlas_restored && pg_restore -U atlas -d atlas_restored -j 4 --no-owner atlas.dump
psql -At -U atlas -d atlas_restored -f Atlas-settlement/src/main/resources/ledger-audit/ledger-audit.sql

# WAL 아카이브 + 시점 복구 (서버 설정)
#   archive_mode=on, archive_command='test ! -f /archive/%f && cp %p /archive/%f', archive_timeout=60
pg_basebackup -D /base/data -Fp -X stream -c fast -U atlas
# 복원: 베이스 백업 복사본에 recovery.signal을 만들고 postgresql.auto.conf에
#   restore_command = 'cp /archive/%f %p'
#   recovery_target_time = '<사고 직전 시각>'   recovery_target_action = 'promote'
```

### 시점 복구(PITR) 뒤 PayPal 대조

복원 시각 T 이후 PayPal에서 일어난 일은 복원된 DB 미인지. **복원 직후 워커를 모두 끈 채로** 시작하고(`ATLAS_PAYMENT_RECOVERY_WORKER_ENABLED=false`, `ATLAS_PAYPAL_PAYOUT_WORKER_ENABLED=false`, webhook 재시도 worker 끔) 아래 완료 뒤 활성

1. 불변식 점검(`ledger-audit.sql`)이 전부 0인지 확인
2. T 이후에 만들어진 결제, 환불, 지급은 DB에 행 부재이므로 PayPal에서 T 이후 구간을 대조
   - 캡처, 환불: PayPal Balance report를 올려 대사(위 "PayPal Balance report 대사")
     - DB에 없는 캡처, 환불은 `UNMATCHED`로 표시
     - 구매자 결제는 완료됐으나 주문이 없는 경우이므로 환불 또는 수동 반영을 결정
   - 지급: Balance report는 지급 결과를 증명 불가(`NOT_VERIFIED_FROM_PAYPAL_REPORT_ALONE`)
     - 대조: PayPal 지급 내역에서 T 이후 배치를 모두 열어 복원된 `settlement_payout`/`settlement_payout_dispatch_outbox`와 `sender_batch_id`로 일치
     - 위험: 복원 DB에 없는 지급은 이미 판매자에게 나간 돈이므로 해당 판매자의 지급 가능 잔액 과대
     - 조치: 워커를 켜기 전에 수동 해결 절차로 기록하거나 잔액을 정정
3. T 이전 시작, T 이후 완료 건은 복원 DB에서 다음 상태
   - `payment_recovery_job`: `PENDING`/`WAITING_FOR_BUYER`
   - `payment_attempt`: `UNKNOWN`/`CAPTURE_PENDING`
   - `settlement_payout`: `DISPATCHING`/`SENT`/`UNKNOWN`
   - 의미: 기존 복구 흐름이 저장된 요청 ID로 PayPal에 상태를 물어 수렴시키는 상태
   - 확인: 워커를 켜면 수렴하지만, 켜기 전에 지급 대기 건(`DISPATCHING`, `SENT`)의 PayPal 쪽 상태를 사람이 한 번 확인
4. 결과(건수와 판단)를 감사 기록에 기록

## 주문 재고 recovery 운영

분산 inventory feature 활성 환경에서는 예약 workflow, checkout 확정, 환불 재입고를 세 worker가 각각 bounded poll

- 공유 설정: poll 간격(`atlas.order-inventory-reservation.recovery.poll-interval`, 기본 `PT1S`), batch 크기(`recovery.batch-size`, 기본 100)
- 환경 변수: `ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_POLL_INTERVAL`, `ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_BATCH_SIZE`
- worker별 설정: 이 값을 worker별로 따로 바꾼 실험이 없어 개별 설정 미설정
- 활성화: 기본 비활성화(`ATLAS_ORDER_INVENTORY_RESERVATION_ENABLED=false`). worker만 끄려면 `recovery.worker-enabled=false`(기본 `true`)

> 이 섹션의 설정 키는 Spring 규칙대로 환경 변수로 덮어쓰기 가능. `.`과 `-`를 `_`로 바꾸고 대문자로 사용. 예를 들어 `atlas.order-inventory-reservation.recovery.lease-duration`은 `ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_LEASE_DURATION`로 변환. 그래서 `application.yml`에는 비밀값과 배포마다 달라지는 주소만 `${ENV}`로 두고, 나머지는 기본값 그대로 기록

- `atlas.order.inventory.recovery.polls{stage,result}`와 `atlas.order.inventory.recovery.duration{stage}`는 stage별 poll 성공, 실패와 처리 시간 표시
- `atlas.order.inventory.recovery.oldest_due_age_seconds{stage}`는 reservation/restock의 due 대기 시간을, `atlas.order.inventory.recovery.oldest_pending_age_seconds{stage="checkout-finalization",state}`는 remote reservation checkout의 대기 연령 표시. 취소 대기는 재시도마다 갱신되는 `updated_at` 대신 최초 `CANCEL_PENDING` 요청 시각을 사용
- V73 index는 예약 pending bounded poll의 `(state, created_at, checkout_id)` 조회에 사용
  - V74는 `CANCEL_PENDING` 최초 진입 시각을 `cancellation_requested_at`에 한 번 저장해 재시도로 age가 초기화되지 않게 하고, 기존 행은 `updated_at`으로 근사 backfill
  - `buyer_checkout_cancel_pending_age_idx`는 취소 age query용 sparse partial index
- [EXP-057](03-experiments/EXP-057-checkout-recovery-index.md): 합성 checkout 100,000건에서 5회 median 기준
  - 구성
    - `RESERVATION_PENDING` 100, `CANCEL_PENDING` 50,000
    - `PAID` 49,900
  - 예약 조회: 4.174 ms → 0.049 ms(78.0~85.2배)
  - 취소 age 조회: 20.163 ms → 19.114 ms(5.2~12.5% 감소)
  - 한계: 같은 호스트에서 두 번 실행한 로컬 관측. 운영 처리량 보장이나 worker 설정 기준 제외

### 예약 NEEDS_REVIEW 운영

보상 재시도를 모두 쓴 예약 workflow(`recovery.max-attempts`, 기본 8회)는 `NEEDS_REVIEW` 상태. 원격 재고가 `CLAIMED`로 남은 건은 TTL이 풀어 주지 않으므로 아래 gauge로 먼저 확인

지표 이름은 접두사 `atlas.order.inventory.`를 생략

| 지표 | 의미 |
|---|---|
| `needs_review{stage="reservation"}` | 사람이 봐야 하는 workflow 수 |
| `needs_review_claimed{stage="reservation"}` | 그중 원격 재고가 `CLAIMED`로 남은 수(자동 복원 없음) |

내부 API(`X-Atlas-Service-Token` header 필요, 기존 `/api/internal/order-inventory/reservations` 아래):

- `GET /needs-review?limit=50`: 오래된 순으로 조회. `limit` 기본값은 50
- `POST /{workflowId}/release`: 보상을 다시 실행해 원격 예약을 해제(`CLAIMED`는 복원)
  - 시도 횟수를 0으로 되돌리고, `NEEDS_REVIEW`가 아니면 현재 상태를 그대로 돌려줘 반복 호출에 안전
  - 원격 재고를 풀기 때문에 주문을 계속 진행하려는 경우에는 미사용

## 인기 상품 admission gate (선택)

한 SKU에 요청이 몰리면 품절 요청도 order DB에 reservation workflow 행 생성. 승인 불가 요청이 DB 쓰기와 CPU를 먼저 소모

- 조건: 재고 100인 SKU 1개, 주문 1건 = SKU 1줄, 측정 20초, 단일 호스트
- 기준선: PostgreSQL만 쓰는 구성은 500/s까지 dropped 0으로 요청률 추종
- 한계: 1,000/s에서 completed/s 383.0~525.0(n=3)으로 하락. 거절 주문당 order DB transaction은 약 5.6~5.9개
- 대응: workflow 생성 전에 요청을 앞단에서 거절하는 선택 기능
- 근거: 측정 요약은 아래 표, 조건과 해석 한계는 [EXP-060](03-experiments/EXP-060-hot-sku-admission-gate.md) / [EXP-062](03-experiments/EXP-062-admission-gate-paired-comparison.md) / [EXP-063](03-experiments/EXP-063-redis-gate-failopen-and-paired-rerun.md), 결정은 [ADR-0066](02-decisions/adr/ADR-0066-redis-admission-gate.md)
- 경계: gate는 거절 비용을 앞으로 옮길 뿐. 재고 정합성의 정본은 계속 inventory-location의 조건부 UPDATE
- 기본값: 모두 비활성

환경 변수 이름은 `atlas.order-inventory-reservation.admission-gate.*` 속성에서 `.`과 `-`를 `_`로 바꾸고 대문자로 쓴 것. 아래 표는 접두사 `ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_`를 생략

| 이름 | 기본값 | 의미 |
|---|---|---|
| `ENABLED` | `false` | Redis gate 활성화(`RedisStockAdmissionControl`) |
| `REDIS_URI` | 부재(활성화 시 필수) | Redis 접속 URI. 인증 정보는 secret manager나 environment에서만 공급 |
| `COMMAND_TIMEOUT` | `PT0.2S` | Redis 명령 timeout |
| `STOCK_TTL` | `PT5S` | SKU별 재고 카운터 key TTL |
| `DECISION_TTL` | `PT10M` | 요청별 판정 key TTL |
| `BREAKER_COOLDOWN` | `PT2S` | Redis 오류 뒤 gate를 건너뛰는 시간 |
| `PRECHECK_ENABLED` | `false` | Redis 없는 대안 활성화(`PrecheckStockAdmissionControl`) |
| `PRECHECK_SOLD_OUT_TTL` | `PT1S` | precheck가 품절로 판정한 key를 기억하는 시간 |

- TTL 세부
  - `STOCK_TTL` 만료 시 location의 실제 판매 가능 수량으로 재충전
  - `DECISION_TTL` 안의 같은 admission key 재시도는 재차감 배제
  - `PRECHECK_SOLD_OUT_TTL`이 `PT0S`이면 캐시 비활성

- Redis 없는 대안: workflow 행 생성 전에 location의 판매 가능 수량을 읽어 요청 수량보다 적으면 거절
  - 기억: 품절로 판정한 key는 `PRECHECK_SOLD_OUT_TTL` 동안 유지. 그 시간에는 location 미재조회
  - 동시성: 차감하지 않는 읽기라 동시 요청은 같은 수량을 보고 통과 가능. 그 요청은 뒤의 정본 경로에서 거절
  - 지표: 이 대안은 별도 metric 미제공
- 두 gate는 **동시에 켜지 않고** 한 가지만 선택. [ADR-0066](02-decisions/adr/ADR-0066-redis-admission-gate.md)은 기본 gate 후보를 precheck로, Redis gate를 location 읽기를 더 줄여야 하는 규모를 위한 옵션으로 유지
- **fail-open**
  - 동작: Redis 호출이 실패하거나 재고를 확인하지 못하면 거절하지 않고 정본 경로 통과
  - 차단 회피: 실패하면 `BREAKER_COOLDOWN` 동안 Redis를 호출하지 않고 통과 → 요청마다 timeout 미대기
  - 기동: Redis 연결은 첫 사용 때 생성. 기동 시점의 Redis 장애가 애플리케이션 기동 비차단
  - precheck: 읽기 실패 시 통과
- Metric `atlas.order.admission.gate{result}`의 `result`는 `admitted`, `rejected`, `fail_open`. `fail_open`이 늘면 gate가 우회되고 있다는 신호

측정 요약

- 조건: 재고 100인 SKU 1개, 주문 1건 = SKU 1줄, location 1개, 단일 호스트
- n: 구성당 반복 횟수

| 구성 | 도착률 | n | completed/s | dropped | 근거 |
|---|---|---|---|---|---|
| gate 끈 기준선 | 1,000/s | 3 | 383.0~525.0 | 7,912~10,239 | EXP-060, 측정 20초 |
| gate 끈 기준선 | 2,000/s | 3 | 456.0~1,041.9 | 17,351~28,498 | EXP-060, 측정 20초 |
| Redis gate | 1,000/s | 2 | 991.3~992.2 | 140~152 | EXP-060, 측정 20초 |
| Redis gate | 2,000/s | 2 | 1,938.1~1,959.2 | 779~1,096 | EXP-060, 측정 20초 |
| Redis 중지, breaker 부재 | 1,000/s | 1 | 355 | 7,299 | EXP-060, 오버셀 부재 |
| Redis 중지, breaker 적용 | 1,000/s | 2 | 707~730 | 3,472~3,774 | EXP-060, 오버셀 부재 |
| precheck | 1,000/s | 6 | 중앙값 988(937~996) | 중앙값 314(95~1,826) | EXP-062, 측정 30초 |
| Redis gate | 1,000/s | 6 | 중앙값 996(982~999) | 중앙값 60(3~448) | EXP-062, 측정 30초 |
| precheck | 2,000/s | 3 | 중앙값 1,964(1,956~1,974) | 중앙값 1,023(727~1,274) | EXP-062, 측정 30초 |
| Redis gate | 2,000/s | 3 | 중앙값 1,683(1,501~1,944) | 중앙값 9,384(1,550~14,864) | EXP-062, 측정 30초, `fail_open` 2회 동반 |
| precheck(보강 jar) | 2,000/s | 4 | 중앙값 1,974(1,965~1,982) | 중앙값 746(497~998) | EXP-063, 측정 30초 |
| Redis gate(보강 jar) | 2,000/s | 4 | 중앙값 1,964(1,931~1,979) | 중앙값 998(510~1,989) | EXP-063, 측정 30초, `fail_open` 0회 |

- 기준선과 gate 실행은 세션이 달라 퍼센트 개선이나 절대 처리량을 근거로 미사용
  - 기준선의 1,000/s 반복 범위 자체가 383.0~525.0
  - 방어 가능한 결론은 "거절 주문이 durable 쓰기를 만든다"와 "그 쓰기를 없애면 포화 지점이 크게 밀린다"는 자릿수 수준
- 교차 비교(EXP-062, 063): 두 방식의 처리량 차이는 run 간 잡음(A/A 대조 4.2%) 안
  - 조건: precheck / Redis gate 1,000/s / 보강 jar 2,000/s
- 미재현: EXP-062의 Redis 조건 2회(1,501/s, 1,683/s)는 `fail_open`을 동반했으나 보강 jar에서는 13회 모두 `fail_open` 0회(원인 미확정)
- EXP-062, 063은 Apple M3 Pro, Colima VM 8 vCPU에서 컨테이너 CPU 한도 합이 vCPU를 넘는 과할당 조건. 모든 구성요소가 한 호스트에서 실행

- 재현 도구: Docker, JDK 25, `python3`
- 선행: 두 JAR 생성(compose가 `build/libs`의 JAR bind mount)
- 격리: 스크립트는 격리된 임시 container/network만 쓰며 종료 시 정리
- 산출물: git-ignore된 로컬 디렉터리에만 기록 → 저장소에서 원본 결과 내려받기 불가

```sh
./gradlew --no-daemon :Atlas-inventory-location:bootJar :Atlas-application:bootJar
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
| `RATES` | `100 300 500 1000 2000` | 도착률(주문/초) 목록. 공백으로 구분하며 값마다 새 compose 스택을 생성 |
| `DURATION` | `20s` | 측정 구간. `<초>s` 형식만 수신 |
| `STOCK` | `100` | 시드할 SKU 재고 |
| `GATE` | `off` | `off`, `redis`, `precheck` 중 하나 |
| `REDIS_KILL_AFTER` | 부재 | 측정 시작 뒤 Redis를 중지할 시점(정수 초). `GATE=redis`에서만 허용 |
| `K6_CPUS` | `1` | k6 container CPU 한도 |
| `LOCATION_CPUS` | `1` | inventory-location container CPU 한도 |
| `APP_POOL_SIZE` | `10` | 애플리케이션 Hikari 최대 pool 크기 |
| `OUT` | Git 제외 로컬 디렉터리(타임스탬프별 하위 경로) | 결과 디렉터리 |

- `APP_POOL_SIZE`는 `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE`보다 우선
- `ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_COMMAND_TIMEOUT`, `ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_BREAKER_COOLDOWN`, `ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_FAIL_OPEN`은 미설정 시 애플리케이션 기본값(`PT0.2S`, `PT2S`, `true`)을 쓰고 환경에 설정하면 Redis gate로 전달
- `FAIL_OPEN=false`는 gate 판단 불가 요청을 통과 대신 409로 거절. 기본값 `true`는 기존 fail-open 동작
- breaker cooldown이 끝나면 probe 1건만 Redis로 보내고, 동시에 들어온 나머지는 `atlas.order.admission.gate.fail_open{reason="half_open"}`으로 즉시 우회/거절. half-open herd를 막기 위한 제한([Azure Circuit Breaker pattern](https://learn.microsoft.com/en-us/azure/architecture/patterns/circuit-breaker))
- breaker가 열려 있거나 half-open probe가 진행 중이면 `confirm`/`release`의 Redis 호출을 건너뛰고 `atlas.order.admission.gate.settle{result="skipped"}`를 증가. 정리는 stock TTL 재시드가 치유

위 결과는 모두 **단일 호스트 탐색적 측정**이며 운영 처리량, SLO, 용량 보장이 미해당. Redis 지연, 장애 격리는 같은 호스트 안 container 사이의 조건에서만 관찰

## 재고가 적은 인기 상품 admission queue (선택)

SKU를 인기 상품으로 표시하면 일반 장바구니 checkout도 Campaign과 같은 Seller-SKU FIFO queue, checkout slot 사용. 새 인프라나 새 환경 변수는 없고, K(`max-active-checkouts`)와 ticket TTL은 기존 `atlas.admission.*` 값을 그대로 사용([ADR-0124](02-decisions/adr/ADR-0124-hot-sku-admission-queue-and-waiting-ux.md), [EXP-138](03-experiments/EXP-138-hot-sku-admission-queue-and-waiting-ux.md))

- buyer-turn 공정성 지표: `atlas.admission.fairness.jain`(최악 SKU Jain), `repeat_share`(2회 이상 승격 구매자 비율), `waiter_expired_ratio`(slot 없이 만료된 비율). `ATLAS_ADMISSION_FAIRNESS_METRICS_ENABLED=true`일 때 1분 주기, seller, SKU, buyer tag 0건

1. 판매자는 기존 정책을 먼저 설정하고 hot을 활성

```sh
curl -X PUT "$BASE/api/sellers/$SELLER_ID/skus/$SKU_ID/admission-policy" \
  -H 'Content-Type: application/json' -d '{"maxActiveCheckouts":10}'
curl -X PUT "$BASE/api/sellers/$SELLER_ID/skus/$SKU_ID/admission-policy/hot" \
  -H 'Content-Type: application/json' -d '{"hotSku":true}'
```

1. 구매자는 Seller-SKU queue에 포함. `Idempotency-Key`는 같은 구매자, SKU에서 재시도에 같은 ticket을 반환

```sh
curl -X POST "$BASE/api/skus/$SELLER_ID/$SKU_ID/queue-tickets" \
  -H "Authorization: Bearer $BUYER_TOKEN" -H "Idempotency-Key: $KEY" \
  -H 'Content-Type: application/json' -d '{"buyerRef":"'"$BUYER_REF"'"}'
```

- 응답
  - 식별, 상태: `ticketId` / `status` / `position` / `waitingAhead`
  - 대기: `estimatedWaitSeconds`, `retryAfterSeconds`
- `estimatedWaitSeconds`: `ceil(position / K) × TTL` 상한. 확정 시간 미해당

1. `GET /api/skus/{sellerId}/{skuId}/queue-tickets/{ticketId}`로 상태를 확인하되 `retryAfterSeconds`보다 자주 조회하지 않고, 조회는 상태 미변경
1. 장바구니 checkout에 ticket 전달. `X-Atlas-Queue-Ticket` header가 없으면 `429 QUEUE_REQUIRED`, 아직 대기 중이면 `429 QUEUE_WAITING`(위치, `Retry-After`), slot 확보 시 통과

```sh
curl -X POST "$BASE/api/buyers/$BUYER_REF/cart/checkout" \
  -H "Idempotency-Key: $CHECKOUT_KEY" -H "X-Atlas-Queue-Ticket: $TICKET_ID" \
  -H 'Content-Type: application/json' -d '{}'
```

- TTL 안에 승격 불가 join은 ticket을 만들지 않고 `429 QUEUE_FULL`과 `Retry-After: TTL`을 반환. 대기 ticket은 K개까지만 발급되므로 50,000명이 와도 50,000개 ticket, 폴러 미생성
- 한 장바구니에 인기 상품이 둘 이상이면 400. checkout이 실패하면 ticket 상태 변경도 같은 트랜잭션에서 롤백돼 slot 보존
- 인기 상품 표시를 끄면 새 join만 막고, 이미 발급된 ticket은 TTL까지 checkout 사용

## 이벤트 로그와 Kafka relay (선택)

예약 workflow의 상태 전이는 baseline(`V1__baseline.sql`)의 trigger가 `order_inventory_event`에 기록. 외부 consumer가 필요할 때만 relay 활성([ADR-0067](02-decisions/adr/ADR-0067-event-log-kafka-relay.md)). 환경 변수 이름은 `atlas.order-inventory-reservation.event-relay.*` 속성에서 위와 같은 규칙으로 생성. 아래 표는 접두사 `ATLAS_ORDER_INVENTORY_RESERVATION_EVENT_RELAY_`를 생략

| 이름 | 기본값 | 의미 |
|---|---|---|
| `ENABLED` | `false` | relay 활성화 |
| `BOOTSTRAP_SERVERS` | `localhost:9092` | Kafka 주소 |
| `TOPIC` | `atlas.order-inventory.events` | Kafka 토픽 |
| `BATCH_SIZE` | `100` | 한 번에 보내는 이벤트 수 |
| `POLL_INTERVAL` | `PT0.2S` | relay poll 간격 |
| `SEND_TIMEOUT` | `PT10S` | 한 묶음 전송 한도(1초 이상 5분 이하) |
| `LEASE_DURATION` | `PT30S` | relay 단일 실행 lease |

- `BATCH_SIZE` 중복 상한: 전송이 실패하면 같은 묶음을 다시 보내므로 broker가 멈춘 구간의 중복이 이 값으로 제한([ADR-0082](02-decisions/adr/ADR-0082-relay-batch-size-and-producer-log.md))
- `SEND_TIMEOUT` 초과: cursor를 옮기지 않고 같은 묶음을 다시 전송
- `LEASE_DURATION` 여유: `SEND_TIMEOUT`의 두 배보다 5초 이상 필요. 묶음이 덩어리로 나뉘어 순서대로 전송되므로 최악 소요가 `SEND_TIMEOUT`의 두 배([ADR-0086](02-decisions/adr/ADR-0086-relay-chunked-send-for-first-delivery-order.md))

- cursor: DB 안 consumer는 `tx_id < pg_snapshot_xmin(pg_current_snapshot())` 아래만 읽기
- 정지 감지: 장기 트랜잭션이 consumer를 멈추게 하는지는 `atlas.order.inventory.event.relay.stalled_seconds`로 판단
- 진행: `atlas.order.inventory.event.relay.lag_events`, `published`, `failed`
- 정확성: `load-tests/event-log-gap-check.sh`
- 측정: 쓰기 8개가 400건씩 총 3,200건을 쓴 1회 실행에서 현행 방식(`event_seq > cursor`)은 1,013건 누락, xmin 안전 방식은 누락 0건([EXP-061](03-experiments/EXP-061-event-log-fanout-and-replay.md))

측정은 아래 스크립트로 재현. 결과는 git-ignore된 로컬 디렉터리에만 기록

```sh
# 이벤트 로그 fan-out·replay. 기본값은 RATE=500, DURATION=60(초 단위 정수), CONSUMERS=3, BATCH=500, POLL_MS=200이다.
load-tests/run-event-log-fanout.sh
# EXP-061의 10,000/s·consumer 12개 조건
RATE=10000 CONSUMERS=12 BATCH=5000 POLL_MS=100 DURATION=30 load-tests/run-event-log-fanout.sh
```

이벤트 로그 fan-out 측정은 [EXP-061](03-experiments/EXP-061-event-log-fanout-and-replay.md), 그 결과로 Kafka를 기본 경로에 도입하지 않은 판단은 [ADR-0067](02-decisions/adr/ADR-0067-event-log-kafka-relay.md) 참조

### 공개 이벤트 계약 (ADR-0103)

payload는 `schemaVersion`으로 버전을 관리

- 버전: topic payload는 `schemaVersion`(현재 1) 포함
  - 필드 추가: 같은 버전
  - 이름, 형식, 뜻 변경 또는 삭제: 버전 상향
  - consumer: 모르는 버전을 건너뛰지 말고 중단(건너뛰면 offset이 지나가 그 이벤트 소실)
- key: `workflowId`. 중복 제거 헤더는 `event-id`(`workflowId:aggregateVersion`)
- 고정: 필드 집합은 `ReservationEventPayloadContractTest`
- relay 도입: 이미 외부 consumer가 소비 중이라면 `schemaVersion` 필드가 추가된 것만 차이(필드 추가)

## 정산 조회 투영 (V41, ADR-0167, 선택)

원장 항목 삽입을 별도 JVM, 별도 PostgreSQL의 조회 투영으로 보내는 경로. 기본은 꺼짐(V41 트리거 `DISABLE`, relay 꺼짐). 근거와 판정은 [EXP-189](03-experiments/EXP-189-settlement-projection-distributed.md), [ADR-0167](02-decisions/adr/ADR-0167-settlement-projection-event-driven.md)

| 속성(접두사 `atlas.settlement.entry-event-relay.`) | 기본값 | 의미 |
|---|---|---|
| `enabled` | `false` | relay와 coverage audit 활성화 |
| `bootstrap-servers` | `localhost:9092` | Kafka 주소 |
| `topic` | `atlas.settlement.ledger-entries` | key = sellerId, 12 partition 가정 |
| `batch-size` | `100` | 한 번에 보내는 항목 수(상한 100) |
| `poll-interval` | `PT0.2S` | relay poll 간격 |
| `checksum-interval` | `PT30S` | 판매자별 대사 값 발행 간격 |
| `audit-interval`, `audit-margin`, `audit-overlap` | `PT1M`, `PT60S`, `PT5M` | 원장 대 이벤트 로그 coverage audit |

- 투영 JVM: 원본 앱과 같은 `Atlas-application` 이미지를 역할 설정으로 띄움(별도 모듈 없음)
  - `atlas.settlement.projection.enabled=true`: 조회 API `/api/internal/settlement-projection/sellers/{id}/balance`, `period`와 Kafka consumer만 켬(기본 `false`)
  - `atlas.scheduling.enabled=false`: `@Scheduled` worker 전체를 끔
  - 투영 DB: `atlas.settlement.projection.datasource.url`, `username`, `password`(별도 PostgreSQL), schema는 `db/settlement-projection` Flyway 이력
  - 앱 DB(`ATLAS_DB_URL`)도 기동에 필요하고 연결 수는 `ATLAS_DB_POOL_MAX=2`로 축소
  - 조회 API는 `atlas.settlement.projection.service-token`(32자 이상)을 `X-Atlas-Service-Token` 헤더로 요구
  - consumer: `atlas.settlement.projection.consumer.bootstrap-servers`, `topic`, `group-id`, `concurrency`, `max-poll-records`
- 켜는 순서
  - 투영 JVM과 투영 DB 기동, topic 생성
  - 원본 앱에 `enabled=true` 설정
  - `ALTER TABLE settlement_entry ENABLE TRIGGER settlement_entry_event_capture`
  - 트리거를 켜기 전 항목은 backfill: 원본 항목을 투영 `settlement_projection_entry`로 `COPY`하고 일별 합, 판매자 잔액을 SQL로 계산
- 끄는 순서: 트리거 `DISABLE`, relay 끔, 필요 시 `scripts/db/rollback/V41__undo_settlement_entry_event_outbox.sql`
- 신호
  - `atlas.settlement.entry.event.relay.lag_events`: relay cursor 뒤 항목 수
  - `atlas.settlement.entry.event.relay.stalled_seconds`: 열린 트랜잭션이 xmin horizon을 붙잡아 못 읽는 가장 오래된 항목의 나이. 값이 계속 자라면 장기 트랜잭션 점검
  - `atlas.settlement.entry.event.unevented_entries`: 이벤트 없이 원장에 들어간 항목 수, 0이 아니면 트리거 꺼짐 또는 우회 삽입
  - 투영 JVM: `atlas.settlement.projection.lag`(항목 삽입부터 적용), `entries.duplicate`, `checksum.drift`
- drift 발생 시: `settlement_projection_drift` 행의 판매자와 구간으로 원인 확인 후, 해당 판매자 항목을 원장에서 다시 `COPY`(투영은 파생 데이터라 원장에서 언제든 재생성)
- 계약: topic payload `schemaVersion`(현재 1), consumer는 모르는 버전에서 멈춤. 필드 집합은 `SettlementEntryEventPayloadContractTest`

## 공개 상품 검색 Redis read cache (선택)

`GET /api/products/search` 결과를 Redis에 두는 read cache. 기본은 꺼짐이며 꺼진 상태에서는 어댑터를 만들지 않음. 근거는 [EXP-161](03-experiments/EXP-161-catalog-search-redis-cache.md), [EXP-165](03-experiments/EXP-165-catalog-cache-singleflight.md)

| 속성(접두사 `atlas.catalog.cache.`) | 환경 변수 | 기본값 | 의미 |
|---|---|---|---|
| `enabled` | `ATLAS_CATALOG_CACHE_ENABLED` | `false` | cache 활성화 |
| `redis-uri` | `ATLAS_CATALOG_CACHE_REDIS_URI` | `redis://127.0.0.1:6379` | Redis 주소(활성 시 필수) |
| `ttl` | `ATLAS_CATALOG_CACHE_TTL` | `PT30S` | 항목 TTL(1ms 이상). 실제 TTL은 기본값에 0~20% jitter 추가, 저장은 `PSETEX` ms |
| `command-timeout` | `ATLAS_CATALOG_CACHE_COMMAND_TIMEOUT` | `PT0.2S` | Redis 명령 timeout. 실패한 연결은 close 뒤 재연결 |

- 무효화: 상품 쓰기 transaction commit 뒤 version key(`catalog:search:version`) 1개를 증가. cache 키에 version 포함, 이전 항목 조회 0건
- cache miss: Redis `SET NX PX` lease를 잡은 요청 하나(leader)만 DB 조회, 나머지는 짧게 대기 후 cache 읽기. 대기 시간 초과 시 직접 조회(fallback)
- Redis 장애: 검색 실패가 아닌 miss로 처리하고 오류 뒤 1초 동안 Redis 호출을 건너뛰며 DB로 조회, TCP connect timeout도 command timeout과 동일
- 깨진 cache payload: 연결 장애로 보지 않고 해당 key만 삭제 후 miss 처리, version key 소실 시 ms epoch로 새 값 확보해 이전 v1 항목 미복원
- 신호: `atlas.catalog.read_cache.hit`, `miss`, `error`, `invalidate`, `singleflight.leader`, `singleflight.wait`, `singleflight.fallback`. dashboard는 `grafana/dashboards/atlas-catalog-cache.json`
- 기본 TTL 30초의 근거: 2초는 broad search 11초보다 짧아 cache가 효과 없었고 30초에서 회복(EXP-165)
- 한계: write가 많은 Seller catalog에서는 version 증가 빈도 상승으로 hit ratio 하락 가능. write 부하와 무효화 동시 측정 0건(EXP-161)
- 끄는 순서: `ATLAS_CATALOG_CACHE_ENABLED=false`로 재시작
- 앞단 nginx cache(공개 GET): `docker compose --profile edge-cache up`으로만 기동하는 `catalog-edge-cache`(host `127.0.0.1:18082`). `Authorization` 요청은 우회, 동시 miss는 합침
  - origin 통신 경계: `proxy_connect_timeout 2s`, `proxy_read_timeout 15s`, `proxy_send_timeout 15s`로 기본 60초 대기를 제한
- SMTP 프로토콜 설정: `ATLAS_SMTP_AUTH`, `ATLAS_SMTP_STARTTLS`, `ATLAS_SMTP_SSL`, `ATLAS_SMTP_QUITWAIT` 환경 변수로 relay 인증, TLS, QUIT 대기 제어(기본 false), 타임아웃 connect/read/write 각 5초

### 할인 경계 후보 B (로컬 검증 전용, #1335)

JDK 25 빌드와 단위 테스트에 이어 PostgreSQL/Redis 통합 10건과 실제 앞단의 기능 smoke 72건을 확인했다. 대표 부하와 운영 채택은 별도 판단 대상이며, 실행 조건과 화면 범위는 [기능 smoke와 실제 Grafana](plans/issue-1335-sale-search-freshness.md#75-기능-smoke와-실제-grafana)에 있다.

- 활성화: 격리 앱의 `sale-freshness` 프로필(`atlas.catalog.search.sale-freshness=true`)
- Redis 사용: 별도 `ATLAS_CATALOG_CACHE_ENABLED=true` 설정
- 가격 필터: 0을 포함한 상·하한 사용 시 캐시 우회와 같은 읽기 스냅샷
- 무필터 검색: `catalog:search:v2:`의 순위·상품 메타데이터만 저장, 모든 SKU 가격 일괄 재조회
- 응답 정책: 검색 `no-store`, 목록, 상세, 장바구니와 주문 계약 유지, 기본 v1과 공개 검색 1초 공유 정책 유지
- `atlas.catalog.read_cache.bypass`: `filter`는 가격 조건 우회, `unavailable`은 세대 조회 불가
- `atlas.catalog.read_cache.store_rejected`: `expired`는 lease(일정 시간 점유권) 만료, `lock_lost`는 교체, `generation`은 세대 불일치

B는 세대 키 유실 시 임의 양수에서 다시 시작한다. 단일 Redis에서 세대와 점유 토큰이 일치해야 v2를 저장한다. 저장 거절이 늘면 2초 넘긴 SQL과 원본 풀 대기·오류를 함께 확인한다. 필터 우회 비중이 높으면 원본 부하가 증가할 수 있으므로 성능 검증 전 운영 활성화는 하지 않는다.

오차나 과부하가 있으면 앞단에서 검색 조회·저장만 우회하고 앱에 들어오는 요청을 줄인다. Redis를 비활성화한 뒤 앱을 순차로 재시작한다. 필요하면 B 프로필도 제거한다. 마지막 구 응답과 캐시가 만료되고 무캐시 결과와 일치해야 공유를 복원한다. Redis 전체 삭제나 이전 주문 재가격 산정은 복구 과정에 포함하지 않는다.

## 상품 검색 read model (선택, ADR-0168)

상품 변경 이벤트로 채우는 별도 저장소의 검색 경로. 별도 Gradle 모듈 없이 `Atlas-catalog` 안에 두고, 별도 JVM과 DB는 같은 `Atlas-application` 이미지를 역할 설정으로 띄움. 기본은 모두 꺼짐이며 운영 전환은 기각([ADR-0168](02-decisions/adr/ADR-0168-catalog-search-read-model-event-sync.md), [EXP-190](03-experiments/EXP-190-catalog-search-read-model.md))

| 역할 | 켜는 속성 | 동작 |
|---|---|---|
| 원본 앱: 변경 이벤트 relay | `atlas.catalog.change-event-relay.enabled=true` | `product_change_event`(V43) outbox를 Kafka topic으로 전송(key = productId, at-least-once). 기본값: `topic=atlas.catalog.product-changes`, `batch-size=200`, `poll-interval=PT0.2S`, `send-timeout=PT10S`, `published-retention=PT72H` |
| 읽기 모델 JVM | `atlas.catalog.search-read-model.enabled=true` | consumer(색인), 검색 API `GET /api/read-model/products/search`, 재색인 트리거 `POST /api/internal/read-model/products/reindex` |
| 검색 전용 JVM | `search-read-model.search-only=true` | consumer와 재색인 트리거 없이 검색 API만. 색인은 `search-only=false`인 다른 JVM이 같은 저장소에 수행 |

- 저장소: `atlas.catalog.search-read-model.store` = `postgres`(기본, 별도 PostgreSQL 투영, `datasource.url` 기본 `jdbc:postgresql://127.0.0.1:5436/atlas_search`) 또는 `opensearch`(`opensearch.url` 기본 `http://127.0.0.1:9200`)
- consumer: `consumer.bootstrap-servers`(`localhost:9092`), `topic`, `group-id`(`catalog-search`), `max-poll-records`(500)
- 재색인 트리거: `service-token`(32자 이상). 앱 DB의 `product`를 전체 스캔해 재색인
- 읽기 모델 JVM에는 `ATLAS_SCHEDULING_ENABLED=false`로 `@Scheduled` worker 전체를 끔(기본 `true`)
- 검색 질의 전용 읽기 풀(선택, `atlas.catalog.search-read-pool.enabled`, 기본 `false`): `ProductServiceImpl.searchProducts` transaction만 별도 풀(`maximum-pool-size` 5, `connection-timeout` 500 ms)로 보냄. `url`이 비면 앱 DB와 같은 서버의 풀 분리, 값이 있으면 그 서버(streaming replica)
- 검색 SQL 변형: `atlas.catalog.search.stage-one-hits-known`(기본 `false`)이 `true`이면 단계 1의 겹침 수 재계산을 생략(결과 동일)
- 계약: 이벤트는 같은 상품의 밀린 행을 최신 version 하나로 합쳐 전송하고, 읽기 모델은 version-gated upsert로 중복과 순서 역전을 흡수
- 끄는 순서: relay와 읽기 모델 flag를 끄고 재시작. outbox 행은 `published-retention` 뒤 정리, Kafka의 이벤트는 보관 기간 뒤 만료
- 판정: 후보 B(별도 PostgreSQL)와 C(OpenSearch 단일 노드)의 운영 전환은 모두 기각, 현행 PostgreSQL 검색 유지 판정도 철회. 재검토 조건과 수치는 ADR-0168

### 읽기 모델 재구축과 lag 복구

| 상황 | 절차 | 확인 |
|---|---|---|
| read model 행 유실 또는 낡은 행 | `POST /api/internal/read-model/products/reindex`(재색인 트리거)로 원본 `product` 전체 스캔과 version-gated upsert | 응답의 `scanned`와 `applied`, 재실행 시 `applied` 0건 |
| consumer 정지 뒤 재시작 | 같은 group id로 재기동, 쌓인 이벤트는 lag이 0으로 줄며 반영 | consumer group lag, 가장 높은 version 수렴 |
| broker 또는 DB 일시 정지 | 복구 뒤 자동 재개, 별도 조치 0건 | 정지 동안 미반영, 복구 뒤 유실 0건 |
| 이벤트 중복과 순서 역전 | 조치 0건, version이 낮은 이벤트는 무시 | 행 수와 상품 수 일치 |

- 시험 근거: `ProductSearchReindexIntegrationTest`(유실 복구와 재실행 멱등), `ProductChangeEventConsumerFaultIntegrationTest`(broker pause와 consumer 재시작), `ProductChangeEventConsumerDbFaultIntegrationTest`(PostgreSQL pause와 rebalance), `ProductChangeEventConsumerIntegrationTest`(중복, 역전, 깨진 레코드)
- 재색인은 업무 시간 밖에 실행, 이벤트 소비와 동시에 돌아도 안전

### 결제 process manager 운영(ADR-0218)

- order, checkout, refund 결제 결과는 항상 도메인별 local transaction 단계로 적용, 단계 실패는 재시도
- 관측: `atlas.checkout.payment_process.pending`, 환불 preparation `atlas.refund.preparation.pending`와 `atlas.refund.preparation.oldest_age_seconds`, SKU pool `atlas.catalog.inventory_pool_outbox.pending`
- 복구: scheduler가 `resumePending`으로 lease가 만료된 행을 이어받음, 수동 조치 0건
- 되돌리기: flag 없이 이전 release 배포, 미처리 행은 worker가 소진

## 알림·감사 Kafka relay와 consumer (ADR-0169)

알림 outbox와 감사 로그를 Kafka로 내보내는 relay와 별도 JVM의 consumer group. 기본 경로는 DB outbox worker([인증 메일 전달](#인증-메일-전달-outbox-adr-0102))이고 승격은 기각. 근거는 [ADR-0169](02-decisions/adr/ADR-0169-notification-kafka-consumer-group.md), [EXP-191](03-experiments/EXP-191-notification-consumer-group-inbox.md)

| 속성(접두사 `atlas.notification.`) | 기본값 | 의미 |
|---|---|---|
| `relay.enabled` | `false` | outbox와 `domain_audit_event`를 topic으로 전송(`ATLAS_NOTIFICATION_RELAY_ENABLED`) |
| `consumer.enabled` | `false` | 알림 consumer(`atlas-notification-consumer`)와 감사 consumer(`atlas-audit-consumer`) 활성(`ATLAS_NOTIFICATION_CONSUMER_ENABLED`) |
| `topic`, `bootstrap-servers` | `atlas.notification.events`, `localhost:9092` | 알림 topic, Kafka 주소. 감사 topic은 `atlas.audit.topic`(`atlas.audit.events`) |
| `relay.batch-size`, `relay.send-timeout`, `relay.lease-duration` | `200`, `PT10S`, `PT30S` | 한 묶음 크기, 전송 한도, 감사 cursor를 쥐는 relay 하나의 lease(`send-timeout`보다 5초 이상 길게) |
| `consumer.concurrency` | `1` | notification listener의 consumer thread 수. 용량 산식의 consumer 수는 thread 합 |
| `consumer.audit-concurrency` | `1` | 감사 listener의 별도 consumer thread 수, 같은 factory concurrency 미사용 |
| `consumer.max-attempts`, `initial-backoff`, `max-backoff` | `5`, `PT5S`, `PT1M` | 처음 시도를 포함한 횟수. 기존 `3`회에서 확대, 넘기면 `<topic>.dlq`로 이동(약 75초 창) |
| `consumer.max-poll-interval` | `PT5M` | Kafka poll 간격 상한, 느린 SMTP·DB 처리 중 rebalance 중복 방지 |
| `consumer.inbox-lease` | `PT2M` | 처리 중 이벤트 lease, DB statement timeout과 SMTP 대화 최악 시간을 덮는 기한 |
| `consumer.session-timeout`, `heartbeat-interval`, `max-poll-records` | `PT10S`, `PT3S`, `5` | rebalance 상한과 poll 크기. SMTP 직렬 처리 최악 시간과 max poll 안에 들어오게 작게 유지 |

- 처리 순서: `event_inbox` claim, 토큰 발급과 SMTP 전송, inbox 완료, offset commit. `(consumer, event_id)` 유일 제약으로 중복 제거
- Kafka publish 실패는 SMTP 시도 횟수를 소진하지 않고 outbox 행을 PENDING으로 되돌림([ADR-0196](02-decisions/adr/ADR-0196-failure-propagation-isolation.md))
- JVM 역할 분리: relay를 켠 JVM은 `ATLAS_ACCOUNT_NOTIFICATION_WORKER_ENABLED=false`로 DB 알림 worker를 꺼 같은 행을 둘이 가져가지 않게 함. consumer는 별도 JVM
- 신호: `atlas.notification.relay.published`, `atlas.notification.relay.failures`, `atlas.notification.consumer.outcomes`, `atlas.notification.consumer.process`, `atlas.notification.consumer.end_to_end`, `atlas.domain.audit.relay.lag_events`, `atlas.domain.audit.relay.oldest_lag_seconds`, `atlas.domain.audit.relay.stalled_seconds`, `atlas.event.inbox.claimed`, `atlas.event.inbox.done`, `atlas.event.inbox.expired_leases`, `atlas.event.inbox.oldest_claimed_age_seconds`, `atlas.event.inbox.oldest_done_age_seconds`
- DLQ `allowed-topics` 기본값: `atlas.settlement.ledger-entries,atlas.catalog.product-changes,atlas.notification.events,atlas.audit.events`
- DLQ topic 생성 계약: 원본과 같은 partition, `min.insync.replicas=2`, `retention.ms=1209600000`(14일), `infra/kafka-ha`와 event-platform topic-init 명시 생성, 알림 DLQ는 `dlq-original-*` header와 원본 partition 보존으로 operator replay 복원
- Producer 통신 경계: relay·DLQ producer `compression.type=lz4`; DLQ publisher/operator delivery timeout은 호출자 대기 5초 안
- 경보·화면: `AtlasAuditRelayBacklogOld`(oldest lag 300초 초과 10분), `AtlasEventInboxExpiredLease`(만료 lease 1건 이상 5분), `atlas-incident-local` panel 13~16 ([ADR-0181](02-decisions/adr/ADR-0181-event-boundary-backlog-inbox-observability.md))
- 롤백: `ATLAS_NOTIFICATION_RELAY_ENABLED=false`, `ATLAS_NOTIFICATION_CONSUMER_ENABLED=false`, `ATLAS_ACCOUNT_NOTIFICATION_WORKER_ENABLED=true`로 재시작. 남은 outbox 행은 DB worker가 다시 가져가고 V42 표 2개는 유지
- 한계: 중복 메일 방지는 inbox만으로 SMTP 읽기 timeout 뒤 재시도 창 차단 불가(DB outbox 경로와 같은 창, ADR-0169)

## EDA 전환 신호 (ADR-0103)

[EXP-114](03-experiments/EXP-114-seller-statement-projection-and-transition-signals.md)에서 정한 신호와 임계값. 임계를 넘으면 오른쪽 전환을 **검토**(자동 전환 아님). 값은 모두 `✓ 결정(가정)`이며 운영 값을 처음 한 주 모은 뒤 다시 확인

| 신호 | 지표 | 기본 | 검토 임계 | 검토할 전환 |
|---|---|---|---|---|
| 큐 표 팽창(T1) | `atlas.db.queue_table` 4개 | 비활성 | 죽은 비율 0.2 이상 1시간 지속 | autovacuum 조정, 분할, DROP, 전용 큐 |
| claim 지연(T1, T2) | `atlas.queue.claim.duration` | 활성(타이머) | `outcome=empty` p95 100 ms, 15분 초과 | 큐 표 정리, 배치 claim, LISTEN/NOTIFY |
| relay 정지(T4) | relay 정지 게이지 2개 | relay를 켠 경우 | `stalled_seconds` 60초 초과 | 세션 확인, CDC나 브로커 |
| 락 대기(T6, T7) | `atlas.db.lock_wait` 2개 | 비활성 | advisory 2.5초 이상, 5분에 3번 | 락 작업 축소, 원장 분리, Redis gate |
| 판매자 이력 조회(3.2) | 정산서, 지급, 환불 라우트 p95, 커서 지연 | 활성 | p95 50 ms 또는 커서 10분 지연 | worker 상태, 기간 조건, 실행 계획 |

신호별 지표 이름, 임계 근거와 전환 상세

- 큐 표 팽창(T1)
  - 지표: `atlas.db.queue_table.dead_tuples`, `live_tuples`, `total_bytes`, `seconds_since_vacuum{table}`
  - 임계: `dead/(dead+live)`가 1시간 넘게 0.2 이상이거나, live가 그대로인데 `total_bytes`가 주 단위로 계속 증가
  - 기준: 위 0.2는 autovacuum 기본 `scale_factor` 0.2를 넘겼는데 정리가 안 된 상태
  - 전환: 그 표의 `autovacuum_vacuum_scale_factor`와 `cost_limit` 조정, 다음 분할, 완료분 DROP, 그래도 부족하면 전용 큐
- claim 지연(T1, T2)
  - 지표: `atlas.queue.claim.duration{queue,outcome}`
  - 임계: `outcome=empty` p95가 100 ms(폴링 간격 1초의 10%)를 15분 넘게 초과
  - 전환: 큐 표 정리, 배치 claim, LISTEN/NOTIFY 깨우기
- relay 정지(T4)
  - 지표: `atlas.order.inventory.event.relay.stalled_seconds`와 `lag_events` 두 값
  - 임계: `stalled_seconds`가 60초(`idle_in_transaction_session_timeout`) 초과
  - 전환: 붙잡은 세션 확인(아래 질의), 반복되면 CDC나 브로커
- 락 대기(T6, T7)
  - 지표: `atlas.db.lock_wait.sessions`와 `oldest_seconds{wait_event}` 두 값
  - 임계: `wait_event=advisory`의 `oldest_seconds`가 2.5초(앱 `lock_timeout` 5초의 절반) 이상인 경우가 5분에 3번 이상이거나 55P03 응답 증가
  - 전환: 판매자 락 안의 작업 축소, 예약 원장 분리, 인기 상품이면 Redis gate(ADR-0066)
- 판매자 이력 조회(3.2)
  - 지표: 정산서와 지급 화면 라우트의 `http.server.requests` p95, 환불 라우트 p95, 마감 커서 지연(아래 "판매자 잔액 마감" 질의)
  - 임계: p95 50 ms 초과 또는 마감 커서 지연 10분(안전 지연 5분 + 주기의 여러 배) 초과
  - 전환: 먼저 마감 worker 상태(실패 카운터, 로그) 확인. 커서가 도는데도 넘으면 정산서 기간 조건과 배분 인덱스(V10) 계획을 `EXPLAIN (ANALYZE, BUFFERS)`로 확인(ADR-0104)

쓰기 지연이 오르는데 락 대기 게이지가 0이면 락이 아니라 CPU 경합을 먼저 확인. EXP-114에서 정산서 독자 4개가 쓰기 처리량을 약 90% 줄였고 원인은 독자의 병렬 질의(독자 쪽 `max_parallel_workers_per_gather = 0`에서 쓰기 처리량 3.4배)

DB 통계 게이지를 켜는 설정(질의 두 개, 둘 다 통계 뷰만 조회. EXP-114: 표 통계 19.6 ms, 락 대기 0.3 ms):

| 환경 변수 | 기본값 | 의미 |
|---|---|---|
| `ATLAS_OBSERVABILITY_DATABASE_SIGNALS_ENABLED` | `false` | 켜기 |
| `ATLAS_OBSERVABILITY_DATABASE_SIGNALS_POLL_INTERVAL` | `PT30S` | 표본 주기 |

- `QUEUE_TABLES` 기본값: `payment_recovery_job,paypal_webhook_retry,settlement_payout_dispatch_outbox,order_inventory_event`
| `ATLAS_OBSERVABILITY_DATABASE_SIGNALS_QUEUE_TABLES` | 4개 큐 표 목록(아래 값) | 볼 표 |

advisory 락은 판매자 지급, SKU 재고, 구매자 등 7곳이 같은 함수로 잡아 게이지로는 용도 구분 불가. 임계를 넘으면 붙잡은 세션 조회

```sql
SELECT w.pid AS waiting_pid, now() - w.query_start AS waited, b.pid AS blocking_pid, b.state, left(b.query, 120)
FROM pg_stat_activity w
JOIN LATERAL unnest(pg_blocking_pids(w.pid)) AS bp(pid) ON true
JOIN pg_stat_activity b ON b.pid = bp.pid
WHERE w.wait_event_type = 'Lock';
```

롤백: 게이지는 설정을 `false`로 되돌리면 빈 미발생. claim 타이머는 지표 하나라 끌 설정 부재(Micrometer `MeterFilter.denyNameStartsWith("atlas.queue.claim")`로 차단 가능)

## 판매자 잔액 마감과 정산서 기간 읽기 (V10, ADR-0104)

[EXP-115](03-experiments/EXP-115-seller-ledger-scale-hardening-and-growth-table-sweep.md)는 판매자 락 안의 환불 분개(보류 잔액)와 지급 예약(지급 가능 잔액), 정산서 잔액을 분리. 30초마다 도는 음수 지급 가능 노출 지표도 판매자, 플랫폼 원장 이력 전체 조회를 분리

- **잔액 = 마감 행 + 꼬리.**
  - 정의: `settlement_seller_balance_checkpoint`는 마감 커서(`settlement_balance_checkpoint_cursor.entry_id`) 아래 항목의 판매자별 합
  - 읽기: 마감 행에 커서 이후 항목 합산
  - 쓰기 영향: 항목 기록(capture, checkout, 환불, 지급)은 이 표를 건드리지 않아 잠금이 V10 전과 동일
  - 변경: 항목 id 기본값만 `settlement_entry_next_id()`(xid를 먼저 받고 UUIDv7 시계를 읽음)
- **마감 worker.**
  - 주기: `SettlementBalanceCheckpointScheduler`가 10초마다(기본) 커서 이동
  - 기록: 마감 한 번은 (그 트랜잭션 시작 시각 − 안전 지연, 자기 xid)를 `pending_entry_id`, `pending_xid` 기록
  - 이동 조건: 다음 마감에서 `pg_snapshot_xmin(pg_current_snapshot())`이 `pending_xid`를 넘었을 때(그보다 먼저 시작한 쓰기 트랜잭션이 어느 DB 역할이든 모두 끝났을 때)만 커서를 `pending_entry_id`까지 이동
  - 효과: 커서 아래로 늦게 커밋되는 항목 부재. 마감이 멈춰도 잔액은 정확하고 꼬리를 더 읽을 뿐
  - 배포 직후: 커서 0. 이력 전체를 따라잡을 때까지(한 주기 최대 batch 20 × 5만 항목) 읽는 양이 V10 전과 동일
- **긴 쓰기 트랜잭션 → 마감 정지.**
  - 원인: 클러스터 안 어느 DB에서든 xid를 가진 채 열려 있는 트랜잭션(유휴 포함)이 끝날 때까지 커서는 그 앞 pending에 유지
  - 측정(EXP-142): 119.1초 hold 동안 커서 전진 0회
    - 그 사이 커밋된 항목 2,320건이 1:1로 꼬리에 적재(꼬리 3,110 → 5,430)
  - 예외: REPEATABLE READ 읽기 전용 트랜잭션은 xid를 받지 않아 커서 미정지(62표본 미정착 0, `backend_xid` 없음)
  - 영향: 잔액은 정확하지만 꼬리가 쓰기 속도로 증가
  - 정상: 마감이 pending 미정착으로 멈춘 것은 실패가 아니라 정상 반환이라 `failures` 미증가
  - 조사: 아래 커서 지연이 커지면 `pg_stat_activity`의 `backend_xid`, `xact_start`(슈퍼유저 또는 `pg_read_all_stats`로 조회)로 그 트랜잭션을 탐색
- **커서 지연 지표와 경보.**
  - 지표: worker가 매 주기 `atlas.settlement.balance_checkpoint.cursor_lag_seconds`(초) 산출
  - 정상: 안전 지연 근처(EXP-142 측정 301.9초). 정지 동안 증가
  - 경보: `AtlasSettlementBalanceCheckpointStalled`가 `max by (job) (...)` 600초 초과 15분 지속에서 발화(ADR-0104 재검토 조건과 같은 임계)
    - 해석: 정지 약 5분에 600초가 되고, 15분 지속이면 정지가 약 20분 이어졌다는 뜻
  - 조치: 자동 종료 미실시. 금전 경로 트랜잭션을 강제 종료하지 말고 소유자와 상의
- **마감 worker와 쓰기 경합.**
  - 락: worker는 판매자 advisory 락을 잡지 않고 마감 표와 커서 행만 사용
  - 비용: 한 주기가 도는 동안 동시 capture, checkout의 p50 1.1~2.3배 상승
    - 조건: EXP-115 H12, 초당 항목 1.6만~4.9만 건에서 0.22~0.74초
  - 기여: 10초 주기 안에서 쓰기 p50 기여는 2.3% 이하
  - 범위: 분당 항목 수가 초당 4.9만 건(분당 약 294만 건)을 넘으면 측정 범위 밖. ADR-0104 재검토 조건대로 다시 측정
- **정산서 기간.** checkout 배분에 분개의 `recorded_at`을 트리거가 채우고(`settlement_seller_allocation.recorded_at`), 배분 인덱스를 `(seller_id, recorded_at, journal_id)`로 변경. 30일 합계의 수수료, 보류는 기간 안 판매자 분개에서 `journal_id`로 탐색

| 환경 변수(접두 `ATLAS_SETTLEMENT_BALANCE_CHECKPOINT_`) / 속성 | 기본값 | 의미 |
|---|---|---|
| `atlas.settlement.balance-checkpoint.enabled` | `true` | 마감 worker. 끄면 잔액 읽기는 정확하지만 마감 이후 이력을 모두 조회 |
| `atlas.settlement.balance-checkpoint.poll-interval` | `PT10S` | 주기 |
| `atlas.settlement.balance-checkpoint.batch-size` | `50000` | 한 트랜잭션이 마감하는 최대 항목 수 |
| `atlas.settlement.balance-checkpoint.max-batches-per-run` | `20` | 한 주기의 최대 batch 수(따라잡기) |
| `atlas.settlement.balance-checkpoint.safety-lag` | `PT5M` | 새 pending을 마감 시작 시각보다 이만큼 앞에 배치. DB 시계 역행 여유 |

상태 확인:

```sql
SELECT now() - uuid_extract_timestamp(entry_id) AS cursor_lag, folded_at,
       now() - uuid_extract_timestamp(pending_entry_id) AS pending_lag,
       pg_snapshot_xmin(pg_current_snapshot()) > pending_xid AS pending_settled
FROM settlement_balance_checkpoint_cursor;
```

분당 원장 항목 수(PK 범위만 조회. 경계를 `now()`로 만들어야 계획기가 PK를 사용. `uuidv7(interval)`은 volatile이라 원장 전체를 순차 스캔. 쓰기가 많을 때는 수 초가 걸리므로 가끔만 돌린다):

```sql
SELECT count(*) AS entries_last_minute
FROM settlement_entry
WHERE entry_id >= (
    SELECT (substr(t, 1, 8) || '-' || substr(t, 9, 4) || '-7000-8000-000000000000')::uuid
    FROM (SELECT lpad(to_hex((extract(epoch FROM now() - interval '1 minute') * 1000)::bigint), 12, '0') AS t) s);
```

- 마감 worker: 원장 정정(break-glass)으로 어느 DB 역할이 항목을 넣든 불필요(xid 경계가 늦은 커밋 차단)
- 금지: `entry_id` 직접 전달. 기본값이 xid를 먼저 받아야 경계 규칙 성립
- 확인: 정정 뒤 원장 점검의 `BALANCE_CHECKPOINT_DRIFT`가 0인지 확인
- 재생성: 0이 아니면 마감을 다시 생성(원장에서 다시 생성 가능한 표)

```sql
BEGIN;
TRUNCATE settlement_seller_balance_checkpoint;
UPDATE settlement_balance_checkpoint_cursor SET entry_id = '00000000-0000-0000-0000-000000000000', folded_at = NULL,
    pending_entry_id = NULL, pending_xid = NULL;
COMMIT;
```

V10 적용: 배분 표에 열을 더하고 기존 행을 1회 충전(V7 추가 전용 트리거를 그 트랜잭션 안에서만 끈다). 채우는 동안 배분 표에 `ACCESS EXCLUSIVE` 잠금이 걸려 checkout 기록이 대기. 롤백: 앱을 V10 이전으로 되돌린 뒤 `scripts/db/rollback/V10__undo_seller_ledger_history_bounded_reads.sql`.

## 분산 이행 단계별 근거

주문, 재고, 결제를 분산 구성으로 옮기는 8단계 각각의 근거와 남은 공백. 4단계의 인기 상품 gate는 4a로 분리

- 상태: `검증 완료`(근거 문서와 테스트, 실험 존재) / `부분`(일부만 근거) / `미구현`
- 해석: 실험은 모두 로컬 단일 호스트의 탐색적 측정이라 운영 보장 대상 제외. 수치는 각 문서의 조건(workload, n, 환경)과 함께 해석
- 환불 합계 상한 DB 가드와 금액 정합성 증명: [ADR-0162](02-decisions/adr/ADR-0162-refund-cap-db-guard.md), [EXP-179](03-experiments/EXP-179-refund-money-invariants.md)
- 용량 산식과 saga 경계(saga 용어 정의: [ADR-0163](02-decisions/adr/ADR-0163-service-split-scoring-and-saga-pattern.md#saga-용어-정의-1259)): [ADR-0160](02-decisions/adr/ADR-0160-capacity-model-and-saga-boundaries.md), [트래픽 프로필](01-requirements/capacity-profiles.md)
- 전체 실험 RPS/TPS/VU 인벤토리: [traffic-scenario-inventory.md](03-experiments/traffic-scenario-inventory.md)
- 환불 내부 owner nested class 검증: `OrderRefundStructureTest`, `OrderRefundProviderAdjustmentTest`

테스트 baseline: `./gradlew clean check --no-build-cache --rerun-tasks --no-daemon` 기준 746건

- 결과: skipped 0, failures 0, errors 0, 10분 40초([ADR-0069](02-decisions/adr/ADR-0069-layered-naming-and-runtime-configuration.md))

- 모듈별
  - application 507, order 48, payment 38, catalog 37
  - account 29, settlement 26, inventory-location 20, admission 19
  - campaign 10, cart 7, inventory 5. 합계 746
- 신규, 변경: 이 PR의 테스트 클래스 19개 합계 84건
- 근거 열: 클래스 옆 숫자는 그 baseline의 클래스별 실행 건수

> 위 건수는 ADR-0069 시점의 값
>
> - 이후 campaign, cart 모듈이 admission, order로 합쳐지고([ADR-0071](02-decisions/adr/ADR-0071-merge-small-campaign-cart-modules.md)) 테스트 증가
> - main `d0790ca2`에서 같은 명령으로 측정한 전체는 955건(skipped 0, failures 0, errors 0, 588초)
> - 모듈별 건수와 근거 열의 클래스별 건수는 746건 시점 값이며 미집계

| 단계 | 상태 |
|---|---|
| 1. 단일 모놀리스 기준선 | 검증 완료 |
| 2. 재고 잠금 전략 선택 | 검증 완료 |
| 3. 독립 재고 위치 서비스 | 검증 완료 |
| 4. 주문 재고 예약 workflow와 복구 | 검증 완료 |
| 4a. 인기 상품 admission gate (선택) | 부분(2,000/s에서 dropped는 run 사이 변동 0.01~1.44%. 503 load shedding은 한도 8~36 모두 유효 15 run에서 0.48~9.8%(good-rate 중앙값 94.2~99.5%), `critical-limit` 상향으로 0.1% 이하 도달 0건, 기본값 8 유지) |
| 5. 독립 결제 서비스 | 미구현(ADR-0075에 따라 in-process 유지) |
| 5a. 결제 결과 불명 복구 | 검증 완료 |
| 6. 이벤트 로그와 broker | 검증 완료(옵트인 relay) |
| 7. 부분 이행, 부분 환불 | 검증 완료(출고 전 위치별 취소와 출고 이후 분할 출고 반품의 출처 location restock을 실제 location 2개와 PayPal Sandbox에서 각 1회 검증, 한계는 금액 한 조합, 다중 order item 제외, 장애 주입 제외) |
| 8. 장애 주입 | 검증 완료(단일 호스트 반복, 다중 호스트·정기 자동 회귀 제외) |

단계별 근거, 측정값과 한계

- 1단계 단일 모놀리스 기준선
  - 근거: [ADR-0058](02-decisions/adr/ADR-0058-distributed-fulfillment-stage-one-baseline.md), `CartCheckoutService`/`CheckoutPaymentService`/`OrderFulfillmentService`
  - 테스트 6종
    - `LocationRoutedCheckoutIntegrationTest` 5, `InventoryStockIntegrationTest`(병합 전 `InventoryConcurrencyIntegrationTest`) 3, `OrderShipmentIntegrationTest` 5
    - `OrderRefundLifecycleIntegrationTest` 24, `BuyerFlowIntegrationTest` 50, `PaymentWorkflowCrashWindowIntegrationTest` 3
  - 측정값과 조건: 6개 클래스 실행 90건 통과, 성능 수치 `설계상 제외`(기능 통합 검증 범위)
    - ADR-0058은 2026-11-20 병합 전 83건 통과와 정적 `@Test` 집계 96개를 적었고, 90건과의 차이는 확인하지 못
  - 한계: 단일 PostgreSQL 안의 동작 확인이며 분산 장애 제외
- 2단계 재고 잠금 전략 선택
  - 근거: [EXP-055](03-experiments/EXP-055-stock-lock-strategy-comparison.md)
    - `Atlas-inventory-location/src/test/java/com/atlas/inventorylocation/InventoryReservationIntegrationTest.java`(13건)
  - 측정값과 조건: 재고 2,000에 32 스레드가 100회씩(3,200회) 경쟁, 방식별 n=3
    - 조건부 UPDATE 690~1,838 ms
    - 비관적 잠금 7,166~12,447 ms
    - 낙관적 잠금 4,283~6,109 ms, 초과 판매 0
  - 한계: 로컬 합성 workload 비교이며 connection pool 제외
    - 측정 harness를 저장소에 두지 않아 재현 불가, 운영 처리량 보장 대상 제외
- 3단계 독립 재고 위치 서비스
  - 근거: [ADR-0059](02-decisions/adr/ADR-0059-independent-inventory-location-service.md), [EXP-053](03-experiments/EXP-053-inventory-location-failure-load.md)
    - `InventoryLocationLayerBoundaryTest` 6, `InventoryReservationExpirySchedulerTest` 1
  - 측정값과 조건: 1,000/s × 30초, 구성당 1회
    - location 1개는 24,649건 완료(약 776/s), dropped 5,352
    - location 2개와 DB 2개는 30,001건 완료(약 1,000/s), dropped 0
  - 한계: 같은 호스트의 container와 Toxiproxy 지연, 중단 주입만 확인
    - 실제 네트워크 분리와 다중 호스트는 `설계상 제외`(같은 호스트 container·Toxiproxy 범위), 두 구성 모두 1회라 방향성 실험
- 4단계 주문 재고 예약 workflow와 복구
  - 근거
    - [ADR-0060](02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md), [ADR-0062](02-decisions/adr/ADR-0062-order-recovery-backlog-observability.md), [ADR-0063](02-decisions/adr/ADR-0063-order-inventory-write-batching.md), [ADR-0064](02-decisions/adr/ADR-0064-order-inventory-just-in-time-lease-claims.md)
    - [EXP-056](03-experiments/EXP-056-order-inventory-recovery-capacity.md), [EXP-057](03-experiments/EXP-057-checkout-recovery-index.md), [EXP-058](03-experiments/EXP-058-order-reservation-submit-capacity.md), [EXP-059](03-experiments/EXP-059-order-reservation-load-and-idempotent-replay.md)
    - [EXP-064](03-experiments/EXP-064-location-fault-convergence.md), [EXP-065](03-experiments/EXP-065-claim-cancel-race.md), [EXP-066](03-experiments/EXP-066-db-outage-convergence.md)
    - `LocationReservationServiceIntegrationTest` 15, `RemoteReservationCheckoutIntegrationTest` 15, `CheckoutCancelWithoutAttemptIntegrationTest` 3
    - `CheckoutCaptureFencePostgresIntegrationTest` 4 (구 `SellerSkuGlobalFifoMigrationIntegrationTest` 5는 #529에서 삭제)
  - 측정값과 조건
    - EXP-056: backlog 1,000건을 poller 32개, batch 50으로 1.290초에 처리(775.00 workflow/s)
    - EXP-058: Testcontainers probe 동시 호출 32에서 528.99 workflow/s(p95 95.49 ms)
    - EXP-059: 250/s × 30초, location 2개에서 iteration 7,329건
    - 같은 실행에서 dropped 172, p95 1,026.77 ms
    - 셋 모두 구성당 1회
  - 한계: 단일 호스트 측정이며 worker 설정값의 운영 기준 제외
    - EXP-058은 service 메서드를 직접 호출하는 probe라 HTTP, inventory DB가 빠져 EXP-059 값과 비교 불가
    - 합성 1,000 order/s 목표는 EXP-056에서 77.5%, EXP-058에서 52.9%
    - EXP-059의 1,000/s 실행은 dropped 14,806~16,637건
- 4a단계 인기 상품 admission gate (선택)
  - 근거: [ADR-0066](02-decisions/adr/ADR-0066-redis-admission-gate.md), [EXP-060](03-experiments/EXP-060-hot-sku-admission-gate.md), [EXP-062](03-experiments/EXP-062-admission-gate-paired-comparison.md), [EXP-063](03-experiments/EXP-063-redis-gate-failopen-and-paired-rerun.md), [EXP-156](03-experiments/EXP-156-hot-sku-multi-sku-gate.md), [EXP-157](03-experiments/EXP-157-hot-sku-multi-sku-jfr.md), [EXP-180](03-experiments/EXP-180-hot-sku-4a-hypotheses.md), [EXP-181](03-experiments/EXP-181-hot-sku-4a-shed-limit.md)
    - `RedisStockAdmissionControlTest` 10, `PrecheckStockAdmissionControlTest` 2
  - 측정값과 조건: 재고 100인 SKU 1개, 1,000/s
    - gate 끈 기준선 completed/s 383.0~525.0(n=3, 20초), Redis gate 991.3~992.2(n=2, 20초)
    - 같은 세션 교차 비교(30초)에서 precheck 중앙값 988(n=6)과 Redis gate 996(n=6)은 잡음 안에서 동일
  - 다중 SKU: 총 재고 1,000, 2,000/s, 60초, precheck, 앱 1대 3 CPU, k6 2대
    - SKU 1개(각 1,000): 1,862.6/s, dropped 6.9%, p95 1,545.3 ms, p99 4,813.8 ms
    - SKU 10개(각 100): 1,916.5/s, dropped 4.2%, p95 495.4 ms, p99 2,862.1 ms
    - 두 조건 재고 불변식 통과, Hikari timeout 0, nonterminal 0
    - JFR: 요청 스레드 3,382 samples, 상위 leaf 2.25% 이하; 보안 81.5%, Micrometer 23.1%, JSON 9.9%, JDBC 7.7%; 409 경로 CPU hotspot 0; SocketTimeout 623
  - 한계: 기준선과 gate는 세션이 달라 퍼센트 개선을 근거로 미사용
    - EXP-156은 조건당 1회이고 k6 VU 상한에 민감. VU를 6,000으로 올린 SKU 10개 조건은 1,906.6/s, p95 1,640.5 ms로 네 기준 미달
    - 실제 네트워크 지연 run은 미실시
    - Redis 복구 뒤 breaker close는 단위 테스트로 확인, 부하 run은 미실시
- 5단계 독립 결제 서비스
  - 상태: 미구현(ADR-0075). 같은 프로세스·같은 PostgreSQL 유지
  - 근거
    - `Atlas-application/src/test/java/com/atlas/payment/PaymentLifecycleIntegrationTest.java` 22건(provider 결과 유실 후 같은 request ID로 복구)
    - `Atlas-application/src/test/java/com/atlas/payment/PaymentRecoveryIntegrationTest.java` 6건(동시 worker claim과 lease fence)
    - `PaymentWorkflowCrashWindowIntegrationTest` 3건
    - [ADR-0038](02-decisions/adr/ADR-0038-durable-payment-recovery-workflow.md), [ADR-0075](02-decisions/adr/ADR-0075-keep-payment-in-process.md), [EXP-073](03-experiments/EXP-073-paypal-sandbox-payouts-response-shapes.md)
    - [EXP-077](03-experiments/EXP-077-payout-dispatch-provider-integration.md), [EXP-081](03-experiments/EXP-081-paypal-double-vs-sandbox.md)
  - 측정값과 조건: 위 3개 클래스 31건 통과, 성능 수치 `설계상 제외`(기능 통합 검증 범위)
  - 한계: PayPal unknown-result 복구와 capture 전 claim은 테스트로 검증
    - 독립 결제 서비스는 미구현
    - 결제는 여전히 같은 애플리케이션, DB 안에 잔류
- 5a단계 결제 결과 불명 복구
  - 근거: `PaymentLifecycleIntegrationTest`, `PaymentRecoveryIntegrationTest`, `PaymentWorkflowCrashWindowIntegrationTest`, [EXP-132](03-experiments/EXP-132-two-jvm-payment-capture-remeasurement.md)
  - 측정값과 조건: 2-JVM capture 중복 196 → 100, request ID별 중복 96 → 0
  - 한계: 독립 프로세스·독립 DB 분리는 미적용
- 6단계 이벤트 로그와 broker
  - 근거
    - [ADR-0067](02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [EXP-061](03-experiments/EXP-061-event-log-fanout-and-replay.md), [EXP-067](03-experiments/EXP-067-event-consumer-contract.md)
    - [EXP-072](03-experiments/EXP-072-kafka-outage-relay.md), [EXP-078](03-experiments/EXP-078-relay-lease-length.md)
    - `ReservationEventKafkaIntegrationTest` 1, `ReservationEventReadIntegrationTest` 1, `ReservationEventTriggerIntegrationTest` 1
  - 측정값과 조건: 합성 이벤트, 구성당 1회
    - 500/s, consumer 3개에서 lag 최대 98건
    - 10,000/s와 consumer 12개(batch 5,000; poll 100 ms)에서 최대 1,229건
    - cursor 손실 재현은 3,200건 중 현행 방식 1,013건 누락, xmin 안전 방식 0건
  - 한계: 현재 측정 workload는 PostgreSQL 로그만으로 충분
    - 독립 consumer 경로 검증을 위해 Kafka relay를 옵트인으로 구현
    - 기본 실행에는 Kafka 불필요, 외부 consumer 요구가 없으면 relay 활성화 불필요
    - 앱 경로의 trigger 오버헤드와 실제 payload 크기는 `설계상 제외`(조건, 한계는 ADR-0067)
- 7단계 부분 이행, 부분 환불
  - 상태: 검증 완료(출고 전 위치별 취소와 출고 이후 분할 출고 반품의 출처 location restock을 실제 location 2개와 PayPal Sandbox에서 각 1회 검증, 한계는 금액 한 조합, 다중 order item 제외, 장애 주입 제외)
  - 근거: [ADR-0061](02-decisions/adr/ADR-0061-return-restock-source-shipment.md), [ADR-0158](02-decisions/adr/ADR-0158-location-scoped-seller-cancellation.md), [EXP-054](03-experiments/EXP-054-location-split-allocation.md), [EXP-177](03-experiments/EXP-177-split-location-remote-e2e.md), [EXP-182](03-experiments/EXP-182-post-shipment-split-location-return-e2e.md)
    - `SplitAllocationCheckoutIntegrationTest` 3, `CartCheckoutAllocationPolicyTest` 2, `LocationRestockServiceImplTest` 2
    - `LocationReservationServiceIntegrationTest` 분할 주문 반품 3건
    - 실제 스택: `load-tests/split-location-e2e/run-local.sh`(location runtime 2개, 호스트 ATLAS, 실제 PayPal Sandbox)
  - 측정값과 조건: location 3곳, SKU A 70, B 65, 주문 70건(결정적 입력 1회)
    - 단일 location만 허용하면 30건, 분할을 허용하면 65건 수락(분할 주문 35건), 초과 판매 0
    - EXP-177: A=2, B=3 재고에 4개 구매, A 2개와 B 2개 분할 예약, Sandbox capture 후 PAID
    - A location 2개 취소: 환불 2,000원(PayPal 143 cents), restock은 A에만 도착, B 불변
    - 같은 key 재전송과 동시 3요청은 refund와 restock 1회, 같은 key의 다른 body와 할당량 초과는 409
    - 3회 취소로 전량 환불 시 PayPal refund 합 286 cents = capture, 두 location 재고 초기값 복원, 검증 59건 전부 통과(run 1회)
    - EXP-182: 같은 구매를 A 2개, B 2개로 출고하고 배송 완료 뒤 B 출고분 1개와 A 출고분 1개를 반품
    - 검수 환불의 restock은 출처 shipment의 location에만 도착(B→B, A→A, 반대편 불변), PayPal refund 2건 합 143 cents <= capture 286 cents, ledger 순합 2,000원
    - 같은 key 재전송, 출처 생략 재전송, 같은 검수 동시 3요청은 refund와 restock 1회, 출고분 잔여 초과, 출처 모호, 배송 전 반품, 출고 뒤 취소, 직접 환불은 409, 검증 105건 전부 통과(run 1회)
  - 한계: 위치 분할 할당, 분할 주문의 location별 출고 이후 부분 반품·부분 환불, 출처 shipment location 재입고까지 근거
    - EXP-177, EXP-182는 단일 호스트 run 1회, 금액 한 조합(수량 4, 반품 수량 1), FX 고정 스냅샷(`SYNTHETIC_FIXTURE`)
    - 다중 order item 반품, 반올림 경계 금액, restock 호출 장애 주입의 실제 스택 검증 0건
    - 배송비와 출고 용량은 입력에 부재
- 8단계 장애 주입
  - 상태: 검증 완료(단일 호스트 반복, 다중 호스트·정기 자동 회귀 제외)
  - 근거
    - [EXP-053](03-experiments/EXP-053-inventory-location-failure-load.md), [EXP-059](03-experiments/EXP-059-order-reservation-load-and-idempotent-replay.md), [EXP-060](03-experiments/EXP-060-hot-sku-admission-gate.md), [EXP-063](03-experiments/EXP-063-redis-gate-failopen-and-paired-rerun.md)
    - [EXP-070](03-experiments/EXP-070-real-stack-fault-injection.md), [EXP-071](03-experiments/EXP-071-production-like-fault-injection.md), [EXP-072](03-experiments/EXP-072-kafka-outage-relay.md)
    - [EXP-085](03-experiments/EXP-085-fault-injection-repeated.md), [EXP-087](03-experiments/EXP-087-fault-injection-network-disk-multi-app.md), [EXP-095](03-experiments/EXP-095-fault-injection-deep-cells.md), [EXP-104](03-experiments/EXP-104-fault-injection-closeout.md)
  - 측정값과 조건
    - 응답 유실 replay 1회(20 workflow/s × 5초): proxy가 응답을 폐기한 101건을 같은 key로 재전송
    - workflow 101건이 모두 `RESERVED`(EXP-059)
    - JVM 강제 종료 뒤 `RESERVED` 수렴은 10초, 1초 해상도, 1회(EXP-053)
    - Redis 중지(1,000/s)에서 breaker가 없으면 355/s(n=1), 있으면 707~730/s(n=2), 오버셀 미관측
  - 한계: Toxiproxy 지연, 중단과 Redis 중지를 단일 호스트에서 탐색적으로 주입
    - 정기 자동 회귀나 다중 호스트 카오스 시험은 미실시
    - Redis 복구 뒤 breaker가 닫히는 동작은 `가정`(닫힘 전제, 확인 run 없음)

## 다중 인스턴스·rolling 배포 전제

app을 여러 대 띄울 때(LB 뒤, rolling 배포, 인스턴스 종료) 지켜야 하는 배포 조건과 되돌리는 방법. 전수 조사 표와 측정은 [EXP-118](03-experiments/EXP-118-multi-instance-assumption-audit.md) 참조

- **JWT 서명 비밀**: 모든 인스턴스 공통 값
  - `ATLAS_JWT_SIGNING_SECRET`(Base64, 32바이트 이상)을 같은 값으로 제공
  - `ATLAS_JWT_SIGNING_KEY_ID`: 새 token의 `kid`(기본 `atlas-local-hs256`)
  - `ATLAS_JWT_PREVIOUS_SIGNING_KEYS`: rotation 중 이전 token 검증용 `kid:Base64` 쉼표 목록
  - `ATLAS_JWT_ALLOW_EPHEMERAL_KEY=true`는 단일 인스턴스 로컬 전용(`compose.yaml`의 기본값 true는 로컬 스택 하나를 위한 것)
  - 키가 다르면 다른 인스턴스가 발급한 토큰을 401로 거절
  - rotation 순서([ADR-0140](02-decisions/adr/ADR-0140-jwt-signing-key-rotation.md))
    1. 준비: current는 유지, 새 key·id를 `ATLAS_JWT_PREVIOUS_SIGNING_KEYS`에 추가
    2. rolling 재시작, 모든 인스턴스가 새 key 검증
    3. 전환: 새 key/id를 current로, old key/id를 previous로
    4. rolling 재시작
    5. access token 10분과 skew 60초 경과 뒤 previous 제거
  - previous key는 로그·저장소에 남기지 않고, 제거 전 모든 인스턴스가 같은 key ring인지 확인
- **transaction mode pooler 도입 조건: 전제 세 개.**
  - advisory lock: 운영 코드의 session advisory lock은 0곳. 주문, checkout 만료 sweep 잠금(`ExpirySweepLockRepository`)은 락 연결의 transaction 안에서 잡는 transaction 범위 lock
  - 시간 제한: 기본 `ATLAS_DB_URL`의 `options`로 거는데 PgBouncer는 이 연결을 거절하고 `track_extra_parameters`로도 미적용
    - pooler 도입 시: `options`를 뺀 URL + `ALTER ROLE <user> IN DATABASE <db> SET statement_timeout = '30s'`(`lock_timeout` 5s, `idle_in_transaction_session_timeout` 60s). 앱 연결에서 `SHOW`로 확인
  - prepared statements: PgBouncer `max_prepared_statements`를 0보다 크게 유지. 0이면 PgJDBC가 `prepared statement "S_1" does not exist`로 실패
  - 근거: [sizing-envelope](02-decisions/sizing-envelope.md) 3.4, EXP-118 H5
- **노드 시계: NTP 동기화.**
  - 앱 시계 사용: 표 만료 / 주문 만료 / location 예약 / 계정 토큰 기한 / location workflow lease. 다른 인스턴스의 앱 시계로 비교하므로 시계 차이만큼 이르거나 늦게 만료
  - 위험: location claim이 시계 차이나 프로세스 정지로 lease를 잃어도 기록하지 못한 CLAIMED 미처리(EXP-117 G1, ADR-0107)
  - 예외: lease(결제 복구, 웹훅 재시도, 지급 dispatch)는 DB 시계라 영향 부재
- **인스턴스별 한도는 클러스터에서 N배다.** `ATLAS_PAYPAL_BULKHEAD_MAX_CONCURRENT_CALLS`, `ATLAS_ORDER_INVENTORY_RESERVATION_BULKHEAD_MAX_CONCURRENT_CALLS`, 품절 음성 캐시, 환율 캐시는 인스턴스마다 따로 집계. 외부 quota를 지키려면 설정값을 전체 ÷ 인스턴스 수로 배분
- **게이지는 `sum`이 아니라 `max`로 본다.** `atlas.account.notification.*` / `atlas.db.*` / `settlement.ledger.audit.*` / 지급 위험 / 반품 검수 게이지는 인스턴스마다 같은 DB 전체 값 산출
- **rolling 순서.**
  - 수신: 새 jar가 기동하며 migration을 적용하는 동안 old jar는 계속 요청을 수신
  - 호환: Flyway는 old jar가 모르는 새 migration을 무시하므로 old jar 재기동도 정상
  - 스키마 변경: 열 이름을 바꾸거나 지우는 변경은 두 번 분할
  - 예외: 이번 `auth_subject_bucket.failures`는 의미만 "검증까지 간 시도 수"로 바뀌고 이름은 그대로라 old, new jar가 섞여도 한 시도 중복 미집계
- **되돌리기.**
  - 범위: EXP-118의 네 변경(인증 주체 한도 예약, 결제 결과 재조회, lease를 잃은 claim의 결과, 만료 sweep 잠금 범위)은 스키마 미변경
  - 배포: 이전 jar로 다시 배포하면 정상
  - 되돌린 동안의 위험
    - 동시 로그인 시도가 주체 한도를 넘을 가능성
    - 인스턴스가 둘 이상이면 오래된 결제 스냅숏이 `PAID`로 되돌아갈 가능성(순서를 고정한 시험에서 재현, 현행 jar 2대 200회에서는 0회)
    - transaction mode pooler 뒤에서는 만료 sweep의 겹침, 정지

### 교체 전 연결 예산 확인

`ConnectionPoolBudgetHealthIndicator`의 `UP`은 앱 한 대에서 주 DB 경로를 쓰는 풀의 상한 합계가 배정량 이하라는 뜻이다.
이 합계에는 주 풀, 활성 예약 상태 조회 풀, URL을 따로 지정하지 않은 검색 풀이 포함된다.

별도 URL의 검색 풀과 projection, 독립 위치 풀은 교체 전 검사에 따로 반영한다.
이전 앱이 연결을 반납할 때까지 단계별 생존 수에 포함한다.

이 인스턴스의 `UP`은 교체 전체의 승인 조건이 아니다.
자동 차단으로 전환하지 않았으며 기준과 한계는 [EXP-221](03-experiments/EXP-221-rollout-db-budget.md)에 기록한다.

1. 실효 설정 확인: 구·신 revision의 프로필, 명령줄과 환경 변수 확인
   - 앱: `ATLAS_REPORT_POOL_INVENTORY=true`로 준비 완료 시 `pool_inventory digest=… roles=…` 확인
   - 독립 location: 배포 revision 및 `INVENTORY_LOCATION_DB_POOL_MAX` 확인
2. 입력 작성: [예시 입력](../load-tests/pool-budget/cases/split.json)의 revision별 `roleOverrides`와 단계별 `live` 기입
3. 물리 경로 확인: DB와 pooler의 매핑, 순허용량, 별칭 검토
4. 결과 확인: 기본 `warn` 종료 0이어도 JSON의 `decision`과 `rows` 확인

앱 로그에는 역할, 물리 풀 ID, 상한과 경로 구분만 기록한다. 같은 그룹의 노드는 지문이 같아야 한다. `--snapshot`은 기본 YAML과 현재 프로세스 환경만 읽으므로 실제 배포와 대조가 필요하다.

마지막 연결을 돌려주기 전이라면 노드를 수신에서 뺐더라도 `live`에 남긴다. 재기동으로 한 대가 더 늘면 늘어난 단계도 적는다.

| 실행 대상 | 입력 역할 |
|---|---|
| 앱 기본 | `primary` |
| 예약 상태 조회와 상품 검색 | `reservation-status`, `catalog-query` |
| 검색 read model과 정산 projection | `catalog-model`, `settlement-projection` |
| 독립 위치 JVM | `location` |

모델이 opensearch면 `catalog-model`만 빼고 주 풀은 유지한다. 예약 상태와 검색 URL이 공백인 검색은 주 경로와 같은 대상이다. 명시 URL은 `separateSearch:true`로 설정하고 별도 논리 경로를 지정하되, 같은 서버를 가리킬 가능성은 따로 확인한다.

| 확인 항목 | 입력 기준 |
|---|---|
| 같은 호스트 한도 공유 | 직결 route나 pooler에 `"shared":["host-a"]` 추가 |
| `netLimits` | 비앱 작업과 운영 예비분을 뺀 순허용량 |
| `pooled:true` | 물리 pooler ID와 `clientLimit`, `serverLimit` |
| 여러 pooler | 물리 pooler별 독립 ID |
| 미확정 한도·매핑 | 수신 보류와 배포 주체 확인 |

주소나 인증 정보는 입력하지 않는다. 한 pooler 안에서 여러 DB나 사용자 한도가 겹쳐 실제 상한을 모를 때도 보류 대상이다.

`OVER`면 새 수신을 보류한다. `UNKNOWN`이면 누락된 경로와 한도 또는 지문부터 확인한다. 확정된 초과는 전체 결과가 `UNKNOWN`이어도 `rows`에 표시된다. 파싱 오류, 보고서 누락과 이전 지문은 정상 결과로 대신 쓰지 않는다.

```sh
./gradlew -q :Atlas-application:poolBudgetPreflight --args="--snapshot app"
./gradlew -q :Atlas-application:poolBudgetPreflight --args="--snapshot location"
./gradlew -q :Atlas-application:poolBudgetPreflight --args="--plan load-tests/pool-budget/cases/same.json --mode warn"
# 차단 후보: 별도 검토한 계획 SHA-256과 각 그룹의 실제 지문을 사용
./gradlew -q :Atlas-application:poolBudgetPreflight \
  --args="--plan $PLAN --mode enforce --expected $APPROVED_PLAN_SHA256 --observed old=$OLD_DIGEST --observed new=$NEW_DIGEST"
```

#### 차단 후보와 롤백

`enforce`는 해당 CLI 호출에만 적용한다. 계산 결과의 예상 지문을 다시 붙여 넣는 대신 배포 주체가 각 그룹의 최근 실효 지문을 독립적으로 확인한다. 주소는 지문에 들어가지 않으므로 실행 직전 실제 배치가 바뀌었는지도 확인한다.

- JVM 종료 코드: `WITHIN` 0, 보류 3, 형식·입출력 오류 2
- Gradle 실행: JVM 실패 시 Gradle 종료 상태와 해당 호출의 최신 JSON 모두 확인
- 읽기 장애: URL 즉시 변경 금지, 신규 수신 보류 및 기존 정상 노드 유지
- 이미 기동한 후보: 수신 제외, 진행 중 거래 처리 및 client/backend 반납 확인
- 원복: 기존 설정을 다시 배치하는 단계의 신규 계산

분리 45/15로 통과하던 최대 수요도 검색 URL을 비우면 주 서버 60으로 달라진다. 오경보라면 `warn`이나 기존 절차로 돌아가며, `ATLAS_REPORT_POOL_INVENTORY=false`는 로그만 끈다. 여기서 풀을 자동 증설하거나 업무 요청을 일괄 재시도하지 않으며 readiness도 그대로 둔다.

### 다중 인스턴스에서 인증 주체 한도

- **인증 주체 한도의 동작.**
  - 예약: 시도는 비밀번호 검증 전에 주체 칸 하나를 예약하고 성공하면 카운터 초기화
  - 거절: 한 주체에 동시 시도가 `ATLAS_AUTH_THROTTLE_SUBJECT_LIMIT`(기본 10)을 넘으면 넘는 몫은 비밀번호가 맞아도 401
    - 조건: 한도만큼의 시도가 동시에 검증 중일 때만 발생. 검증 중이던 시도가 성공하면 카운터가 지워져 재시도 통과(EXP-118 H1f: 15건 동시에 5건 거절, 250 ms 뒤 재시도로 5건 모두 성공)
  - 클라이언트: 같은 계정으로 동시에 여러 번 로그인하는 클라이언트(공유 계정 자동화 등)는 401 뒤 잠깐 쉬고 한 번 재시도
  - 잔존: 인스턴스가 검증 중에 죽으면 그 시도의 예약이 남아 다음 성공 로그인이나 window 끝(`ATLAS_AUTH_THROTTLE_WINDOW`, 기본 15분)까지 한도를 그만큼 감소
  - 해제: 운영자가 풀어야 하면 성공 로그인과 같은 효과로 `DELETE FROM auth_subject_bucket WHERE subject_key = encode(sha256(convert_to(lower(trim(<email>)), 'UTF8')), 'hex') AND scope = 'LOGIN'`
- **반복 검증 하네스.** 위 전제와 장애 4종(DB stop/restart, Redis stop/restart, PayPal timeout/5xx, rolling restart)의 반복 검증: `load-tests/chaos/`
  - 구성: 앱 JVM 2대, 위치 서비스 JVM 2대, PostgreSQL 3개, Redis, PayPal stub, Prometheus
  - 판정: 초과 판매, 결제 중복, 예약 수렴, 중복 원격 예약, stuck workflow, canary 복구 시간
  - 결과: `report.md`의 불변식·SLO 표. 단일 호스트 탐색값이며 운영 SLO 승인 값 아님([EXP-146](03-experiments/EXP-146-two-instance-chaos-slo-matrix.md))

## 만료 sweep 운영

만료 sweep은 1초 주기 bounded batch

- 만료 처리: `RESERVED` 주문과 checkout은 1초 주기 scheduler
  - 조회: 한 tick은 후보를 최대 `ATLAS_ORDERS_EXPIRY_SWEEP_BATCH_SIZE`(기본 100)건까지만
  - 이월: 경과 시간이 `ATLAS_ORDERS_EXPIRY_SWEEP_TIME_BUDGET`(기본 `PT2S`)을 넘으면 남은 후보를 다음 tick으로
  - 공통: 후보별 개별 transaction, 잠금 순서, 상태 전이는 기존과 동일

- 만료가 지연되면 해당 주문의 재고 reservation이 계속 점유되어 다른 구매자에게 품절로 보일 가능성. Backlog가 지속되면 batch를 키우거나 [ADR-0039](02-decisions/adr/ADR-0039-bounded-expiry-sweep.md)의 후속 검토를 준수
- 상한 적용 전후 후보 조회 비용은 [EXP-079](03-experiments/EXP-079-expiry-sweep-bound.md)에 기록(로컬 합성 데이터, 운영 SLA 아님)

### Admission queue 만료

Admission ticket 만료는 keyset cursor bounded sweep

- 대상: Admission `WAITING`/`CHECKOUT_ACTIVE` ticket. 1초 poll에서 `(expires_at, ticket_id)` keyset으로 due row를 이어 읽기
- 제한: `ATLAS_ADMISSION_EXPIRY_SWEEP_BATCH_SIZE`(기본 100, 후보 window 2×), `ATLAS_ADMISSION_EXPIRY_SWEEP_TIME_BUDGET`(기본 `PT2S`, 정수초만 허용)
- 진전 보장: candidate query timeout 후 성공한 page는 deadline이 지나도 첫 pair를 처리/skip해 cursor를 전진
- 소요: 이때 pair transaction의 정수초 timeout 때문에 tick은 budget보다 최대 약 1초 더 소요
- 오류: query timeout/error는 cursor를 보존해 다음 tick에 재시도. WARN은 분당 1회로 제한
- 잠금: counter가 다른 instance에 잠겨 있으면 `SKIP LOCKED`로 기다리지 않고 cursor 전진
- 인덱스: V41 composite index가 first/cursor read에 정렬된 index scan 사용
- 근거: 세부 한계와 측정은 [ADR-0041](02-decisions/adr/ADR-0041-bounded-admission-expiry-sweep.md), [EXP-029](03-experiments/EXP-029-admission-expiry-candidates.md) 기록

## `pg_wal` 볼륨이 가득 찰 때

`pg_wal` 볼륨 고갈은 서버 종료로 이어지며 복구는 공간 확보뿐

- 조건: order DB의 `pg_wal`이 별도 볼륨이고 그 볼륨이 가득 참
- 증상: PostgreSQL이 WAL 세그먼트(16MB) 경계를 넘는 쓰기에서 `PANIC: could not write to file "pg_wal/...": No space left on device`로 서버 종료([EXP-095](03-experiments/EXP-095-fault-injection-deep-cells.md), 로컬 128MiB ext4 볼륨, 경계를 넘은 10/10)
  - application: order DB 연결 실패(5xx)
  - DB 로그: `PANIC`, `No space left`
- 복구: 공간 확보뿐
  - `pg_wal`의 채움 원인 삭제 또는 볼륨 확장
  - 컨테이너가 종료돼 있으면 한 번 시작(`redo`가 끝나고 1~2초 안에 연결 수신, `pg_resetwal` 불필요)
- 재시작 정책: `restart: unless-stopped`가 있으면 채움이 이어지는 동안 DB가 재시작을 되풀이(30초에 8번). 공간을 확보하면 사람 없이 6~9초 안에 복구
- 정합성: 두 경우 모두 응답받은 예약 유실과 중복 예약 0
- 알람: `pg_wal` 볼륨 사용률(가득 차기 전), DB 컨테이너 재시작 횟수
- 책임: 인프라. application 설정으로 차단 불가

## 운영 경보·복제 장애 조치·원격 PITR 훈련

범위: 로컬/검증 Compose profile의 수치 경보 및 복구 훈련 절차. production SLO로 승인된 값이 아니며, [ADR-0121](02-decisions/adr/ADR-0121-ops-resilience-slos-and-recovery.md)과 [EXP-130](03-experiments/EXP-130-ops-resilience.md)의 acceptance 목표. production 기본 설정, 환경 변수 미변경

## 경보 확인

로컬 관측 profile에서 경보 규칙을 deterministic fixture로 확인

1. `docker compose --profile observability up -d`로 이미 있는 관측 profile을 적용하고 서비스 기본 Compose profile, application settings는 미변경
2. Grafana `ATLAS reliability SLO` 대시보드에서 30일 availability(목표 99.9%)와 5분 SLI, `ALERTS{alertstate="firing"}`을 확인. 첫 30일 데이터가 없는 SLI는 빈 값으로 표시
3. `./observability/test-alert-rules.sh`: 실제로 target을 중지하지 않는 deterministic Prometheus rule fixture
   - Alert condition
     - SLO <99.9% for 2m, app/exporter scrape down for 2m
     - SyncRep synchronous standby count <2 for 1m
     - synchronous replication replay lag >1 MiB for 2m
   - Resolve: rule별 `keep_firing_for`(HTTP 5m, SyncRep 2m) 통과
4. 실제 stack fault injection: 담당자가 공유 측정 잠금을 받은 경우에만 실행
   - 기록: fault start/end, alert state timestamp, load1, 다른 label stack 여부
   - 금지: 사용자에게 영향을 주는 production stack에서는 미실시

## SyncRep failover drill (측정 승인 필요)

공유 measure lock 승인 아래에서 failover RTO/RPO를 측정

1. 격리된 PostgreSQL 18.6 test stack에서 primary 1개와 synchronous standby 2개를 준비
   - 확인: `pg_stat_replication`에서 두 standby가 `state='streaming'`, `sync_state='sync'`
   - 기대 설정: `synchronous_standby_names='FIRST 2 (standby_a,standby_b)'`, `synchronous_commit=on`
   - PostgreSQL 기본 Compose service 미변경
2. 1,000건의 고유 ledger marker를 초당 20건으로 쓰고, 클라이언트가 각 commit 성공을 확인한 ID 목록과 기준 timestamp를 보관
3. 공유 measure lock 승인 후 primary를 종료하고 standby를 promote
   - RTO: primary fault timestamp부터 새 primary에서 첫 성공한 read/write까지
   - RPO: primary가 성공을 응답한 marker 중 승격 후 누락 marker 수
   - 목표: RTO ≤30s, RPO=0
4. 승격된 노드와 복제 peer 역할을 확인하고, 새 primary의 ledger를 ID set 및 [ledger audit SQL](../Atlas-settlement/src/main/resources/ledger-audit/ledger-audit.sql) 9개 invariant로 검사. audit 위반 0건일 때만 run 통과 판정
5. replication state가 2로 복귀하는지, 경보가 firing→resolved로 전환하는지 확인. 장애 상태를 reset한 뒤에만 다음 run을 시작. 측정 없는 run을 pass로 미사용

## Off-host backup/PITR drill

- 현재 상태: 저장소에 원격 백업 endpoint 설정 부재
- 금지: **같은 VM, bind mount, Docker named volume, 같은 host의 MinIO를 off-host 호칭 금지.**
- 선행 입력: 운영자 입력 필요: 다음
  - 별도 failure-domain target, endpoint/account/region
  - 외부 비용/보존 한도
  - 비밀을 repo에 넣지 않는 workload identity 또는 secret mount 방식
- 결정: 이 입력으로 ADR-0053의 숫자 비용, benefit을 승인하기 전에는 storage provider를 고르거나 stack 추가 금지

- 시점 gate: [ADR-0100](02-decisions/adr/ADR-0100-settlement-ledger-guards.md)은 pgBackRest/WAL-G 도구 비용 비교 시점을 PayPal live 결제 전 또는 원장 분개 2,000,000건 초과로 확정
- 데이터: EXP-111의 222,000건은 합성 데이터. 실제 production row count 미조회
- 원칙: 이 사전 gate를 만족했다고 추정 금지. target, 사용량, 비용 근거로 다시 판정

승인된 target을 받은 뒤에만 별도 격리된 backup/restore stack을 생성

### 운영자에게 요청할 입력

아래 항목의 **식별자와 정책만** 제공. 비밀 값은 채팅, issue, 저장소에 미전송

- 기존 대상 유형과 endpoint 식별자: managed bucket의 provider/account/region/bucket. remote POSIX/SSH는 host와 경로
- 별도 failure domain 증거: DB VM/계정/region과 backup target이 공유하지 않는 장애 도메인, 그리고 검증 방법
- 인증 주입 방법: workload identity, 단기 자격 증명 또는 repo 밖 secret mount 중 승인된 수단과 test VM에서의 접근 허가
- 보존 기간(일) / 보존할 base backup 수 / 월 저장 / 요청 / egress 비용 상한과 통화 / 비용 승인자
- 현재 workload로 추정한 WAL bytes/day 또는 이를 안전하게 측정할 소유자와 승인된 측정 window

- 선택지
  - (A) 이미 운영 중인 managed object-storage endpoint를 pgBackRest/WAL-G repository로 사용
  - (B) 기존 별도 host의 POSIX/SSH repository를 pgBackRest remote repository로 사용
  - (C) 입력, 수치 gate 전까지 보류
- 미선택: A/B 어느 쪽도 사전 미선택
- 한계: C는 host loss 보호를 충족하지 않으며 P1-5를 완료로 미표시

1. 대상과 DB가 다른 failure domain임을 증명하고, target 접근, 쓰기, 읽기 권한을 secret 값 노출 없이 확인
2. 1,000 ledger rows를 20 rows/s로 넣고, base backup과 연속 WAL archive를 target에 전송. 목표 archive cadence ≤45s와 전달 지연 ≤15s를 각각 기록
3. 복구 기준 시각 뒤에 합성 데이터 변경과 ledger 손상을 주입하고 primary 복구 절차를 시작
   - RPO: 마지막으로 복구 가능한 ledger write와 fault 사이의 시차
   - RTO: restore 시작부터 promotion, read/write readiness, audit 종료까지
   - 목표: RPO ≤60s, RTO ≤120s
4. 복원 후 ledger audit SQL 9개 invariant 각각 0건, ID/hash와 기준 시각 행 수 일치를 확인. audit 실패면 app traffic 미개방
5. 원자료는 저장소 밖에 보관하고 집계값만 EXP-130에 기록. Target 분리 증거나 실제 archive 전달 시각이 없으면 off-host/PITR 완료로 미표시

## 과부하 load shedding (ADR-0157)

HTTP 진입에서 priority별 in-flight 상한을 적용한다. 상한을 넘으면 요청을 큐에 넣지 않고 503 `LOAD_SHED`와 `Retry-After`를 반환한다.

### 우선순위

| priority | 예 | 기본 limit |
|---|---|---:|
| CRITICAL | PayPal webhook, checkout capture, payout approve, internal reservation | 8 |
| HIGH | checkout, payment prepare, auth, cart write, seller write | 12 |
| NORMAL | order read, settlement read, 기타 API | 12 |
| LOW | product search/list, assistant turn | 6 |
| BACKGROUND | 보조 API | 2 |

- 합계 40, Tomcat `max-threads` 기본값과 동일
- limit 합계는 Tomcat thread 이하
- 미매핑 path는 NORMAL

### 설정

| 환경 변수 | 기본값 | 의미 |
|---|---|---|
| `ATLAS_LOAD_SHEDDING_ENABLED` | `true` | filter 판정 |
| `ATLAS_LOAD_SHEDDING_DRY_RUN` | `false` | 503 없이 metric만 기록 |
| `ATLAS_LOAD_SHEDDING_CRITICAL_LIMIT` | `8` | CRITICAL 상한 |
| `ATLAS_LOAD_SHEDDING_HIGH_LIMIT` | `12` | HIGH 상한 |
| `ATLAS_LOAD_SHEDDING_NORMAL_LIMIT` | `12` | NORMAL 상한 |
| `ATLAS_LOAD_SHEDDING_LOW_LIMIT` | `6` | LOW 상한 |
| `ATLAS_LOAD_SHEDDING_BACKGROUND_LIMIT` | `2` | BACKGROUND 상한 |
| `ATLAS_LOAD_SHEDDING_LATENCY_TARGET` | `PT0.5S` | adaptive target |
| `ATLAS_LOAD_SHEDDING_ADJUST_INTERVAL` | `PT1S` | 조정 주기 |
| `ATLAS_LOAD_SHEDDING_MIN_SAMPLES` | `20` | 조정 전 최소 sample |
| `ATLAS_LOAD_SHEDDING_DECREASE_FACTOR` | `0.9` | 지연 초과 시 감소 |
| `ATLAS_LOAD_SHEDDING_INCREASE_STEP` | `1` | 안정 시 증가 |

### Dashboard

- dashboard UID `atlas-load-shedding-local`: priority별 in-flight/limit, shed rate, admitted latency, HTTP 503, Tomcat/Hikari pressure
- `load-tests/priority-load-shedding.js`: critical webhook + low product read mixed scenario
- `load-tests/run-priority-load-shedding.sh`: disabled/enabled arm 재현
- alert: `AtlasCriticalRequestShed`, `AtlasBackgroundShedSustained`, `AtlasHighPriorityLimitAtFloor`, `AtlasLoadSheddingMetricsMissing`
- EXP-158: 10s one-run 탐색 측정, host load 12.70, 운영 SLO 근거 아님

### Global concurrency (ADR-0159)

- 기본 비활성
- replica 2 이상에서 shared PostgreSQL/Hikari 보호 필요 시에만 활성화
- CRITICAL과 HIGH만 Redis global budget 사용
- NORMAL/LOW/BACKGROUND는 local filter만 사용
- global acquire는 local permit 뒤 실행
- global 거절 시 local permit 반납

| 환경 변수 | 기본값 | 의미 |
|---|---|---|
| `ATLAS_LOAD_SHEDDING_GLOBAL_ENABLED` | `false` | global gate |
| `ATLAS_LOAD_SHEDDING_GLOBAL_REDIS_URI` | `redis://127.0.0.1:6379` | Redis URI |
| `ATLAS_LOAD_SHEDDING_GLOBAL_COMMAND_TIMEOUT` | `PT0.2S` | Redis command timeout |

- 이전 기본값 `PT0.05S`는 cold connection fail-open 11건 뒤 `PT0.2S`로 상향
| `ATLAS_LOAD_SHEDDING_GLOBAL_LEASE_DURATION` | `PT30S` | lease TTL |
| `ATLAS_LOAD_SHEDDING_GLOBAL_CRITICAL_LIMIT` | `4` | 전체 CRITICAL budget |
| `ATLAS_LOAD_SHEDDING_GLOBAL_HIGH_LIMIT` | `6` | 전체 HIGH budget |
| `ATLAS_LOAD_SHEDDING_GLOBAL_FAIL_OPEN` | `true` | Redis 장애 시 local only |
| `ATLAS_LOAD_SHEDDING_GLOBAL_BREAKER_COOLDOWN` | `PT2S` | error breaker |

- Redis key: `atlas:load-shedding:global:<priority>`
- lease score: request 시작 시각 + lease duration
- release: token ZREM. breaker open 중에는 Redis를 호출하지 않고 TTL score 회수에 맡김
- Redis 오류 시 connection을 버리고 다음 half-open probe/cooldown 뒤 새 연결을 사용
- crash lease: TTL score 회수
- fail-open=true: Redis 장애 시 local filter만 적용
- fail-open=false: Redis 장애 시 CRITICAL/HIGH 503
- global rejected metric: `atlas.http.load_shedding.global{priority,result}`
- failure metric: `atlas.http.load_shedding.global.failure{result=fail_open|fail_closed}`

### global metric query

```promql
sum by (priority, result) (rate(atlas_http_load_shedding_global_total[5m]))
sum by (result) (rate(atlas_http_load_shedding_global_failure_total[5m]))
```

- global rejected만 증가하고 local admitted 안정: global limit 병목
- failure 증가: Redis 또는 breaker 상태 먼저 확인

### Global failure drill

1. Redis 중단, `fail-open=true`에서 critical local 통과 여부 확인
2. `fail-open=false` 재기동, critical 503 `LOAD_SHED` 여부 확인
3. Redis 복구, breaker cooldown 뒤 global admitted 재개 여부 확인
4. Redis key `FLUSHDB` 금지, key TTL과 token release로 회수
5. drill 중 결제·정산 상태 변경은 local filter와 별개 검증

- drill은 격리된 Redis와 replica에서 실행
- production Redis flush, ACL 변경, fail-open 전환은 승인 전제

### Redis key 확인

```sh
redis-cli ZRANGE "atlas:load-shedding:global:critical" 0 -1 WITHSCORES
redis-cli ZCARD "atlas:load-shedding:global:high"
redis-cli TTL "atlas:load-shedding:global:critical"
```

- score는 만료 epoch ms
- active lease만 남으면 ZCARD가 현재 permit 수
- key TTL -1: application gate 미사용 또는 TTL 갱신 전
- 운영 중 key 직접 삭제 시 global budget 초기화
- 장애 대응 외 key 삭제 금지

진단 순서:

1. `atlas_http_load_shedding_global{result="rejected"}`와 priority 확인
2. local in-flight/limit 포화 여부 먼저 확인
3. global rejected만 높고 local 여유 있으면 global limit 또는 replica 수 확인
4. fail_open 지속 시 Redis DNS, timeout, breaker, ACL 확인
5. Redis 장애가 결제 503으로 확대되면 fail-open=true 임시 전환
6. global budget 증가 전 Hikari pending과 PostgreSQL lock wait 확인

rollback:

- `ATLAS_LOAD_SHEDDING_GLOBAL_ENABLED=false` 후 application 재기동
- Redis key는 TTL로 소멸
- local filtering 유지
- DB 변경과 migration 0건

### 관측

- `atlas.http.load_shedding.requests{priority,result}`: admitted, shed, would_shed
- `atlas.http.load_shedding.in_flight{priority}`
- `atlas.http.load_shedding.limit{priority}`
- `atlas.http.load_shedding.duration{priority}`

limit가 최소값에 오래 머물면 Tomcat, Hikari, DB lock, provider latency 중 어느 자원이 병목인지 먼저 분리한다. limit만 올려서 해결하지 않는다.

### 배포와 rollback

- `ATLAS_LOAD_SHEDDING_DRY_RUN=true` 배포, `would_shed`와 latency 확인
- 실제 거절 전 route mapping과 limit 합계가 Tomcat thread 이하인지 확인
- 정상 거래 차단 시 `ATLAS_LOAD_SHEDDING_ENABLED=false`로 즉시 비활성화, DB 변경과 migration 0건
- `Retry-After` 1~3초, client는 같은 Idempotency-Key로 재시도

- 한계: limit는 instance별, replica 증가 시 총 허용량 증가
- 한계: route mapping은 배포 시 고정
- 실제 부하 limit 산정 검증 전 운영 SLO 근거 미사용

## 위치별 출고 전 부분 취소 (ADR-0158)

split location 주문에서 판매자가 특정 location 수량만 취소한다.

### API

```http
POST /api/sellers/{sellerId}/orders/{orderId}/cancellations
Idempotency-Key: cancel-20261208-1
Content-Type: application/json

{"items":[{"orderItemId":"...","quantity":1,"fulfillmentLocationId":"..."}]}
```

| 응답 필드 | 의미 |
|---|---|
| refundId | 기존 refund와 같은 식별자 |
| refundAmountWon | 취소 수량 환불액 |
| status | PARTIALLY_RECORDED 또는 FULLY_RECORDED |
| paymentStatus | COMPLETED, PENDING, UNKNOWN, NOT_APPLICABLE |
| providerRefundId | PayPal refund ID, provider 미사용 시 null |

### 응답 예시

```json
{
  "refundId": "019b...",
  "orderId": "019b...",
  "refundAmountWon": 200,
  "status": "PARTIALLY_RECORDED",
  "paymentStatus": "COMPLETED",
  "providerRefundId": "1AB...",
  "createdAt": "2026-12-08T00:00:00Z"
}
```

```json
{
  "type": "about:blank",
  "title": "Conflict",
  "status": 409,
  "detail": "Cancellation quantity exceeds the location allocation",
  "code": "CONFLICT"
}
```

### 오류와 대응

| status | code | 원인 | 대응 |
|---:|---|---|---|
| 400 | INVALID_REQUEST | item, 수량, location 누락 | 요청 수정 |
| 403 | FORBIDDEN | 다른 seller | 소유권 확인 |
| 404 | ORDER_NOT_FOUND | 주문 0건 | orderId 확인 |
| 409 | CONFLICT | 상태, allocation, key facts | 수량, location, key 확인 |
| 502/503 | PAYMENT_PROVIDER_UNAVAILABLE | provider | 같은 key 재시도 |
| 200 | paymentStatus=UNKNOWN | 결과 불명 | 같은 key로 reconcile |

### 감사 체크

- cancellation refund row와 provider refund operation을 orderId로 대조
- `order_inventory_restock`의 location, reservationId, quantity를 allocation과 대조
- restock_state가 NEEDS_REVIEW이면 수량 임의 보정 금지
- 같은 key replay에서 새 payment operation이 생기지 않았는지 확인
- settlement journal의 refund amount와 refund row amount를 대조

### curl

```sh
curl -X POST "http://127.0.0.1:8080/api/sellers/$SELLER_ID/orders/$ORDER_ID/cancellations" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Idempotency-Key: cancel-20261208-1" \
  -H "Content-Type: application/json" \
  -d '{"items":[{"orderItemId":"'$ITEM_ID'","quantity":1,"fulfillmentLocationId":"'$LOCATION_ID'"}]}'
```

- `TOKEN`은 seller JWT
- `LOCATION_ID`는 seller 주문 allocation에서 확인
- 응답 `paymentStatus`가 `PENDING` 또는 `UNKNOWN`이면 같은 key로 재시도

### 검증

- PAID 주문, seller 소유, fulfillment UNFULFILLED 또는 IN_PROGRESS만 허용
- shipment 시작 뒤 취소는 거절
- workflow allocation 또는 단일 location 할당량 초과 거절
- 같은 key로 다른 item, quantity, location을 보내면 CONFLICT
- 위치는 `order_refund_request_item.fulfillment_location_id`에 저장

### 재입고

- remote location: 환불 확정 시 `stageAtLocations`로 지정 location만 재입고
- local inventory: `restoreClaimed` 사용
- restock service 미구성, workflow CLAIMED 아님, allocation 불일치: CONFLICT
- remote 재입고 실패: 기존 recovery worker와 NEEDS_REVIEW 경로 유지

### 되돌리기

- 신규 endpoint 미사용 시 기존 `/refund-records` 경로 유지
- V38 column은 nullable, 기존 refund row 영향 0건
- cancellation refund row 삭제 금지. 재입고 추적과 감사 근거

## 중단·롤백

drill 자원은 전용 label로 띄우고 종료 후 정리

- 실험용 standby/restore container는 전용 Compose project label로만 띄우고, drill 뒤 해당 project만 중지. 기존 사용자 stack/container는 이름으로 미중지
- Alert threshold가 가짜 firing 또는 false resolve를 일으키면 sample fixture를 고치고 `promtool test rules`로 재확인. 임의로 production 설정 미변경
- 원격 backup 비용/retention이 gate를 통과하지 못하면 off-host infra를 만들지 않고 명시적 `운영 게이트` 상태를 유지(비용·retention 승인 전)

## 검증 상태

- 단계별 근거: 테스트 클래스 / 건수와 EXP 링크, 성능 수치는 EXP 조건에 한정
- 성능 수치 없는 단계(1, 5): `설계상 제외`, 기능 통합 검증만 기록
- 다중 호스트, 실제 네트워크: `설계상 제외`, 같은 호스트 container와 Toxiproxy 결과만 근거
- SyncRep, off-host drill: `운영 게이트`, 측정 승인, 원격 target, 비용 승인 전 실행 금지
- breaker 복구 동작 등 확인 전 항목: `가정`, 확인 run 전 운영 판단 근거로 사용 금지

## 용량 산식 적용

- 기준: [ADR-0160](02-decisions/adr/ADR-0160-capacity-model-and-saga-boundaries.md), [capacity-profiles.md](01-requirements/capacity-profiles.md)
- 계산기: `python3 load-tests/capacity-model.py --offered <rps> --p95-ms <ms> [--hit-ratio <0..1>]`
- 입력 누락 값은 `null`; 임의 기본값 입력 금지

| 신호 | 확인 | 판정 |
|---|---|---|
| Little's law | `L = offered × p95_s` | VU와 pool 상한 비교 |
| DB QPS | `offered × (1 - hit_ratio)` | pool hold time과 함께 |
| Redis ops | hit/miss 경로별 ops | Redis CPU와 timeout |
| Kafka bytes | events × event bytes | partition 목표와 비교 |
| instance 수 | offered / measured per instance | CPU, p99, drop 함께 |

- cache hit는 DB read 0건이지만 version read 잔존
- p95가 SLO를 넘으면 capacity 인정 불가. drop과 error를 함께 확인
- instance 증설로 풀리지 않는 병목: 단일 row lock, 단일 Redis key, 단일 pool
- provider call latency는 DB hold time에서 제외
- saga 단계는 로컬 transaction, provider call, 보상, 복구 worker를 모두 기록

## 다주문 광고 전환 귀속과 복구 (#1338)

[EXP-223](03-experiments/EXP-223-ad-multi-order-attribution.md)의 빌드, 단위 및 구조 검사, PostgreSQL·Redis 통합 시험 41건을 통과했다. Grafana와 DB를 대조한 결과 전환은 주문 A만 기록했고, 늦은 환불과 확정 분쟁도 A의 전표에만 반영했다. 사전 등록 부하 비교는 **실행하지 않음**. 이 결과는 배포 승인이나 성능 증거가 아니다.

[계획](plans/issue-1338-ad-multi-order-attribution.md)의 주문 단위 정책, 결제 시각 안정성, 비용을 확인하기 전에는 후보를 켜지 않는다.

| `ATLAS_AD_ATTRIBUTION_MODE` | 신규 명시 전환 | 자동 대조와 보정 |
|---|---|---|
| `legacy`(기본) | 요청 시각 기준, 지정 주문의 일치 항목 | 기존 다주문 합산과 과거 무항목 전환 복원 유지 |
| `single-order` | 공통 선택 결과와 다른 요청 주문은 409 `AD_CONFLICT` | 한 주문의 적격 항목만 기록, 창 만료 뒤 잠금 안에서 종료 재검사, 출처·배분 불일치 보정 보류 |
| `pause` | 기존 재전송 200, 새 전환 503 `AD_ATTRIBUTION_PAUSED`와 `Retry-After` | 새 귀속, 후보 종료 중지, 기존 보정 대조, 일별 스냅숏 스케줄 유지 |

`legacy`에는 다주문 합산 문제가 남아 있어 안전한 복구용 쓰기 모드가 아니다. `pause`에서도 과금, 클릭, 고객 환불은 계속된다.

설정은 시작할 때 읽고 다른 값은 거부한다. 직접 실행은 환경 변수를 내보내고 Compose는 `--env-file` 또는 셸 변수로 전달한다. 요청 시각과 결제 기준 시각은 각각 마지막 유효 클릭부터 귀속 창 끝까지 양끝을 포함해야 한다. 후보는 결정 시각 이후의 결제를 제외하고 가장 이른 `PAID` 주문을 고른다. 동률이면 소문자 UUID 문자열 순이다. 명시 요청의 해시에는 요청 시각 또는 생략 표식을 쓰되 실적은 선택 주문의 UTC 날짜로 집계한다. 양쪽 토큰이 없는 과거 자료는 명시한 주문과 이전 요청 시각 기준만 허용한다.

### 전환, 중단, 복구 순서

1. 명시 전환 요청·자동 대조 차단, 진행 중인 트랜잭션 배출, 미확정 실적의 별도 마감 작업 정지
2. 전체 노드의 `pause` 호환 버전 적용, 별도 읽기 트랜잭션에서 `AdServingService.auditConversionAttribution()`으로 분류 건수 확인
3. 보류 행의 원본, 마감 재작성과 임의 재배분 금지, 정책 승인, 합성 검증 뒤 전체 노드의 후보 모드 통일 및 유입 재개
4. 503은 대기 힌트 뒤 같은 ID, 본문으로 재전송, 409는 새 ID 자동 발급 금지. 입찰당 전환, 과금 1건과 항목 합계, 차감 출처, 후발 차이, 일별 마감값 대조 후 마감 재개
5. 이상 발생 시 유입, 작업자 재차 차단 및 `pause` 복귀, 구버전 읽기 복원 시에도 다주문 쓰기 재개 금지, 실제 결제, 환불 유지

`pause`를 지원하지 않는 구버전은 설정을 무시한다. 환경 변수만으로는 혼합 쓰기를 차단하지 못한다. 감사는 전체 이력을 순회하므로 요청 경로나 매 대조 주기에 붙이지 않는다. 신규 공개 감사 API는 없다.

| 감사 분류 | 근거 |
|---|---|
| `MIXED` | 저장 주문 외 다른 주문에서 확인한 항목 |
| `NO_SOURCE` | 주문 또는 항목 소속 불명 |
| `NO_ITEMS` | 저장 항목 부재 |
| `VALUE_MISMATCH` | 상품, 항목 내용, 합계 불일치 |
| `ALLOCATION_DRIFT` | 기기록 출처별 차감과 현재 재구성 불일치 |
| `CONSISTENT` | 기존 행의 근거 일치, 미처리 손실 0건 보장과 별개 |

`purchase_order.updated_at`이 결제 뒤 달라진다면 불변 시각을 정하기 전까지 후보 채택을 보류한다.

### 광고 귀속 관측

- `atlas.ad.attribution.decision{path,outcome}`: `click`, `explicit`, `automatic`, `audit` 경로의 `accepted`(커밋 수락), `aborted`(롤백), `late`(닫힌 예약에 도착한 입력) 등 판정 기록
- `atlas.ad.attribution.lock{path,phase,outcome}`: `wait`는 예약 조회 왕복 포함, `held`는 획득 후 완료 콜백까지의 보유 추정치, 잠금 획득 실패는 대기만 기록
- `mixed`, `no_items`, `no_source`, `value_mismatch`, `allocation_drift`, `overflow`, `drift`, `lock_failed`, `id_conflict`: 1건부터 검토(추정 경보 기준)

늦은 결제만 있고 새 입력이 없으면 `late`에 잡히지 않는다. 대조 횟수와 고유 영향 건수는 다르며 자동 대조의 보유 시간 합계도 실제 경과 시간과 다르다. 로그와 지표에는 토큰, 주문, 구매자 원문을 넣지 않는다.

자동 대조는 후보별 트랜잭션에서 실패한 입찰만 롤백한다. 자동 누적 전환 금액은 해당 후보의 커밋 뒤 늘어난다. 다만 `atlas.ad.event`와 `atlas.ad.conversion.value_micros`에는 명시 요청의 시도도 포함되므로 두 지표만으로 전체 커밋 수를 판단하지 않는다.

## 광고 환불 반영 지연 점검

환불이 끝났는데 광고의 순매출이 그대로라면 원장 반영 지연과 이미 마감된 날짜의 고정값부터 구분한다. [EXP-224](03-experiments/EXP-224-ad-adjustment-scaling.md)의 p95 60초는 합성 실험 목표(추정)이며 운영 경보 기준이 아니다.

1. 환불 상태가 `COMPLETED` 또는 `NOT_APPLICABLE`인지, 손실은 `POSTED`인 분쟁·역전인지 확인
2. 전환 원본과 항목 스냅숏을 출처별 보정과 대조, 누락·중복 여부 및 잔액 확인, UTC 마감 일자의 조회값과 원장 구분
3. `atlas.ad.conversion.adjustment.failed` 증가, 예약 잠금 대기, 전환, 보정과 캡처의 실행 시간 및 다음 시작까지의 대기 확인
4. 대조 차이나 원천 지연 악화 시 실험 중단, 고객 환불 우선 처리와 마감 보류, 원인 제거 후 기존 전체 대조로 재확인

페이지 크기 200은 회차 상한이 아니다. 하나의 전환에서 예외가 나도 다음 건으로 넘어가므로 삽입 0건만으로 복구를 선언하지 않는다. 출처별 차이 0건과 원본 불변을 확인하기 전에는 마감을 재개하지 않는다. 환불을 다시 요청하거나 원 전환·마감 스냅숏을 직접 수정하지 않는다.

## 광고 전환 일별 마감과 누락일 복구

- 근거: [ADR-0204](02-decisions/adr/ADR-0204-ad-daily-close-recovery.md), [EXP-225](03-experiments/EXP-225-ad-daily-close-recovery.md)
- 대상: 캠페인별 UTC 날짜의 전환 순액과 건수
- 경계: 지출, 노출, 클릭은 라이브 조회, ROAS 전체의 불변 보장은 제외

| 설정 | 기본값 | 적용 기준 |
|---|---|---|
| `ATLAS_AD_CLOSE_MODE` | `paused` | 마감 쓰기 중지. `shadow`는 대조만, `guarded`는 검증한 쌍만 최초 저장 |
| `ATLAS_AD_CLOSE_START_DAY` | 미지정 | 승인한 UTC 시작일 `YYYY-MM-DD` 없이는 신규 마감 중지 |
| `ATLAS_AD_CLOSE_DISCOVERY_LIMIT` | 100 | 회차별 미등록 쌍 추가 상한 |
| `ATLAS_AD_CLOSE_BATCH_SIZE` | 20 | 회차별 기한 도래 마감 상한 |
| `ATLAS_AD_CLOSE_AUDIT_LIMIT` | 10 | 회차별 확정일 재점검 상한 |

### 광고 귀속과 마감의 통합 점검

- #1338의 `AdServingService.auditConversionAttribution()`과 #1340의 `reconcileForClose()` 모두 유지
- `AdServingServiceImpl` 충돌 지점: 생성자와 전환 대조, 보정 처리, 항목 복원, 기존 직접 마감 진입점
  - 단일 주문 모드의 적격 결제 시각과 UUID 문자열 순서 유지
  - 선택한 주문의 항목만 반영하고, 혼합 주문·불완전 복원의 자동 보정 금지
  - 원천 미결을 단순 삽입 0건으로 바꾸지 말고 회차 보고의 영향 범위와 사유 유지
  - `auditConversionAttribution()`의 분류 집계는 원천 대조 참고용이며 마감 허가 근거에서 제외
- 귀속 `ATLAS_AD_ATTRIBUTION_MODE=pause`: 신규 전환과 신규 마감 보류, 기존 환불 및 확정 전표 대조 유지
- 마감 `ATLAS_AD_CLOSE_MODE=paused`: 신규 마감 중지, 전환과 보정 대조 유지
- 후보별 롤백: 원 전환 UTC 날짜 또는 클릭 창의 해당 캠페인만 보류, 범위 미상의 조회 장애는 회차 전체 보류
- 점검 앞당기기: 커밋한 전환과 새 보정의 원 전환 ID만 전달, 스냅숏을 쓰기 전에 같은 읽기 시점에서 출처 재확인
- #1339의 후보 최적화는 마감 선행 조건에서 제외
- 통합 커밋에서 단일 주문, 후발 환불, 미선택 주문의 환불, 부분 실패 재검증 전 마감 중지

### 전환 순서

1. 무조건 전날을 캡처하던 구버전의 실행 중지 확인
2. V73 신규 표와 호환 버전의 기본 `paused` 확인, 기존 V65와 전환 대조·보정 경로 유지
3. 격리 환경에서 승인한 시작일과 양수 한도를 지정한 후 `shadow`로 원천 차이 확인
4. 주문·결제와 광고가 같은 읽기 시점을 공유하는지 확인 후 `guarded`로 소량 재개
5. 첫 확정일의 순액·명세와 후발 차이 확인 후 한도 조정

- 기본값 변경의 영향: 신규 일별 스냅숏 생성 중지, 미마감 날짜의 라이브 통계 유지
- 환경 변수: [예시](../.env.example)와 [Compose](../compose.yaml)의 application 서비스에 다섯 키 명시
- 전체 예약·만료까지 멈추는 `atlas.scheduling.enabled=false`를 광고 전용 중지 수단으로 사용 금지

### 진단과 복구

```sql
SELECT state, last_reason, count(*) AS pairs, min(first_due_at) AS oldest_due
FROM ad_close_day WHERE state <> 'SEALED'
GROUP BY state, last_reason ORDER BY oldest_due;

SELECT d.campaign_id, d.snapshot_date, d.state, d.generation, d.attempts, d.last_reason,
       d.observed_at, d.input_count, d.input_digest, s.net_value_micros, s.conversion_count
FROM ad_close_day d LEFT JOIN ad_conversion_daily_snapshot s USING (campaign_id, snapshot_date)
WHERE d.campaign_id = :campaign_id AND d.snapshot_date = :snapshot_date;

SELECT difference_kind, kind, count(*) AS sources,
       sum(coalesce(current_micros, 0) - coalesce(previous_micros, 0)) AS delta_micros
FROM ad_close_difference WHERE campaign_id = :campaign_id AND snapshot_date = :snapshot_date
GROUP BY difference_kind, kind;
```

- `WAITING`: 30, 60, 120, 240초 후 재시도, 5번째 실패 시 `REVIEW` 전환
- `REVIEW`: 누락 주문·항목과 확정 손실을 소유 모듈에서 대조하고 원인 해소 후 승인한 한 쌍만 `AdDailyCloseService.resumeClose(campaignId, day, expectedGeneration)`으로 재개
- `LEGACY_REVIEW`: 당시 입력 부재로 후발 여부 미상, 자동 재확정 금지
- `SEALED`: 최초 마감과 명세 보존, 기존 확정액에 차이를 다시 더하거나 원본 수정 금지
- 미반영 경보: `UNRESOLVED` 발생 시 완료 환불과 광고 보정의 시차 확인, 후속 재점검에서 출처별 차이 검토
- 차이표 판독: 동일 출처의 여러 관측 버전과 항목 근거 포함, 단순 합계를 현재 순액으로 해석 금지
- 관측: [광고 대시보드](../grafana/dashboards/atlas-ad.json)의 등록 대기 수, 가장 오래된 대기, 사유별 판정, 새 차이와 단계별 시간 확인
- 경보 후보(추정): 근거 없는 신규 확정 1건, 정상 대상 2회 연속 미진행, 검토 필요 상태 발생, 최초 기한에서 2시간 초과
- 관측 한계: 등록 전 누락일은 대기 지표에서 제외, 전체 조회 실패 시 마지막 집계의 시각과 스케줄러 실패 지표 별도 확인
- 롤백: 전 노드의 마감 모드만 `paused`로 전환하고 진행 중인 트랜잭션 종료 확인 후 기존 V65·V73 보존

### 재기동 직후 확인

- 순서: DB 복구와 쓰기 수락 확인 → 최초 마감·명세 조회 → 완료 환불 존재 확인 → 앱 readiness → 후발 차이 확인
- 판정: 최초 순액과 명세는 유지, 확정 후 완료된 환불은 별도 `ADDED` 차이로 기록. 기존 마감의 `UNKNOWN_BASELINE` 유지
- 근거: [EXP-225의 로컬 재기동](03-experiments/EXP-225-ad-daily-close-recovery.md#로컬-compose-전환재기동). 이 결과는 합성 DB에서 확인한 계약이며 운영 복구 시간이나 처리량으로 사용 금지
- 증거 수집: 같은 합성 실행의 원본 Prometheus 표본과 DB 행을 먼저 확인한 후 실제 화면 캡처. 수집 중단·빈 화면은 통과에서 제외
