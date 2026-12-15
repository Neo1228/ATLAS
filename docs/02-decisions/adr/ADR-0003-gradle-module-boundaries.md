# ADR-0003: 도메인 모듈과 계층 경계

- 상태: ✓ 확정
- 후속 변경(2026-11-24): 아래의 `ATLAS-<이름>` 디렉터리와 `<이름>-module` project 이름은 [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md)에 따라 소문자 `atlas-<이름>` 하나로 통일. 이 문서는 당시 결정 기록
- 날짜: 2026-11-03
- 담당자: Project Owner
- 관련 결정: [D-037/D-038/D-047/D-050/D-051/D-053/D-054/D-061/D-066](../../00-governance/decision-log.md)

## 배경

- ADR-0001의 Buyer 흐름: Campaign, Admission, Inventory 경계
- 위 흐름에 Order/Checkout, Payment 경계와 단일 배포형 modular monolith 포함
- 기존 코드: 하나의 Gradle project에 결합, build 의존 경계 미보장, 네 도메인 service가 SQL과 row mapping까지 담당
- 사용자 요구: 도메인별 `-module`, 명시적 계층, CQRS와 `internal` package 금지

## 근거와 대안

| 선택 | 절충 |
|---|---|
| 패키지만 분리 | 시작은 단순하나 모듈 간 compile dependency 차단 실패 |
| 도메인별 Gradle module + 단일 실행 module — 선택 | build 의존과 소유권 노출, 모듈 간 API 연결 필요, 운영 배포는 하나 |
| 도메인별 독립 서비스 | 독립 배포·데이터 소유 근거 부재, 네트워크 장애와 분산 transaction 조기 도입 |

## 결정

- ATLAS는 Spring Boot modular monolith
- `:atlas-application`이 다른 Gradle project 조립, 실행
- 후속 결정은 Catalog, Cart, Fulfillment, Settlement와 Account 경계 확장
- Gradle project 추가는 독립 서비스 분리 미해당

| Gradle project path | 소유 책임 |
|---|---|
| `:atlas-application` | Spring Boot 실행, HTTP/controller, 보안, 오류 설정, Flyway |
| `:atlas-account` | Account, Buyer/Seller identity 연결, JWT, refresh session |
| `:atlas-catalog` | Seller, Product/category/SKU, 가격과 판매 channel |
| `:atlas-admission` | FIFO queue, ticket, idempotency, checkout slot, Campaign과 판매 자격(구 `campaign-module`) |
| `:atlas-inventory` | 재고 pool, 예약, location, adjustment, transfer |
| `:atlas-inventory-location` | 별도 프로세스·DB의 location 재고 서비스(ADR-0059) |
| `:atlas-order` | Buyer-wide Cart/CartItem(구 `cart-module`), BuyerCheckout, SellerOrder/OrderItem, 배송, 환불 및 반품 |
| `:atlas-payment` | PayPal provider operation, PaymentAttempt, webhook, recovery |
| `:atlas-settlement` | Capture/refund ledger, Seller allocation과 statement |
| `:atlas-ai` | LLM client, 쇼핑 비서, 반품 검토 구현(ADR-0109) |

- 후속 변경: `cart`는 `order`, `campaign`은 `admission`으로 병합([ADR-0071](ADR-0071-merge-small-campaign-cart-modules.md)). `inventory-location`과 `atlas-ai`는 이후 추가
- Gradle dependency graph는 각 디렉터리의 `build.gradle` 기준
- `ModuleBoundaryTest`가 허용 경계 검증, 모듈 간 호출은 public `.service`와 DTO 계약 사용
- 현재 모듈 개요는 [README](../../../README.md#현재-기능과-모듈) 참고

### 물리 디렉터리 구성

- 10개 Gradle module의 물리 디렉터리는 `ATLAS-<이름>` 형식
- `settings.gradle`이 Gradle project name과 directory 매핑
- Java package와 dependency boundary는 module 내부 계약 따름

| 선택지 | 절충 |
|---|---|
| 기존 `*-module` 디렉터리를 root에 유지 | 설정 단순, Gradle 모듈 이름의 폴더 노출 부재 |
| `modules/<이름>` 하위 그룹화 | root에서 바로 찾기 어려움 |
| `ATLAS-<이름>` 디렉터리를 root에 배치 — 선택 | root에서 여섯 모듈 구분, 기존 Gradle project/task path 유지 |
| Gradle project path도 `ATLAS-<이름>`으로 변경 | dependency와 task references 갱신 필요, 영향 확대 |

- Java package 구조는 D-047/ADR-0003 유지
- 검토 결과 중복, 미사용 근거가 있는 package/class 0건, 삭제 미실시
- [REF-092](../../00-governance/reference-register.md)는 Gradle `projectDir` mapping 기능 근거, 디렉터리 구성의 보편적 best practice 입증 미해당
- 구현, 검증은 [PR #90](https://github.com/Neo1228/ATLAS/pull/90)

### 계층과 데이터 접근

- **공개 API:** `.service`, `.dto.request`, `.dto.response`, `.exception`
- 업무 오류는 모듈별 typed exception 하나와 `Code` enum으로 표현
- **공유 상태:** lifecycle enum은 `.model`에 두고 필요한 cross-module contract에서만 공유
- DB 저장 상태, 단계 enum은 service 계약에서 사용되더라도 `.model` 배치
- Request/response record는 `.dto.request`/`.dto.response` 배치
- service 소비 이유만으로 workflow enum을 `.service`에 배치 금지
- **저장소 계층:** JPA entity는 `.persistence.entity`, repository는 모듈 내부 `.repository`
- 다른 모듈 entity/repository 직접 접근 금지, 연관 관계에는 scalar ID 사용
- **구현 계층:** workflow와 scheduled expiry는 `.service.impl`, provider 구현은 `.provider.*`
- Entity 이름 중복 `Entity` 접미사 금지
- **도메인 명칭:** 책임이 드러나는 용어 사용
- Inventory 일반명 `Pool`은 `InventoryPool`로 구체화
- Java 타입/ID/repository/DTO/service operation만 변경, DB schema와 API 응답 필드는 유지 ([D-053](../../00-governance/decision-log.md))
- **CRUD, schema:** 일반 CRUD는 JPA, schema는 Flyway 소유
- Hibernate는 `ddl-auto=validate`
- **특화 SQL:** PostgreSQL 전용 lock, sequence, guarded update만 `.repository`에서 JDBC/native SQL 담당
- **HTTP:** controller, transport DTO, 설정, 오류 변환은 `atlas-application` 소유
- HTTP/domain request 분리는 입력 모양이나 validation 규칙 차이 시에만 허용
- **Transaction:** 불변조건 기준 경계 설정
- Admission counter+ticket, Inventory pool+reservation은 한 transaction
- PSP 호출은 DB transaction 밖
- **금지 pattern:** CQRS와 CommandBus, handler/mediator, `internal`, `package-info.java` marker
- 새 pattern은 구체 요구와 ADR 승인 대상
- **Test:** consumer-visible behavior, module boundary, state transition
- error contract, concurrency 검증 한정
- PostgreSQL 전용 동작은 PostgreSQL로 검증, wiring/중복 위험 테스트 금지 ([REF-099](../../00-governance/reference-register.md))

## 결과와 한계

- `atlas-application`은 Spring Boot application 조립, 실행
- Gradle dependency graph와 ArchUnit test가 module 방향, public contract 검사
- 현재 module 책임은 [README](../../../README.md#현재-기능과-모듈) 기준
- JPA와 PostgreSQL SQL 범위, 절충은 ADR-0004 기록
- 독립 서비스 추출, 추가 persistence framework는 근거와 사용자 승인 없이 미진행

## 판단 근거

- Google Cloud, [Promote modular design](https://docs.cloud.google.com/architecture/framework/performance-optimization/promote-modular-design): 명확한 경계와 모듈화 비용의 균형 (REF-087)
- Gradle 9.8.2, [Multi-Project Builds](https://docs.gradle.org/9.8.2/userguide/multi_project_builds.html): subproject 의존과 이름 규칙 (REF-092)
- Alibaba COLA 작성자, [The Simplicity of COLA](https://www.alibabacloud.com/blog/the-simplicity-of-cola-an-alibaba-open-source-application-architecture_597234): 불필요한 CommandBus를 줄이고 직접 읽히는 흐름을 선택한 작성자 경험 (REF-089)
- 위 작성자 경험은 보편적 지침이나 ATLAS 선택의 유일한 근거 미해당
- Meituan Engineering, [领域驱动设计在互联网业务开发中的实践](https://tech.meituan.com/2017/12/22/ddd-in-practice.html): 업무 의미에 따른 capability 경계 사례 (REF-094)
- 위 사례는 ATLAS 경계나 성능 입증 미해당
- Spring JDBC와 PostgreSQL 잠금 근거: [REF-056/057/073](../../00-governance/reference-register.md)
- 개인 실무자 참고: [REF-095](../../00-governance/reference-register.md)는 모듈 경계와 내부 계층 별도 검토, 복잡도 맞춤 층 축소 관점
- [REF-096](../../00-governance/reference-register.md)은 결제 pending/unknown에서 같은 attempt 재사용 사례
- 두 자료 모두 업계 표준 증거 미해당
- ArchUnit, [User Guide](https://www.archunit.org/userguide/html/000_Index.html): annotation, package metadata 없이 bytecode package 의존 규칙 검사 (REF-098)
- ArchUnit 규칙은 ATLAS가 명시한 allowlist에만 적용

## 정정

- 정정: 구 Gradle project `:cart-module`, `:campaign-module`는 ADR-0071에서 병합됐
