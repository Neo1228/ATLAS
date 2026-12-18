# EDA 전환 배포 경계와 데이터 소유권 기준선

- 상태: 설계 계약(P0 기준), 실행 결과는 [ADR-0219](adr/ADR-0219-cross-module-transaction-split.md), [ADR-0220](adr/ADR-0220-separate-runtime-execution-result.md), [ADR-0221](adr/ADR-0221-readmodel-separate-runtime-result.md) 참고
- 날짜: 2026-12-17
- 관련: [#1359](https://github.com/Neo1228/ATLAS/issues/1359), [#1360](https://github.com/Neo1228/ATLAS/issues/1360), [ADR-0206](adr/ADR-0206-eda-transition-program-and-boundaries.md), [ADR-0163](adr/ADR-0163-service-split-scoring-and-saga-pattern.md), [ADR-0179](adr/ADR-0179-eda-transition-preconditions-and-evidence.md)
- 정본 연결: [EDA 이벤트 계약 목록](eda-event-contracts.md), [도메인별 처리 순서와 조회 최신성](domain-ordering-and-freshness.md), `config/module-table-ownership.txt`, `scripts/coupling-audit.py`

## P0 원칙

- 전환 계기: 사용자 명시적 이벤트 기반 분산 환경 요구, 성능 실험에 따른 분리 이득 입증 주장 0건
- P0 범위: 기능, migration, Kafka 기본값 변경 0건, 경계, 소유권, 계약, 측정 기준 고정
- `Atlas-*` 11개 모듈의 11개 서비스와 11개 DB 기계 분리 금지, 논리 경계 지금 고정, 물리 JVM과 DB 분리는 조건표로 결정
- 데이터 소유권과 공유 transaction 금지 우선. 다른 경계 table SQL 접근과 같은 transaction의 다른 모듈 service 호출은 전환 미완료
- 금액, 재고, 권한, read-after-write 판정은 owning context primary read와 동기 API 유지. 모든 읽기의 eventual projection 전환 금지

## deployable boundary 후보와 최종 경계

P0의 논리 경계는 11개다. `inventory-location`은 이미 별도 JVM과 DB이고, `application-platform`은 도메인 데이터 소유 0건인 조립과 운영 경계다. 나머지 경계는 현재 같은 JVM과 application DB를 공유하지만 table 소유권은 `config/module-table-ownership.txt`로 분리한다.

| 경계 | 소스 모듈과 실행 단위 | 소유 table (manifest 기준) | P0 물리 위치 | 이벤트와 비동기 전환 후보 | JVM과 DB 분리 조건 |
|---|---|---|---|---|---|
| application-platform | `Atlas-application` API, 조립, scheduler, provider | `platform` 4개, `legacy` 1개(domain table 소유 0) | app DB, 단일 JVM | 기존 relay, consumer, DLQ 운영 경로, P2 process manager 조립 | 독립 배포, 장애 격리, 운영 API 분리 요구 측정 전까지 조립 경계 유지 |
| account | `Atlas-account` | `buyer`, `buyer_account`, `account_*`, `auth_*`, `refresh_token_family`, `user_account`, `seller_account`, `payout_operator_account`(8 rules) | app DB, 동일 JVM | 기존 알림 outbox와 inbox, 감사 relay | 인증, 세션, 알림의 독립 부하와 보안, 복구 요구 측정 시 |
| catalog | `Atlas-catalog` | `product`, `product_*`, `seller`, `seller_*`, `buyer_wishlist_item`, `product_search`(search scope, 6 rules) | app DB와 선택 `search` DB, 동일 JVM | 기존 상품 변경 outbox와 검색 read model | 검색 read model의 부하, freshness, 장애 격리 요구 측정 시. 목록과 상세는 primary 유지 |
| admission | `Atlas-admission` | `admission_*`, `campaign`(2 rules) | app DB, 동일 JVM | P3 campaign과 policy 변경 fanout 후보. queue와 slot 판정은 동기 유지 | 입장 gate p95, CPU, row lock 경합의 경계 분리 필요 측정 시 |
| inventory | `Atlas-inventory` | `inventory_capacity_adjustment`, `inventory_location`, `inventory_pool`, `inventory_transfer`(4 rules) | app DB, 동일 JVM | P2 예약, claim, release command와 결과, location 원격 경계 | C1 달성과 재고, location 부하, lock 경합 측정 시 |
| inventory-location | `Atlas-inventory-location` | `inventory_location_*`, `inventory_reservation`, `inventory_reservation_*`(location scope, 3 rules) | 별도 `location` DB, 별도 JVM | 기존 HTTP/2 h2c 계약. 이벤트 전환은 후속 | 이미 분리된 대조 경계, 현 상태 유지 |
| order | `Atlas-order` | `buyer_checkout`, `order_*`, `purchase_order`, `product_review`, `shopping_cart`, `shopping_cart_item`, `subscription`, `subscription_*`(8 rules) | app DB, 동일 JVM | P2 checkout, refund, return process manager, 기존 예약 workflow event log | C1 달성 후 checkout, 주문, 환불 부하와 독립 배포 요구 측정 시 |
| payment | `Atlas-payment` | `payment_*`, `payment_fx_quote`, `paypal_webhook_retry*`(3 rules) | app DB, 동일 JVM | P2 결제 command와 결과, webhook adapter. 외부 PayPal 호출은 transaction 밖 | C1 달성 후 결제, provider 격리, 복구 요구 측정 시 |
| settlement | `Atlas-settlement` | `settlement_*`, `seller_payout_profile`, `seller_payout_profile_action`, `paypal_balance_report_*`(app scope), `settlement_projection_*`(projection scope, 7 rules) | app DB와 선택 `projection` DB, 동일 JVM | 기존 원장 ENTRY와 CHECKSUM event, 정산 조회 projection | projection은 별도 DB 선택 유지. C1 달성 후 원장, payout 부하, 배포 요구 측정 시 |
| ad | `Atlas-ad` | `ad_campaign`, `ad_creative`, `ad_budget_bucket`, `ad_bid_reservation`, `ad_event`, `ad_billing_ledger`, `ad_conversion_item`, `ad_conversion_adjustment`, `ad_conversion_daily_snapshot`, `ad_close_day`, `ad_close_fact`, `ad_close_difference`(12 rules) | app DB, 동일 JVM | P3 과금, 전환, 일별 마감 fanout 후보. 입찰과 이벤트 API는 동기 유지 | 광고 서빙 p95, CPU, campaign 격리 요구 측정 시 |
| ai | `Atlas-ai` | `assistant_*`(1 rule) | app DB, 동일 JVM | 대화 상태와 도구 호출은 소유 경계. 외부 LLM 호출은 transaction 밖 | 외부 provider 격리와 부하 요구 측정 시. 기본 분리 0건 |

## 데이터 소유권과 DB

P0의 `DB 소유권`은 table 소유권과 datasource scope 소유권을 뜻한다. `app` scope 안의 물리 DB는 하나로 유지하지만 table owner별 경계는 지금부터 강제한다.

| scope | 소유 경계 | P0 물리 DB | 현재 용도 | 분리 조건 | 유지와 축소 조건 |
|---|---|---|---|---|---|
| app | 각 domain owner와 platform | application PostgreSQL 1개 | transaction 원본과 domain table | 경계별 backup, migration, 장애 격리, 부하, 데이터량 요구 측정 시 해당 owner만 분리 | 소유권만 분리되고 분리 이득 미측정 시 같은 cluster 안 schema와 role 유지 |
| location | inventory-location | 별도 PostgreSQL | 위치 재고 예약과 restock | 이미 분리 | 변경 0건 |
| search | catalog | 선택 별도 PostgreSQL | 상품 검색 read model | 검색 부하, projection lag, 원본 쓰기 간섭이 기준 초과 시 유지와 확장 | 요구 0건이면 선택 해제 가능 |
| projection | settlement | 선택 별도 PostgreSQL | 정산 조회 투영 | 조회 부하, projection lag, 집계 분리 요구 측정 시 유지 | 요구 0건이면 선택 해제 가능 |

- `config/module-table-ownership.txt`의 59개 rule이 table 소유권의 정본. scope별 owner 수는 app 11, location 1, search 1, projection 1
- 새 table, schema, owner 추가 시 migration과 같은 변경에서 manifest 갱신. `ModularDataOwnershipTest`가 미지정 owner와 교차 소유 SQL 실패
- P0 시점 application 예외는 ADR-0141의 tombstone purge 2 table뿐: `admission_ticket` read와 write, `purchase_order` read. 새 예외는 ADR 없는 허용 0건
- 최종 DB 개수는 P3의 분리 조건 판정 결과로 결정. P0 현실 토폴로지는 `app` 1개, `location` 1개, 선택 read model 2개로 고정

## 정적 결합 기준선

측정 명령은 `python3 scripts/coupling-audit.py imports`, `tx-static`, `sql`이다. 이 기준선은 `2026-12-17` `main` `628bfb58`과 P0 worktree에서 실행한 값이다. 기존 audit script가 `Atlas-ad`를 누락해 이전 수치보다 모듈 쌍 3쌍과 application import 13개가 늘어난 것을 확인해 script에 `ad`를 포함하고 이 문서를 정정된 기준선으로 둔다.

| 지표 | P0 기준값 | 명령 | 비고 |
|---|---:|---|---|
| 모듈 쌍별 import | 21쌍 | `python3 scripts/coupling-audit.py imports` | ad 포함 |
| 도메인 모듈 양방향 import 쌍 | 0쌍 | `python3 scripts/coupling-audit.py imports` | 0 유지 |
| application fan-out 모듈 수 | 9개 | `python3 scripts/coupling-audit.py imports` | ad 포함 366 import |
| application out import | 366 | `python3 scripts/coupling-audit.py imports` | ad 13 import 포함 |
| transaction 영역 총계 | 397개 | `python3 scripts/coupling-audit.py tx-static` | 정적 필드 추적 |
| 타 모듈 호출 포함 transaction 영역 | 36개 | `python3 scripts/coupling-audit.py tx-static` | application 13/23, order 19/133, admission 3/18, catalog 1/40 |
| application 교차 소유 table 읽기 | 2지점 | `python3 scripts/coupling-audit.py sql` | `admission_ticket`, `purchase_order`, ADR-0141 예외 |
| application 교차 소유 table 쓰기 | 1지점 | `python3 scripts/coupling-audit.py sql` | `admission_ticket` tombstone purge |
| domain 모듈 교차 소유 SQL | 0지점 | `ModularDataOwnershipTest` | `sql` script의 app table 기준과 함께 확인 |

### 모듈별 transaction 기준선

| 모듈 | transaction 영역 | 타 모듈 호출 포함 |
|---|---:|---:|
| account | 35 | 0 |
| ad | 25 | 0 |
| admission | 18 | 3 |
| ai | 1 | 0 |
| application | 23 | 13 |
| catalog | 40 | 1 |
| inventory | 9 | 0 |
| inventory-location | 11 | 0 |
| order | 133 | 19 |
| payment | 34 | 0 |
| settlement | 68 | 0 |

## guard 구현과 target

| guard | 현재 구현 | P0 target |
|---|---|---|
| table 소유권 | `ModularDataOwnershipTest.everyCreatedTableHasOneOwnerAndEachRuleMatchesATable` | migration table과 manifest 1:1, stale rule 0 |
| 교차 소유 SQL | `ModularDataOwnershipTest.domainModulesDoNotWriteOrReadAnotherModulesTables`, `applicationWritesOnlyDeclaredDomainMaintenanceTables`, `applicationReadsOnlyDeclaredDomainTables` | 새 교차 소유 SQL 0, application 예외는 ADR-0141 2 table만, P2와 P3에서 예외 제거 |
| 모듈 의존 | `ModuleBoundaryTest.dependenciesRespectLayeredModulePackages`, `domainModulesExposeServicesOnlyAsContracts` | 새 모듈 간 type 의존은 P0 경계표와 같은 PR에서만 허용, `application`의 AI와 client 예외 유지 |
| 정적 결합 기준선 | `scripts/coupling-audit.py` ad 포함 정정, 이 문서 기준선 | P1 착수 시 import, tx-static, sql 기준선 ratchet 고정, 새 위반 CI 실패 |
| transaction 경계 | `scripts/coupling-audit.py tx-static` 기준선 | P2에서 핵심 흐름 36개 중 금융 4경계 호출 제거, P3에서 전역 36에서 0 목표, 공유 transaction 0 전까지 cutover 금지 |

- P0에서 새 Java guard 추가 0건. 기존 ArchUnit과 소유권 test, 정정된 audit script를 구현 기준선으로 사용
- P1에서 `tx-static`과 `sql` 결과 자동 ratchet CI 검사 추가
- `ModuleBoundaryTest`와 `ModularDataOwnershipTest`는 P0 변경 후에도 통과 필요. 실패 시 production 코드 수정 전에 경계표, manifest, ADR 먼저 갱신

## rollback과 중단 기준

- P0 산출물은 문서, baseline, audit script, guard test만 변경. production `application.yml` 기본값, Flyway migration, Kafka relay와 consumer 기본값, API 응답 계약 변경 시 P0 범위 위반으로 되돌림
- P1 shadow 불일치 1건 이상, consumer lag 또는 DLQ age 기준 초과, 중복, 역전, 재시작 위반 1건 이상 시 해당 경로 승격 중단과 rollback
- P2 공유 transaction 0 미달, 중복 capture 또는 refund, 원장 불일치, 주문 invariant 위반 1건 이상 시 해당 경계 cutover 중단
- P3 물리 분리 비용이 측정 이득보다 크거나 운영 인력 부족 시 통합 상태 유지와 schema, role 분리 대체. 분리 결정 번복 시 rollback 절차와 데이터 소유권 이관 함께 기록
- rollback 데이터 손실 또는 중복 위험 시 cutover 금지. old sync path와 임시 flag 제거는 P4에서 shadow, 장애, 부하 검증 뒤에만 실행

## P0에서 바꾸지 않는 것

- `application.yml`의 Kafka relay, consumer, DLQ, pool 기본값
- Flyway migration과 DB 연결, transaction 격리, lock 정책
- HTTP API와 이벤트 payload의 runtime 의미, 기존 schemaVersion
- `Atlas-application`에서 도메인 모듈로의 기존 호출 경로와 기존 outbox, inbox producer, consumer
- 새 JVM, 새 DB, 새 Kafka topic의 production 배포

## 검증

- `python3 scripts/coupling-audit.py imports|tx-static|sql` 실행 결과를 이 문서 기준선에 기록
- `./gradlew :Atlas-application:test --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.ModularDataOwnershipTest'` 통과
- Markdown lint 통과
- 상세 실행 결과와 환경은 PR 본문과 CI run에 기록
