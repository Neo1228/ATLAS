# ADR-0069: 계층형 이름과 런타임 설정 축소

> 2026-12-15 갱신: 모듈 디렉터리·Gradle project 이름은 [ADR-0178](ADR-0178-module-casing-and-config-cleanup.md)로 `Atlas-*` 통일. Java package `com.atlas.*`와 runtime image/group/thread 이름은 소문자 규칙 유지.


- 상태: Accepted(구현, 검증 완료)
- 날짜: 2026-11-23
- 관련 결정: [ADR-0058](ADR-0058-distributed-fulfillment-stage-one-baseline.md), [ADR-0059](ADR-0059-independent-inventory-location-service.md), [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md)
- 관련 결정: [ADR-0066](ADR-0066-redis-admission-gate.md), [ADR-0067](ADR-0067-event-log-kafka-relay.md)
- 근거 실험: [EXP-053](../../03-experiments/EXP-053-inventory-location-failure-load.md), [EXP-060](../../03-experiments/EXP-060-hot-sku-admission-gate.md), [EXP-062](../../03-experiments/EXP-062-admission-gate-paired-comparison.md), [EXP-063](../../03-experiments/EXP-063-redis-gate-failopen-and-paired-rerun.md)

## 문제

- 새 주문 이행 코드: `OrderInventory`식 모듈·도메인 반복 접두어 증가
- `Coordinator`, `Planner`, `Finalizer`: 저장소 계층 이름과 불일치 클래스명 발생
- 서비스 계약·구현체 패키지 배치, 테스트 위치: 기존 구조와 불일치
- 설정: 세 recovery 워커의 poll 간격·batch 크기 개별 조정, 기본값 중첩 fallback 반복
- 워커별 값 차등 설정 실험: 0건
- 노출 설정 효과: 사용자 관리 항목 증가, 운영 이점 입증 0건
- `origin/main` Java main 클래스 451개 마지막 단어 분류
  - 분포: `Request` 71, `Response` 58, `Repository` 49, `Service` 42
  - 분포: `Controller` 31, `Impl` 22, `Configuration` 12
- Order 모듈: `service` 10개, `service/impl` 10개, `repository` 10개
- Order 모듈 DTO: 요청·응답 패키지 분리
- 신규 코드 방향: 별도 명명 체계 대신 기존 구조 준수

## 대안과 절충

- 기존 이름·배치 유지
  - 장점: 수정 위험 최저
  - 단점: 계층 경계 이름 미노출, 모듈명·도메인명 반복
- 전 구체 클래스 인터페이스 + 새 adapter 계층
  - 장점: 형식 균일
  - 단점: 단일 구현 계산 정책까지 추상화, 코드·탐색 비용 증가
- 기존 패키지 규약 준수 + 실제 호출 경계 인터페이스
  - 선택 근거: 단일 구현 순수 계산 로직은 구체 정책 클래스 유지

## 결정

- Controller: `application/controller/order`
- 서비스 계약: `order/service`
- 구현체: `order/service/impl`
- 저장소: `order/repository`
- 요청 DTO: `order/dto/request`, 응답 DTO: `order/dto/response`
- 접두어: 재고 위치 모듈 이름 충돌 시에만 `LocationReservation...` 사용
- `OrderInventory...`식 모듈·도메인 반복 접두어: 제거
- 인터페이스 분리 대상: 예약, 재입고, checkout 확정, 이벤트 서비스(Controller·워커 사용)
- 인터페이스 분리 대상: location client, stock admission, event publisher(구현 전략 복수)
- 예외: I/O 없는 단일 allocation 계산은 `CartCheckoutServiceImpl.AllocationPolicy` 유지, 인터페이스 추가 0건
- Spring 빈 조립·조건부 활성화: `order/config` 담당, 구현 클래스의 설정 책임 배제
- 이벤트 projection: DB read `ReservationEvent`는 `order/persistence/projection` 유지
- 서비스 경계: `ReservationWorkflowResponse` DTO만 노출, 구현체에서 projection-DTO 변환
- HTTP/Kafka 구현: `application/service/impl`
- relay 워커: `application/service`, controller: `application/controller/order`
- 외부 계약 유지: HTTP 경로, DB 테이블, 열
- 외부 계약 유지: migration 이력, metric 이름, 외부 property 이름
- recovery 워커 설정: 개별 poll 및 batch, 중첩 fallback을 공용 poll 간격과 batch 크기로 통합
  - 근거: 워커별 설정 차이 뒷받침 실험 0건
  - 유지: 공용 값의 운영 부하 기반 조정 가능성
- 설정 유지 대상: 비밀값, 배포별 주소, 기능 플래그
- 설정 유지 대상: 실험 변경 요청률, 재고량, gate 방식, timeout
- 설정 제거 배제 대상: 재고 TTL, 멱등성 보존, timeout, lease 등 상태 안전성 영향 항목
  - 근거: 해당 설정의 제거 근거 부재
- 실행 스크립트·결과: Git 제외 로컬 디렉터리
- 추적 대상: 재현 필요 Compose 정의, 관측 도구 코드(`load-tests/`)
- EXP-053: git-ignore 영역 원본만 잔존, 저장소 단독 재현 불가 명시
- 추상과 구체 경계(2026-11-24 추가): 이름 결정 시 질문 2개
  - 질문 1: 기술·공급자 교체 시 이 이름의 수정 대상 여부
  - 질문 2: 설명 대상의 바깥(타 모듈 기대 기능)·안쪽(구현 기술) 구분
  - 계약(interface) 명명: 역할 이름, 기술명 배제(`StockAdmissionControl`, `PaymentProvider`, `LocationClient`)
  - 계약 이름 유지: 기술 교체에도 불변
  - 구현체 명명: 기술 접두어 + 구체 이름
  - 구현체 예: `RedisStockAdmissionControl`, `PrecheckStockAdmissionControl`, `PayPalPaymentProvider`, `HttpLocationClient`
  - 한 계약 구현 2개 이상: 이름만으로 구분
  - 구현 1개: `*Impl`
  - 기술 설정 클래스: 안쪽 이름, 기술 노출(`RedisStockAdmissionControlConfiguration`)
  - 공급자 결합 계약: 공급자 이름이 정확한 이름
  - `PayPalPayoutsProvider`: PayPal 요청 id·USD 전제, `PayoutProvider` 명명은 공급자 교체 가능성 오인 유발
  - 일반화 시점: 공급자 2개 시점, 요청·응답 타입과 함께
  - `Service` 명명: 역할 미표현, 역할 단어 사용(store, client, provider)
  - 역할 단어 예: sender, publisher
  - admission control: 업계 확립 용어, 계약명 `StockAdmissionService`에서 `StockAdmissionControl`로 변경
  - `Gate` 초기 명명: ADR-0066 문서 용어 추종
  - `Gate` 배제 사유: admission control 내 하위 메커니즘(capacity gate) 지칭
  - `Gate` 배제 사유: Fowler Gateway(외부 시스템 접근 래퍼)와 의미 차이
  - 유지 대상: 속성 `admission-gate`, metric `atlas.order.admission.gate`(외부 계약)
  - 인프라 구성 요소: 역할 + 기술(`order-postgres`, `location-postgres`, `node-exporter`)
  - 근거: 운영자 서버 목록 식별성, 저장소 Compose 서비스 이름 기존 방식
- 모듈·패키지 이름(2026-11-24 추가): Gradle 권고, Spring Modulith 모듈 정의 준수
  - Gradle 권고: 하위 프로젝트 기본 이름 = 디렉터리 이름, 소문자 하이픈
  - Spring Modulith 모듈 정의: 모듈 = 기반 패키지의 직접 하위 패키지
  - Gradle 프로젝트·디렉터리: 동일 이름 `atlas-<모듈>`
  - 배제: 대문자 접두어, `-module` 접미어, `projectDir` 매핑
  - 부팅 jar 이름: 프로젝트 이름 기반 `Atlas-application.jar`
  - 모듈 루트 패키지: `com.atlas.<모듈>` 한 단계, 상호 비중첩
  - `inventory-location` 루트: `com.atlas.inventorylocation`
  - `com.atlas.inventory` 하위 타 모듈 배치 금지: `inventory..` 허용 규칙의 해당 모듈 확장
  - 공개 어휘(상태 enum, 저장 계약 값 타입): `model`
  - 내부(DB 행, SQL 결과): `persistence.*`
  - 안쪽 이름(`persistence`)의 바깥 사용 금지
  - application `controller` 하위 패키지: 엔드포인트 도메인 모듈 이름
  - 호출자(`seller`, `buyer`) 기준 분할 배제
  - 검사: `PackageLayoutRulesTest`
  - 위임 전용·로직 0건 클래스: 배제
  - SQL 구현: 계약 직접 구현(`PayoutDispatchRepository`)
  - 도메인 모듈 공개 `service`: 타 모듈 호출 계약(interface), 값 타입 한정
  - 구현·모듈 내부 구체 클래스(정책, 암호화, 메일 발송): `service.impl`
  - Spring Modulith 구분 동일: "공개 인터페이스와 내부 구현 컴포넌트"
  - 검사: `ModuleBoundaryTest.domainModulesExposeServicesOnlyAsContracts`
  - 기술명 노출 구현: 기술 접두어(`CsvPayPalBalanceReportParser`)

## 검증과 한계

- DTO 경계·구현체 등록 수정 후: `ModuleBoundaryTest` 4건, `ReservationEventKafkaIntegrationTest` 1건 통과
- 수정 전 전체 모듈 실행: 507건 중 3건 실패
  - 실패 2건: persistence projection의 서비스 계약 노출 경계 위반
  - 실패 1건: Spring 테스트의 인터페이스-구현체 등록 오류
  - 수정: projection/DTO 분리, 테스트의 `ReservationEventServiceImpl` 등록
- 최종 `./gradlew clean check --no-build-cache --rerun-tasks --no-daemon --console=plain`
  - 결과: **746 tests / skipped 0 / failures 0 / errors 0**, `BUILD SUCCESSFUL`(10분 40초)
- Markdown lint 130개 파일: 통과
- 변경 shell 6개: `bash -n`, ShellCheck 통과
- 변경 Python 4개: byte-compile 통과
- Compose 설정 2개: 통과
- 변경 Markdown 26개 깨진 상대 링크: 0건
- 명명 변경: 성능 향상 의미 배제, 성능 개선 주장 0건
- 설정 배선 확인 환경: hot-SKU runner 100 req/s, 10초 측정(워밍업 별도)
- 설정 배선 확인 조건: stock 100, k6 CPU 1, 단일 호스트
  - Redis gate 기본 timeout 1회(요청 1,001건), `PT0.05S` override 1회(1,001건)
  - 두 실행 결과: RESERVED 100, dropped 0, workflow nonterminal 0건, 앱 오류 로그 0줄
  - `PT0.05S` 선행 임시 실행(1,000건) 오류 48줄: 같은 조건 재실행 미재현, 원인 확인 0건
  - 48줄 오류: 결론 근거 배제
  - n=1: 성능 측정 대상 배제
- 단일 호스트 결과: 다중 노드, 실제 네트워크 분리, 운영 트래픽 성능 미증명
- 설정 항목 축소 결정: 실험 부재 값의 성능 기준 주장 배제
- 축소 결정 근거: 근거 없는 중복 노출 회피의 유지보수성 선택

## 용량 가정

- 프로필: `P0` / `S0` — 용량 주장 미해당; 이 ADR은 명명 / 설정 축소 결정, 문서 자체가 성능 개선 주장 0건 명시
- 배선 확인: hot-SKU runner 100 req/s / 10초, stock 100, k6 CPU 1, 단일 호스트, n=1, 요청 1,001건; RESERVED 100 / dropped 0 / workflow nonterminal 0
- 산정 부재: n=1 배선 확인은 성능 측정 대상 아님, 다중 노드 / 운영 트래픽 미증명; RPS/TPS / p95 주장 부재
- 신뢰도: 해당 부재(배선 확인); 누락 가정: 다중 인스턴스, 실제 네트워크 분리
- 상세: [capacity-claim-register](../capacity-claim-register.md#5-문서별-등록)

## 검증 상태

- `측정`: 최종 `clean check` 746 tests, 실패 0, 10분 40초
- `측정`: 설정 배선 100 req/s 10초 2회, RESERVED 100 / dropped 0
- `가정`: 다중 인스턴스와 실제 네트워크 분리 미적용, 배선 확인만
- `설계상 제외`: 성능 개선 주장, 명명 변경에 성능 의미 미해당
- `설계상 제외`: `PT0.05S` 선행 실행 오류 48줄, 재현 0건으로 근거 배제

## 정정

- 정정: 구 `ReservationEventResponse`는 현재 `ReservationWorkflowResponse`
