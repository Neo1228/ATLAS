# #1336 증설·교체 중 전용 풀을 포함한 DB별 연결 예산 검증

- 상태: 구현 및 지정 JUnit 39건 통과, 실DB와 부하 측정 미실행
- 관련 이슈: [이슈 #1336](https://github.com/Neo1228/ATLAS/issues/1336), Refs #1336
- 기준: `main@5d9d63ac27686c341274003c651ff2b2214ff9a0`
- 증거 구분: 설정 기본값과 과거 관측은 사실, 신규 조건과 표본 및 허용선은 추정

첫 시험은 실제 `application.yml`에서 주 연결 최대 10, 인스턴스 예산 10, 예약 조회 5, URL 없는 검색 조회 5를 읽는다. 현재 health는 `UP`이지만 같은 대상의 상한은 20이다. 설정의 합산 결과이며 실제 연결 20개나 응답 지연을 관측한 값은 아니다.

## 1. 해결할 문제와 범위

**각 서버가 허용량을 지켜도 교체 중 동시에 살아 있는 서버가 같은 한도를 나눠 쓰면서 주문 처리와 밀린 작업의 복구가 늦어질 위험이 있다.**

배포 전에는 구버전과 신버전이 한도를 얼마나 나눠 쓰는지 확인한다. 기동 후에는 연결 획득 대기가 주문 예약 완료에 영향을 줬는지 측정한다. 두 판정의 분모를 구분한다.

| 항목 | 기준 |
|---|---|
| 사전 판정 목표(추정) | 누락, 중복, 허위 정상, 분리 대상 오경보 각 0건 |
| 입력 불명 | 대상 또는 한도 미확정 사례의 `UNKNOWN` 판정 100% |
| 교체 목표(추정) | 새 앱 수신 전 초과 발견, 기존 정상 앱 자동 제외 0건 |
| 완료율 목표(추정) | 정상 비교군의 주문 예약 완료율 하락 1%p 이내 |

자동 증설과 pool 크기 튜닝, 즉시 운영 차단, 실제 DB 한도 변경과 복제본 승격은 범위 밖이다. 결제사 호출과 무결성 검사를 위한 거래 강제 종료도 제외한다. 이 문서의 주문 완료는 **결제 전 주문 예약 완료**이며 결제나 배송 완료를 뜻하지 않는다.

## 2. 사실과 추적 근거

### Fact: 역할별 연결 원장

[앱 기본 설정](../../Atlas-application/src/main/resources/application.yml)과 각 모듈의 생성 조건을 함께 읽는다. 접속 문자열과 계정, 비밀번호는 보고서 입력이나 차원에서 제외한다.

| 논리 역할 | 활성 조건과 기본 상한 | 정본 |
|---|---|---|
| `primary` | `spring.datasource.hikari.maximum-pool-size` 10, 획득 500ms | [현재 health](../../Atlas-application/src/main/java/com/atlas/application/health/ConnectionPoolBudgetHealthIndicator.java) 35–66 |
| `reservation-status` | `atlas.order-inventory-reservation.enabled=true`, `status-read.max-pool-size` 5 | [DatabaseReservationStatusRepository](../../Atlas-order/src/main/java/com/atlas/order/repository/DatabaseReservationStatusRepository.java) 19–44 |
| `catalog-query` | `atlas.catalog.search-read-pool.enabled=true`, `hikari.maximum-pool-size` 5 | [ProductSearchReadPoolConfiguration](../../Atlas-catalog/src/main/java/com/atlas/catalog/config/ProductSearchReadPoolConfiguration.java) 41–84 |
| `catalog-model` | `atlas.catalog.search-read-model.enabled=true` 및 `store=postgres`, `datasource.hikari.maximum-pool-size` 10 | [ProductSearchReadModelConfiguration](../../Atlas-catalog/src/main/java/com/atlas/catalog/config/ProductSearchReadModelConfiguration.java) 27–51 |
| `settlement-projection` | `atlas.settlement.projection.enabled=true`, `datasource.hikari.maximum-pool-size` 10 | [SettlementProjectionConfiguration](../../Atlas-settlement/src/main/java/com/atlas/settlement/config/SettlementProjectionConfiguration.java) |
| `location` | 독립 JVM, `INVENTORY_LOCATION_DB_POOL_MAX` 10 | [독립 위치 서비스 설정](../../Atlas-inventory-location/src/main/resources/application.yml) |

기준 SHA의 health는 JVM마다 하나인 주 풀만 `atlas.datasource.pool-budget-per-replica`와 비교했다.
[#1346](https://github.com/Neo1228/ATLAS/pull/1346) 이후에는 같은 경로의 예약 상태 조회와 기본 URL 검색 풀을 각 한 번 더한다.
몫이 0 이하면 `UNKNOWN`, 이를 넘으면 `OUT_OF_SERVICE`다.

예약 상태 조회는 주 URL로 풀을 별도로 만들고 `find/findAll`이 공유한다. 최소 유휴 연결은 1개, 획득 상한은 1초다. 대상은 주 경로와 같다.

상품 검색 풀의 획득 상한은 500ms다. URL 공백은 주 경로, 명시 URL은 배포 측 매핑 대상이다. [EXP-210 정정](../03-experiments/EXP-210-scale-out-durability-verification.md) 이후 기본 라우팅은 읽기 전용 `searchProducts` 트랜잭션 한 개다.

PostgreSQL 검색 read model은 별도 저장소와 자체 Flyway를 쓴다. `opensearch`로 바꾸면 그 PostgreSQL 역할만 0이고 앱 JVM의 주 풀은 남는다. 정산 projection은 전용 저장소를 쓰며 다른 역할과 물리 한도를 공유하는지 따로 확인한다.

독립 위치 서비스는 앱 수가 아니라 그 JVM의 생존 수로 곱한다. 같은 물리 서버를 쓰면 공통 한도에도 더한다. 반면 [SlowQueryDataSourceConfiguration](../../Atlas-application/src/main/java/com/atlas/application/config/SlowQueryDataSourceConfiguration.java)의 래퍼와 검색 라우터, 지연 연결 프록시는 새 풀을 만들지 않는다. 저장소가 내부에 가진 풀은 Spring Bean 수만 세면 빠진다.

[관측 설정](../../Atlas-application/src/main/resources/application-observability.yml) 17–25의 readiness는 세부 정보를 숨기고 `readinessState,db`만 확인한다. 이번 합산 경고를 readiness나 자동 교체 트리거에 연결하지 않는다. [FR-037](../01-requirements/requirements-index.md), [ADR-0196](../02-decisions/adr/ADR-0196-failure-propagation-isolation.md), [EXP-217](../03-experiments/EXP-217-failure-propagation-verification.md)의 장애 전파 작업에서 이 예산 합산은 후속으로 남겼다.

[연결 예산 3.4절](../02-decisions/sizing-envelope.md)의 운영 여유 예시는 `max_connections × 0.8`이다. [EXP-038](../03-experiments/EXP-038-scale-out-limits-and-infra.md)에서는 pooler 적용 후 backend 연결이 40→17, p95는 1,808→1,856ms였다. 기존 검사기 주석의 다른 실험에서는 `cl_waiting=0`에도 `maxwait=48s`였다. 두 값은 이번 토폴로지의 기준선이 아니다.

### Assumption: 검증과 반증

| 가정 | 근거 | 판정 방법 |
|---|---|---|
| H1. 주 풀 검사만으로 과소 계산 | 활성 전용 풀이 독립 연결 보유 | 주 풀, 예약 및 검색의 실제 생성 조합 비교 |
| H2. 단일 합계로 분리 서버 오경보 | 검색 URL 설정에 따라 실제 대상 차이 | 같은 수치에서 별칭과 독립 DB 대조 |
| H3. 평균보다 겹친 최대 생존 수 우선 | readiness 이전이나 종료 중에도 연결 보유 | 연결 생성부터 마지막 반환까지 2→3→2 기록 |
| H4. 예산 초과와 지연의 일대일 대응 부재 | 지연 생성, pooler 양쪽 한도의 차이 | 동일 예산 및 데이터의 점유, 대기, 완료율 대조 |

별개 풀이 없거나 여러 이름이 같은 풀의 별칭이면 H1을 기각하고 한 번만 센다. H2에서 물리 매핑이 불명확하면 UNKNOWN이다. 실제 겹침이 없으면 H3의 과부하 가설을 기각하되 설계상 최대치는 따로 적는다. 대기 증가가 없는 H4 사례에서는 잠재 위험까지만 주장한다.

### Open question

물리 한도와 별칭의 보증 주체를 정하기 전에는 배포자가 revision별로 확인한 논리 매핑을 쓴다. URL 일치와 DNS 결과만으로는 확정하지 않으며 증빙이 낡으면 UNKNOWN으로 둔다.

운영 예비분과 관리 세션, 비앱 배치 몫을 하나로 받을지도 미정이다. 이미 차감한 순허용량을 받는 방식을 우선한다. 같은 공제를 두 번 적용하지 않는다.

읽기 장애 후 전환 정책은 라우터의 기본 경로와 별개다. 실제 정책이 없다면 주 서버로 자동 전환한다고 가정하지 않고 수동 전환도 별개 배치로 재검사한다.

## 3. 제안과 대안

### 우선안: 같은 계산기로 두 결정을 분리

1. 인스턴스에서 활성 풀과 상한 추출, 배포 전 검사에서 구·신 revision과 실제 생존 수 입력
2. `(revision, group, physicalPoolId)` 기준 등록 원천 단일화, 별칭 중복 제거
3. 단계별로 실제 연결 경로의 수요와 논리 DB 및 물리 서버의 한도 각각 비교
4. pooler client 한도와 backend 상한 분리, 기존 수신과 신규 교체 승인 분리

같은 물리 풀 ID에 다른 상한이 오면 충돌이다. URL이 같아도 별개 풀은 둘 다 센다. 각 단계 `p`와 연결 경로 `r`의 산식은 `client[p,r] = Σ(maxPool × live[p,group,revision])`이다. 연결은 음이 아닌 정수로 계산한다. 곱셈이나 합산 오버플로, 중복 그룹, 모르는 역할, 누락된 단계, 허용량 불명은 UNKNOWN이다. 비활성 풀은 제외하고 활성 풀의 0은 누락으로 본다.

직결 쪽 산식은 `server[p,t] = 직결 합 + 해당 서버로 연결하는 독립 풀러별 서버 측 상한 합 + 별도 직결 작업`이다. group별 한도와 공동 물리 한도를 각각 비교하고 같은 집계에서 부모와 자식 소비를 두 번 더하지 않는다. 한 pooler가 여러 DB를 공유하면 pooler의 실제 제한 단위로 묶는다. 상위 한도나 우선순위가 불명인 경우 UNKNOWN이다.

pooler의 판정식은 `client[p,r] ≤ clientLimit[r]`과 `server[p,t] ≤ netLimit[t]`다. backend 상한에 앱 수를 곱하지 않고 물리 pooler마다 한 번 더한다. 다른 직결 작업이 한도를 공유하면 그 수요도 포함한다. 역할 또는 사용자 하위 제한은 비식별 논리 그룹으로 나눠 본다.

결과는 `WITHIN / OVER / UNKNOWN`이다. 부분 미확인 시 전체는 UNKNOWN이어도 확인된 초과 내역은 보존한다. 경고 모드에서 정상 앱을 자동 제외하지 않으며 차단 후보 모드도 새 교체 계획 한 건에만 적용한다.

```mermaid
flowchart TD
    X["구·신 설정과 실제 생존 단계"] --> R["활성 역할 → 물리 풀 한 번씩"]
    R --> K{"대상·예산·전환 경로가 확정됐는가?"}
    K -->|아니오| U["UNKNOWN: 기존 수신 유지, 새 계획 검토"]
    K -->|예| D["직결 합"]
    K -->|예| P["풀러 클라이언트 합과 클라이언트 한도 비교"]
    P --> S["풀러별 서버 상한 한 번만 반영"]
    D --> T["물리 대상·하위 그룹별 합산"]
    S --> T
    T --> V{"어느 한도든 초과했는가?"}
    V -->|예| H["OVER: 단계와 부족량 표시"]
    V -->|아니오| W["WITHIN: 실제 대기·완료율은 별도 측정"]
```

| 대안 | 장점 | 배제 이유 |
|---|---|---|
| 주 DB 한도 하나에 전체 풀 합산 | 단순 계산 | 독립 복제본 및 projection 중복 합산, pooler 뒤 오경보 |
| 대기와 사용률만 경보 | 실제 포화 관측 | 수신 전 검증 불가, 짧은 피크와 pooler 내부 대기 누락 |

대기와 사용률은 보완 지표로 유지한다. 주 풀만 쓰는 배치는 기존 인스턴스 검사가 우선이다. 동적 서비스 탐색이나 자동 풀 조절기, 관리용 DB 테이블 없이 배포 측 매핑으로 제한한다. 그 대신 매핑 유지 비용과 변경 누락 위험이 남는다.

## 4. 구현 순서와 파일

접두사 `A` = `Atlas-application/src/main/java/com/atlas/application`, `T` = `Atlas-application/src/test/java/com/atlas/application`.

### 현행 반례와 실효 설정 추출

[ConnectionPoolBudgetHealthIndicatorTest](../../Atlas-application/src/test/java/com/atlas/application/health/ConnectionPoolBudgetHealthIndicatorTest.java)의 기존 10/10, 5/10, 25/10, 100/0 판정은 유지한다. `T/health/PoolBudgetTopologyTest.java`는 [PlatformConfigurationTest](../../Atlas-application/src/test/java/com/atlas/application/config/PlatformConfigurationTest.java)와 같이 `YamlPropertySourceLoader`로 main YAML을 읽고 시스템 환경을 제거한 뒤 명시 override를 입력한다. `src/test/resources/application.yml`의 별도 기본값과 `Atlas-application/build.gradle`의 예약 기능 강제 비활성 때문에 각 fixture에서 활성 조건을 직접 검증한다.

`A/config/ConnectionPoolInventory.java`는 `Environment`와 `Binder`를 읽고 `role, physicalPoolId, max, routeRef`만 반환한다. 공백 URL은 주 경로라는 사실만 기록하고 명시 URL은 배포자가 준 논리 ID로 판정한다. 모듈 소유 설정 키는 변경하지 않고 전용 풀 4종의 생성 조건을 계약 시험에 고정한다. [ModuleBoundaryTest](../../Atlas-application/src/test/java/com/atlas/ModuleBoundaryTest.java)에 따라 운영 application 코드에서 Hikari 구현이나 타 모듈 repository를 직접 참조하지 않는다.

### 순수 계산과 배포 전 검증

`A/health/ConnectionPoolBudget.java`의 순수 함수 `evaluate(inventories, phases, routes, limits)`가 불변 결과를 만들며 계산량은 단계 수 × 등록 풀 수에 비례한다. `A/health/ConnectionPoolBudgetHealthIndicator.java`는 같은 추출기의 주 풀 설정을 받아 기존 `poolSize, budgetPerReplica`와 상태 계약을 유지한다. 전체 판정은 별도 보고서와 계측을 읽으며 기존 `UP`으로 승인하지 않는다.

`Atlas-application/src/preflight/java/com/atlas/application/config/ConnectionPoolPreflight.java`와 `Atlas-application/build.gradle`의 `poolBudgetPreflight`는 독립 JavaExec 진입점이다. `mainClass` 자동 탐색과 `com.atlas.AtlasApplication` 충돌을 피하려고 main과 분리한 preflight 소스셋에만 둔다. main 출력과 runtime classpath를 읽으며 `workingDir=rootProject.projectDir`로 실행한다. DB, 서버, Flyway를 기동하지 않는다. 실제 JVM의 역할과 상한 체크섬이 사전 계획과 다르면 수신 전 UNKNOWN이다.

정답표는 `load-tests/pool-budget/cases/same.json`, `split.json`, `pooled.json`, `unknown.json`, `expected.json`이다. `schemaVersion=1`, `groups[]`, `phases[]`, `routes[]`, `netLimits`와 선택 `poolers[]`를 받는다. 각 group에는 `revision, id, roleOverrides`가 필요하고 단계마다 `live`를 적는다. revision별 실효 설정을 각각 정규화한다. 민감값과 임의 URL, 지원하지 않는 키는 거절한다.

### 실제 풀과 부하 관측

`T/health/PoolBudgetTopologyIntegrationTest.java`는 PostgreSQL에서 연결을 빌리고 반환한 뒤 획득 상한, pool 종료 및 래퍼 중복을 대조한다. 전용 풀의 생성과 해제는 모듈 테스트와 임시 DB의 논리 application_name으로 확인한다. 같은 URL을 쓰는 예약 상태와 주 풀은 테스트 전용 pool 계측으로 구분한다. `Atlas-catalog/src/test/java/com/atlas/catalog/config/ProductSearchReadPoolConfigurationTest.java`는 URL 분기와 래퍼 동작을 확인한다.

`load-tests/pool-budget/{run.sh,compose.yaml,traffic.js,observe.py,judge.py}`와 [위치별 로컬 구성](../../load-tests/compose-inventory-location.yaml)에서 앱, 격리된 DB, 선택 검색 DB와 pooler를 조립한다. `grafana/dashboards/atlas-capacity.json`은 계획 상한, 실제 세션, 획득 대기와 예약 완료를 따로 표시한다. 운영 API, DB 테이블, 마이그레이션, 기본 pool 크기 및 readiness는 유지한다.

### 입력 예와 실패 계약

아래는 추정 fixture의 축약형이다. `roleOverrides`는 일반 사례의 실효 설정에서 만들고 `app`은 예비분을 차감한 뒤의 한도다.

```json
{
  "schemaVersion": 1,
  "groups": [
    {"id":"old","revision":"A","roleOverrides":{"primary":10,"reservation-status":5,"catalog-query":5}},
    {"id":"new","revision":"B","roleOverrides":{"primary":10,"reservation-status":5,"catalog-query":5}}
  ],
  "phases": [
    {"id":"stable","live":{"old":2,"new":0}},
    {"id":"overlap","live":{"old":2,"new":1}},
    {"id":"replaced","live":{"old":1,"new":1}}
  ],
  "routes": [{"id":"direct","groups":["old","new"],"roles":["primary","reservation-status","catalog-query"],"target":"app"}],
  "netLimits": {"app":59}
}
```

출력은 `phase, target, kind, demand, limit, headroom, decision, reasons, inputDigest`다. 기대 결과 `40/59 WITHIN → 60/59 OVER → 40/59 WITHIN`에서 겹칠 때 부족한 연결은 1개다. 경고 모드는 보고서 생성 자체를 성공으로 봐서 JSON의 업무 판정까지 읽어야 한다.

차단 후보 모드는 WITHIN만 통과하고 OVER와 UNKNOWN은 보류한다. 파싱 오류나 보고서 손실은 프로세스 실패다. 이전에 생성된 성공 파일을 재사용하지 않는다.

## 5. 정상·경계·실패·동시성 시험표

표의 수치는 설정 산식 또는 추정 시험 입력이다. 각 실행에서 입력과 기대값, 실제 결과와 판정 이유를 남긴다.

| 셀 | 입력과 순서 | 불변식과 관찰점 |
|---|---|---|
| 기본/선택 | 검색 URL 공백, 주 풀에 예약과 검색을 따로 또는 함께 추가 | 10/15/15/20, 주 풀 몫 10과 전역 계산 구분 |
| 경계 | 2→3→2, 순허용 60 또는 59 | 40→60→40, 59에서 부족분 1, 최초 OVER가 수신 전 |
| 다른 버전 | 구 2×15 + 신 1×20, 이후 구 1×15 + 신 1×20 | 50→35, 실제 revision별 설정 유지 |
| 분리 및 별칭 | 3대, 검색 풀 5, 독립 DB 또는 별칭 | app 45와 read 15, 공통 한도 59면 60 초과, 래퍼 0 |
| 읽기 모델 | PostgreSQL 모델 10 및 projection 10, 모델만 opensearch 전환 | 앱 주 풀 유지, PostgreSQL 역할만 10 감소 |
| pooler | client 60/64, backend 24, 직결 8, 순허용 32 | 24+8=32, 직결 9 또는 clientLimit 59의 해당 차원 초과 |
| 불명 및 재시도 | 대상이나 한도 누락, 생존 수 누락, 중복 ID, 동일 계획 2회 | UNKNOWN, 동일 결과와 추가 연결 0, 확인된 초과 보존 |
| 순서 역전과 재기동 | 신 앱 기동, 구 readiness 제외, 연결 잔류 중 재시도와 오래된 응답 | 세션 반환까지 합산, 지문 불일치와 과거 결과 승인 거부 |
| 부분 실패 | 검색 DB 단절과 빈 URL 수동 전환, 후보 준비 실패 | 전환 45→60 재판정 전 수신 보류, 기존 정상 앱 유지 |
| 대량 부하와 장애 | 상태 조회 경합, 위치 응답 지연과 동일 키 checkout 재시도 | 예약 중복 0, 202 및 대기는 완료 제외, 상한과 포화 구분 |
| 롤백 | 신 앱 수신 제외, 연결 반환 확인 후 구 설정 재계산 | 종료 요청만으로 차감 금지, 잔류 세션과 다음 기동 수 확인 |

pooler에서는 `SHOW POOLS`의 cl_waiting, maxwait, sv_active와 서버 세션을 함께 기록한다. 부분 실패는 연결 획득 지연, 503, Retry-After와 기존 앱의 readiness를 확인한다. 대량 부하는 업무 ID별 완료, 미결, 실패와 가장 오래된 복구 작업의 대기 시간을 본다. 지문 불일치는 오류 이유 코드와 마지막 세션 반환 시각으로 대조한다.

## 6. 측정 설계와 실행 명령

### 기준선과 통제

대조군 A는 기준 SHA의 현재 검사, 실험군 B는 같은 역할과 크기에 추가 경고만 적용한다. 59는 가상 순예산으로만 초과를 판정하는 값이다. 정상 비용 비교는 허용 60 이상으로 분리하며 초과를 만들 목적으로 실제 DB 한도를 낮추거나 운영 노드를 끊지 않는다.

- 추정 환경: JDK 25, 로컬 독립 PostgreSQL 18.6
- 추정 자원: 앱 2 vCPU / 1GiB, 주 DB 2 vCPU / 2GiB, 실제 적용값 기록
- 추정 데이터: 무작위 시드 1336, 상품 1,000 및 2,000 SKU, 합성 구매자와 장바구니
- 격리 조건: 충분한 위치별 재고, 합성 계정 인증과 분리 DB의 동일 데이터 복원

독립 검색 DB는 같은 테스트 데이터의 복사본이다. 실제 replica 지연은 실험의 검증 범위가 아니다.

추정 부하는 40 시작/s × 180초로 논리 입력 7,200개다. 요청 10개마다 검색 4, 사전 생성한 상태 조회 3, checkout 2와 비동기 예약 제출 1을 반복한다.

| 용도 | API |
|---|---|
| 검색 | `GET /api/products/search` |
| 예약 상태 | `GET /api/internal/order-inventory/reservations/{workflowId}/status` |
| 장바구니 checkout | `POST /api/buyers/{buyerRef}/cart/checkout` |
| 별도 예약 제출 | `POST /api/internal/order-inventory/reservations` |

[컨트롤러](../../Atlas-application/src/main/java/com/atlas/application/controller/order/LocationReservationController.java)와 [장바구니 계약](../../Atlas-application/src/main/java/com/atlas/application/controller/order/CartController.java)의 요청 DTO를 쓴다. 별도 예약 제출은 복구 worker로 보내고 추가 상태 확인이나 재시도는 신규 입력과 구분한다. 같은 요청을 재전송할 때만 동일 `Idempotency-Key`를 재사용한다.

[REAL_PROVIDER](../../load-tests/REAL_PROVIDER.md)의 격리 기준에 따라 `/payment` 이후는 제외한다. `--atlas.order-inventory-reservation.enabled=true`에서 실제 `reservation-status-read` 생성과 폴링을 검증한다. `INVENTORY_LOCATION_SERVICE_TOKEN`과 `ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN`은 실행마다 32자 이상의 임시 토큰으로 주입한다. 실제 위치 런타임을 쓰되 결제 대역, 실제 결제사, 외부 환율은 호출하지 않는다.

[CartCheckoutServiceImpl](../../Atlas-order/src/main/java/com/atlas/order/service/impl/CartCheckoutServiceImpl.java)의 위치 예약은 `RESERVATION_PENDING`에서 시작한다. `buyer_checkout.state=RESERVED`와 주문 및 workflow가 모두 RESERVED로 일치한 첫 커밋만 완료다. 위치의 `inventory.reservation-ttl` 기본 2분([설정](../../Atlas-inventory-location/src/main/resources/application.yml) 29행)과 앱의 `atlas.checkout-window` 10분을 구별한다.

격리 DB의 지연 트리거와 테스트 원장은 첫 `buyer_checkout` 및 주문과 예약 상태가 일치한 커밋만 보존한다. 롤백 기록은 제외한다. 두 군에 같은 계측 비용을 두고 표본을 검교정한다.

- 마감 대사: 첫 완료, 이후 만료 및 해제, 미결의 별도 집계
- 직접 예약 제출: 추정 720건, checkout 분자와 분모 제외
- 웜업 분리: 다른 ID 및 SKU와 정상 취소 및 격리 재고 대사

### 웜업과 교체 단계

| 시점(추정) | 단계 |
|---|---|
| 측정 전 60초 | 웜업 제외 |
| 시작 +60초 | 새 앱 기동 |
| +120초 | 이전 앱 수신 제외 및 정상 종료 |
| +180초 | 신규 제출 중단 |
| 이후 120초 | 후처리 확인 |

실제 3대가 한 번도 겹치지 않은 실행은 무효다. 미결은 실패 분모에 남기고 시간별 잔량을 기록한다. 같은 대상과 분리 대상에서 최소 AB/BA/AB 3쌍씩, pooler 조건은 별도 3쌍이다. 노드별 기동과 readiness, 첫 업무 요청 및 마지막 연결 반환을 타임라인에 남긴다.

pooler 조건은 [운영 가이드](../operations-guide.md)와 [EXP-118](../03-experiments/EXP-118-multi-instance-assumption-audit.md)의 transaction lock, 역할별 실효 timeout과 prepared statement 전제를 따른다. Flyway `transactional-lock=false`로 먼저 직결해 동일 스키마를 준비하고, 각 앱의 기동에서는 migration을 반복하지 않는다. 기동 직결이 겹치면 그 역할을 더한다. 전제가 확인되지 않은 pooler 결과는 보류한다.

### 기존 명령: 워크트리 루트에서 후속 실행

```sh
git rev-parse HEAD
java -version
docker version
./gradlew :Atlas-application:bootJar :Atlas-inventory-location:bootJar
./gradlew :Atlas-application:test --tests '*ConnectionPoolBudgetHealthIndicatorTest' --tests '*PlatformConfigurationTest' --tests '*ProductSearchReadModelRoleTest'
./gradlew :Atlas-catalog:test --tests '*ProductSearchReadPoolConfigurationTest'
./gradlew :Atlas-application:test --tests '*PoolExhaustionResponseIntegrationTest' --tests '*ModuleBoundaryTest' --tests '*LocationReservationServiceIntegrationTest'
python3 -B load-tests/capacity-model_test.py
```

### 신규 계산기와 부하 하네스 구현 후

```sh
./gradlew :Atlas-application:test --tests '*PoolBudgetTopologyTest' --tests '*PoolBudgetTopologyIntegrationTest' --rerun-tasks
./gradlew clean check
for topology in same split pooled unknown; do
  ./gradlew :Atlas-application:poolBudgetPreflight --args="--plan load-tests/pool-budget/cases/$topology.json --mode warn"
done
export ATLAS_MEASURE_LOCK="$(git rev-parse --path-format=absolute --git-common-dir)/../.omp/scripts/measure-lock.sh"
test -x "$ATLAS_MEASURE_LOCK" || exit 1
source load-tests/lib/atlas-local.sh
export OUT="$ATLAS_LOCAL/out/issue-1336/$(date -u +%Y%m%dT%H%M%SZ)"
env -u DOCKER_HOST DOCKER_CONTEXT=colima bash load-tests/pool-budget/run.sh --base 5d9d63ac27686c341274003c651ff2b2214ff9a0 --topologies same,split,pooled --seed 1336 --rate 40 --seconds 180 --pairs 3 --out "$OUT"
python3 -B load-tests/pool-budget/judge.py --input "$OUT" --expected load-tests/pool-budget/cases/expected.json
```

기준 SHA와 후보는 `git archive`로 각각 분리하고 같은 계측 코드로 빌드한다. heartbeat는 잠금 갱신이 아닌 생존 신호다. 두 archive의 준비와 각 A/B 쌍 뒤 잠금을 반환한다.

- Docker 전제: `docker ps` 성공, Colima 컨텍스트와 측정 잠금 소켓 일치
- 로컬 경로: `$ATLAS_LOCAL/out/issue-1336` 신규 실행 폴더와 `$ATLAS_LOCAL/tmp/issue-1336` 전용 scratch
- 잠금 확인: `env -u ATLAS_MEASURE_NO_DOCKER "$ATLAS_MEASURE_LOCK" guard "$TAG"`로 실제 소유 라벨 확인
- 중단 조건: 타 작업 실행, 소유권 불명 또는 잠금 부재
- 볼륨 정책: acquire와 release에만 `ATLAS_MEASURE_NO_DOCKER=1` 적용, 전역 prune 금지
- 종료 확인: heartbeat와 소유 태그 대조, 자기 Compose 프로젝트만 정리

### 측정과 복구 판단

`pg_stat_activity`에서 대상별 client backend와 관측 전용 세션을 분리한다. 추정 수집 간격은 1초다. active와 idle, idle in transaction, pool의 active/pending과 획득 timeout, pooler `maxwait` 및 거래 p50/p95/p99를 기록한다. 지표에 보이지 않는 전용 풀은 통합 fixture에서 직접 관측한다. 누락은 0으로 대체하지 않고 짧은 스파이크는 연결 생성과 반환 이벤트로 대조한다.

[LocationReservationScheduler](../../Atlas-application/src/main/java/com/atlas/application/service/LocationReservationScheduler.java)의 `atlas.order.inventory.recovery.oldest_due_age_seconds{stage="reservation"}`는 같은 DB의 노드별 max이며 처리량과 구분한다. `phase, role, limitKind, decision`만 낮은 카디널리티의 지표 라벨로 두고 `run, phase, seq, requestId, digest`는 비식별 로그에 남긴다. SQL 원문이나 개인정보 및 토큰과 URL은 수집하지 않는다.

- 정답표: 누락과 중복, 허위 정상과 오경보 및 미확인 검출률 각각 집계
- 사전 판정: OVER 기록 전에 신규 노드가 이미 요청을 받았으면 실패
- 정상 비용: 고유 예약 완료 / 계획 신규 checkout 수(추정 1,440건), 쌍별 B−A −1%p 이상
- 별도 결과: HTTP 503 및 202, timeout, 미시작, 중복 및 미결
- p99 대조: DB CPU와 lock, 앱 GC 및 pooler 대기와 복구 age

시드나 자원, 부하 입력, 교체 순서가 다르거나 계측이 빠진 실행은 원자료를 보존하고 다시 실행한다. 실제 오류율 상승과 늦은 회수는 무효 사유가 아니라 결과다. 초과 조건은 정상 완료율에 섞지 않는다.

장애가 나면 신규 수신만 보류하고 현재 경로를 유지한다. 잘못 매핑한 역할이나 한도, revision을 고쳐 다시 계산한다. 후보가 이미 기동했다면 #1337 절차로 수신에서 빼고 세션 반환을 확인한다. 오판과 과다 지연 시 경고 전용이나 기존 검사로 복귀한다. 기존 앱과 업무 데이터는 그대로 두며 연결 수 자동 증가나 일괄 재시도는 금지한다.

## 7. 의존성과 완료 조건

교체를 다루는 #1337과 원장 점검 #1343은 DB 풀 설정과 실제 생존 수를 같은 조건으로 기록하되 서로의 구현을 기다릴 필요는 없다. #1333 위치 통신, #1334 구독 과금 스케줄러와 #1335 검색 캐시는 변경하지 않는다. #1327 접속 옵션 수정과 별개이며 `f0b2da1e`가 통합되면 `ConnectionPoolBudgetHealthIndicator`와 `application.yml`부터 대조한다.

- [ ] 기준 반례와 정답표 및 UNKNOWN 사례, revision별 지문, 실효 풀과 종료 증거 확보
- [ ] 최대 생존 수, 완료율과 재시도, 복구 age, pooler 대기와 오경보 비용을 같은 시간축에 기록
- [ ] [근거 기준](../00-governance/change-evidence-standard.md)에 맞춘 결과와 미실행 및 한계 기록
- [ ] EXP와 새로 채택하는 ADR의 번호 확인, `docs/operations-guide.md`에 경고 전환과 롤백 기록
- [ ] 원자료와 JUnit XML, 대시보드 캡처는 `ATLAS_LOCAL/out/issue-1336/`에 로컬 보관
- [ ] `docs/03-experiments/traffic-audit-2026-12.jsonl` 행과 `python3 load-tests/generate-traffic-inventory.py` 출력 동기화
- [ ] [PR 양식](../../.github/PULL_REQUEST_TEMPLATE.md)에 실제 실행 명령과 한계 명시

### 구현 인계와 편차 (2026-12-16)

- 작성 범위: [EXP-221](../03-experiments/EXP-221-rollout-db-budget.md)의 부하 및 판정 절차, 기본값 유지
- 실행 설정: `ATLAS_REPORT_POOL_INVENTORY=true`에서 준비 완료 뒤 지문 출력, 수신 차단 권한 부여 0건
- 스키마와 API: 운영 마이그레이션과 API 변경 0건

명시적 검색 URL은 해당 그룹에 `separateSearch:true`로 표시한다. 별도 경로를 뜻하며 독립 DB의 증거는 아니다. 같은 서버의 별칭을 동일 `target`이나 검증된 `shared`로 묶는 절차는 [운영 가이드](../operations-guide.md#교체-전-연결-예산-확인)에 있다.

`orchestrate.py`는 격리 환경의 기동과 교체를 맡는다. `BudgetProbe.java`와 `LocationBudgetProbe.java`는 양쪽 비교용 archive에만 넣는다. 정답표의 공유 DB 직결 상한 8과 실제 부하 비교의 독립 위치 DB 상한 10을 구분한다.

| 검증 경계 | 확인 방식과 상태 |
|---|---|
| 순서 역전과 재기동 | 단계별 생존 수를 고정한 계산 시험 작성 |
| 검색 경로 수동 전환 | 경로와 지문 검증 시험 작성 |
| 위치 지연, 신규 준비 실패, 연결 잔류 | 별도 장애 주입 미실행 |
| 재시도, 마감, 분모, 누락 | `python3 -B load-tests/pool-budget/judge_test.py` 5건 통과 |
| JDK 25 빌드와 지정 시험 | JAR 2개, JUnit 39건 통과 |
| preflight와 증거 검사 | 정답표 4종 일치, 증거 누락 시 종료 3 |
| PostgreSQL 동일 DB 교체 | 초기 guard 종료 6, 이후 격리 교체 1회 성공 및 이전 앱 세션 0 |
| 미실행 항목 | Testcontainers 통합 클래스, 분리 DB·pooler, 장애 주입 및 A/B 부하 |

실행 명령과 결과는 [EXP-221](../03-experiments/EXP-221-rollout-db-budget.md)에 있다. 상한 합계는 교체 전후 20이고 두 앱이 겹치는 동안 40이었다.

같은 후보의 두 조회 경로에서 총 68건이 모두 HTTP 200이었다. 이는 단일 DB의 동작 확인이며 운영 용량을 뜻하지 않는다. 병합 시 인벤토리의 양쪽 원본 JSONL을 합친 후 다시 생성한다.

## 8. RDD

**이력서 한 줄 초안(실측 전):** 교체 중 주문 및 복구 지연 위험. 주 풀 10과 활성 역할 최대 20의 차이 및 분리 DB 오경보 분석. 교체 단계마다 직결과 pooler의 예산 분리. 알려진 초과 누락 0건과 예약 완료율 하락 1%p 이내 목표(추정)

왜 설정 상한과 실제 사용량, 완료량을 각각 확인하는가? 모든 풀을 한데 합치거나 대기 지표만 감시하면 어느 배치에서 오판하는가? 읽기 대상 장애나 잘못된 별칭으로 배포가 보류되면 기존 거래를 지키면서 어떻게 재개하는가?
