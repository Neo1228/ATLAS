# 외부 참고자료 레지스트리

> [!NOTE]
> 이 목록은 ATLAS 설계에서 실제 참고한 자료만 수록
> 외부 권고는 근거 후보, 프로젝트 결정·측정 결과 대체 0

| 문서 ID | 정리일 |
|---|---|
| DOC-006 | 2026-11-12 |

## 등록 기준

- 현재 ADR, 요구사항, 실험에서 인용하는 외부 자료만 수록
- 각 항목에 사용 맥락과 적용 한계 기록
- REF ID 재사용 0; 제거 항목 번호는 공백 유지

| ID | 제목 / 유형 | URL | 확인일 | ATLAS 적용 대상 | 제한점 / 상태 |
|---|---|---|---|---|---|
| REF-022 | Wolfram, Little's Law / ref | https://mathworld.wolfram.com/LittlesLaw.html | 2026-10-29 | 도착률, 시간, 처리 중 요청 수 관계 | ✓ 확인; 정상 상태 관계식, 용량 목표 부정 |
| REF-023 | Shopify, Inventory Reservations / post | https://shopify.engineering/scaling-inventory-reservations | 2026-10-30 | 상품/location별 재고 식별, 임시 reservation과 claim 구분 | ✓ 검토; Shopify 규모와 MySQL 설계는 맥락 의존 |
| REF-032 | PayPal, Idempotency / API ref | https://developer.paypal.com/api/rest/reference/idempotency/ | 2026-10-30 | `PayPal-Request-Id`의 동일 provider operation 재시도 사용 | ✓ PayPal contract 한정; endpoint별 보존 기간은 문서와 측정 확인 |
| REF-039 | Ticketmaster, Checkout time limit / policy | https://help.ticketmaster.com/hc/en-us/articles/9642204793617-Why-is-there-a-time-limit-for-checking-out | 2026-10-30 | 티켓 수요별 checkout 보류 시간 | ✓ 검토; Ticketmaster 정책, 보편 수치 권고 0 |
| REF-040 | Broadleaf, Checkout reservations / docs | https://developer.broadleafcommerce.com/services/inventory-services/checkout-inventory-reservations | 2026-10-30 | checkout 실패 후 만료되는 임시 재고 예약 | ✓ 검토; 설정 가능한 5분 제품 사례, ATLAS 기본값 부정 |
| REF-041 | PayPal, Integrate webhooks / guide | https://developer.paypal.com/api/rest/webhooks/rest | 2026-10-30 | 실패 webhook 전달의 3일간 최대 25회 재시도 | ✓ 검토; 전달 재시도 계약, checkout TTL/API 기한 부정 |
| REF-050 | Shopify, Deconstructing the Monolith / case | https://shopify.engineering/deconstructing-monolith-designing-software-maximizes-developer-productivity | 2026-11-02 | 1회 배포와 강제 모듈 경계의 microservices 절충 | ✓ Rails 사례, 개발자 1,000명 이상 코드베이스; 소규모 보편 규칙 0 |
| REF-056 | PostgreSQL 18, Explicit Locking / doc | https://www.postgresql.org/docs/18/explicit-locking.html | 2026-11-02 | 행 잠금; 트랜잭션 수명; 교착 상태; 잠금 순서 | ✓ 버전별 의미 설명, ATLAS 용량/설계 증명 0 |
| REF-057 | PostgreSQL 18, Transaction Isolation / doc | https://www.postgresql.org/docs/18/transaction-iso.html | 2026-11-02 | 격리 수준 동작과 sequence 값 변경의 트랜잭션 비포함 | ✓ 버전별 의미 설명, 배포 버전 미정 |
| REF-058 | EcomLinx, Inventory OS SELECT FOR UPDATE / blog | https://www.ecomlinx.com/blog/inventory-os-select-for-update | 2026-11-02 | 행 잠금과 조건부 재고 갱신 결합 사례 | 검토 한계: 공급업체 홍보 자료, 정량 주장 독립 검증 0; ATLAS 권고 부정 |
| REF-059 | Oracle, Java SE Support Roadmap / policy | https://www.oracle.com/java/technologies/java-se-support-roadmap.html | 2026-11-02 | Java 25 LTS 여부와 Oracle 지원 일정 | ✓ LTS 참고; JDK 배포판/라이선스 미정 |
| REF-060 | Spring Boot 4.1.2, System Requirements / doc | https://docs.spring.io/spring-boot/system-requirements.html | 2026-11-02 | Java 17–27과 Gradle 8.14+/9.x 빌드 지원 | ✓ Spring Boot 4.1.2 요구사항; 타사 의존성 호환성 별도 확인 |
| REF-061 | PostgreSQL, Versioning Policy / policy | https://www.postgresql.org/support/versioning/ | 2026-11-02 | 주요 버전 지원 기간, 현재 18.6, 17.11 마이너 | ✓ 18 지원 기간 2030-11-14까지; 릴리스/업그레이드 정책, ATLAS 용량 근거 0 |
| REF-062 | Gradle, 9.8.2 Release Notes / release | https://docs.gradle.org/9.8.2/release-notes.html | 2026-11-02 | Gradle Wrapper 9.8.2 선택 | ✓ 현재 릴리스; 플러그인 생태계 호환성 별도 확인 |
| REF-063 | Spring Modulith 2.1.2 Release / release | https://spring.io/blog/2026/10/23/spring-modulith-2-2-rc1-2-1-2-0-9-and-1-4-14-released | 2026-11-02 | 안정 버전 2.1.2 사용 가능 | ✓ 버전 발표 자료; 모듈 검증은 테스트 도구, 도메인 설계 부정 |
| REF-064 | Spring Modulith, 2.1.2 POM / metadata | https://github.com/spring-projects/spring-modulith/blob/2.1.2/pom.xml | 2026-11-02 | `spring-boot.version` 속성의 Spring Boot 4.1.2 호환성 | ✓ 기준 의존성 버전 확인; 실행 시 의존성 검증 요건 |
| REF-065 | Testcontainers 2.0.5, PostgreSQL module / API | https://javadoc.io/doc/org.testcontainers/testcontainers-postgresql/2.0.5 | 2026-11-02 | PostgreSQL 18.6 통합 테스트의 2.0.5 artifact 사용 | ✓ 테스트 전용 의존성, 운영 런타임 주장 0 |
| REF-066 | Zakaria Bouazza, Flyway on Spring Boot 4 / report | https://blog.zakaria.lu/flyway-on-spring-boot-4-and-java-25-a-silent-failure-and-what-it-taught-me-about-modular-auto-config | 2026-11-02 | Spring Boot 4의 Flyway 자동 설정 `spring-boot-flyway` 분리 | 검토 한계: Spring Boot 4.1.0 단일 사례; 원인은 ATLAS 로그 일치, 독립 벤치마크 0 |
| REF-067 | Spring Boot, Flyway auto-config module / doc | https://docs.spring.io/spring-boot/appendix/auto-configuration-classes/spring-boot-flyway.html | 2026-11-02 | 전용 `spring-boot-flyway` 자동 설정 모듈 확인 | ✓ 모듈/패키지 참고; 마이그레이션 증명은 ATLAS 테스트 결과 |
| REF-068 | Checkstyle, RegexpSinglelineJava / rule doc | https://checkstyle.org/checks/regexp/regexpsinglelinejava.html | 2026-11-02 | Java 코드 FQCN 사용 금지 규칙 | ✓ 패턴 기반 스타일 검사; 패키지 경계/의미 정확성 별도 검사 |
| REF-069 | JetBrains, Modular Monolith with Modulith / article | https://blog.jetbrains.com/idea/2026/02/migrating-to-modular-monolith-using-spring-modulith-and-intellij-idea/ | 2026-11-02 | 기능 중심 패키지, 명시적 모듈 API, 패키지 전용 구현 | 검토 한계: Modulith 2.0.3 서점 예시; 독립 아키텍처/성능 근거 0 |
| REF-070 | Shopify, Redis to MySQL inventory / case | https://shopify.engineering/scaling-inventory-reservations | 2026-11-02 | 조회 횟수; 트랜잭션; DB 연결 점유; 잠금 경합; 부하 시험 진단 | 검토 한계: MySQL/Shopify 운영 부하 사례; 패턴/결과의 ATLAS 적용 0 |
| REF-071 | Fowler, Domain Logic and SQL / article | https://martinfowler.com/articles/dblogic.html | 2026-11-02 | N+1 조회 비용, 왕복 횟수, 유지보수성 절충 | 검토 한계: 2003년 Ruby 예시; 현대 Java/PostgreSQL 벤치마크 아닌 조회 형태 설명 |
| REF-072 | Roșca, JPA concurrency control / article | https://softice.dev/posts/optimistic_and_pessimistic_locking_with_spring_data_jpa/ | 2026-11-02 | JPA repository 잠금 옵션과 동시성 절충 | 검토 한계: 예약 사례, 벤치마크 0; advisory lock/명시적 SQL 권고 0 |
| REF-073 | Spring Framework, JDBC Access / doc | https://docs.spring.io/spring-framework/reference/data-access/jdbc/choose-style.html | 2026-11-02 | `JdbcTemplate`/`NamedParameterJdbcTemplate` 등 JDBC 접근 | ✓ 기존 Spring JDBC 참고; ATLAS 도메인/repository 경계 미정 |
| REF-074 | Meta, Translating Java to Kotlin / case | https://engineering.fb.com/2024/12/18/android/translating-java-to-kotlin-at-scale | 2026-11-02 | 대규모 전환의 Kotlin null 안전성, 변환, 도구체인 비용 | 검토 한계: Android 자동화 코드베이스 사례; Spring 백엔드 벤치마크 0 |
| REF-075 | JetBrains/Xebia, Kotlin in Real Projects / guide | https://blog.jetbrains.com/kotlin/2025/10/evaluating-kotlin-in-real-projects/ | 2026-11-02 | Kotlin 학습, 상호 운용성, Spring 관례, 단계적 시범 위험 | 검토 한계: 공급업체/컨설턴트 지침; 독립 생산성/결함률 벤치마크 0 |
| REF-076 | Spring Boot 4.1.2, Kotlin support / doc | https://docs.spring.io/spring-boot/reference/features/kotlin.html | 2026-11-02 | Kotlin 의존성, 플러그인, null 허용성, Spring proxy 요구 | ✓ 프레임워크 기능 설명; ATLAS Kotlin 선택 미정 |
| REF-077 | Spotify, Tech Migrations / post | https://engineering.atspotify.com/2020/6/tech-migrations-the-spotify-way | 2026-11-02 | 마이그레이션 비용 책임, 시범 적용, 이점, 교육, 잔여 작업 | 검토 한계: 대규모 조직 절차 사례; ATLAS 언어/도구 권고 0 |
| REF-078 | Papadopoulos, Maven vs Gradle / comparison | https://www.thoughtfularchitect.dev/posts/maven-vs-gradle | 2026-11-02 | Maven 관례/예측 가능성과 Gradle 유연성/캐싱 절충 | 검토 한계: 실무자 의견; 통제된 빌드 벤치마크 0 |
| REF-079 | Quarkus Insights #255 / comparison | https://quarkus.io/blog/quarkus-insights-255-faster-leaner-predictable-quarkus/ | 2026-11-02 | Spring Boot/Quarkus 단일 서비스 시작 시간, 메모리, 지연 비교 | 검토 한계: Quarkus 게시 AI 요약, 임베디드 ML 환경 한정; 독립 벤치마크 0 |
| REF-080 | Fowler, Command Query Separation / principle | https://martinfowler.com/bliki/CommandQuerySeparation.html | 2026-11-02 | 상태 변경 명령과 조회의 분리 | 검토 한계: 일반 설계 원칙; HTTP/도메인 계약 대체 0 |
| REF-081 | IETF, RFC 9110 Safe Methods | https://www.rfc-editor.org/rfc/rfc9110.html#section-9.2.1 | 2026-11-02 | GET의 안전 메서드 의미와 상태 변경 부재 기대 | ✓ 프로토콜 의미 설명; 애플리케이션별 만료 처리 별도 |
| REF-082 | Spring Framework 7.0, WebFlux / doc | https://docs.spring.io/spring-framework/reference/web/webflux/new-framework.html | 2026-11-02 | 차단형 JDBC/JPA/MVC 적합성, 반응형 동시성/자원 절충 | ✓ 프레임워크 지침; 애플리케이션 부하 벤치마크 0 |
| REF-083 | Spring Boot 3.5.16, System Requirements | https://docs.spring.io/spring-boot/3.5/system-requirements.html | 2026-11-02 | 유지보수 Spring Boot 계열의 Java 17–25, Gradle 7.6+/8.x 지원 | ✓ 버전 호환성 정보; 성능/품질 직접 비교 0 |
| REF-084 | Spring Framework 7.0, Error Responses | https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-rest-exceptions.html | 2026-11-02 | RFC 9457 `ProblemDetail`, `ErrorResponse`, `@ControllerAdvice` | ✓ 표준 프레임워크 지원; 공통 API 응답 형식은 ATLAS 정책 |
| REF-085 | IETF, RFC 9457 Problem Details | https://www.rfc-editor.org/rfc/rfc9457.html | 2026-11-02 | 표준 HTTP API 오류 표현 | ✓ 프로토콜 표준; ATLAS `code`는 확장 속성 |
| REF-086 | Apache Maven 3.9.16, Release Notes | https://maven.apache.org/docs/3.9.16/release-notes.html | 2026-11-02 | Gradle과 함께 검토한 Maven Wrapper 대안 버전 | ✓ 릴리스 정보; 빌드 속도 비교 근거 0 |
| REF-087 | Google Cloud, Promote modular design / guide | https://docs.cloud.google.com/architecture/framework/performance-optimization/promote-modular-design | 2026-11-02 | 모놀리스/microservices의 모듈 interface, 느슨한 결합, 성능 절충 | ✓ Google Cloud 공식 지침; 특정 ATLAS 구성/벤치마크 0 |
| REF-089 | Alibaba, The Simplicity of COLA / blog | https://www.alibabacloud.com/blog/the-simplicity-of-cola-an-alibaba-open-source-application-architecture_597234 | 2026-11-02 | 불필요한 CommandBus/interceptor/assembler 제거와 읽기 쉬운 흐름 | 검토 한계: 작성자 견해; 보편 성능/품질 증명 0 |
| REF-092 | Gradle 9.8.2, Multi-Project Builds / doc | https://docs.gradle.org/9.8.2/userguide/multi_project_builds.html | 2026-11-02 | 하위 프로젝트, 의존성 선언, 소문자 kebab-case 이름 | ✓ Gradle 동작/이름 규칙 공식 문서; 도메인 경계 미정 |
| REF-094 | Meituan, DDD in practice / case | https://tech.meituan.com/2017/12/22/ddd-in-practice.html | 2026-11-02 | 비즈니스 개념, 기능 경계, 응집 컨텍스트, 컨텍스트 간 관계 | ✓ 복권 플랫폼 DDD 맥락; ATLAS 모듈 구성/성능 근거 0 |
| REF-095 | 少个分号, ArchUnit / blog | https://shaogefenhao.com/posts/architecture/arch-unit.html | 2026-11-02 | 기능별 모듈/내부 계층 분리, 복잡도별 구조 선택, 경계 검사 | 검토 한계: 개인 경험; 제안 계층/ArchUnit 도입의 ATLAS 일반화 0 |
| REF-096 | Tiktuzki, Payment State & Idempotency / blog | https://www.tiktuzki.com/docs/production-patterns/payment-state-and-idempotency | 2026-11-02 | 결제 대기, 미확정 상태, 시도 idempotency, 공급자 상태 매핑 | 검토 한계: 개인 설계 글; 업계 표준/ATLAS 결제 상태 계약 입증 0 |
| REF-097 | Spring Data JPA, Repository Interfaces / doc | https://docs.spring.io/spring-data/jpa/reference/repositories/definition.html | 2026-11-02 | `JpaRepository` CRUD 제공 계약 | ✓ 공식 API 문서; JPA 채택의 성능 향상 증명 0 |
| REF-098 | ArchUnit 1.5.1, User Guide / doc | https://www.archunit.org/userguide/html/000_Index.html | 2026-11-02 | 패키지 메타데이터 없는 의존성 규칙 명시 검사 | ✓ 공식 도구 안내; ATLAS 규칙만 강제, 경계 타당성 보장 0 |
| REF-099 | Google Testing, Avoid Mocks / guidance | https://testing.googleblog.com/2024/02/increase-test-fidelity-by-avoiding-mocks.html | 2026-11-03 | 테스트 대역과 운영 동작 차이, 충실도 중시 시 실제 의존성 | 검토 한계: 실무 지침; mock 전면 금지/테스트 수 공식 0 |
| REF-101 | Alibaba, Redis Snap-Up System / article | https://www.alibabacloud.com/blog/597858 | 2026-11-03 | 주문/결제 시점 재고 차감과 선차감 후 timeout 해제 절충 | 검토 한계: Redis 구버전 아키텍처; 생명주기 절충만 참고, Redis/규모/구현 적용 0 |
| REF-102 | Meituan, Distributed Queue Programming / article | https://tech.meituan.com/2016/07/29/distributed-queue-based-programming.html | 2026-11-03 | 대기열 모델 절충, producer/소비자 분리, 순차 처리 | 검토 한계: 2016 Meituan 여러 분야 사례; ATLAS 공정성/K 정책 미정 |
| REF-104 | PostgreSQL 18, UUID Functions / doc | https://www.postgresql.org/docs/18/functions-uuid.html | 2026-11-03 | UUIDv7 시간순, PostgreSQL 18의 `uuidv7()` 제공 | ✓ 함수 계약; ATLAS 성능 결과 0 |
| REF-105 | Hibernate ORM 7.4, `UuidVersion7Strategy` | https://docs.hibernate.org/orm/7.4/javadocs/org/hibernate/id/uuid/UuidVersion7Strategy.html | 2026-11-03 | UUIDv7 생성 전략, `VERSION_7` generator의 incubating 표시 | ✓ API 사용 가능 여부; 생성기 안정성/성능 증명 0 |
| REF-106 | Atkinson, Avoid UUIDv4 Primary Keys / analysis | https://andyatkinson.com/avoid-uuid-version-4-primary-keys | 2025-07-02 | PostgreSQL UUIDv4/v7 인덱스 지역성, 페이지 밀도 비교 | 검토 한계: 다른 부하 실무자 측정; ATLAS 결과 이전 0 |
| REF-107 | Snowflake, Postgres Primary Key / blog | https://www.snowflake.com/en/developers/blog/postgres-primary-keys/ | 2026-09-17 | UUIDv7 타임스탬프 노출과 BIGINT/UUID 크기 절충 | 검토 한계: 설계 지침; ATLAS 벤치마크 0 |
| REF-108 | Meituan, Order DB Sharding / case | https://tech.meituan.com/2016/11/18/dianping-order-db-sharding.html | 2026-11-04 | 측정 병목 한정 분할 검토, 분할 키, 조회 제한, 이관 대사 비용 | 검토 한계: 2016 MySQL 사례; PostgreSQL 기준 0; 규모/분할 수/구조 복제 0 |
| REF-109 | Ordering.co, Reorder option / doc | https://docs.ordering.co/docs/products/customer-app/orders-support/reorder | 2026-11-04 | Reorder의 과거 주문 재현 보장 0, Cart 충돌의 고객 선택 요건 | 검토 한계: Vendor workflow; 보편 Cart merge 정책 0 |
| REF-110 | Shopify, Canceling orders / doc | https://help.shopify.com/en/manual/fulfillment/managing-orders/canceling-orders.md | 2026-11-04 | Inventory restock은 Cart 복원과 분리된 취소 옵션 | ✓ Shopify admin 동작; cross-platform 규칙 0 |
| REF-111 | Optimizely, Revert cart to saved order / doc | https://support.optimizely.com/hc/en-us/articles/4413199851533-Revert-a-cart-to-a-saved-order | 2026-11-04 | Saved-order restore의 명시적 Cart action | 검토 한계: B2B 제품 workflow; 보편 기본값 0 |
| REF-112 | Meituan, Waimai order center / article | https://tech.meituan.com/2016/09/09/mt-waimai-order-evolution.html | 2026-11-04 | 결제 뒤 판매자 처리, 배송, 수령, 사후 처리 흐름 | 검토 한계: 2016 음식 배달 사례; 업무 순서만 참고, 아키텍처/SLO/용량 일반화 0 |
| REF-113 | Shopify, Fulfilling own orders / doc | https://help.shopify.com/en/manual/fulfillment/fulfilling-orders/single-fulfillment | 2026-11-04 | fulfillment 상태, carrier tracking, multiple fulfillment 비교 | 검토 한계: Shopify 정책 미채택; ATLAS는 주문당 단일 shipment와 수동 local delivery |
| REF-114 | Meituan, Multi-business Ranking / article | https://tech.meituan.com/2021/11/19/Exploration-and-Practice-of-Multi-business-Commodities-Ranking-in-Meituan-Search.html | 2026-11-04 | 다중 업무별 상품 relevance ranking의 별도 모델링 과제 | 검토 한계: 검색 순위 사례; 목록 정렬/검색/merchandising 정책 근거 0 |
| REF-115 | Stripe, List pagination / doc | https://docs.stripe.com/api/pagination | 2026-11-05 | Cursor pagination contract, list limit 기본 10/최대 100 | ✓ Stripe `v1` API precedent; ATLAS 용량/지연 근거 0 |
| REF-116 | Meituan, Trade System Design / article | https://tech.meituan.com/2024/05/09/DDD-Practice-Trading-System.html | 2026-11-06 | Marketplace trade lifecycle과 business boundary 비교 | 검토 한계: 사례 한정; ATLAS 용량 근거 0 |
| REF-117 | Shopify, Deconstructing the Monolith / article | https://shopify.engineering/shopify-monolith | 2026-11-06 | Modular monolith와 팀 책임 경계 사례 | 검토 한계: Shopify 규모/팀/기술 구성의 ATLAS 용량/배포 판단 일반화 0 |
| REF-118 | Alibaba, 物流发货 API / doc | https://open.taobao.com/doc.htm?docId=101128&docType=1 | 2026-11-07 | Order-level과 split-shipment API contract 비교 | 검토 한계: Alibaba API; provider/delivery/scale 미채택 |
| REF-119 | Meituan, Food Name Standardization / article | https://tech.meituan.com/2021/05/27/Food-Name-Standardization.html | 2026-11-07 | Merchant product-name variance와 category granularity 과제 | 검토 한계: Food NLP/CV 사례; pipeline/scale은 ATLAS 요구 0 |
| REF-120 | Shopify, Product Classification / article | https://shopify.engineering/evolution-product-classification | 2026-11-07 | Central Product Taxonomy와 category별 classification evolution | 검토 한계: 대규모 VLM 사례; 규모/기술 미채택 |
| REF-121 | Meituan, Travel Settlement Platform / article | https://tech.meituan.com/2018/01/15/high-performance-platform-design.html | 2026-11-07 | Seller settlement statement와 posting/reconciliation 업무 흐름 | 검토 한계: 2018 여행 플랫폼 사례; broker/분산 구조/규모/성능 미적용 |
| REF-122 | Shopify, Product status / doc | https://help.shopify.com/en/manual/products/product-status | 2026-11-08 | Product 전역 판매 상태와 sales-channel availability 분리 | 검토 한계: Shopify 고유 정책; 개념 구분만 참고, 상태 종류/채널 정책 미도입 |
| REF-123 | PayPal, Balance Reconciliation report / doc | https://developer.paypal.com/reports/balance | 2026-11-15 | CSV, RH/RD/RF, header field, transaction ID, gross/fee/net | ✓ Report contract; Record ID는 transaction 식별자, capture 동등성 0 |
| REF-124 | PayPal, Sample Balance Report / CSV | https://www.paypalobjects.com/ppdevdocs/Sample-Balance%20Report-CCOP.csv | 2026-11-15 | field 순서, gross/fee/net column, row 종류, negative amount | ✓ layout/row 종류만; EXP-103의 39 row 확인, ID mapping은 LG-1 |
| REF-125 | PayPal, Package tracking / Orders v2 | https://developer.paypal.com/api/orders-v2/track-orders/use/ | 2026-11-16 | top-level order ID와 nested `purchase_units[].payments.captures[].id` 분리, `capture_id` 사용 | ✓ Order ID와 capture ID 구분; Balance `Record ID` crosswalk 미확립 |
| REF-126 | PayPal, Refund details / Payments v2 | https://developer.paypal.com/api/payments/v2/refunds-get | 2026-11-16 | `refund_id` path의 PayPal 생성 refund 식별자와 details 조회 | ✓ refund ID 의미 정의; Balance `Record ID` 동등성 미확립 |
| REF-127 | Google SRE, Handling Overload / book | https://sre.google/sre-book/handling-overload | 2026-12-05 | 과부하 응답, retry budget, client-side throttling | ✓ SRE 원칙; ATLAS retry budget 수치·구현 검증 0건 |
| REF-128 | Google SRE, Addressing Cascading Failures / book | https://sre.google/sre-book/addressing-cascading-failures | 2026-12-05 | 재시도 증폭, timeout, 연쇄 장애 차단 | ✓ 원칙; ATLAS 외부 호출 재시도 계약 별도 |
| REF-129 | Google SRE, Service Best Practices / book | https://sre.google/sre-book/service-best-practices | 2026-12-05 | N+2 프로비저닝, 계획·비계획 장애 동시 대응 | ✓ 원칙; ATLAS T1–T3 운영 검증 0 |
| REF-130 | AWS Builders' Library, Timeouts, retries, and backoff with jitter | https://aws.amazon.com/builders-library/timeouts-retries-and-backoff-with-jitter/ | 2026-12-05 | full jitter, idempotent retry, 시도 상한 | ✓ 패턴; ATLAS webhook jitter 0 |
| REF-131 | AWS Builders' Library, Using load shedding to avoid overload | https://aws.amazon.com/builders-library/using-load-shedding-to-avoid-overload | 2026-12-05 | 초기 거절, 우선순위, 수용 작업 완료 | ✓ 적용(ADR-0157); route priority와 adaptive concurrency |
| REF-132 | AWS Builders' Library, Static stability using Availability Zones | https://aws.amazon.com/builders-library/static-stability-using-availability-zones | 2026-12-05 | 장애 전 정적 예비 용량, failover 경로 | ✓ 원칙; ATLAS 단일 PG·AZ 검증 0 |
| REF-133 | Dean·Barroso, The Tail at Scale / CACM | https://research.google/pubs/the-tail-at-scale/ | 2026-12-05 | tail-tolerant, hedged request, fan-out tail | ✓ 원칙; ATLAS read hedging 미적용 |
| REF-134 | Stripe, Webhook best practices / doc | https://docs.stripe.com/webhooks/best-practices | 2026-12-05 | signature 검증, idempotent receiver, retry contract | ✓ 원칙; ATLAS reservation webhook 서명 0 |
| REF-135 | GitHub, Handling webhook deliveries / doc | https://docs.github.com/en/webhooks/using-webhooks/handling-webhook-deliveries | 2026-12-05 | 2xx 10초 deadline, delivery 실패 처리 | ✓ 수신 deadline 사례; ATLAS read timeout 3초 |
| REF-136 | Netflix, Performance Under Load / engineering | https://netflixtechblog.com/performance-under-load-3e6fa9a60581 | 2026-12-05 | adaptive concurrency limit, Little's Law 기반 동시성 | ✓ 패턴; ATLAS bulkhead는 정적·opt-in |
| REF-137 | Confluent, Monitor Consumer Lag / doc | https://docs.confluent.io/platform/current/monitor/monitor-consumer-lag.html | 2026-12-05 | consumer lag = production-consumption 지연 | ✓ 정의; ATLAS Kafka relay는 lag SLO 미정 |
| REF-138 | PostgreSQL wiki, Number Of Database Connections / doc | https://wiki.postgresql.org/wiki/Number_Of_Database_Connections | 2026-12-05 | 연결 수보다 동시 작업·pool 크기 조정 | ✓ 원칙; ATLAS max_connections 실측은 환경별 |
| REF-139 | Netflix, Service-Level Prioritized Load Shedding / engineering | https://netflixtechblog.com/enhancing-netflix-reliability-with-service-level-prioritized-load-shedding-e735e6ce8f7d | 2026-12-05 | 사용자 요청·백그라운드 우선순위별 shed | ✓ 적용(ADR-0157); priority별 shed |
| REF-140 | Shopify, BFCM readiness / engineering | https://shopify.engineering/bfcm-readiness-2025 | 2026-12-05 | 피크 전 load test, game day, 병목 제거 | ✓ 사례; ATLAS 단일 회차 반복 부족 |
| REF-141 | Microsoft Azure Architecture Center, Event-Driven Architecture Style / doc | https://learn.microsoft.com/en-us/azure/architecture/guide/architecture-styles/event-driven | 2026-12-15 | 단순 request-response와 강한 일관성 요구에서 EDA 부적합, 소비자 분리와 observability, testing 비용 | ✓ 공식 아키텍처 지침; ATLAS 처리량 수치 대체 0 |
| REF-142 | AWS Prescriptive Guidance, Transactional outbox pattern / doc | https://docs.aws.amazon.com/prescriptive-guidance/latest/cloud-design-patterns/transactional-outbox.html | 2026-12-15 | dual write 불일치, 중복 메시지 idempotency, rollback 시 이벤트 미발행, 서비스 간 saga | ✓ 패턴 설명; AWS 서비스 예시와 ATLAS 구현 별개 |
| REF-143 | Zapier, Lessons from using the outbox pattern at scale / blog | https://zapier.com/blog/lessons-from-using-outbox-pattern-at-scale | 2026-12-15 | Kafka 장애 중 이벤트 수용, SQLite 50 shard, 피크 약 15,000 events/s, StatefulSet, EBS, VACUUM 비용, S3/SQS fallback | ✓ 엔지니어링 사례; Zapier 환경 수치의 ATLAS 이식 0 |
| REF-144 | DoorDash, How DoorDash transitioned from a code monolith to microservices / blog | https://doordash.engineering/2020/12/02/how-doordash-transitioned-from-a-monolith-to-microservices | 2026-12-15 | 2018년 신뢰성 문제, 2019년 성장 뒤 모놀리스 결합, 테스트 대기, 배포 취약성, 2019년 말 기능 동결, 도메인 격리 | 검토 한계: 배달 도메인 정성 사례, ATLAS 처리량 수치 0 |
| REF-145 | Modern Treasury, Behind the Scenes: How We Built Ledgers for High Throughput / blog | https://www.moderntreasury.com/journal/behind-the-scenes-how-we-built-ledgers-for-high-throughput | 2026-12-15 | 1,200 transactions(4,800 entries)/s 쓰기, 3,600 reads/s, p90 쓰기 297ms와 읽기 89ms, 동기 응답 요구 | 검토 한계: 벤더 부하 시험, ATLAS 단일 PostgreSQL·workload와 차이 |
| REF-146 | RudderStack, Lessons from scaling PostgreSQL queues to 100k events per second / blog | https://www.rudderstack.com/blog/scaling-postgres-queue | 2026-12-15 | dataset 상한 100,000행, 100,000 jobs×10 retries×2=2,000,000행 bloat, 물리 쓰기 약 3배 증폭, PostgreSQL 큐 유지 | 검토 한계: RudderStack 환경 수치, ATLAS 재현 0 |
| REF-147 | Spring Framework, Programmatic Transaction Management / doc | https://docs.spring.io/spring-framework/reference/data-access/transaction/programmatic.html | 2026-12-15 | TransactionTemplate callback으로 transaction 자원 획득과 정리를 분리, imperative 흐름 권장 | ✓ 공식 문서; ATLAS 직접 측정 대체 0 |
| REF-148 | HikariCP, README / doc | https://github.com/brettwooldridge/HikariCP | 2026-12-15 | pool maximum 도달과 유휴 연결 부재 시 getConnection이 connectionTimeout까지 대기 | ✓ 공식 문서; ATLAS pool 값은 실험 조건 |
| REF-149 | Prometheus, Alerting rules / doc | https://prometheus.io/docs/prometheus/latest/configuration/alerting_rules/ | 2026-12-15 | for는 조건 active 뒤 firing까지 대기, keep_firing_for는 flapping과 false resolution 방지 | ✓ 공식 문서; ATLAS 임계값 실증 대체 0 |
| REF-150 | Micrometer, Gauges / doc | https://docs.micrometer.io/micrometer/reference/concepts/gauges.html | 2026-12-15 | gauge는 publish 시점 instantaneous value 전송, 이름·tag 조합당 meter 하나 | ✓ 공식 문서; ATLAS query 비용 측정 별도 |
| REF-151 | PostgreSQL, CREATE DATABASE / doc | https://www.postgresql.org/docs/current/sql-createdatabase.html | 2026-12-15 | `TEMPLATE`로 database 복제, 복제 중 template DB 다른 세션 연결 불가 | ✓ 공식 문서; ATLAS template 복제 실험은 EXP-203 |
| REF-152 | Spring Framework, Context Caching / doc | https://docs.spring.io/spring-framework/reference/testing/testcontext-framework/ctx-management/caching.html | 2026-12-15 | 컨텍스트 캐시 키에 dynamic property source 포함, fork 시 static cache 초기화 | ✓ 공식 문서; ATLAS context 재사용은 실험 결과 한정 |
| REF-153 | Testcontainers, Manual container lifecycle control / doc | https://java.testcontainers.org/test_framework_integration/manual_lifecycle_control/ | 2026-12-15 | 여러 클래스 공유 singleton container는 extension 미지원, static 초기화 패턴 사용 | ✓ 공식 문서; ATLAS SharedPostgresContainer 구현 근거 |
| REF-154 | Stripe, Ledger: Stripe’s system for tracking and validating money movement / blog | https://stripe.com/blog/ledger-stripe-system-for-tracking-and-validating-money-movement | 2026-12-16 | 불변 event, double-entry bookkeeping, 잔액·외부 보고 대조 | ✓ 공식 블로그; Stripe 인프라·규모의 ATLAS 이식 0 |
| REF-155 | Monzo, Processing payments safely at scale / blog | https://monzo.com/blog/2022/02/08/processing-payments-safely-at-scale | 2026-12-16 | payment lifecycle coherence check, reconciliation, monitoring·alerting 병행 | ✓ 공식 블로그; Monzo silo·infra의 ATLAS 이식 0 |
| REF-157 | Stripe, Risk and liability management with Connect / docs | https://docs.stripe.com/connect/risk-management | 2026-12-16 | refund·chargeback negative balance, 책임 분리, 자동 출금·platform reserve 상계 | ✓ 공식 문서; Stripe Connect 정책의 ATLAS 이식 0 |
| REF-158 | Stripe, Balances / docs | https://docs.stripe.com/connect/account-balances | 2026-12-16 | available·pending 잔액 구분과 지급·환불 반영 시점 | ✓ 공식 문서; ATLAS payout 계산은 자체 구현 |
| REF-159 | Stripe, Refunds / docs | https://docs.stripe.com/refunds | 2026-12-16 | 환불 수수료·부분 환불·플랫폼/판매자 부담 | ✓ 공식 문서; Stripe 수수료 정책의 ATLAS 이식 0 |
| REF-160 | Stripe, Funds segregation for separate charges and transfers / docs | https://docs.stripe.com/connect/funds-segregation | 2026-12-16 | separate charges and transfers 지정 자금 추적·할당 | ✓ 공식 문서; ATLAS는 규제 자금 분리 범위 밖 |
| REF-161 | Google Ads API, Conversion adjustments / docs | https://developers.google.com/google-ads/api/docs/conversions/upload-adjustments | 2026-12-16 | 기존 전환을 수정하지 않는 restatement·retraction adjustment | ✓ 공식 문서; ATLAS 광고 전환 보정은 설계 후보 |
| REF-162 | SeatGeek, The Transactional Outbox Pattern / engineering | https://chairnerd.seatgeek.com/transactional-outbox-pattern/ | 2026-12-16 | 단일 outbox table 병목·lock, 별도 cleanup, Schema Registry와 CI schema 검증, WAL 직접 쓰기 대안 | 검토 한계: SeatGeek 규모·Kafka Connect 환경; ATLAS 수치 이식 0 |
| REF-163 | Decodable, Revisiting the Outbox Pattern / blog | https://www.decodable.co/blog/revisiting-the-outbox-pattern | 2026-12-16 | polling은 동시 transaction commit 순서를 보장 못 함, housekeeping, backfill 동시 쓰기, idempotency journal 한계 | 검토 한계: 아키텍처 설명; ATLAS polling 실측 대체 0 |
| REF-164 | Event-Driven.io, Postgres sequences issues / blog | https://event-driven.io/en/ordering_in_postgres_outbox | 2026-12-16 | sequence는 commit 전 발급되어 gap·역전, xid8과 pg_snapshot_xmin visible horizon | 검토 한계: Postgres polling 패턴; ATLAS 기존 cursor 설계 확인 |
| REF-165 | Factor House, Kafka dead letter queue patterns/pitfalls / article | https://factorhouse.io/articles/dead-letter-queues-kafka/ | 2026-12-16 | retry-topic+DLQ, DLQ partition/key 보존, replay order loss·blind replay, oldest age 모니터링 | 검토 한계: 벤더 가이드; ATLAS DLQ 트래픽 실측 0 |
| REF-166 | Uber Engineering, Reliable Reprocessing and DLQ / blog | https://www.uber.com/blog/reliable-reprocessing/ | 2026-12-16 | retry queue 계층, blocking retry가 batch를 막는 문제, conclusive outcome 뒤 offset commit, retry delay | 검토 한계: Uber Insurance 사례; ATLAS retry-topic 미구현 |
| REF-167 | Grab Engineering, Kafka stream contracts / blog | https://engineering.grab.com/real-time-data-quality-monitoring | 2026-12-16 | syntactic·semantic contract, rogue producer, poison data 가시성·alert | 검토 한계: Grab Coban/Flink 환경; ATLAS 계약 시험에만 적용 |
| REF-168 | HiZidan, Kafka rebalance safety for stateful workers / blog | https://hizidan.com/blog/kafka-consumer-rebalance-safety-for-stateful-workers | 2026-12-16 | rebalance 중 중복·순서·side effect, durable commit·checkpoint·ownership epoch | 검토 한계: 플랫폼 독립 지침; ATLAS epoch fencing 미도입 |
| REF-169 | AWS Builders' Library, Workload isolation using shuffle-sharding / article | https://aws.amazon.com/builders-library/workload-isolation-using-shuffle-sharding | 2026-12-16 | 전용 virtual shard 조합으로 장애·과부하 blast radius 축소, 순수 sharding보다 격리 효과 | 검토 한계: Route 53/DNS 사례; ATLAS hot tenant 격리 미적용, 후속 후보 |
| REF-170 | AWS Builders' Library, Avoiding insurmountable queue backlogs / article | https://aws.amazon.com/builders-library/avoiding-insurmountable-queue-backlogs | 2026-12-16 | backlog는 지연을 누적해 복구 불가능해지며 age·first-attempt·backpressure·우선순위·DLQ 관측 필요 | 검토 한계: AWS 서비스 사례; ATLAS queue age 운영 실측 0 |
| REF-171 | Google SRE, Distributed Periodic Scheduling with Cron / book | https://sre.google/sre-book/distributed-periodic-scheduling/ | 2026-12-16 | 분산 periodic job의 ownership·failover·partial launch·idempotency·Paxos 상태 | 검토 한계: Google Cron/Paxos 구현; ATLAS는 DB lease/fencing으로 단순화 |
| REF-172 | Meta Engineering, Scaling services with Shard Manager / blog | https://engineering.fb.com/2020/08/24/production-engineering/scaling-services-with-shard-manager | 2026-12-16 | stateless web과 stateful shard의 소유권·failover·load balancing·shard scaling | 검토 한계: Meta Shard Manager 규모; ATLAS 전용 shard manager 미도입 |
| REF-173 | G마켓 기술블로그, 지마켓 대기열 시스템 파헤치기 / blog | https://dev.gmarket.com/46 | 2026-12-16 | 이벤트·인기 있는 상품에 순간 트래픽 집중, 대기열로 유입 제어, 대기 순번·모니터링 | 검토 한계: G마켓 Redcarpet 사례; ATLAS `인기 상품` 용어와 대기열 UX 설명 근거 |
| REF-174 | Johny Cho (Kurly), 트래픽이 100배 급증하는 0.1%만 따로 처리하기 / blog | https://johnycho.dev/blog/hotspot-traffic-isolation | 2026-12-16 | 특정 대상(핫스팟)의 급증 트래픽을 감지·스로틀링·격리하고 전체 확장과 구분 | 검토 한계: LINE 오픈챗 사례 재정리; ATLAS 기준 수치로 이식하지 않고 용어·개념 대조에만 사용 |

- REF-030~086과 REF-087/089/092/094~100/101~103 등록
- REF-104~126 등록

- PayPal API, 지역, 계정, 자금 흐름은 구현 시점 공식 문서 확인
- Authorization 유효·honor 기간은 결제 공급자 정책, ATLAS inventory TTL과 별개
- Webhook 재전송 기간도 구매자 결제 단계 TTL, API 기한과 별개

## 관련 문서

- [외부 용량·과부하 기준 검토](../02-decisions/external-capacity-review.md): REF-127~REF-135 적용과 8개 격차

- [ADR-0001](../02-decisions/adr/ADR-0001-architecture-style.md): D-037 REF-023/050~052; D-038/D-039 REF-050/053~058
- [ADR-0001](../02-decisions/adr/ADR-0001-architecture-style.md): D-040/D-041 REF-059~067; D-043 REF-068; Issue #75 REF-053~055/069~073
- [ADR-0002](../02-decisions/adr/ADR-0002-runtime-technology-review.md): REF-059~086 기술 선택 자료 비교, 자료별 적용 한계 유지
- [EXP-014](../03-experiments/EXP-014-id-strategy-comparison.md), [ADR-0007](../02-decisions/adr/ADR-0007-uuidv7-identifiers.md): REF-104/105 UUIDv7 API 계약, REF-106 다른 부하 실측, REF-107 key 크기/public ID 절충
  - 외부 측정의 ATLAS 재현 0; ATLAS 실측 근거는 EXP-014
- [요구사항과 미결정 범위](../01-requirements/requirements-index.md#project-context-and-scope): 합성 시나리오만; 실제 결제, 보안, 배포, 운영 성능 미승인
- [Seller-SKU 결정](../02-decisions/adr/ADR-0005-seller-sku-inventory-global-admission.md): D-049는 REF-023 재고 사례, REF-101 판매 집중 재고 처리, REF-102/103 대기열 순서·처리량 절충 참고
  - 전역 FIFO/K는 외부 권고 아닌 소유자 결정
- [ADR-0008](../02-decisions/adr/ADR-0008-catalog-cart-order-boundaries.md): D-063은 REF-109~111 Reorder/cancel 사례 비교
  - automatic Cart restore 대신 explicit Reorder와 Cart 충돌 확인 선택
  - 사례 자료는 보편 규칙 0
- [ADR-0010](../02-decisions/adr/ADR-0010-order-fulfillment-lifecycle.md): REF-112 결제 후 주문 여정, REF-113 vendor-specific fulfillment 수명주기
  - 단일 PAID Order당 fulfillment는 D-065 결정
- [ADR-0011](../02-decisions/adr/ADR-0011-gross-capture-settlement-ledger.md): D-066 gross capture 이중기입 owner decision; REF-027 PostgreSQL 재시도/멱등 패턴 참고, 회계 모델 근거 0
- [ADR-0012](../02-decisions/adr/ADR-0012-catalog-listing-order.md): REF-114 다중 업무형 상품 relevance ranking 사례; ID 정렬 정당화 일반 규칙 0
  - D-067은 기존 query 응답 재현성만 규정
- [ADR-0013](../02-decisions/adr/ADR-0013-pre-shipment-refund-recording.md): D-068 OrderItem 환불 eligibility, snapshot 금액, 재고 복원, ledger reversal 결정
  - PayPal provider call/결과 확인은 [D-081](decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md) 기준
- [ADR-0012](../02-decisions/adr/ADR-0012-catalog-listing-order.md): REF-115 `limit=10` 기본/`100` 상한 API 계약 사례; ATLAS 성능/용량 근거 0
- [ADR-0014](../02-decisions/adr/ADR-0014-seller-inventory-capacity-adjustment.md): D-069 재고 capacity 조정, audit, idempotency 소유자 정책
- [ADR-0015 초기 결제 progression](../02-decisions/adr/ADR-0015-initial-payment-progression.md): D-070 초기 provider operation state/idempotency 기록; 현재 contract는 [D-081](decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md) 대체
- [ADR-0016](../02-decisions/adr/ADR-0016-buyer-wide-cart-multi-seller-checkout.md): REF-116 business boundary 비교, REF-117 modular monolith 비교; 기술/규모 복사 0
- [ADR-0018](../02-decisions/adr/ADR-0018-seller-order-shipments.md): REF-112 Meituan 주문 여정, REF-118 전체/분할 출고 contract 비교
  - Shipment/refund 경계는 소유자 결정; 외부 사례 업무/규모/성능 일반화 0
- [ADR-0019](../02-decisions/adr/ADR-0019-seller-product-categories.md): REF-119/120 상품명 편차, taxonomy evolution 사례
  - Seller-owned category, flat scope, PostgreSQL filtering은 D-074 결정
  - 외부 pipeline/scale 복사 0
- [ADR-0020](../02-decisions/adr/ADR-0020-seller-settlement-statement.md): REF-121 Seller 명세/대사 업무 흐름 비교
  - 내부 ledger view, signed allocation, 기간 cursor는 D-075 결정; 외부 플랫폼 규모/아키텍처 미도입
- [ADR-0021](../02-decisions/adr/ADR-0021-product-orderability-lifecycle.md): REF-122 전역 Product status와 sales-channel availability 분리 Shopify 동작 비교
  - ATLAS 두 구매 channel/상태 정책의 보편 사례 일반화 0
- [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md): REF-123/124 Balance report schema/amount/identifier contract
  - REF-125 Orders v2 capture ID 구분, REF-126 Refund API ID 의미
  - 공개 자료는 보편 Balance Record ID crosswalk/merchant entitlement 보증 0
  - ID 교차 검증은 [EXP-103](../03-experiments/EXP-103-balance-report-id-crosswalk-real-sandbox.md); 실제 보고서 확인은 Live gate LG-1([ADR-0095](../02-decisions/adr/ADR-0095-balance-report-id-crosswalk-evidence-and-live-gate.md))

## 검증 상태

- `측정`: REF 항목의 직접 열람과 인용 문장 추출
- `계산`: 공개 문서와 ATLAS 결정의 대응 관계 정리
- `설계상 제외`: 외부 권고의 프로젝트 결정 / 측정 결과 대체(보증 0)
- `운영 게이트`: ATLAS retry budget 수치 / 구현 검증(구현과 부하 시험이 수용 기준)

- [ADR-0179](../02-decisions/adr/ADR-0179-eda-transition-preconditions-and-evidence.md): REF-141~146 EDA 전환 5W1H 외부 근거
- [ADR-0180](../02-decisions/adr/ADR-0180-external-io-transaction-boundary.md): REF-147/148 transaction 경계와 Hikari pool 대기
- [ADR-0181](../02-decisions/adr/ADR-0181-event-boundary-backlog-inbox-observability.md): REF-149/150 alerting rule과 gauge 동작
- [ADR-0182](../02-decisions/adr/ADR-0182-shared-test-postgres-container.md): REF-151~153 template database, test context cache, singleton container
- [결제·정산·광고 정합성 설계 검토](../02-decisions/transaction-integrity-design.md): REF-154, REF-155, REF-157~161 결제·정산·광고 전환 외부 사례 대조
