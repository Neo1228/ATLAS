# ADR-0141: 모듈 table 소유권

- 상태: 채택
- 날짜: 2026-12-08
- 관련:
  - [ADR-0003](ADR-0003-gradle-module-boundaries.md)
  - [ADR-0004](ADR-0004-jpa-and-sql-boundary.md)
  - [#1108](https://github.com/Neo1228/ATLAS/issues/1108)

## 맥락

ATLAS는 하나의 배포 단위 안에서 `atlas-*` 모듈을 나눈 modular monolith다. Java 경계는 ArchUnit이 강제하지만, PostgreSQL `public` schema를 함께 쓰므로 다른 모듈 table을 SQL로 직접 읽고 쓰는 경로는 컴파일과 ArchUnit에 잡히지 않는다.

- application migration이 만드는 table 91개
- `inventory-location` 전용 PostgreSQL migration이 만드는 table 4개
- 같은 `inventory_reservation` 이름이 두 datasource에 중복
- 일부 모듈은 다른 모듈 table을 read-only로 조회: `admission`의 migration 전 주문 정리, `payment`의 PayPal report 대사

schema-per-module로 바로 옮기면 migration·배포 위험이 크다. 먼저 table 소유권과 datasource scope를 manifest로 고정하고, 새 교차 접근을 CI에서 막는다.

## 결정

- `config/module-table-ownership.txt`에 `scope owner table` 형식으로 소유권 기록
  - scope: `app`(application PostgreSQL), `location`(inventory-location 전용 PostgreSQL)
  - token: exact table 또는 끝에 `*`를 붙인 prefix. exact가 prefix보다 우선
  - `platform`: 여러 모듈이 append-only로 쓰는 운영 table(`domain_audit_event` 등)
  - `legacy`: 새 datasource로 대체된 미사용 table
- `ModularDataOwnershipTest`가 CI에서 검사
  - 모든 migration table: 정확히 한 owner
  - 모든 manifest 규칙: 최소 한 table과 일치(stale rule 금지)
  - domain module: 다른 domain owner의 table read/write 금지. `platform`·`legacy`는 shared 예외
  - cross-module read 예외: 0건
  - cross-module write: domain module 0건, `platform` append-only table은 shared 예외
  - application write: 조립·유지보수 예외 1건만 허용, 나머지는 CI 실패
  - `atlas-application`: 조립 계층으로 모든 app table read 허용
- scope가 다르면 같은 table 이름을 허용
- 새 table을 추가하면 migration과 manifest를 같은 변경에서 수정

### 읽기 예외

- 2026-12-08 기준 0건
- `admission` 정리 query: [ADR-0216](ADR-0216-remaining-boundary-classification-and-execution-units.md)으로 `AdmissionTombstoneService`와 `OrderService.referencedTicketIds` 계약 분리, application 예외 0건
- `payment` report 대사 query: application `PayPalReportMatchRepository`로 이동, `order_refund_request` 참조
- domain module의 다른 domain table 직접 read 0건

### application write 예외

| table | 이유 |
|---|---|
| 0건 | ADR-0216으로 `admission_ticket` 예외 삭제 |

- `payment_provider_reconciliation_checkpoint`와 `order_inventory_webhook_outbox` 데이터 접근은 각각 `Atlas-payment`, `Atlas-order` 저장소·서비스 계약으로 이동해 application write 예외에서 제외

새 application write는 이 표와 `APPLICATION_WRITE_EXCEPTIONS`에 동시에 추가해야 통과한다.

## 결과

- 새 교차 모듈 write: CI 실패
- 새 교차 모듈 read: 예외를 코드에 추가하고 이 ADR을 갱신해야 통과
- table 소유권: 코드 리뷰에서 manifest diff로 드러남
- datasource 경계: 같은 table 이름의 우연한 결합을 scope로 구분
- 물리 schema 분리, DB role 분리, row-level security: 아직 미적용

## 대안

- schema-per-module: 물리 경계가 강하지만 91개 table migration과 `search_path`·Flyway 이력 이전이 필요. 후속 후보
- database-per-module: 운영 비용과 cross-module transaction 손실이 커서 현재 단계에서 기각
- ArchUnit만 유지: SQL literal 검사 0건
- 모든 cross-module read 허용: 경계가 다시 무너짐

## 근거

- 중국
  - [美团 modular-event](https://tech.meituan.com/2018/12/20/modular-event.html): module 간 직접 참조 대신 message bus로 결합 감소
  - [InfoQ 单体保卫战](https://www.infoq.cn/article/monolith-defense-part-1): monolith는 module화 없이는 지속 불가
  - [阿里云 单体架构服务转型踩坑](https://developer.aliyun.com/article/1201685): modular monolith를 대규모 단일 배포의 현실적 중간 형태로 분류
- 인도
  - [Thoughtworks India modular monolith](https://www.thoughtworks.com/en-in/insights/blog/microservices/modular-monolith-better-way-build-software): 초기 제품에서 modular monolith의 비용·복잡도 우위
- 데이터 경계
  - [Milan Jovanovic: data boundaries in a modular monolith](https://milanjovanovic.tech/blog/how-to-keep-your-data-boundaries-intact-in-a-modular-monolith): PostgreSQL schema·role로 소유권을 강제
  - [Federica Calò: schema sharing vs separation](https://federicocalo.dev/en/blog/database-design-modular-monolith-schema-pattern): single DB에서 table owner를 명시하는 단계적 접근

## 검증

- `./gradlew :atlas-application:test --tests 'com.atlas.ModularDataOwnershipTest'`
- migration table 95개(중복 `inventory_reservation` 2 scope 포함)와 manifest 일치
- cross-module read 예외 0건, domain module write 0건, application maintenance write 1건
