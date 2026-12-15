# 저장소 작업 지침

## 프로젝트 개요

ATLAS는 **PayPal AI Hackathon** 참가용 이커머스 플랫폼. 상품 탐색부터 장바구니/결제/주문 이행/정산까지 전체 거래 흐름이 대상이며 한정 판매에 국한되지 않음. 기능의 정본은 [요구사항 인덱스](docs/01-requirements/requirements-index.md), 실행 가능한 기능 요약과 흐름은 [README](README.md) 참고

## 아키텍처와 데이터 흐름

- Spring Boot 기반 **modular monolith**. `Atlas-*` 디렉터리별로 도메인 책임을 나누며 애플리케이션은 하나로 실행
- 디렉터리 이름과 Gradle project 이름은 `Atlas-*`로 동일([`settings.gradle`](settings.gradle))
- task 이름은 `:Atlas-application:...` 형식
- 주요 흐름
  - Buyer cart/checkout → admission
  - inventory 예약 → PayPal authorization/capture
  - Seller별 order → shipment/return/refund
  - settlement ledger
- Campaign 참여는 선택 경로
- 세부 흐름은 README의 Mermaid diagram 참고

|모듈 디렉터리|주 책임|
|---|---|
|`Atlas-application/`|Spring Boot 진입점, HTTP API, 보안, 공통 오류, scheduler/migration, load shedding, 선택 Kafka relay/consumer 조립|
|`Atlas-account/`|계정, 인증 세션, 인증 메일 notification outbox|
|`Atlas-catalog/`|Seller, Product, category, SKU, 가격, 판매 가능성, 상품 관련도 검색, 선택 Redis read cache, 선택 검색 read model(별도 JVM·DB는 역할 설정), coupon 자동 promotion|
|`Atlas-admission/`|FIFO queue, ticket, checkout slot, Campaign과 구매 자격|
|`Atlas-inventory/`|재고 pool, reservation, location, transfer|
|`Atlas-inventory-location/`|location별 독립 runtime과 별도 PostgreSQL의 예약, claim, release|
|`Atlas-order/`|Buyer checkout, Seller order, shipment/return/refund, cart, subscription plan, invoice, dunning|
|`Atlas-payment/`|PayPal Sandbox authorization/capture/refund, webhook|
|`Atlas-settlement/`|내부 capture/refund ledger와 Seller statement, payout, 선택 정산 조회 투영|
|`Atlas-ai/`|OpenAI LLM 클라이언트, 대화형 쇼핑 비서, 반품 검토 LLM 구현. 도메인 의존 0건, 기본 꺼짐|
|`Atlas-ad/`|광고주 캠페인, 소재, 일일 예산과 OpenRTB 입찰, 예약, 과금 원장, 광고 이벤트|

이 표는 에이전트 지침에 자동으로 실리는 요약, 설명의 정본은 README [현재 기능과 모듈](README.md#현재-기능과-모듈). 모듈 추가·변경 시 두 표 함께 수정, 아래 계층 규칙과 [패키지 구조와 명명](#패키지-구조와-명명)은 모든 `Atlas-*` 모듈 적용 대상

| 계층 | 책임 | 두지 않을 책임 |
|---|---|---|
| Controller | HTTP binding, validation, response mapping | business logic, persistence |
| Service | use-case orchestration, transaction | HTTP 처리 |
| Repository | persistence | service logic, API response DTO |

계층 간 전달 DTO는 `*Request`/`*Response`로 구분. Persistence record/entity는 API에 노출하지 않으며, 의존성은 constructor DI와 모듈 소유 계약으로 연결

## 주요 디렉터리와 파일

| 경로 | 용도 |
|---|---|
| `Atlas-*/src/main/java/` | 각 모듈의 Java 구현 |
| `Atlas-application/src/main/java/com/atlas/AtlasApplication.java` | Spring Boot 진입점 |
| `Atlas-*/src/test/java/` | JUnit 단위, 통합 테스트 |
| `Atlas-application/src/main/resources/` | `application.yml`, 관측 설정, Flyway migration |
| `config/checkstyle/checkstyle.xml` | Java Checkstyle 규칙 |
| `compose.yaml`, `observability/` | PostgreSQL, 개발용 메일 서버(Mailpit), application, 선택 edge cache, 실험 관측 환경 |
| `load-tests/` | 시나리오별 k6 스크립트 |
| `.local/` | 로컬 산출물 단일 루트(git 제외): `wt/`(worktree), `out/`(측정 원자료), `cache/`(캡처·에셋 캐시), `tmp/`. 경로 정의는 `load-tests/lib/atlas-local.sh`와 `atlas_local.py`, `ATLAS_LOCAL`로 재정의 |
| `docs/00-governance/`, `docs/01-requirements/`, `docs/02-decisions/`, `docs/03-experiments/` | 결정, 요구사항, ADR, 검증 근거의 정본 |
| `docs/operations-guide.md` | README에서 옮긴 기능별 API 동작과 운영 절차 |
| `.github/` | Issue/PR 템플릿과 CI workflow |
| `settings.gradle`, `build.gradle`, `gradlew` | 모듈 mapping, 공통 빌드 설정, Gradle Wrapper |

## 개발 명령

```sh
./gradlew clean check
./gradlew :Atlas-application:bootRun
./gradlew :Atlas-application:bootJar
git ls-files -z -- '*.md' | xargs -0 npx --yes markdownlint-cli2@0.24.0
```

PostgreSQL 통합 테스트는 Docker 사용. 로컬 실행 환경, Sandbox 환경 변수와 `.env.local` 처리 기준은 README 참고. 애플리케이션의 `.env.local` 자동 로드 0건

## Runtime과 도구

- 애플리케이션은 JDK 25와 Gradle Wrapper 사용
- Node.js는 application runtime 제외
- PostgreSQL integration test와 local database는 Docker Compose 사용
- k6는 `load-tests/` 시나리오 실행 전용
- [.env.example](.env.example)을 환경 변수 예시로 사용
- `.env.local` 부재 시에만 복사, 기존 자격 증명 보존, 실행 shell export
- 비밀값 commit/log 금지
- 절차는 [README](README.md#로컬-개발) 참고

## 코드 규칙과 공통 패턴

- JDK 25와 저장소의 Gradle Wrapper, Checkstyle 설정 유지
- 새 runtime/plugin/dependency는 필요성과 대안 확인 후 변경 이유 기록
- Java FQCN 직접 표기 금지
- 필요한 타입은 import, 단순 이름 사용
- 클래스/메서드명은 책임 중심의 짧고 통용되는 용어 사용
- Controller의 business logic, Repository의 service logic, API DTO 배치 0건
- 계층 간 전달 DTO는 `*Request`/`*Response` 구분, persistence record/entity API 노출 0건
- 작은 클래스/단독 패키지의 형식적 추가 0건, 실제 책임 경계 발생 시 분리
- 기존 오류 응답/error code/validation/logging contract 재사용
- 민감값과 credential의 코드, 로그, Issue, PR 기록 0건
- PayPal 통화, 환율 스냅샷, callback URL, UNKNOWN capture 복구의 기준: [ADR-0030](docs/02-decisions/adr/ADR-0030-paypal-currency-boundary.md)
- DB transaction은 필요한 원자성 범위 한정
- Provider network call은 transaction 밖에서 실행
- 저장된 provider amount/currency와 FX 스냅샷 일치 시에만 내부 상태 반영
- HTTP 요청은 현재 동기 흐름 기본 유지
- 비동기 처리/thread pool은 처리 순서, 재시도, 상태 추적의 구체적 요구와 검증 근거가 있을 때만 도입
- 테스트의 동시 실행 코드를 production pattern으로 복사 0건
- 업무 상태는 소유 모듈의 영속화와 명시적 상태 전이로 관리
- 숨은 mutable singleton state 추가 0건
- 락은 보호할 invariant와 재현 가능한 경쟁 조건이 있을 때만 추가
- lock scope/order, transaction boundary, retry, failure recovery의 PostgreSQL 통합 테스트 검증
- DDD, CQRS, hexagonal architecture 등 패턴 전제 0건
- 기존 계층 구조 유지, 구조 변경은 구체적 문제와 근거가 있을 때만 검토

## 패키지 구조와 명명

세부 결정은 [ADR-0069](docs/02-decisions/adr/ADR-0069-layered-naming-and-runtime-configuration.md). 아래 규칙은 `ModuleBoundaryTest`가 강제

- 모든 모듈이 같은 패키지 어휘 사용: `controller`/`dto.request`/`dto.response`/`exception`/`repository`/`service`/`service.impl`/`persistence.entity|projection|state`/`model`(상태 enum)/`config`/`security`/`provider`(외부 연동)/`health`. `domain` 같은 모듈 고유 어휘 금지
- 계층 패키지는 클래스 1개여도 상위 통합 0건
- 모듈마다 같은 자리의 같은 종류 배치로 탐색 비용 감소, 패키지 이름 기반 규칙 적용
- 어휘에 없는 새 패키지는 모든 모듈 적용 가능성 우선 확인
- 모듈 루트(`com.atlas.<module>`)에는 `*Application` 진입점만 배치

|대상|위치와 이름|
|---|---|
|`*Controller`|`controller[.<도메인>]`|
|`*Repository`, `@Repository`|`repository`. `JdbcTemplate`, `EntityManager` 같은 영속 API는 `repository`와 `persistence`에서만 사용|
|`*ServiceImpl`|`service.impl`. 이름은 `<인터페이스>Impl`|
|`*Configuration`|`config`. 보안 필터, 인터셉터, 암호화는 `security`|
|`*Request`, `*Response`|`dto.request`, `dto.response`. `*Page`, `*Summary`, enum은 허용. HTTP 바인딩 전용은 `controller.dto`|
|예외|`exception`|
|DB에서 읽은 값|`persistence.projection`. 저장소 클래스 내 record 선언 0건. 모듈 밖 반출 시 서비스의 응답 DTO 변환|

- 인터페이스와 `*Impl`은 다른 Gradle 모듈 계약에만 사용
- 한 모듈 안의 순수 계산은 구체 클래스 유지
- 같은 필드 복사만 하는 DTO 사본 0건, 소유 모듈 응답 DTO 그대로 사용
- `Helper`/`Util`/`Manager`/`Support`/`Common` 등 뭉뚱그린 이름 금지
- 역할을 이름에 노출
- 40줄 안팎의 package-private 보조 클래스는 모듈별 허용
- DB table 소유권은 `config/module-table-ownership.txt`의 `scope owner table`로 기록하고, 새 table은 migration과 같은 변경에서 manifest를 갱신. `ModularDataOwnershipTest`가 교차 모듈 read/write를 검사
- 공유 시 모듈 간 신규 의존 발생, 두 번째 사본 등장 시 비용 비교
- `Atlas-application`은 진입점, HTTP, 보안, 스케줄러 조립이 책임. 도메인 규칙과 SQL은 도메인 모듈이 소유

## 테스트와 품질 확인

- JUnit Platform과 Spring Boot Test 사용. 단순 로직은 unit test, SQL, transaction, locking 동작은 PostgreSQL integration test로 확인
- `ModuleBoundaryTest`는 ArchUnit으로 계층/모듈 의존 규칙 검증
- PostgreSQL integration test는 Testcontainers, PayPal HTTP test는 MockWebServer 사용
- 테스트는 꼭 필요한 핵심 검증에만 작성
- 새 코드마다 테스트 기계적 증가 0건
- 우선 검증 대상 1: 돈, 재고, 권한, 데이터 정합성 관련 불변식과 재현된 버그 회귀
- 우선 검증 대상 2: 모듈 간 계약, 동시성, 트랜잭션, 복구 경계
- 커버리지 비율 gate 미설정, 임의 기준 주장 0건
- 테스트 미추가 대상: getter, 단순 위임, 매핑, 프레임워크 동작
- 이미 다른 테스트가 같은 불변식을 검증하는 분기, 구현 세부(호출 순서, SQL 문자열, mock 호출 횟수)에 묶인 검증
- 리팩터링은 기존 테스트의 동작 보존 검증 시 테스트 증가 0건, 그대로 통과
- 테스트 하나는 하나의 동작/불변식 검증, 이름에 의미 반영
- 같은 검증의 중복 테스트와 중복 fixture는 통합 또는 삭제
- 동작 변경으로 의미를 잃은 테스트는 수정보다 삭제 여부 우선 판단
- 변경 요약에는 추가/삭제 테스트와 이유 기록
- 성능 변경은 workload/dataset/자원/측정 지표/반복 횟수/제한 기록
- 요청 경로 또는 시스템 부하 측정 실험은 관측 지표와 결과 산출물 함께 보관
- 미실행 테스트/성능 결과의 통과 간주 작성 0건, 실행 명령, 결과, 제한을 Issue/PR에 기록

## 문서와 Git 작업 흐름

- 문서는 한국어 작성; 코드 식별자와 통용 기술 용어는 원문 유지
- GitHub Flavored Markdown/상대 링크/간결한 표/목록/Mermaid 사용
- 복잡한 도메인/상태 전이는 Issue/PR 본문에서 사실, 가정, 대안, 영향 설명
- 문서 링크나 ID만으로 설명 대체 0건
- PR/commit 제목은 `<type>(<scope>): <한국어 요약>` 형식
- Issue 제목은 해당 Issue template의 한국어 분류 사용
- PR checklist와 Issue/추적 ID 표기는 템플릿 및 `.github/workflows/docs-lint.yml` parser 계약 준수
- 관련 Issue와 commit은 하나의 목적에 맞는 PR로 통합
- 독립 목적, 위험, 검증 기준일 때만 분리
- 필수 CI와 추적 링크 확인
- 작업 전 `git status`와 대상 파일 확인, 기존 사용자 변경 보존
- `main` 직접 push 0건
