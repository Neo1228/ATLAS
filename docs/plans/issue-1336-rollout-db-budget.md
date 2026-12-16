# #1336 증설·교체 중 전용 풀을 포함한 DB별 연결 예산 검증

- 상태: 구현 및 지정 JUnit 39건 통과, 실DB와 부하 측정 미실행
- 관련 이슈: [이슈 #1336](https://github.com/Neo1228/ATLAS/issues/1336), Refs #1336
- 기준: `main@5d9d63ac27686c341274003c651ff2b2214ff9a0`. 코드·설정 기본값과 과거 근거, 그로부터 계산한 상한은 사실과 산식으로 구별했다. 신규 조건·표본·허용선은 **추정**이며 실행 결과는 없다.
- 첫 재현: 실제 `application.yml`을 읽는 시험에서 주 연결 최대 10, 인스턴스 예산 10, 예약 조회 5, URL 없는 검색 조회 5를 켠다. 기존 검사 `UP`과 같은 대상의 최대 20을 나란히 출력한다. 이는 **설정 상한의 차이**이지 연결 20개 사용이나 응답 지연이 관측됐다는 뜻이 아니다.

## 1. 해결할 문제와 범위

**각 서버는 허용량을 지켜도 교체 도중 모든 서버가 함께 쓸 수 있는 연결 수가 한도를 넘어 주문 처리와 밀린 작업의 복구가 같이 늦어질 수 있다.**

- 배포 전 질문은 “이 계획대로 동시에 살아 있는 구·신 서버가 같은 한도를 얼마나 나눠 쓰는가?”다. 실행 중 질문은 “실제 연결·대기가 업무 완료를 늦췄는가?”다. 두 질문의 분모를 섞지 않는다.
- 성공 기준(추정): 알려진 배치에서 누락·중복·허위 정상·분리 대상 오경보 각 0건, 대상 또는 한도 불명 시 `UNKNOWN` 100%, 초과 상태는 신규 수신 **전** 발견, 기존 정상 인스턴스 자동 제외 0건, 정상군의 주문 예약 완료율 하락 1%p 이내.
- 범위 밖: 자동 증설·풀 크기 튜닝, 운영 배포 중지 기능 즉시 활성화, 실제 DB 한도 변경, 복제본 승격, 결제사 호출, 무결성 검사를 위해 거래 강제 종료. 이 문서의 주문 완료는 **결제 전 주문 예약 완료**이며 결제·배송 완료를 의미하지 않는다.

## 2. 사실과 추적 근거

### Fact: 역할별 연결 원장

기본값은 [앱 기본 설정](../../Atlas-application/src/main/resources/application.yml)과 각 모듈의 실제 생성 조건을 함께 읽는다. 접속 문자열·계정·비밀번호는 보고서 입력이나 차원으로 쓰지 않는다.

| 논리 역할 | 활성 조건·기본 상한 | 과금할 연결 한도와 근거 |
|---|---|---|
| `primary` | 앱 JVM당 `spring.datasource.hikari.maximum-pool-size` 10, 획득 500ms | [현재 health](../../Atlas-application/src/main/java/com/atlas/application/health/ConnectionPoolBudgetHealthIndicator.java) 35–66은 이 값만 `atlas.datasource.pool-budget-per-replica`와 비교한다. 몫 ≤ 0이면 UNKNOWN, 초과면 OUT_OF_SERVICE. |
| `reservation-status` | `atlas.order-inventory-reservation.enabled=true`일 때 `status-read.max-pool-size` 5, 최소 유휴 1, 획득 1초 | [DatabaseReservationStatusRepository](../../Atlas-order/src/main/java/com/atlas/order/repository/DatabaseReservationStatusRepository.java) 19–44는 주 URL로 별개 풀을 생성한다. `find/findAll`이 이를 공유한다. 항상 주 경로와 같은 대상으로 센다. |
| `catalog-query` | `atlas.catalog.search-read-pool.enabled=true`일 때 `hikari.maximum-pool-size` 5, 획득 500ms | [ProductSearchReadPoolConfiguration](../../Atlas-catalog/src/main/java/com/atlas/catalog/config/ProductSearchReadPoolConfiguration.java) 41–84. URL 공백이면 주 대상, 명시한 경우 배포 측 매핑이 필요하다. 읽기 전용이며 지정 이름인 트랜잭션만 사용한다. |
| `catalog-model` | `atlas.catalog.search-read-model.enabled=true` 및 `store=postgres`이면 `datasource.hikari.maximum-pool-size` 10 | [ProductSearchReadModelConfiguration](../../Atlas-catalog/src/main/java/com/atlas/catalog/config/ProductSearchReadModelConfiguration.java) 27–51. 별도 저장소와 자체 Flyway. `opensearch`이면 이 PostgreSQL 역할은 0, 같은 앱 JVM의 주 풀은 남는다. |
| `settlement-projection` | `atlas.settlement.projection.enabled=true`일 때 `datasource.hikari.maximum-pool-size` 10 | [SettlementProjectionConfiguration](../../Atlas-settlement/src/main/java/com/atlas/settlement/config/SettlementProjectionConfiguration.java)의 전용 저장소. 물리 한도 공유 여부를 별도 매핑한다. |
| `location` | [독립 위치 런타임](../../Atlas-inventory-location/src/main/resources/application.yml)의 `INVENTORY_LOCATION_DB_POOL_MAX` 기본 10 | 앱 수를 곱하지 않는다. 별도 JVM의 동시 생존 수와 대상별로 합산하고, 같은 물리 서버라면 공유 한도도 확인한다. |

- 프록시·라우팅 키 개수는 물리 풀 개수가 아니다. [SlowQueryDataSourceConfiguration](../../Atlas-application/src/main/java/com/atlas/application/config/SlowQueryDataSourceConfiguration.java)의 감싸기, 검색 라우터와 지연 연결 프록시는 추가 0개다. 반대로 저장소가 내부 소유한 풀은 Bean 개수만 세면 빠진다.
- [관측 설정](../../Atlas-application/src/main/resources/application-observability.yml) 17–25에서 readiness는 `readinessState,db`이며 세부 정보는 숨긴다. 합산한 경고를 readiness에 넣거나 일반 health를 자동 교체 트리거로 바꾸지 않는다.
- [FR-037](../01-requirements/requirements-index.md)과 [ADR-0196](../02-decisions/adr/ADR-0196-failure-propagation-isolation.md)·[EXP-217](../03-experiments/EXP-217-failure-propagation-verification.md)은 장애 전파를 다루지만 전용 DB 풀 합산은 후속이다. [EXP-210 정정](../03-experiments/EXP-210-scale-out-durability-verification.md)의 기본 검색 라우팅 대상은 `searchProducts` 한 개다.
- [연결 예산 3.4절](../02-decisions/sizing-envelope.md)는 `max_connections × 0.8`을 운영 여유 반영 예시로 둔다. [EXP-038](../03-experiments/EXP-038-scale-out-limits-and-infra.md)의 풀러 비교에서 백엔드 연결 40→17인데 p95는 1,808→1,856ms였다. 현재 검사기 주석의 별도 과거 관찰은 `cl_waiting=0`에도 `maxwait=48s`였다. 이 숫자들은 현재 토폴로지의 기준선이 아니다.

### Assumption: 검증과 반증

| 가정 | 왜 가능한가 | 어떻게 가를 것인가 |
|---|---|---|
| H1. 주 풀 검사만으로는 과소 계산한다. | 활성 역할이 별개 연결을 보유한다. | 주·예약·검색의 실제 생성 조합과 보고서를 대조한다. 추가 풀이 없거나 같은 인스턴스를 가리키면 가정 기각, 그 풀은 한 번만 센다. |
| H2. 무조건 총합하면 분리된 서버까지 잘못 막는다. | 검색 URL이 공백일 때와 별도 저장소일 때의 예산이 다르다. | 별칭 두 개가 한 서버인 경우와 서로 독립인 경우를 같은 숫자로 비교한다. 물리 매핑이 확인되지 않으면 정답을 지어내지 않는다. |
| H3. 교체 중에는 평균 서버 수보다 겹친 최대치가 중요하다. | readiness 이전 기동과 종료 중인 구 인스턴스도 연결을 보유한다. | 연결 생성부터 실제 반환까지의 구간을 2→3→2로 기록한다. 겹침이 없다면 해당 과부하 가정은 기각하되 설계상 최대는 따로 보고한다. |
| H4. 초과 경고와 실측 지연은 일대일 대응하지 않는다. | 풀은 지연 생성될 수 있고 풀러의 서버 한도와 클라이언트 한도는 다르다. | 같은 예산·데이터에서 대기/점유와 완료율을 대조한다. 대기가 없으면 잠재 위험만 주장한다. |

### Open question

- 누가 물리 한도와 별칭을 보증하는가? 기본은 배포자가 버전 고정한 논리 매핑이다. URL 문자열 일치나 DNS 해석으로 추정하지 않는다. 증빙이 낡으면 UNKNOWN이다.
- 운영 예비분, 관리 세션, 비앱 배치 몫을 하나의 계약으로 받는지 미정이다. **순허용량을 직접 받는 방식 우선**이며 같은 차감을 두 번 하지 않는다.
- 읽기 장애 시 자동으로 주 서버에 합류하는가? 현재 라우터의 기본 선택과 장애 발생 후 우회는 다르다. 실제 전환 정책이 없으면 자동 전환을 가정하지 않는다. 수동 전환은 별개 계획으로 재검사한다.

## 3. 제안과 대안

### 우선안: 같은 계산기로 두 결정을 분리

1. 인스턴스는 자신의 **활성 풀 목록과 상한**만 만든다. 배포 전 검사는 구·신 버전의 각 목록, 시점별 동시 생존 수, 공유 대상 매핑·허용량을 받는다. 전체 인스턴스 수를 앱에서 추정하지 않는다.
2. 항목 키는 `(revision, group, physicalPoolId)`다. 등록 원천은 하나로 정한다. 같은 풀의 별칭은 한 번만, 같은 ID에 서로 다른 수치가 오면 입력 충돌로 UNKNOWN이다. 별개 풀은 URL이 같아도 둘 다 센다.
3. 각 단계 `p`, 실제 연결 경로 `r`에 대해 `client[p,r] = Σ(maxPool × live[p,group,revision])`. 단위는 연결 개수, 수치는 음이 아닌 정수다. 곱셈·합산 오버플로, 중복 그룹, 미지 역할, 누락된 단계, 허용량 불명은 UNKNOWN이다. 비활성 풀은 제외하고 활성 최대치 0은 누락 취급한다.
4. 직결은 논리 DB·물리 서버별로 각각 검증한다. `server[p,t] = 직결 합 + 해당 서버로 연결하는 독립 풀러별 서버 측 상한 합 + 별도 직결 작업`. 그룹별 서버 제한과 공동 물리 제한을 **별도** 비교한다. 같은 집계에 부모 한도와 자식 소비량을 두 번 더하지 않는다. 동일 풀러가 여러 DB를 공유하면 그 풀러의 실제 제한 단위별로 묶고, 우선순위·상위 제한이 불분명하면 UNKNOWN이다.
5. 중간 풀러는 `client[p,r] ≤ clientLimit[r]`과 `server[p,t] ≤ netLimit[t]`를 각각 판정한다. 풀러 서버 상한은 풀러 개수에만 곱하며 앱 개수에는 곱하지 않는다. 다른 직결 작업이 같은 물리 한도를 쓰면 합산한다. 역할별·사용자별 하위 제한이 있으면 비식별 논리 그룹을 추가로 확인한다.
6. 대상별 결과는 `WITHIN / OVER / UNKNOWN`. 입력 일부가 미확인이면 전체도 UNKNOWN으로 내되 확정된 초과 내역은 별도로 유지한다. 경고 모드에서 기존 인스턴스 자동 제외 없음. 차단 모드도 허용량을 넘는 **새 교체 계획만** 보류한다. 미확인은 정상 승인이 아니며 검토 대기다.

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

| 대안 | 장점 | 채택하지 않는 이유 |
|---|---|---|
| 풀 합을 주 DB 몫 하나와 비교 | 계산이 짧다. | 독립 복제본과 별도 투영을 중복 청구하며 풀러 뒤에서 잘못된 차단을 낳는다. |
| 대기와 사용률만 경보 | 실제 포화를 본다. | 수신 전 검증이 불가능하고 순간 최대·풀러 내부 대기를 놓친다. 보완 지표로는 유지한다. |

단일 주 풀 배치에서는 기존 인스턴스 검사만으로도 충분할 수 있다. 동적 서비스 탐색, 자동 풀 조절기, 관리용 DB 테이블은 추가하지 않는다. 매핑 유지 비용과 변경 누락 위험은 교체 전 정적 검사의 비용으로 기록한다.

## 4. 후속 구현 순서와 파일

접두사 `A` = `Atlas-application/src/main/java/com/atlas/application`, `T` = `Atlas-application/src/test/java/com/atlas/application`. 신규 파일은 다음 단계의 제안이다.

1. **현행 반례부터.** [ConnectionPoolBudgetHealthIndicatorTest](../../Atlas-application/src/test/java/com/atlas/application/health/ConnectionPoolBudgetHealthIndicatorTest.java)의 10/10, 5/10, 25/10, 100/0 기존 기대를 보존한다. 신규 `T/health/PoolBudgetTopologyTest.java`는 [PlatformConfigurationTest](../../Atlas-application/src/test/java/com/atlas/application/config/PlatformConfigurationTest.java)처럼 `YamlPropertySourceLoader`로 **main** YAML을 읽고 OS 환경을 제거한 뒤 명시적 override를 최우선으로 넣는다. `src/test/resources/application.yml`은 기본값이 다르고 `Atlas-application/build.gradle`은 예약 기능을 테스트에서 강제로 끄므로 개별 fixture에서 활성 여부를 다시 검증한다.
2. **추출기.** 신규 `A/config/ConnectionPoolInventory.java`에서 `Environment`와 `Binder`로 위 표의 실제 조건·최대치를 읽어 `role, physicalPoolId, max, routeRef`만 반환한다. 공백 URL이면 동일 경로라는 사실만 전달한다. 명시적 URL은 배포자가 준 논리 ID가 필수다. 모듈 소유 클래스의 설정 키를 변경하지 말고 위 표의 4개 전용 풀 생성 조건과 계약 시험으로 동기화한다. [ModuleBoundaryTest](../../Atlas-application/src/test/java/com/atlas/ModuleBoundaryTest.java)상 application에서 Hikari 구현이나 타 모듈 repository 직접 참조 금지다.
3. **단일 계산기.** 신규 `A/health/ConnectionPoolBudget.java`에 순수 함수 `evaluate(inventories, phases, routes, limits)`와 불변 결과를 둔다. 계산량은 단계 수 × 등록 풀 수에 비례한다. 기존 `A/health/ConnectionPoolBudgetHealthIndicator.java`는 레거시 주 풀 비교의 입력을 같은 추출기에서 가져오되 기존 `poolSize, budgetPerReplica`와 상태 계약은 유지한다. 통합 결과는 별도 보고서·계측으로 출력하고 레거시 `UP`을 전역 승인으로 쓰지 않는다.
4. **배포 전 검증 진입점.** 신규 `Atlas-application/src/preflight/java/com/atlas/application/config/ConnectionPoolPreflight.java`와 `Atlas-application/build.gradle`의 `poolBudgetPreflight` JavaExec 작업을 추가한다. `mainClass` 자동 탐색이 기존 `com.atlas.AtlasApplication`과 충돌하지 않도록 전용 진입점은 분리한 preflight 소스셋에만 두고 main 소스셋에는 두지 않는다. preflight 소스셋은 main 출력과 runtime classpath를 읽으며 `workingDir=rootProject.projectDir`로 고정한다. DB·서버·Flyway 기동 없이 설정과 비식별 계획만 읽는다. 별도 JVM 실효 설정과 사전 산출물의 역할·수치 체크섬이 다르면 수신 전 UNKNOWN이다.
5. **신규 입력과 결과.** `load-tests/pool-budget/cases/same.json`, `split.json`, `pooled.json`, `unknown.json`과 `expected.json`(같은 디렉터리)에 정답표를 둔다. 입력은 `schemaVersion=1`, `groups[]`, `phases[]`, `routes[]`, `netLimits`, 선택 `poolers[]`다. 각 group의 `revision, id, roleOverrides`와 단계별 `live`는 필수다. 구·신의 역할 및 버전이 다르면 각각의 정규화된 실제 설정을 넣는다. 민감값·임의 URL·미지원 키 입력은 거절한다.
6. **실행 증거.** 신규 `T/health/PoolBudgetTopologyIntegrationTest.java`는 실제 PostgreSQL에서 각 풀로 연결을 빌려 반환하고 대기 상한·풀 종료·프록시 중복을 대조한다. 전용 풀의 실제 생성·해제는 모듈 소유 테스트와 임시 DB의 논리 application_name으로 검증한다. 동일 URL인 예약·주 풀의 구분은 세션 이름 추정 대신 테스트 전용 풀 계측을 사용한다. `Atlas-catalog/src/test/java/com/atlas/catalog/config/ProductSearchReadPoolConfigurationTest.java`에도 공백/명시 경로 분기와 래퍼 중복을 고정한다.
7. **부하 하네스.** `load-tests/pool-budget/{run.sh,compose.yaml,traffic.js,observe.py,judge.py}`(신규)에서 [위치별 로컬 구성](../../load-tests/compose-inventory-location.yaml)과 격리된 앱 DB, 전용 검색 DB, 선택 풀러를 조립한다. `grafana/dashboards/atlas-capacity.json`에 계획 상한·실측 세션·획득 대기·예약 완료를 분리 표시한다. API·DB 테이블·마이그레이션·기본 풀 크기·readiness 변경은 없다.

### 입력 예와 실패 계약

아래는 추정 fixture의 축약형이다. `roleOverrides`는 일반 사례에서는 실제 설정 추출 결과로 생성한다. `app` 한도는 별도 공제한 뒤의 값이다.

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

출력은 `phase, target, kind, demand, limit, headroom, decision, reasons, inputDigest`다. 예시의 답은 `40/59 WITHIN → 60/59 OVER → 40/59 WITHIN`이며 중간 부족분은 1이다. 경고 모드에서는 유효한 보고서 생산 자체가 성공이고 업무 판정은 JSON으로 읽는다. 차단 후보 모드에서는 WITHIN만 실행 가능, OVER·UNKNOWN은 보류한다. 파싱 오류와 보고서 손실은 프로세스 실패이며 이전 성공 파일을 재사용하지 않는다.

## 5. 정상·경계·실패·동시성 시험표

아래 수치는 설정 대입 산식 또는 **추정 시험 입력**이다. 표의 각 셀마다 입력·기대·실제·판정 이유를 보존한다.

| 셀 | 입력과 순서 | 불변식·기대 | 관찰 |
|---|---|---|---|
| 기본/선택 | 주만 → 예약만 추가 → 검색만 추가 → 둘 다 추가. 검색 URL 공백 | 한 대당 10, 15, 15, 20. 몫 10의 레거시와 전역 비교를 구분 | 활성 역할 목록·상한·건너뛴 이유 |
| 경계 | 같은 대상으로 2→3→2, 순허용 60/59 | 40→60→40. 60은 허용, 59는 겹칠 때 1 초과 | 최초 OVER 시각 < 신규 요청 수신 |
| 다른 버전 | 구 2대×15 + 신 1대×20, 이후 구 1대×15 + 신 1대×20 | 50→35, 새 버전 설정으로 옛 버전을 역산하지 않음 | 구·신별 산출 항목 |
| 분리·별칭 | 3대, 검색 5가 독립이면 app 45, read 15. 다른 이름으로 같은 호스트 한도라면 다시 합산 | 독립 45/15 통과, 공유 59라면 60으로 초과. 동일 래퍼는 추가 0 | 대상별·공통 상한, 오분류 수 |
| 읽기 모델 | 별도 JVM에서 postgres 모델 10과 투영 10을 켠 뒤 모델만 opensearch로 교체 | 각 JVM 주 풀을 먼저 반영하고 해당 postgres 역할만 10 감소 | 생성/해제와 대상별 예상치 |
| 풀러 | 앱 클라이언트 합 60, 허용 64, 풀러 서버 상한 24, 같은 DB에 직결 8, 순허용 32 | 60≤64, 24+8=32 통과. 직결 9 또는 clientLimit 59면 해당 차원만 초과 | `SHOW POOLS`의 cl_waiting·maxwait·sv_active, 서버 세션 |
| 불명·재시도 | 대상·한도 하나 누락, 동시 생존 수 누락, 중복 ID 충돌, 동일 계획 두 번 재생 | 불명은 UNKNOWN, 동일 입력은 동일 결과·추가 연결 0. 불명 속 확정 초과도 별도 노출 | 사유 코드, digest, 상태 변화 |
| 순서 역전·재기동 | 신버전 기동 → 구 readiness 제외 → 연결이 남은 채 다음 기동 요청 → 이전 판정 지연 도착 | 종료 전 구 풀을 계속 합산. 현재 digest와 다른 결과·낡은 버전 승인 거부 | 마지막 세션 해제, 인벤토리 시각 |
| 부분 실패 | 검색 대상 연결 단절, 빈 URL로 수동 전환 계획 제출, 신규 앱 준비 실패 | 원래 토폴로지와 장애 상태를 분리. 전환 후 45→60 재검사 전 라우팅 금지. 기존 정상 노드 유지 | DB 획득 지연, 503·Retry-After, 기존 readiness |
| 대량·장애 | 혼합 부하 중 상태 조회 경합, 위치 응답 지연, 동일 키 checkout 재시도 | 예약 중복 없음. 202·대기는 완료 아님. 과다 상한만으로 포화 추정 금지 | 업무 ID별 완료·미결·실패, 가장 오래된 복구 나이 |
| 롤백 | 새 설정과 구 버전이 겹친 시점에 신 버전 제외 → 풀 반환 확인 → 구 설정 재검사 | 이전 계획 재적용도 새 단계로 계산. 종료 요청만으로 사용량 차감 금지 | 활성 세션 잔류·다음 기동 수 |

## 6. 측정 설계와 실행 명령

### 기준선 및 통제

- **A**는 기준 SHA의 기존 검사, **B**는 같은 역할·크기에 신규 검사 경고 모드만 추가한다. 알려진 초과는 실제 한도 고갈 없이 가상의 순예산을 59로 낮춰 판정한다. 초과를 유발하기 위해 실제 DB 제한을 낮추거나 운영 노드를 끊지 않는다. 정상 비용 비교는 허용 60 이상으로 별도 수행한다.
- **추정 조건:** JDK 25, 로컬 독립 PostgreSQL 18.6, 앱당 2 vCPU·1GiB, 주 DB 2 vCPU·2GiB로 시작하고 실제 적용값을 기록한다. seed 1336, 1,000상품·2,000 SKU, 합성 구매자별 장바구니·충분한 위치별 재고와 인증을 미리 준비한다. 검색 분리군은 동일한 데이터를 미리 복원한 별도 서버이며 실제 복제 지연 검증이 아니다.
- **추정 부하:** 40 시작/s × 180초 = 7,200개 논리 입력. 10개마다 검색 4, 미리 생성한 예약 상태 조회 3, 장바구니 checkout 2, 비동기 예약 제출 1. `GET /api/products/search`, `GET /api/internal/order-inventory/reservations/{workflowId}/status`, `POST /api/buyers/{buyerRef}/cart/checkout`, `POST /api/internal/order-inventory/reservations` 순환이다. 예약 제출은 복구 worker에 할당하며 별도 재시도·상태 확인은 신규 입력과 구분한다. 실제 [컨트롤러](../../Atlas-application/src/main/java/com/atlas/application/controller/order/LocationReservationController.java)의 요청 DTO와 [장바구니 계약](../../Atlas-application/src/main/java/com/atlas/application/controller/order/CartController.java)을 사용한다. 동일 키 재전송만 같은 `Idempotency-Key`를 쓴다. 토큰은 각 run의 격리된 비밀 주입으로만 전달한다.
- **격리:** [REAL_PROVIDER](../../load-tests/REAL_PROVIDER.md)에 따라 `/payment` 이후 경로는 부하 대상이 아니다. `--atlas.order-inventory-reservation.enabled=true`로 활성화한 뒤 실제 `reservation-status-read` 풀 생성·폴링을 확인한다. `INVENTORY_LOCATION_SERVICE_TOKEN` 및 `ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN`은 실행별 임시값(각 32자 이상)을 사용한다. 실제 위치 런타임을 쓰고 결제 대역·실제 결제사·외부 환율을 사용하지 않는다. [CartCheckoutServiceImpl](../../Atlas-order/src/main/java/com/atlas/order/service/impl/CartCheckoutServiceImpl.java)은 위치 예약 시 `RESERVATION_PENDING`부터 시작한다. `buyer_checkout.state=RESERVED`와 주문·예약의 일치가 확인된 고유 업무만 완료다.
- **만료와 완료 구분:** 위치 런타임 `inventory.reservation-ttl` 기본 2분([설정](../../Atlas-inventory-location/src/main/resources/application.yml) 29행)과 앱 `atlas.checkout-window` 10분은 다르다. 시험 전용 관측기가 합성 checkout에 대해 첫 `buyer_checkout`·해당 주문·연결된 workflow 전체가 동시에 `RESERVED`인 커밋을 기록한다. 격리된 시험 DB의 지연 실행 검증 트리거와 별도 시험 원장으로 최초 커밋만 남기고, 롤백된 기록은 제외한다. A/B 계측 비용은 동일하게 두고 표본으로 검교정한다. 마감 시 상태만 보지 말고 첫 완료와 이후 만료·해제·미결을 별도 대사한다. 직접 예약 제출 720건(추정)은 별도 부하·복구 지표이며 checkout 분자·분모에서 제외한다. 예열은 별도 ID와 SKU로 격리하고 정상 취소·잔량 소진을 확인한 뒤 본 측정을 시작한다.
- **추정 순서:** 60초 예열 제외, 시작 +60초에 새 앱 기동, +120초에 구 앱 수신 제외 후 정상 종료, +180초에 신규 제출 중단, 이후 120초 정리 창. 기동·종료 지연으로 실제 3대 중첩 시간이 없으면 무효다. 미결 건은 실패 분모에 남기고 시간별 잔량을 추가 기록한다. 같은 대상/분리 대상 각각 AB, BA, AB의 최소 3쌍. 풀러군은 별도 3쌍이다. 노드별 기동, readiness, 첫 업무 요청, 마지막 연결 종료를 이벤트로 남긴다.
- **풀러 사전조건:** [운영 가이드](../operations-guide.md)의 다중 인스턴스 절과 [EXP-118](../03-experiments/EXP-118-multi-instance-assumption-audit.md)에 따라 트랜잭션 잠금, 역할별 timeout 실효값, prepared statement 조건을 확인한다. 현재 Flyway는 `transactional-lock=false`다. 격리된 동일 스키마를 직결로 먼저 준비하고 앱에서는 두 군 모두 마이그레이션을 반복하지 않는다. 별도 기동용 직결이 실제로 겹치면 별도 역할로 더한다. 미확인 시 풀러 결과를 보류한다.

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
export OUT="$PWD/.local/out/issue-1336/$(date -u +%Y%m%dT%H%M%SZ)"
env -u DOCKER_HOST DOCKER_CONTEXT=colima bash load-tests/pool-budget/run.sh --base 5d9d63ac27686c341274003c651ff2b2214ff9a0 --topologies same,split,pooled --seed 1336 --rate 40 --seconds 180 --pairs 3 --out "$OUT"
python3 -B load-tests/pool-budget/judge.py --input "$OUT" --expected load-tests/pool-budget/cases/expected.json
```

기준 SHA와 후보는 각각 `git archive`로 분리해 동일한 계측 코드를 넣어 빌드한다. 잠금의 heartbeat는 생존 신호이며 만료 시간을 연장하지 않는다. archive 준비와 A/B 한 쌍을 별도로 잠그고 각 작업 종료 뒤 잠금을 반환한다.

- Docker 전제: `docker ps` 성공, Colima 컨텍스트와 측정 잠금의 소켓 일치
- 잠금 확인: `env -u ATLAS_MEASURE_NO_DOCKER "$ATLAS_MEASURE_LOCK" guard "$TAG"`로 실제 소유 라벨 확인
- 실행 중단 조건: 타 작업 실행, 소유권 불명 또는 잠금 부재
- 볼륨 정책: acquire와 release에만 `ATLAS_MEASURE_NO_DOCKER=1` 적용, 전역 prune 금지
- 종료 확인: heartbeat와 소유 태그 대조, 자기 Compose 프로젝트만 정리

### 측정·실패 판정과 복구

- `pg_stat_activity`의 client backend를 대상별로 분류한다. 측정 전용 세션은 별도 계수한다. **추정** 1초 간격으로 active·idle·idle in transaction, 풀별 active/pending/획득 timeout, 풀러 `maxwait`, 거래 p50/p95/p99를 기록한다. 숨은 전용 풀이 기본 메트릭에 보이지 않으면 통합 fixture의 직접 관측값과 시험 전용 계측을 추가한다. 관측 누락을 0으로 바꾸지 않는다. 짧은 스파이크는 연결 생성·반환 이벤트와 함께 대조한다.
- [LocationReservationScheduler](../../Atlas-application/src/main/java/com/atlas/application/service/LocationReservationScheduler.java)의 `atlas.order.inventory.recovery.oldest_due_age_seconds{stage="reservation"}`는 같은 DB에 대해 노드별 max로 본다. 처리량과 분리한다. `phase, role, limitKind, decision`만 저카디널리티 지표로 사용하고 `run, phase, seq, requestId, digest`는 별도 비식별 로그로 보존한다. 원본 SQL·개인정보·토큰·URL을 내보내지 않는다.
- **정답표 판정:** 계획별 누락·중복·허위 정상·오경보와 미확인 검출률을 각각 집계한다. OVER를 기동 전에 내도 이미 새 노드가 요청을 받았으면 실패다. **정상 비용:** 고유 예약 완료 / 계획한 신규 checkout 수(추정 1,440건). B−A를 쌍별 %p로 계산해 각 쌍 −1%p 이상인지 본다. 503, timeout, 202, 미시작, 중복과 미결을 별도로 남긴다. p99 악화는 DB CPU·잠금·GC·풀러 대기·복구 age와 맞춰 본다.
- 같은 seed·자원·부하 입력·단계 순서가 아니거나 계측이 비어 있으면 무효로 보관하고 다시 실행한다. 실제 오류율 상승이나 늦은 회수는 무효 사유가 아니라 결과다. 초과 사례를 정상 완료율에 섞지 않는다.
- **복구:** 신규 수신을 보류하고 현재 경로를 유지한다. 잘못 매핑한 역할·예산·버전을 정정해 다시 계산한다. 새 인스턴스가 이미 기동했다면 #1337의 종료 절차에 따라 제외하고 실제 세션 반환을 확인한다. 오판·과다 지연이면 경고 전용 또는 기존 검사로 복귀하고 기존 앱과 업무 데이터를 건드리지 않는다. 연결 수 자동 증가와 일괄 재시도는 금지한다.

## 7. 의존성과 완료 조건

- #1337의 교체·#1343의 원장 점검과 **공통 자원 통제** 관계다. 각 실험 전 동일 풀 설정·생존 수를 기록하되 서로의 구현을 기다릴 필요는 없다. #1333은 위치 통신, #1334는 청구 스케줄러, #1335는 검색 캐시이므로 여기서는 프로토콜·스케줄러·캐시를 고정한다. #1327의 접속 옵션 변경과 구분한다. 별도 로컬 작업 `f0b2da1e`가 통합되면 `ConnectionPoolBudgetHealthIndicator`·`application.yml`부터 다시 대조한다.
- [ ] 기준 반례, 정답표와 unknown 사례, 구·신 버전별 입력 digest, 별도 풀 실효값 및 종료 증거 확보
- [ ] 동시 생존 최고점·업무 완료율·재시도·복구 age·풀러 대기와 잘못된 경고 비용을 한 시간축에 기록
- [ ] 결과·미실행·한계를 [근거 기준](../00-governance/change-evidence-standard.md)대로 정리. 신규 EXP와 채택 시 ADR은 통합 시점의 빈 번호를 사용하고 `docs/operations-guide.md`에 경고/차단 전환·롤백 기록
- [ ] 원자료·JUnit XML·대시보드 캡처는 `.local/out/issue-1336/`, 신규 EXP의 `docs/03-experiments/traffic-audit-2026-12.jsonl` 행과 `python3 load-tests/generate-traffic-inventory.py` 결과 동기화. [PR 양식](../../.github/PULL_REQUEST_TEMPLATE.md)에 실제 실행 명령과 제한 명시

### 구현 인계와 편차 (2026-12-16)

- 작성 범위: [EXP-221](../03-experiments/EXP-221-rollout-db-budget.md)의 부하 및 판정 절차, 기본값 유지
- 런타임 변경: `ATLAS_REPORT_POOL_INVENTORY=true`에서 준비 완료 뒤 지문 출력, 수신 차단 권한 부여 0건
- 스키마와 API: 운영 마이그레이션과 API 변경 0건

명시적 검색 URL은 해당 그룹에 `separateSearch:true`로 표시한다. 별도 경로라는 뜻이며 독립 DB라는 증거는 아니다. 배포 주체가 같은 서버의 별칭을 동일 `target`이나 검증된 `shared`로 묶는 절차는 [운영 가이드](../operations-guide.md#교체-전-연결-예산-확인)에 적었다.

`orchestrate.py`는 격리 환경의 기동과 교체를 맡는다. `BudgetProbe.java`와 `LocationBudgetProbe.java`는 양쪽 비교용 archive에만 동일하게 넣는다. 정답표의 공유 DB 직결 상한 8과 실제 부하 비교의 독립 위치 DB 상한 10을 구분했다.

| 검증 경계 | 확인 방식과 상태 |
|---|---|
| 순서 역전과 재기동 | 단계별 생존 수를 고정한 계산 시험 작성 |
| 검색 경로 수동 전환 | 경로와 지문 검증 시험 작성 |
| 위치 지연, 신규 준비 실패, 연결 잔류 | 별도 장애 주입 미실행 |
| 재시도, 마감, 분모, 누락 | `python3 -B load-tests/pool-budget/judge_test.py` 5건 통과 |
| JDK 25 빌드와 지정 단위·설정 시험 | JAR 2개, JUnit 39건 통과 |
| preflight 계산과 증거 검사 | 정답표 4종 일치, 증거 누락 시 종료 3 |
| PostgreSQL 통합 및 실험 | 타 Testcontainers로 guard 종료 6, 기동 0건 |

실행 명령과 결과는 [EXP-221](../03-experiments/EXP-221-rollout-db-budget.md)에 기록했다. #1337 및 #1343과 같은 설정과 교체 구간인지 대조한 뒤 실험한다. EXP 인벤토리 공통 파일을 병합할 때는 원본 JSONL을 합쳐 다시 만든다.

## 8. RDD

**이력서 한 줄 초안(실측 전):** 교체 중 주문·복구 지연 위험 → 주 풀 10과 실제 활성 역할 최대 20의 차이 및 독립 대상 오경보 분석 → 구·신 동시 생존 단계별 직결·풀러 분리 판정 → 로컬 검증에서 알려진 초과 누락 0건·예약 완료율 하락 1%p 이내 목표(추정).

1. 왜 허용 연결 수와 현재 사용량, 쿼리 완료량을 각각 봐야 하는가?
2. 모든 풀을 한데 합치거나 대기 지표만 감시하면 어느 배치에서 오판하는가?
3. 읽기 대상 장애나 잘못된 별칭으로 새 배포가 보류되면 기존 거래를 지키면서 어떻게 재개하는가?
