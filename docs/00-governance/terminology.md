# 용어 표기 기준

문서에서 한국어와 영어 용어를 고르는 기준과 이 저장소에서 정의해 쓰는 약어. 새 용어를 만들지 않고, 한국 개발 회사 기술 블로그에서 확인한 표기를 따른다.

## 선택 기준

- 코드 식별자, 설정 키, 메트릭 이름, 클래스·테이블 이름은 원문 그대로
- 한국 개발 회사 기술 블로그(우아한형제들, 카카오페이, 토스, 네이버 D2, 컬리, 올리브영, LY Corporation)에서 영어로 쓰는 용어는 영어 유지
- 한글 표기가 확인된 용어는 한글 표기를 쓰고 처음 한 번 영어 병기
- 한국어 자료를 찾지 못한 용어는 새 한글 이름 없이 영어 원문에 설명 병기
- 영어 단어를 쉼표나 가운뎃점으로 나열하지 않고 무엇을 하는지 설명하는 문장으로 씀

## 영어 유지 또는 한글 병기

| 용어 | 문서 표기 | 확인한 자료(2026-12-14 열람) |
|---|---|---|
| outbox | outbox. 처음에만 "트랜잭션 outbox(아웃박스)" | [컬리](https://helloworld.kurly.com/blog/2026-outbox-pattern-and-retry-topic), [우아한형제들](https://techblog.woowahan.com/17386/) |
| consumer group | consumer group | [컬리](https://helloworld.kurly.com/blog/2024-spring-kafka-consumer-offset-seeking/), [카카오페이](https://tech.kakaopay.com/post/kakaopaysec-mongodb-cdc/) |
| circuit breaker | circuit breaker | [올리브영](https://oliveyoung.tech/2023-08-31/circuitbreaker-inventory-squad), [우아한형제들](https://techblog.woowahan.com/15694) |
| failover | failover | [올리브영](https://oliveyoung.tech/2024-11-07/cdc-failover/), [카카오페이](https://tech.kakaopay.com/post/kakaopaysec-redis-on-kubernetes/) |
| SPOF | 단일 장애점(SPOF) | [우아한형제들](https://techblog.woowahan.com/2586/), [LY](https://techblog.lycorp.co.jp/ko/using-topology-spread-constraints-to-spread-out-pods) |
| saga | saga, 보상 트랜잭션 | [카카오페이](https://tech.kakaopay.com/post/msa-transaction) |
| warm-up | 웜업 | [카카오페이](https://tech.kakaopay.com/post/jvm-warm-up/), [올리브영](https://oliveyoung.tech/2024-10-30/application_warmup_algorithm/) |
| deadlock | 데드락 | [컬리](https://helloworld.kurly.com/blog/vsms-performance-experiment/), [올리브영](https://oliveyoung.tech/2025-12-30/alimtalk_improve_event_driven_architecture/) |
| 낙관적·비관적 락 | 낙관적 락, 비관적 락 | [우아한형제들](https://techblog.woowahan.com/10795/) |
| 핫키 | hot key(핫키) | [토스](https://toss.tech/article/cache-traffic-tip), [올리브영](https://oliveyoung.tech/2025-07-23/redis-tips-for-developer/) |
| cache stampede | 캐시 스탬피드 | [올리브영](https://oliveyoung.tech/2025-08-04/gift-renewal-2/), [토스](https://toss.tech/article/cache-traffic-tip) |
| dual write | 이중 쓰기(dual write) | [LY](https://techblog.lycorp.co.jp/ko/experience-in-migrating-order-db-on-ecommerce-platform) |
| 결과적 일관성 | 결과적 일관성(eventual consistency) | [우아한형제들](https://techblog.woowahan.com/13101/) |
| CDC | CDC(change data capture) | [토스](https://toss.tech/article/cdc_pipeline), [카카오페이](https://tech.kakaopay.com/post/kakaopaysec-mongodb-cdc/) |
| DLQ | DLQ(dead letter queue) | [올리브영](https://oliveyoung.tech/2024-10-16/oliveyoung-scm-oms-kafka/) |
| 전달 보장 | at-least-once(최소 한 번), exactly-once(정확히 한 번) | [올리브영](https://oliveyoung.tech/2024-10-16/oliveyoung-scm-oms-kafka/) |
| 멱등성 | 멱등성, idempotency key | [카카오페이](https://tech.kakaopay.com/post/msa-transaction/) |
| 원장 | 원장(ledger) | [토스페이먼츠](https://toss.tech/article/payments-legacy-5) |
| feature flag | feature flag, 기능 플래그 | [우아한형제들](https://techblog.woowahan.com/9935/), [카카오페이](https://tech.kakaopay.com/post/feature-flag/) |
| baseline | 기준선(baseline) | [카카오페이](https://tech.kakaopay.com/post/querydsl-paging-strategy/) |
| A/B 테스트 | A/B 테스트, 대조군, 실험군 | [카카오페이](https://tech.kakaopay.com/post/kakaopay-growth-platform-abtest/) |
| 가상 사용자 | VU(가상 사용자, vuser) | [우아한형제들](https://techblog.woowahan.com/15398/) |
| 처리량 | 처리량, TPS, RPS | [토스](https://toss.tech/article/milvus-optimization-and-sizing) |
| 유실 | 유실(메시지·요청이 사라짐) | [올리브영](https://oliveyoung.tech/2024-10-16/oliveyoung-scm-oms-kafka/), [토스](https://toss.tech/article/kafka-distribution-3) |
| 선점과 해제 | 점유(claim), 해제(release) | [컬리](https://helloworld.kurly.com/blog/distributed-redisson-lock/) |
| 테스트 데이터 | 테스트 데이터(seed는 코드·스크립트 이름에만) | [카카오페이](https://tech.kakaopay.com/post/given-test-code-2/) |
| 정상 상태 | 정상 상태(steady state) | [올리브영](https://oliveyoung.tech/2025-10-28/oliveyoung-zero-downtime-oauth2-migration/) |

## 한국 자료를 찾지 못해 영어에 설명을 붙이는 용어

| 용어 | 문서 표기 |
|---|---|
| admission gate | "대기열 입장 제한"이라 새로 부르지 않고 "admission gate(주문 진입 전 대기열·수용량 제한)"로 처음에 설명 |
| load shedding | load shedding(과부하 때 우선순위가 낮은 요청을 먼저 거절). 한국 사례는 우아한형제들 API Gateway 글 한 곳만 확인([링크](https://techblog.woowahan.com/2523/)) |
| read model, projection | read model(조회 전용으로 만든 복제 데이터), projection(원본 데이터에서 조회용으로 변환·복제하는 처리). "투영"은 한국 자료에서 확인하지 못해 단독 사용 0건 |
| relay | outbox 행을 broker로 옮기는 처리. "relay(outbox 전달기)"로 처음에 설명 |
| lease, fencing | 한국 자료 직접 확인 0건. "lease(일정 시간 점유권)", "fencing(만료된 점유자의 쓰기 차단)"으로 설명 |

## 이 저장소에서 정의해 쓰는 약어와 표기

- **H1, H2, H7a**: 실험 문서 안에서만 번호를 매기는 가설. 문서마다 의미가 다르므로 다른 문서의 가설은 문서 번호를 붙여 인용(예: "EXP-113 H21")
- **4a, 4단계**: 분산 이행 8단계 중 4단계(주문 재고 예약)의 하위 단계로 인기 상품 admission gate를 가리킴. 표는 [단계별 근거](../operations-guide.md#분산-이행-단계별-근거)
- **인기 상품**: 판매자가 주문 집중을 예상해 admission queue·gate 대상으로 표시한 SKU. 한국 이커머스 사례는 "이벤트 또는 인기 있는 상품"([G마켓](https://dev.gmarket.com/46))처럼 표현하며, `hot SKU` 독자 표기는 국내 자료에서 확인하지 못해 본문에서 사용하지 않음. 코드 식별자·API 필드·파일명의 `hotSku`/`hot-sku`는 호환성 때문에 유지
- **S/P 코드**(예: S3/P2): 트래픽 시나리오와 패턴 코드. 정의는 [용량 프로필](../01-requirements/capacity-profiles.md)과 [트래픽 인벤토리](../03-experiments/traffic-scenario-inventory.md)
- **조건**: A/B 비교에서 실험 변수가 다른 한 쪽(영어 arm). 이전 문서의 "팔"을 이 표기로 교체
- **재실행**: 같은 실험을 다시 돌림, 이전 문서의 "재이행"을 교체. "이행"은 주문 이행(fulfillment)과 분산 이행(migration)에만 사용
- **사전 등록**: 측정 전에 가설과 판정 기준을 문서에 고정하는 절차(pre-registration)
- **판정 기호**: `✓`는 확정 또는 결정, `✗`는 기각, 자세한 범례는 [결정 로그](decision-log.md) 상단
- **X 0건**: 측정 결과에서는 관측 횟수 0, 규칙 문장에서는 금지를 의미. 규칙은 가능하면 "금지"나 "하지 않음" 대신 구체적 행위로 기술
