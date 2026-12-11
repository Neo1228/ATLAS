# ATLAS

ATLAS: **PayPal AI Hackathon 참가용 이커머스 플랫폼**

- 흐름: 상품 탐색, 장바구니, PayPal 결제 → 주문 이행, 정산
- 정합성: 결제, 재고, 원장 데이터 정합성까지 포함
- 범위: 한정 판매 외 일반 거래 포함

> [!IMPORTANT]
> PayPal Sandbox API 사용. 자격 증명은 Git 제외 대상인 `.env로컬 산출물`에 보관
> OS 환경 변수만 읽는 Spring 애플리케이션은 `.env로컬 산출물` 자동 로드 미지원

![ATLAS 실행 구조](docs/images/architecture.png)

로컬 compose 기준 실행 구조

- 본체(파랑): application, 주 PostgreSQL, 개발용 메일 서버. 모듈 7개가 한 프로세스에서 실행
- 선택 영역(회색): 재고 예약, 결제, Redis, Kafka. 설정으로만 동작하며 기본값은 비활성
- 기동 대상: 기본은 PostgreSQL. application과 메일 서버는 `observability` / `loadtest` / `edge-cache` 프로파일에서 기동, 카탈로그 캐시는 `edge-cache`, 초록 영역은 `observability` 프로파일
- 아이콘: Spring, Redis는 [Technology Logos](https://github.com/excalidraw/excalidraw-libraries/blob/297a349eaff859e678f78d4dbc8e68df5fce42e5/libraries/maeddes/technology-logos.excalidrawlib)(maeddes), Prometheus, Grafana는 [Redis Grafana](https://github.com/excalidraw/excalidraw-libraries/blob/297a349eaff859e678f78d4dbc8e68df5fce42e5/libraries/mikhailredis/redis-grafana.excalidrawlib)(mikhailredis) 라이브러리
- 아이콘 라이선스: [excalidraw-libraries](https://github.com/excalidraw/excalidraw-libraries), MIT, Copyright (c) 2020 Excalidraw. 각 제품 상표는 소유자 귀속

## 현재 기능과 모듈

모듈 디렉터리와 책임

| 모듈 디렉터리 | 책임 |
|---|---|
| `atlas-application/` | Spring Boot 실행, HTTP API, 보안, 공통 오류, Flyway migration |
| `atlas-account/` | Buyer account, Seller profile, JWT와 refresh session revoke |
| `atlas-catalog/` | Seller, Product, category, SKU, 가격, 판매 상태, coupon 자동 promotion |
| `atlas-admission/` | FIFO queue와 ticket, checkout slot, Campaign 자격 |
| `atlas-inventory/` | Stock pool, reservation, fulfillment location, transfer |
| `atlas-inventory-location/` | 독립 Spring Boot runtime, process당 location 1개와 별도 PostgreSQL |
| `atlas-settlement-projection/` | 정산 조회 투영 runtime, 별도 PostgreSQL, 기본 꺼짐(옵트인, ADR-0167) |
| `atlas-catalog-search/` | 상품 검색 indexer와 검색 저장소 후보 runtime, 별도 저장소, 기본 꺼짐(옵트인, ADR-0168) |
| `atlas-order/` | Seller별 주문, 배송, 반품, 환불, Buyer cart, subscription plan, invoice, dunning |
| `atlas-payment/` | PayPal authorization/capture/refund, webhook, recovery |
| `atlas-settlement/` | Capture/refund 내부 ledger, Seller별 allocation과 statement |
| `atlas-ai/` | 쇼핑 비서와 반품 권고 LLM, 기본 비활성 |

모듈별 생략한 책임

- `atlas-application/`: scheduler 설정
- `atlas-account/`: family 기반 즉시 revoke, 기기별 session 관리
- `atlas-admission/`: queue policy, Campaign 구매 자격
- `atlas-inventory/`: capacity 조정
- `atlas-inventory-location/`: 예약, claim, release, 만료 관리
- `atlas-order/`: Buyer 주문 내역(cursor), Buyer cart item
- `atlas-payment/`: PayPal Sandbox 결제, payment recovery
- `atlas-ai/` 세부는 아래 목록

- 클라이언트: OpenAI 호환 chat completions(`provider`, tool calling)
- 클라이언트 한도: 시간 제한, 재시도, 대화별 토큰 예산
- 쇼핑 비서: 상품 검색, 장바구니, checkout 도구를 구매자 권한과 지출 상한 아래 실행
  - 결제는 기존 PayPal 승인 링크로만 시작([ADR-0109](docs/02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md))
- 반품 권고: order가 소유한 검토 계약의 LLM 구현. 도메인 모듈은 이 모듈 비의존

상품 관련도 검색 `GET /api/products/search`는 한국어(조사, 오타 포함)와 영어를 찾고 LLM 없이 동작(라벨 질의 64건 recall@5 0.956, [EXP-120](docs/03-experiments/EXP-120-shopping-assistant-search-and-tool-safety.md))

각 기능의 API 동작과 운영 절차는 [기능 상세와 운영 가이드](docs/operations-guide.md) 참조

## 구매 흐름과 아키텍처

Gradle multi-module 구조의 Spring Boot **modular monolith**. 코드는 모듈별 디렉터리로 분리하고 애플리케이션은 단일 프로세스로 실행. 상세 경계와 데이터 흐름은 [모듈 경계 결정 기록](docs/02-decisions/adr/ADR-0003-gradle-module-boundaries.md) 참고

```mermaid
flowchart LR
    Buyer[구매자 계정] --> Cart[장바구니]
    Cart --> Checkout[BuyerCheckout]
    Campaign[Campaign 구매 자격 경로] --> Checkout
    Checkout --> Inventory[위치별 재고 예약]
    Checkout --> Payment[PayPal Sandbox]
    Payment -->|확인된 capture| Order[Seller별 주문]
    Order --> Ledger[내부 정산 ledger]
    Order --> Fulfillment[배송, 반품]
    Fulfillment -->|검수 결과| Refund[환불, 재고 반영]
    Account[JWT account principal] -. 소유자 검증 .-> Cart
    Account -. 소유자 검증 .-> Checkout
```

PayPal API 호출은 DB transaction 밖에서 수행. 확인된 응답만 주문, 재고, ledger 상태에 반영하며, 결과가 불명확하면 기존 attempt 확인 시점까지 재고 hold 유지

### 검증된 거래 정합성

- 한정 판매 재고 행 하나의 처리 한계: 약 772.7/s, offered 1,000/s에서 dropped 4,548건, p95 2.7초. 앱 인스턴스 증가만으로 같은 재고 행 병목이 풀리지 않는 조건은 [EXP-131](docs/03-experiments/EXP-131-hot-sku-order-coordinator-ceiling-baseline.md)
- 2-JVM 동시 PayPal 반환: capture 호출 196건 → 100건, request ID별 중복 호출 96건 → 0건. 조건과 반복 수는 [EXP-132](docs/03-experiments/EXP-132-two-jvm-payment-capture-remeasurement.md)
- Kafka `pause20`: DB event 2,000건, topic distinct 2,000건, lost 0, first-delivery 위반 0
  - 중복 2/8/10 → 108/108/108, reconnect 원인 분리는 후속. [EXP-155](docs/03-experiments/EXP-155-kafka-pause20-before-after.md)
- 주문 환불, capture, 정산 journal 장기 drift: read-only finding과 운영자 조회, 해결 API
  - 자동 자금 이동 0건. [ADR-0135](docs/02-decisions/adr/ADR-0135-reconciliation-finding-operator-review.md)

## 로컬 개발

필요 도구는 JDK 25와 Docker Compose이고, PostgreSQL 18.6은 `compose.yaml`로 실행
환경 변수 예시는 [.env.example](.env.example). 저장소 root에서 다음 순서로 준비:

```sh
export JAVA_HOME="<JDK 25 home>"
export PATH="$JAVA_HOME/bin:$PATH"
if [ ! -f .env로컬 산출물 ]; then cp .env.example .env로컬 산출물; fi
chmod 600 .env로컬 산출물
# `.env로컬 산출물`에 SMTP host·발신자와 PayPal Sandbox Business 자격 증명을 설정한다. 환율은 기본 BOK ECOS(API key 필요) 또는 무가입 Frankfurter(`ATLAS_EXCHANGE_RATE_PROVIDER=frankfurter`)를 선택한 뒤 현재 shell에 로드한다.
set -a
. ./.env로컬 산출물
set +a
docker compose up -d --wait postgres
./gradlew :atlas-application:bootRun
```

DB 스키마는 `atlas-application/src/main/resources/db/migration/V1__baseline.sql` 하나로 시작

- 이전 증분 마이그레이션(V1~V75): 아직 배포 전이라 같은 최종 스키마를 만드는 기준 마이그레이션으로 대체
- 이전 버전 로컬 DB: Flyway 이력 불일치 → `docker compose down -v`로 볼륨 삭제 후 재기동
- 이후 변경: 이미 있는 마지막 번호 다음 번호(`V<다음 번호>__...`)로 추가

선택 구성: PayPal Payouts / 독립 inventory-location 실행 / 부하 측정 / 핫 SKU gate / Kafka relay

설정과 절차는 [운영 가이드](docs/operations-guide.md) 참조

### OpenAI로 쇼핑 비서 실행

OpenAI를 첫 공급자로 두고 local OpenAI 호환 endpoint를 fallback으로 둔다. API key는 shell 환경 변수로만 넣고 파일·로그에 남기지 않는다.

```sh
export OPENAI_API_KEY=...   # shell only
ATLAS_LLM_ENABLED=true ATLAS_LLM_MULTI_PROVIDER=true ATLAS_LLM_OPENAI_MODEL=gpt-4o-mini   ATLAS_LLM_OPENAI_BASE_URL=https://api.openai.com/v1   ./gradlew :atlas-application:bootRun
```

- failover: 연결 실패와 429/502/503/504만 다음 공급자. 응답 시간 초과는 과금 중복 방지로 제외([ADR-0138](docs/02-decisions/adr/ADR-0138-multi-provider-llm-failover.md))
- local fallback: `ATLAS_LLM_LOCAL_BASE_URL`과 `ATLAS_LLM_LOCAL_MODEL`로 변경; 둘 중 하나가 비면 해당 공급자 제외
- 계측: `atlas.llm.provider.attempts`, `atlas.llm.provider.latency`, `atlas.llm.provider.failovers`
- circuit: 3회 연속 `UNAVAILABLE`·`TIMEOUT` 뒤 30초 cooldown, 만료 뒤 probe 한 번([ADR-0139](docs/02-decisions/adr/ADR-0139-llm-provider-cooldown-circuit-breaker.md))
- 아래 로컬 Qwen 절: key 없는 실험 전용

### 로컬 Qwen으로 쇼핑 비서 실행

키 없이 로컬 Ollama Qwen으로 비서 실행

쇼핑 비서([ADR-0109](docs/02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md))는 OpenAI 호환 `/v1` endpoint면 어느 모델이든 사용 가능. 키 없이 로컬 [Ollama](https://ollama.com)의 Qwen 실행 순서. 위 "로컬 개발"의 shell에서 이어서 실행하고, `TOKEN`, `BUYER_REF`는 로그인 응답의 `accessToken`, `buyerRef`다([계정 인증](docs/operations-guide.md#계정-인증))

```sh
OLLAMA_HOST=127.0.0.1:11434 ollama serve &   # 이 기기에서만 듣는다
ollama pull qwen2.5:3b
ATLAS_LLM_ENABLED=true ATLAS_LLM_BASE_URL=http://127.0.0.1:11434/v1 ATLAS_LLM_MODEL=qwen2.5:3b \
  ATLAS_LLM_READ_TIMEOUT=PT120S ./gradlew :atlas-application:bootRun
curl -X PUT "localhost:8080/api/buyers/$BUYER_REF/assistant/spending-cap" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"capWon": 100000}'
curl -X POST "localhost:8080/api/buyers/$BUYER_REF/assistant/turns" -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"message": "요가 매트 2개 담아줘"}'
```

- 응답의 `cart`(서버 계산 장바구니)와 `toolCalls`(도구별 실행, 거절과 사유)가 정본
  - 결제는 앱이 보여 준 `cart.totalWon`을 구매자가 확인해 다음 차례에 `"confirmedTotalWon"`으로 보내야 `start_checkout`의 PayPal 승인 링크 생성
  - 상한이 없으면 결제를 미시작
- 환율 공급자 기본값 `bok-ecos`는 `BOK_ECOS_API_KEY`가 없으면 환율을 읽지 못하고, `start_checkout`이 `PAYMENT_PROVIDER_UNAVAILABLE`로 실패(#748 관측). key 없이 데모하려면 `ATLAS_EXCHANGE_RATE_PROVIDER=frankfurter`를 위 `bootRun`과 같은 shell에 추가
- 판매자 반품 권고 `POST /api/sellers/{sellerId}/orders/{orderId}/returns/{returnId}/recommendation` `{"items": [{"orderItemId": "<uuid>", "condition": "OPENED"}]}`는 LLM 없이 결정 규칙으로 응답([ADR-0110](docs/02-decisions/adr/ADR-0110-seller-return-refund-recommendation.md))
  - 다중 공급자는 `ATLAS_LLM_MULTI_PROVIDER=true`와 `OPENAI_API_KEY`/`ATLAS_LLM_OPENAI_MODEL`로 OpenAI를 첫 공급자로 두고 local OpenAI 호환 endpoint fallback 구성. failover는 연결 실패와 429/502/503/504만 해당([ADR-0138](docs/02-decisions/adr/ADR-0138-multi-provider-llm-failover.md))
  - LLM 검토 층은 `ATLAS_LLM_ENABLED`와 따로 `ATLAS_ORDER_RETURN_RECOMMENDATION_LLM_REVIEW_ENABLED=true`로 활성
  - qwen2.5 3b, 1.5b는 평가 미통과로 미활성([ADR-0114](docs/02-decisions/adr/ADR-0114-live-model-findings-tool-loop-and-review-switch.md))
- 되돌리기: `ATLAS_LLM_ENABLED=false`로 재시작(대화 API는 503 `ASSISTANT_DISABLED`, 검색과 반품 권고는 그대로). 끝나면 `ollama stop qwen2.5:3b`와 `ollama serve` 중지

### 검증

Gradle check와 markdownlint로 검증

```sh
./gradlew --no-daemon check :atlas-application:bootJar
git ls-files -z -- '*.md' | xargs -0 npx --yes markdownlint-cli2@0.24.0
```

PostgreSQL integration test에는 Docker 접근 필요. Colima에서는 현재 Docker context에서 `DOCKER_HOST`를 설정하고 `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock` 사용. 기기별 socket path 고정 금지

> [!WARNING]
> V6 migration은 빈 데이터베이스에서 시작하는 경우만 지원. 기존 application table에 행이 있으면 DDL 전 중단. 자동 변환, backfill 미지원. 상세 기준은 [ADR-0006](docs/02-decisions/adr/ADR-0006-v6-clean-start.md) 참고

## 문서 지도

내용별 정본 문서

| 확인할 내용 | 정본 |
|---|---|
| 기능 요구사항, 불변조건, 미결정 정책 | [요구사항 인덱스](docs/01-requirements/requirements-index.md) |
| 승인된 결정과 현재 상태 | [결정 로그](docs/00-governance/decision-log.md) |
| 설계 결정과 근거 | [설계 결정 기록(ADR)](docs/02-decisions/adr/) |
| PayPal 결제 통화, FX 스냅샷 | ADR-0030 |
| AI 비서, 반품 권고 | ADR-0109, ADR-0110, EXP-122 |
| 성능, 장애 가설, workload와 측정 결과 | [실험 기록](docs/03-experiments/) |
| 코드 규칙, 테스트, GitHub Markdown 작성법 | [저장소 작업 규칙](AGENTS.md) |
| 외부 참고자료와 적용 한계 | [참고 자료 목록](docs/00-governance/reference-register.md) |
| 기능별 API 동작과 운영 절차 | [기능 상세와 운영 가이드](docs/operations-guide.md) |

- 통화 경계: [ADR-0030](docs/02-decisions/adr/ADR-0030-paypal-currency-boundary.md)
- AI 비서: [ADR-0109](docs/02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md), [ADR-0110](docs/02-decisions/adr/ADR-0110-seller-return-refund-recommendation.md)
- 모델 평가: [EXP-122](docs/03-experiments/EXP-122-local-qwen-live-model-evaluation.md)

## 분산 이행 단계별 근거

분산 이행 8단계별 근거 상태. 4단계의 hot SKU gate는 4a로 분리

- 상태: `검증 완료`(근거 문서와 테스트, 실험 존재) / `부분`(일부만 근거) / `미구현`
- 한계: 실험은 모두 로컬 단일 호스트 탐색적 측정. 운영 보장 대상 제외
- 원본: 측정값, 조건, 한계를 단계별로 적은 표는 [운영 가이드](docs/operations-guide.md#분산-이행-단계별-근거) 참조
- 환불 합계 상한 DB 가드와 금액 정합성 증명: [ADR-0162](docs/02-decisions/adr/ADR-0162-refund-cap-db-guard.md), [EXP-179](docs/03-experiments/EXP-179-refund-money-invariants.md)
- 용량 산식과 saga 경계: [ADR-0160](docs/02-decisions/adr/ADR-0160-capacity-model-and-saga-boundaries.md), [트래픽 프로필](docs/01-requirements/capacity-profiles.md)

| 단계 | 상태 |
|---|---|
| 1. 단일 모놀리스 기준선 | 검증 완료 |
| 2. 재고 잠금 전략 선택 | 검증 완료 |
| 3. 독립 재고 위치 서비스 | 검증 완료 |
| 4. 주문 재고 예약 workflow와 복구 | 검증 완료 |
| 4a. 핫 SKU admission gate (선택) | 부분(2,000/s에서 dropped는 run 사이 변동 0.01~1.44%. 503 load shedding은 한도 8~36 모두 유효 15 run에서 0.48~9.8%(good-rate 중앙값 94.2~99.5%), `critical-limit` 상향으로 0.1% 이하 도달 0건, 기본값 8 유지) |
| 5. 독립 결제 서비스 | 미구현(ADR-0075에 따라 in-process 유지) |
| 5a. 결제 결과 불명 복구 | 검증 완료 |
| 6. 이벤트 로그와 broker | 검증 완료(옵트인 relay) |
| 7. 부분 이행, 부분 환불 | 검증 완료(출고 전 위치별 취소와 출고 이후 분할 출고 반품의 출처 location restock을 실제 location 2개와 PayPal Sandbox에서 각 1회 검증, 한계는 금액 한 조합, 다중 order item 제외, 장애 주입 제외) |
| 8. 장애 주입 | 검증 완료(단일 호스트 반복, 다중 호스트·정기 자동 회귀 제외) |

단계별 근거 문서

- 1단계 단일 모놀리스 기준선: [ADR-0058](docs/02-decisions/adr/ADR-0058-distributed-fulfillment-stage-one-baseline.md)
- 2단계 재고 잠금 전략 선택: [EXP-055](docs/03-experiments/EXP-055-stock-lock-strategy-comparison.md)
- 3단계 독립 재고 위치 서비스: [ADR-0059](docs/02-decisions/adr/ADR-0059-independent-inventory-location-service.md), [EXP-053](docs/03-experiments/EXP-053-inventory-location-failure-load.md)
- 4단계 주문 재고 예약 workflow와 복구
  - [ADR-0060](docs/02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md), [ADR-0062](docs/02-decisions/adr/ADR-0062-order-recovery-backlog-observability.md), [ADR-0063](docs/02-decisions/adr/ADR-0063-order-inventory-write-batching.md)
  - [ADR-0064](docs/02-decisions/adr/ADR-0064-order-inventory-just-in-time-lease-claims.md), [EXP-056](docs/03-experiments/EXP-056-order-inventory-recovery-capacity.md), [EXP-057](docs/03-experiments/EXP-057-checkout-recovery-index.md)
  - [EXP-058](docs/03-experiments/EXP-058-order-reservation-submit-capacity.md), [EXP-059](docs/03-experiments/EXP-059-order-reservation-load-and-idempotent-replay.md), [EXP-064](docs/03-experiments/EXP-064-location-fault-convergence.md)
  - [EXP-065](docs/03-experiments/EXP-065-claim-cancel-race.md), [EXP-066](docs/03-experiments/EXP-066-db-outage-convergence.md)
- 4a단계 핫 SKU admission gate (선택)
  - [ADR-0066](docs/02-decisions/adr/ADR-0066-redis-admission-gate.md), [EXP-060](docs/03-experiments/EXP-060-hot-sku-admission-gate.md), [EXP-062](docs/03-experiments/EXP-062-admission-gate-paired-comparison.md)
  - [EXP-063](docs/03-experiments/EXP-063-redis-gate-failopen-and-paired-rerun.md), [EXP-156](docs/03-experiments/EXP-156-hot-sku-multi-sku-gate.md), [EXP-157](docs/03-experiments/EXP-157-hot-sku-multi-sku-jfr.md), [EXP-180](docs/03-experiments/EXP-180-hot-sku-4a-hypotheses.md), [EXP-181](docs/03-experiments/EXP-181-hot-sku-4a-shed-limit.md)
- 5단계 독립 결제 서비스
  - [ADR-0038](docs/02-decisions/adr/ADR-0038-durable-payment-recovery-workflow.md), [ADR-0075](docs/02-decisions/adr/ADR-0075-keep-payment-in-process.md), [EXP-073](docs/03-experiments/EXP-073-paypal-sandbox-payouts-response-shapes.md)
  - [EXP-077](docs/03-experiments/EXP-077-payout-dispatch-provider-integration.md), [EXP-081](docs/03-experiments/EXP-081-paypal-double-vs-sandbox.md)
- 6단계 이벤트 로그와 broker
  - [ADR-0067](docs/02-decisions/adr/ADR-0067-event-log-kafka-relay.md), [EXP-061](docs/03-experiments/EXP-061-event-log-fanout-and-replay.md), [EXP-067](docs/03-experiments/EXP-067-event-consumer-contract.md)
  - [EXP-072](docs/03-experiments/EXP-072-kafka-outage-relay.md), [EXP-078](docs/03-experiments/EXP-078-relay-lease-length.md)
- 7단계 부분 이행, 부분 환불: [ADR-0061](docs/02-decisions/adr/ADR-0061-return-restock-source-shipment.md), [ADR-0158](docs/02-decisions/adr/ADR-0158-location-scoped-seller-cancellation.md), [EXP-054](docs/03-experiments/EXP-054-location-split-allocation.md), [EXP-177](docs/03-experiments/EXP-177-split-location-remote-e2e.md), [EXP-182](docs/03-experiments/EXP-182-post-shipment-split-location-return-e2e.md)
- 8단계 장애 주입
  - [EXP-053](docs/03-experiments/EXP-053-inventory-location-failure-load.md), [EXP-059](docs/03-experiments/EXP-059-order-reservation-load-and-idempotent-replay.md), [EXP-060](docs/03-experiments/EXP-060-hot-sku-admission-gate.md)
  - [EXP-063](docs/03-experiments/EXP-063-redis-gate-failopen-and-paired-rerun.md), [EXP-070](docs/03-experiments/EXP-070-real-stack-fault-injection.md), [EXP-071](docs/03-experiments/EXP-071-production-like-fault-injection.md)
  - [EXP-072](docs/03-experiments/EXP-072-kafka-outage-relay.md)

- 전체 실험 RPS/TPS/VU 인벤토리: [traffic-scenario-inventory.md](docs/03-experiments/traffic-scenario-inventory.md)

- 환불 내부 owner nested class 검증: `OrderRefundStructureTest`, `OrderRefundProviderAdjustmentTest`
