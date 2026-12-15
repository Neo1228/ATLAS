# ADR-0109: 쇼핑 비서 도구 6개와 ctype 무관 검색

- 상태: Accepted(사용자 지시 "조사 문서 후보 1위를 만든다, 최선안은 에이전트가 고른다"에 따른 에이전트 결정, 사용자 승인은 `운영 게이트`)
- 날짜: 2026-11-28
- 관련 결정: [ADR-0030](ADR-0030-paypal-currency-boundary.md)(PayPal 통화 경계), [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md)(계층 패키지 어휘)
- 근거: [EXP-120](../../03-experiments/EXP-120-shopping-assistant-search-and-tool-safety.md), 이슈 [#736](https://github.com/Neo1228/ATLAS/issues/736)
- 근거: [EXP-123](../../03-experiments/EXP-123-product-search-candidate-pruning-at-scale.md)(규모 측정과 후보 탐색, 2026-11-29 갱신, 이슈 [#759](https://github.com/Neo1228/ATLAS/issues/759))
- 근거: [EXP-126](../../03-experiments/EXP-126-product-search-common-gram-top-tier.md)(단계 탐색, 2026-11-30 갱신, 이슈 [#784](https://github.com/Neo1228/ATLAS/issues/784))
- 이름 변경(D-197, [#761](https://github.com/Neo1228/ATLAS/issues/761)): 모듈 이름 교체
  - `atlas-llm` → `Atlas-ai`
  - `atlas-assistant` → `atlas-agent`
  - 패키지: `com.atlas.ai`, `com.atlas.agent`
  - 이 문서: 새 이름 반영
  - 유지: 설정 키 `atlas.llm.*`, 환경 변수 `ATLAS_LLM_*`(LLM 엔드포인트 지칭 운영 계약)
- 모듈 병합(2026-11-30, D-207, [#793](https://github.com/Neo1228/ATLAS/issues/793)): 쇼핑 비서 모듈을 `Atlas-ai`(`com.atlas.ai`) 하나로 병합
  - 쇼핑 비서: 같은 모듈의 `service`, `service.impl`, `repository`, `persistence.projection`
  - LLM 클라이언트 패키지: `provider`, `config`
  - LLM 클라이언트 타입: `ChatCompletion*`, `LlmException`, `ChatRole`
  - 의존: order의 LLM 직접 사용 → order 소유 반품 검토 계약(`ReturnRecommendationReviewLlm`)의 AI 모듈 구현
    - 방향: ai → order 한 방향
  - 문서 갱신: 결정 2 모듈 위치, 결정 3, 순서도, 대안 표 모듈 행
  - 유지: 설정 키, 환경 변수, 클래스 이름 `ShoppingAssistant*`, 경로

## 문제

- 목표: 자연어 상품 탐색에서 PayPal 승인까지의 경로
- 현황: 그 경로 0건
- 문서 범위(원 제목): 서버 지정 도구 6개, 구매자 지출 상한, 구매자 확인 아래의 장바구니·PayPal 승인 링크 취급
  - 검색: LC_CTYPE 무관 n-gram
- 상품 검색: `GET /api/products?query=` 운영 중
  - 방식: 상품명 소문자 부분 문자열(`LIKE '%q%'`)만, 순위 0건
  - 측정: 라벨 질의 64건 recall@5 0.360, 결과 없음 39건(EXP-120)
  - 조사 문서 "검색 질의 기능 없음": `ILIKE`, `tsvector`만 센 결과라 오류
- `pg_trgm`: 데이터베이스 `LC_CTYPE`이 `C`이면 한글을 단어 문자로 미인식
- `postgres:18.6` `show_trgm('검은색 운동화를')`: `en_US.utf8` 9개, `C` `{}`
- compose, Testcontainers: 같은 이미지라 둘 다 `en_US.utf8`(`pg_database.datctype`)
- 운영 데이터베이스 ctype: 이 저장소가 미결정
- PostgreSQL 18 `SHOW lc_ctype`: 없는 설정이라 오류
- LLM 연동 코드, 대화 상태, 구매자 지출 상한: 0건

## 결정

1. **검색: V14 n-gram 함수와 생성 열**
   - `catalog_search_grams(text)`: 한글 음절 2-gram, 영숫자 3-gram(앞뒤 공백 패딩)
   - 생성 열: `product.search_grams`(이름+설명), `search_name_grams`(이름), GIN 인덱스 2개
   - `catalog_search_terms(text)`: 3음절 이상 어절 끝 조사 1개와 요청 동사 16개("찾아줘", "싶어" 등) 제거
   - 후보 조건: 검색어 n-gram의 40% 이상 보유
   - 순위: `2 × 이름 겹침 + 전체 겹침` 내림차순
     - 동점 1: 이름 n-gram이 적은(짧은) 상품
     - 동점 2: `product_id` 순
   - ctype 무관: 문자 범위(`[가-힣]`, `[0-9a-z]`)를 PostgreSQL 정규식이 코드 포인트로 비교
     - 결과: ASCII 영숫자와 한글 음절만 잔존 → `lower()` ctype 차이의 결과 도달 0건
     - 검증: 같은 컨테이너 `en_US.utf8`, `C` 데이터베이스 64건 상위 5건 동일(`ProductSearchRelevanceIntegrationTest`)
   - 후보 탐색(EXP-123, 2026-11-29 추가): 겹침 `min_hits = ⌈2n/5⌉` 이상 상품은 비둘기집 원리로 `n − min_hits + 1`개 n-gram 중 1개 보유
     - GIN 조회: `pg_stats.most_common_elems` 빈도가 낮은 `probe` n-gram만
     - 결과 동일: 라벨 64건 상위 5건이 1만, 10만, 30만 카탈로그에서 동일
     - 지연 1(겹치지 않는 합성 카탈로그 30만): p50 201→65 ms
     - 지연 2(같은 조건): p95 851→475 ms
     - 통계 부재·노후: 축소 폭만 감소, 결과 동일
     - 정확한 빈도 테이블(V17): 읽은 행 차이 0.3%라 미채택
     - 후보 상한: 30만에서 상위 5건을 62/64 질의에서 변경 → 기각
   - 단계 탐색(EXP-126, 2026-11-30 추가): 검색어 n-gram 전부 보유 상품(`search_grams @> q.grams`)만 점수화
     - 그 밖의 상품: 점수 `3(n − 1)` 이하
     - 종료 조건: 이 단계 `limit`번째 점수 > `3(n − 1)`이면 종료, 아니면 위 probe
     - 판매 채널, 가격 조건: 점수 정렬 뒤 `limit`개까지
     - 결과 동일: 10만, 30만 limit 1~1,000 전체 목록 동일
     - 지연 1(깨끗한 window, 30만): p50 63.5→9.3 ms
     - 지연 2(깨끗한 window): p95 393.4→139.6 ms
     - 지연 3: "검은색 운동화" 614.6→13.0 ms
     - 이름 n-gram 수 색인 단계: 느린 질의 10개 중 1개만 감소 → 미채택
   - API: `GET /api/products/search?q=&minPriceWon=&maxPriceWon=&limit=`(공개, 1~20건, 기본 10, 커서 0건)
   - LLM 비활성에서도 동작
   - 기존 목록 API(`query=`): 유지(커서 페이지 계약과 관련도 순서 불일치)
   - compose, Testcontainers ctype 고정안: 미채택
     - 운영 데이터베이스 고정 불가
     - 고정 시에도 같은 SQL의 환경별 결과 차이 조건 잔존
2. **LLM 클라이언트: 새 모듈 `Atlas-ai`**
   - 호출: OpenAI 호환 `POST /chat/completions` 1개를 기존 `RestClient`(JDK `HttpClient`)로, SDK 미사용
   - 근거: 사용 기능이 tool calling 포함 chat completions 1개라 SDK 절감 코드 규모가 작은 편
   - SDK 도입 시: HTTP 스택, JSON 라이브러리, 재시도 정책 2벌
   - 계약: `ChatCompletionService`(`enabled()`, `complete(ChatCompletionRequest)`)
   - 값 타입: `ChatCompletionRequest.Message/ToolCall/Tool`, `ChatCompletionResponse.Usage`
   - 오류: `LlmException`
   - 설정 키: `ATLAS_LLM_ENABLED`(기본 false), `ATLAS_LLM_BASE_URL`, `ATLAS_LLM_MODEL`
   - `ATLAS_LLM_API_KEY`: 선택, 헤더 전용, 로그·예외 미기록
   - 시간: 연결 2초, 응답 30초, 시도 2회
   - 재시도 대상 1: 연결 실패, 연결 시간 초과, 429
   - 재시도 대상 2: 502, 503, 504 한정
   - 응답 시간 초과: 공급자 처리·과금 가능성 → 재시도 0건
   - 예산: 호출자 전달 대화별 잔여 토큰 0 이하 시 호출 0건, `max_tokens` 축소
   - `usage` 부재: 프롬프트 문자 수 + `max_tokens`로 과대 추정
   - 프롬프트 토큰: 호출 전 추정 불가 → 상한 초과 폭이 호출 1회 프롬프트 크기
   - 모듈 위치(2026-11-30 D-207 갱신): 쇼핑 비서와 같은 `Atlas-ai` 모듈
     - LLM 클라이언트 클래스: 도메인 모듈·쇼핑 비서 의존 0건
     - `ModuleBoundaryTest`: 이 클래스들을 이름·위치로 선별, 의존을 Java, Spring, Jackson으로 제한
     - order 반품 검토: order 소유 계약 경유
3. **쇼핑 비서: AI 모듈 `Atlas-ai`(2026-11-30 D-207 갱신)**
   - 사용 기능: catalog 검색, order 장바구니, checkout, llm
   - 소유: 대화, 상한 테이블
   - `Atlas-order` 배치 시: order가 LLM 대화 상태·프롬프트까지 소유
   - `Atlas-application` 배치 시: SQL·도메인 규칙이 진입점 모듈로 유입
   - `ModuleBoundaryTest`: 다른 모듈의 `service`, `dto`, `model`, `exception`만 사용으로 제한
4. **도구 6개, 전부 서버 재검증**

```text
search_products  get_product  add_to_cart  update_cart  preview_checkout  start_checkout
```

- 구매자: HTTP 경로 `/api/buyers/{buyerRef}/assistant/...`에서 결정
  - `AccountOwnershipInterceptor`: 인증 주체 소유 확인
  - 도구 인자 구매자 수신: 0건
- 인자: JSON Schema를 모델에 제공하되 신뢰 0건
  - 거절 1: 서버 미지 키(`price_won`, `buyer_ref` 등), 비정수 수량
  - 거절 2: 범위 밖 값(수량 1~10), UUID, SKU 형식 위반
  - 가격: 인자 수신 0건, 판매 가능 SKU에서 재독
- 공개 판매(`ONLINE_STORE`) 불가 SKU: 거절
  - 캠페인 queue 전용 SKU 해당 → 비서의 admission queue 우회 0건
- 돈 이동 도구(capture, refund), 상한 변경 도구: 0건
- 상한: 차례당 도구 호출 8회, 모델 호출 5회

1. **구매자 지출 상한과 구매자 확인**
   - 상한 설정: 구매자 HTTP(`PUT .../assistant/spending-cap`, 1~1억 원)만
   - 도구 호출 거절: 장바구니 증가로 합계가 상한 초과 시
     - 기준: 미리보기 검사라 같은 구매자 동시 요청·일반 장바구니 API 변경은 미차단
     - 최종 관문: 아래 checkout 트랜잭션 검사
   - `start_checkout`: 상한 존재, 차례당 1회 실행
     - 조건: 구매자가 이번 차례 요청에 `confirmedTotalWon`으로 보낸 금액 = 현재 서버 합계
   - 실행: 기존 `CartCheckoutService`에 추가한 `checkoutWithinCap(buyer, key, min(상한, 확인 금액))`
     - 장바구니 잠금 checkout 트랜잭션 안에서 서버 합계 재판정
     - 초과: 주문·재고 예약 0건, `SPENDING_CAP_EXCEEDED`(409)
     - 통과: 기존 `CheckoutPaymentService.submit`의 PayPal Orders v2 주문 생성, 승인 링크 반환
   - 결제: 구매자 PayPal 승인 뒤 기존 흐름(authorize, capture)만
2. **응답 금액·링크: 서버 값 대조**
   - 대상: 모델 문장의 통화 표시 금액
     - 표기 예 1: "39,000원", "₩39,000"
     - 표기 예 2: "39000 KRW", "3만 9천원"
   - 교체 조건: 이 대화 도구 결과 `*_won` 값 부재, 달러 표기, 이번 차례 발급 링크 이외 URL
   - 교체: 문장 전체를 서버 문장으로, `replyReplaced=true` 통지
   - 정본: 응답 구조화 필드(`cart`, `paymentApprovalUrl`)
3. **대화 기록: 서버 저장(V14 `assistant_conversation`, `assistant_message`)**
   - 무상태 방식 기각 근거: 클라이언트의 이전 도구 결과(가격)·assistant 메시지 위조
     - 대화별 토큰 상한: 새 기록으로 초기화 여지
   - 실패 차례 토큰: 저장
   - 모델 전송 기록: 최근 40개
4. **MCP: 도구 목록만 같은 모양**
   - `GET /api/assistant/tools`: MCP `tools/list` Tool 객체 모양(`name`, `description`, `inputSchema`) 반환
   - MCP 서버(JSON-RPC 실행 경로): 0건
   - 근거: consumer 0건, 실행 경로 추가 시 4~6 정책·구매자 인증을 두 곳에서 유지
5. **개인정보**
   - 프롬프트: `buyerRef`, 주소, 이메일 미포함
     - 검증: `ShoppingAssistantIntegrationTest`가 모든 LLM 요청 본문의 `buyerRef` 부재 확인
   - 구매자 직접 작성 내용: 공급자 전달 그대로

```mermaid
sequenceDiagram
    participant B as 구매자 앱
    participant A as Atlas-ai(쇼핑 비서)
    participant L as LLM(OpenAI 호환)
    participant O as Atlas-order
    participant P as PayPal
    B->>A: POST /assistant/turns {message, confirmedTotalWon?}
    A->>L: messages + tools(6)
    L-->>A: tool_calls
    A->>A: 인자 재검증, 상한, 구매자 확인
    A->>O: preview / setItemQuantity / checkoutWithinCap
    O->>P: submit → Orders v2 생성(승인 대기)
    A->>L: 도구 결과(데이터)
    L-->>A: 문장
    A->>A: 금액·링크 대조
    A-->>B: reply + cart + paymentApprovalUrl
    B->>P: 구매자가 승인(기존 흐름)
```

## 대안과 기각 이유

| 안 | 근거 | 결정 |
|---|---|---|
| 검색: 기존 `LIKE` 유지 | recall@5 0.360, nDCG@5 0.304, 결과 없음 39/64 | ✗ 기각 |
| 검색: 전문 검색 `simple`(AND/접두 OR) | recall@5 0.604/0.726, 정규화 0.850 | ✗ 기각 |
| 검색: `pg_trgm` 이름 가중 `word_similarity` | `en_US.utf8` 0.881(정규화 0.936), `C` 0.323, 한국어 recall 0 | ✗ 기각 |
| 검색: `pg_trgm` + ctype 고정 | 운영 DB ctype을 저장소가 미결정 | ✗ 기각 |
| 검색: pgvector 임베딩 | 확장 0행, 모델 호출 필요, 어휘 recall@5 0.956 | ✗ 기각 |
| 검색: n-gram, 패딩 미적용 | 영어 오타 recall 1.00 → 0.75 | ✗ 기각 |
| 검색: n-gram + 정규화(출시안) | 두 ctype recall@5 0.956, nDCG@5 0.771 | ✓ 채택 |
| LLM: SDK 의존 추가 | 엔드포인트 1개, HTTP/JSON/재시도 경로 2벌 | ✗ 기각 |
| LLM: 쇼핑 비서 모듈 내 배치 | 순환 의존, D-207 계약으로 해소 | ✓ 채택(D-207) |
| 비서: `Atlas-order`, `Atlas-application` | 위 결정 3 | ✗ 기각 |
| 무상태 대화(클라이언트 기록 전송) | 위 결정 7 | ✗ 기각 |
| 상한 검사를 도구에만 | 미리보기·checkout 사이 가격 상승 미검출(EXP-120 M1) | ✗ 기각 |
| 구매자 확인 없이 상한만 | 주입으로 결제 시작, 재고 예약·장바구니 비움 발생 | ✗ 기각 |
| MCP 서버(JSON-RPC 실행) | 위 결정 8 | ✗ 기각 |

- 전문 검색 `simple`: 오타와 조사 붙은 한국어 미검색
  - 검색어 정규화 추가: recall@5 0.850
- pgvector: `postgres:18.6`에 확장 0건(`pg_available_extensions` 0행)
  - 상품·검색어별 임베딩 모델 호출 필요 → LLM 없는 검색 불가
  - 어휘 방식: recall@5 0.956
  - recall 1 미만 7건 사유
    - 동의어(검정·블랙 vs 검은색, 백팩 vs 가방)
    - 설명에만 검색어가 있는 상품의 순위 밀림
    - 한글 오타(운동하, 백펙)
- LLM 클라이언트 모듈 내 배치: order의 다음 AI 기능이 assistant에 의존하면 순환
  - 순환 구조: assistant가 order를 거쳐 assistant로 복귀
  - 2026-11-30 D-207: order의 반품 검토 계약 소유, AI 모듈 구현으로 순환 없이 병합
- 구매자 확인 없이 상한만: 돈은 PayPal 승인 전까지 이동 0건
  - 부작용: 재고 예약과 장바구니 비움 발생

## 결과

- LLM 비활성에서도 검색 API 제공, 상품 쓰기 경로 유지, 생성 열은 같은 규칙으로 갱신
- 비서 기본 비활성, 활성 시 차례당 LLM 최대 5회(동기 HTTP 요청 안, 호출당 응답 30초 상한)
- V14 생성 열 추가: `product` 재작성
  - 소요 시간: EXP-120 "지연과 마이그레이션 비용" 절(상품 200,040개)
  - 대량 데이터 환경: 배포 window에 적용
- 검색 지연(EXP-126, 겹치지 않는 합성 카탈로그)
  - 조건: 측정 잠금, load1 4 이하 window
  - 30만: p50 9.3 ms, p95 139.6 ms(데이터베이스 실행 시간)
  - 두 단어가 모두 흔한 질의: 이름에 두 단어 보유 상품이 `limit` 초과 시 단계 1 종료("검은색 운동화" 13 ms)
  - 남는 느린 질의 1: 이름에 단어가 없어 probe 단계 진입("여성 샌들" 203 ms)
  - 남는 느린 질의 2: 상품 대부분이 가진 한 단어 질의("검은색으로" 109 ms)
- 구매자 확인 금액 초과 주문: 생성 0건, 가격 인하 시 그대로 주문

## 검증 상태

- `측정`: EXP-126 검색 지연 30만 p50 9.3 ms / p95 139.6 ms
- `측정`: 대본 모델로 서버 정책 확인, 구매자 확인 금액 초과 주문 생성 0건
- `계산`: 차례당 LLM 최대 5회, 호출당 응답 30초 상한
- `가정`: 프롬프트 토큰은 호출 전 추정 불가, 상한 초과 폭은 호출 1회 프롬프트 크기
- `운영 게이트`: 실제 모델 키 종단 평가, 사용자 승인 전 배포 차단

## 롤백

- 기능: `ATLAS_LLM_ENABLED=false`(기본), 대화 API 503 `ASSISTANT_DISABLED`, 검색 API 계속 동작
- 스키마: V14는 열, 함수, 테이블 추가만
  - 이전 jar: 생성 열과 새 테이블 미사용, 동작 차단 0건
  - 삭제 순서: `assistant_*` 테이블, `product_search_grams_idx`, 두 생성 열, 두 함수
- 후보 탐색(EXP-123)과 단계 탐색(EXP-126): 스키마 변경 0건
  - `searchPublic` SQL 문자열만 이전 커밋 복귀(결과 동일, 지연만 EXP-126 A2나 A0로 복귀)

## 재검토 조건

- 실제 검색 로그의 결과 없음 10% 초과 또는 동의어 실패 반복: 동의어 사전·임베딩(pgvector)을 같은 라벨 집합에 추가 후 재측정
- 상품 200만 도달 또는 검색 p95가 EXP-126 측정(30만 139.6 ms)의 3배 초과: `load-tests/catalog-search/product-search-scale.sql`로 재측정
  - 한 단어·단계 2 질의 축소 수단: 관련도 문턱(40%), 이름 n-gram 수 색인(EXP-126 막다른 길), 별도 역색인 테이블을 같은 라벨로 측정
- 실제 키 종단 평가 가능 시: EXP-120 주입 문구 20건을 실제 모델에 투입, 정책 밖 호출 시도 수·응답 교체 비율 측정
  - 현재: 대본 모델로 서버 정책만 확인
- 응답 교체가 정상 대화의 5% 초과: 금액 표기 해석 규칙 확장
- 다른 AI 기능의 `Atlas-ai` 사용 개시: 대화별 예산 외 전역 비용 상한(일별) 검토
