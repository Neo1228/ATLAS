# ATLAS

**PayPal AI Hackathon 참가용 이커머스 플랫폼**. 한정 판매에 국한하지 않는 전체 거래 흐름을 다룬다.

- 흐름: 상품 탐색, 장바구니, PayPal 결제 → Seller별 주문 이행, 반품·환불 → 정산
- 정합성: 결제, 재고, 원장 불변식을 PostgreSQL 통합 테스트로 검증
- 구조: Gradle multi-module Spring Boot **modular monolith**(모듈 10개, 프로세스 1개). 선택 구성은 설정으로만 켜서 사용

> [!IMPORTANT]
> PayPal Sandbox API 사용. 자격 증명은 Git 제외 대상인 `.env.local`에만 보관
> Spring 애플리케이션은 `.env.local`을 자동으로 읽지 않으므로 실행 shell에서 export

## 실행 구조

![ATLAS 실행 구조](docs/images/architecture.png)

편집 원본은 [architecture.drawio](docs/images/architecture.drawio). 실선은 기본 경로, 점선은 선택 구성과 비동기 경로. 기술 로고는 [Simple Icons](https://simpleicons.org)(CC0), Mailpit은 [공식 저장소](https://github.com/axllent/mailpit) 로고, 한국은행은 [한국은행 누리집](https://www.bok.or.kr) 공개 아이콘이며 각 상표는 소유자 귀속, 제품 식별 용도

## 현재 기능과 모듈

| 모듈 디렉터리 | 책임 |
|---|---|
| `Atlas-application/` | Spring Boot 실행, HTTP API, 보안, 공통 오류, Flyway migration, load shedding |
| `Atlas-account/` | Buyer account, Seller profile, JWT와 refresh session revoke |
| `Atlas-catalog/` | Seller, Product, category, SKU, 가격, 판매 상태, coupon, 관련도 검색, 선택적 Redis read cache |
| `Atlas-admission/` | 선착순 대기열과 입장권(ticket), 결제 진입 슬롯, Campaign 참여 자격 |
| `Atlas-inventory/` | 재고 수량 관리, 예약, 출고 위치(location), 위치 간 이동 |
| `Atlas-inventory-location/` | 독립 Spring Boot runtime, process당 location 1개와 별도 PostgreSQL |
| `Atlas-order/` | Seller별 주문, 배송, 반품, 환불, cart, subscription plan, invoice, dunning |
| `Atlas-payment/` | PayPal authorization/capture/refund, webhook, 결과 불명 복구 |
| `Atlas-settlement/` | 결제·환불 내역을 기록하는 내부 원장(ledger), Seller별 정산 배분, 정산서, 지급 |
| `Atlas-ai/` | 쇼핑 비서와 반품 권고 LLM 구현. 도메인 모듈은 이 모듈에 의존하지 않고 설정으로만 사용 |
| `Atlas-ad/` | 광고 캠페인, 소재, 예산과 OpenRTB 입찰, 노출, 클릭, 전환 이벤트, 예산 원장 |

각 기능의 API 동작과 운영 절차는 [기능 상세와 운영 가이드](docs/operations-guide.md), 모듈 경계는 [ADR-0003](docs/02-decisions/adr/ADR-0003-gradle-module-boundaries.md) 참조

### 구매 흐름

```mermaid
flowchart LR
    Buyer[구매자 계정] --> Cart[장바구니]
    Cart --> Checkout[BuyerCheckout]
    Campaign[Campaign 구매 자격] --> Checkout
    Checkout --> Inventory[위치별 재고 예약]
    Checkout --> Payment[PayPal Sandbox]
    Payment -->|확인된 capture| Order[Seller별 주문]
    Order --> Ledger[내부 정산 ledger]
    Order --> Fulfillment[배송, 반품]
    Fulfillment -->|검수 결과| Refund[환불, 재고 반영]
    Account[JWT account principal] -. 소유자 검증 .-> Cart
    Account -. 소유자 검증 .-> Checkout
```

PayPal API 호출은 DB transaction 밖에서 수행한다. 확인된 응답만 주문, 재고, ledger 상태에 반영하고, 결과가 불명확하면 기존 attempt를 확인할 때까지 재고 hold를 유지한다.

### 선택 구성 설정

| 구성 | 켜는 설정 | 상세 |
|---|---|---|
| 독립 inventory-location | `atlas.order-inventory-reservation.enabled`, `location-endpoints` | [운영 가이드](docs/operations-guide.md#독립-inventory-location-실행) |
| 특정 상품 주문 폭주 방어(hot SKU admission gate, Redis) | `atlas.order-inventory-reservation.admission-gate.enabled`, `redis-uri` | [운영 가이드](docs/operations-guide.md#핫-sku-admission-gate-선택) |
| 과부하 시 요청 거절(load shedding) | `atlas.load-shedding.global.enabled` | [운영 가이드](docs/operations-guide.md#과부하-load-shedding-adr-0157) |
| 공개 상품 검색 Redis read cache | `atlas.catalog.cache.enabled` | [운영 가이드](docs/operations-guide.md#공개-상품-검색-redis-read-cache-선택) |
| 예약 이벤트 Kafka 발행(outbox relay) | `atlas.order-inventory-reservation.event-relay.enabled` | [운영 가이드](docs/operations-guide.md#이벤트-로그와-kafka-relay-선택) |
| 정산 조회용 복제 모델(projection, 별도 JVM·DB) | `atlas.settlement.projection.enabled` | [운영 가이드](docs/operations-guide.md#정산-조회-투영-v41-adr-0167-선택) |
| 상품 검색용 조회 모델(read model) | `atlas.catalog.search-read-model.enabled` | [운영 가이드](docs/operations-guide.md#상품-검색-read-model-선택-adr-0168) |
| 알림·감사 이벤트 소비(Kafka consumer) | `atlas.notification.relay.enabled`, `consumer.enabled` | [운영 가이드](docs/operations-guide.md#알림감사-kafka-relay와-consumer-adr-0169) |
| PayPal Payouts | `atlas.payment.paypal.payouts.enabled` | [운영 가이드](docs/operations-guide.md#paypal-payouts-sandbox-opt-in) |
| LLM 쇼핑 비서(OpenAI 우선, local fallback) | `atlas.llm.enabled`, `atlas.llm.multi-provider` | [운영 가이드](docs/operations-guide.md#쇼핑-비서-실행-예) |

## 로컬 개발

필요 도구는 JDK 25와 Docker Compose이며, PostgreSQL 18.6은 `compose.yaml`로 실행한다. 환경 변수 예시는 [.env.example](.env.example)이고, 저장소 root에서 다음 순서로 준비한다.

```sh
export JAVA_HOME="<JDK 25 home>"
export PATH="$JAVA_HOME/bin:$PATH"
if [ ! -f .env.local ]; then cp .env.example .env.local; fi
chmod 600 .env.local
# .env.local에 SMTP host·발신자, PayPal Sandbox Business 자격 증명, 환율 공급자를 설정한다.
# 환율은 기본 BOK ECOS(API key 필요) 또는 무가입 Frankfurter(ATLAS_EXCHANGE_RATE_PROVIDER=frankfurter)
set -a
. ./.env.local
set +a
docker compose up -d --wait postgres
./gradlew :Atlas-application:bootRun
```

- compose 기본 서비스는 PostgreSQL. application과 메일 서버(Mailpit)는 `observability`, `loadtest`, `edge-cache` 프로파일에서 함께 기동
- DB 스키마는 `V1__baseline.sql` 하나로 시작하며, 이전 로컬 DB는 `docker compose down -v` 후 재기동([DB 스키마 baseline](docs/operations-guide.md#db-스키마-baseline과-마이그레이션))

### 검증

```sh
./gradlew --no-daemon check :Atlas-application:bootJar
git ls-files -z -- '*.md' | xargs -0 npx --yes markdownlint-cli2@0.24.0
```

PostgreSQL integration test는 Docker 접근이 필요하다. Colima에서는 현재 Docker context의 `DOCKER_HOST`와 `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock`을 사용하고, 기기별 socket path는 고정하지 않는다.

## 문서 지도

| 확인할 내용 | 정본 |
|---|---|
| 기능 요구사항, 불변조건, 미결정 정책 | [요구사항 인덱스](docs/01-requirements/requirements-index.md) |
| 결제·정산·광고 정합성 설계 검토 | [결제·정산·광고 정합성 설계 검토](docs/02-decisions/transaction-integrity-design.md) |
| 트래픽 프로필과 용량 산식 | [용량 프로필](docs/01-requirements/capacity-profiles.md), [ADR-0160](docs/02-decisions/adr/ADR-0160-capacity-model-and-saga-boundaries.md) |
| 승인된 결정과 현재 상태 | [결정 로그](docs/00-governance/decision-log.md) |
| 설계 결정과 근거 | [설계 결정 기록(ADR)](docs/02-decisions/adr/) |
| 성능, 장애 가설, 측정 결과 | [실험 기록](docs/03-experiments/), [RPS/TPS/VU 인벤토리](docs/03-experiments/traffic-scenario-inventory.md) |
| 검증된 거래 정합성, 분산 이행 8단계별 근거 | [운영 가이드](docs/operations-guide.md#검증된-거래-정합성), [단계별 근거](docs/operations-guide.md#분산-이행-단계별-근거) |
| PayPal 결제 통화, FX 스냅샷 | [ADR-0030](docs/02-decisions/adr/ADR-0030-paypal-currency-boundary.md) |
| AI 비서, 반품 권고, 모델 평가 | [ADR-0109](docs/02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md), [ADR-0110](docs/02-decisions/adr/ADR-0110-seller-return-refund-recommendation.md), [EXP-122](docs/03-experiments/EXP-122-local-qwen-live-model-evaluation.md) |
| 코드 규칙, 테스트, 패키지 구조 | [저장소 작업 규칙](AGENTS.md) |
| 외부 참고자료와 적용 한계 | [참고 자료 목록](docs/00-governance/reference-register.md) |
| 용어 표기 기준과 저장소 약어(H1, 4a 등) | [용어 표기 기준](docs/00-governance/terminology.md) |
| 기능별 API 동작과 운영 절차 | [기능 상세와 운영 가이드](docs/operations-guide.md) |
