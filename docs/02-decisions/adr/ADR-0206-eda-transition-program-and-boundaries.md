# ADR-0206: EDA 전환 프로그램과 배포 데이터 소유권 경계

- 상태: 채택
- 날짜: 2026-12-17
- 관련: [#1359](https://github.com/Neo1228/ATLAS/issues/1359), [#1360](https://github.com/Neo1228/ATLAS/issues/1360), [ADR-0163](ADR-0163-service-split-scoring-and-saga-pattern.md), [ADR-0179](ADR-0179-eda-transition-preconditions-and-evidence.md), [ADR-0141](ADR-0141-module-table-ownership.md), [EDA 전환 배포 경계와 기준선](../eda-transition-boundaries.md), [EDA 이벤트 계약 목록](../eda-event-contracts.md), [도메인별 처리 순서와 조회 최신성](../domain-ordering-and-freshness.md)
- 관련 결정: [D-291](../../00-governance/decision-log.md)
- 측정: `python3 scripts/coupling-audit.py imports`, `tx-static`, `sql` (2026-12-17, `main` `628bfb58`)

## 문제

- ADR-0163의 서비스 분리 기각 결정과 ADR-0179의 EDA 전환 구현 0건, Kafka relay 기본 꺼짐 유지 결정이 현재 기록
- 사용자의 명시적 이벤트 기반 분산 환경 전면 전환 요구와 현재 ADR의 충돌
- 새 결정과 rollback 기준이 없으면 P1 이후 작업의 근거 부재
- 현재 정적 기준선: 모듈 쌍 import 21쌍, application fan-out 9모듈 366 import, 타 모듈 호출 포함 transaction 영역 36개, application 교차 소유 table 접근 3지점(읽기 2, 쓰기 1)
- 기존 audit script의 `Atlas-ad` 누락으로 이전 수치 과소 계상
- 물리 DB와 JVM만 먼저 늘리면 데이터 소유권과 transaction 경계가 남은 상태에서 dual write와 분산 transaction 위험 증가

## 결정

1. **ADR-0163과 ADR-0179의 현재 결정 대체**
   - ADR-0163의 `서비스 분리 구현 0건, modular monolith 유지` 결정과 ADR-0179의 `EDA 메시징 전환 구현 0건, Kafka relay 기본 꺼짐 유지` 결정을 이 ADR로 대체
   - ADR-0163의 C1(데이터 소유권 분리, 공유 transaction 0건) 선행 조건, saga와 보상 transaction 적용 범위, 정적 계측과 실험 결과는 전환의 안전 기준으로 유지
   - ADR-0179의 이벤트 계약, 소유권, 관측 안전장치와 외부 조사 근거는 P1~P4에서 재사용. 과거 기록의 결정 문장은 소급 수정하지 않고 상태 줄에 대체 관계만 기록
2. **P0~P4 단계 프로그램 착수**
   - P0: 결정, 배포 경계, 데이터 소유권, 이벤트와 동기 API 계약, 정적 결합 기준선, guard 기준 고정
   - P1: 기존 이벤트 경로의 shadow 대사, 장애 시험, 승격 조건 검증
   - P2: 주문, 결제, 재고, 정산 핵심 흐름을 local transaction과 process manager, command/event로 전환
   - P3: 나머지 경계 전환과 측정 조건에 따른 선택적 JVM, DB 분리
   - P4: cutover, rollback, 장애와 부하 검증, 기존 동기 경로 제거
3. **논리 경계와 데이터 소유권 우선, 물리 분리는 조건에 따른 결정**
   - 논리 경계는 application-platform, account, catalog, admission, inventory, inventory-location, order, payment, settlement, ad, ai의 11개
   - 11개 모듈의 11개 서비스와 DB 기계 분리 0건
   - `config/module-table-ownership.txt`의 59개 rule을 table 소유권 정본으로 유지. 각 경계는 자기 table만 쓰고 다른 경계 table 직접 SQL 접근 0건
   - P0 물리 토폴로지는 application PostgreSQL 1개, inventory-location PostgreSQL 1개, 선택 search와 projection DB 2개. 물리 JVM과 DB 추가는 P3 조건표의 측정값과 비용 비교를 통과할 때만 허용
   - `inventory-location`은 이미 분리된 대조 경계로 유지. application-platform은 도메인 table 소유 0건
4. **동기 API와 이벤트 경계 분리**
   - 금액, 재고, 권한, read-after-write 판정과 사용자 동기 조회는 owning context primary read와 API 유지
   - 상태 전파, 후속 처리, 읽기 모델, 비핵심 fanout은 Kafka event/command와 outbox/inbox로 전환
   - 금융 흐름은 DB process manager가 조정하고 외부 PayPal 호출은 transaction 밖에서 같은 request ID, provider call claim, recovery로 수렴. exactly-once 가정 0건
   - `202 + polling` 후속 처리는 API 계약과 polling 상태 조회를 먼저 고정
5. **기준선과 guard 고정**
   - 정적 기준선은 `docs/02-decisions/eda-transition-boundaries.md`에 기록. `scripts/coupling-audit.py`는 `Atlas-ad`를 포함하도록 정정
   - `ModuleBoundaryTest`와 `ModularDataOwnershipTest`를 P0의 기존 guard로 사용. 새 교차 소유 SQL, 새 물리 경계, 새 모듈 의존은 경계표, manifest, ADR을 먼저 갱신
   - P1에서 `tx-static`과 `sql` 결과를 자동 ratchet으로 고정. P2와 P3 완료 전에는 36개 공유 transaction 영역의 0건 주장 금지
6. **P0 production 동작 변경 0건**
   - `application.yml` 기본값, Flyway migration, Kafka 기본 경로, API와 이벤트 schemaVersion, lock과 transaction 정책 변경 0건
   - P0 산출물은 문서, audit script 정정, 기준선과 guard 검증 결과

## 조건부 판단

| 조건 | 결정 |
|---|---|
| 경계가 자기 table만 쓰고 공유 transaction 0건 | 독립 JVM과 DB를 바로 늘리지 않고 배포, 장애 격리, 부하, 데이터량을 먼저 측정 |
| 다른 경계 table을 직접 SQL로 읽거나 쓰는 경우 | 소유 context 공개 계약으로 이동 또는 공동 경계로 재분류. 교차 소유 SQL이 남으면 cutover 금지 |
| 같은 transaction에서 다른 모듈 service 호출 | P2와 P3 전환 대상으로 기록. 공유 transaction 0 전에는 해당 경계의 Kafka 기본 경로 승격 금지 |
| shadow 불일치, 중복, 역전, DLQ, rebalance 시험 실패 | 해당 경로 승격과 cutover 중단. 원인 수정과 shadow 재실행 뒤 재개 |
| 물리 분리 비용이 측정 이득보다 크거나 운영 인력이 부족 | schema와 role 분리 또는 통합 유지. 재검토 조건과 수치 기록 |
| rollback에 데이터 손실 또는 중복 위험 | cutover 금지. migration, outbox replay, 복구 절차를 먼저 검증 |
| 금액, 재고, 권한, read-after-write 응답 | owning context primary read와 동기 API 유지. projection 판정 사용 0건 |

## 대안

| 대안 | 기각 이유 |
|---|---|
| ADR-0163과 ADR-0179의 현재 결정 유지 | 사용자의 명시적 전환 요구와 충돌, P1 이후 작업 근거 부재 |
| 즉시 11개 서비스와 11개 DB 분리 | 데이터 소유권, 공유 transaction, 이벤트 계약 기준선 부재로 dual write와 분산 consistency 위험 증가 |
| Kafka 먼저 기본 활성화 | 기존 이벤트 경로의 shadow, 장애, rollback 검증 부재. shared transaction 잔존 상태에서 broker 추가는 장애 영역만 증가 |
| 물리 DB 통합 고정 | 조건부 분리 요구와 충돌. 물리 개수는 조건표로 유연하게 결정 |
| event sourcing 전면 도입 | 저장 원천 교체는 별도 ADR 수준. 이번 목표는 경계 간 상태 전파의 분산화 |

## 결과

- 기존 ADR의 결정 문장은 역사 기록으로 남기고 상태 줄에 [ADR-0206](ADR-0206-eda-transition-program-and-boundaries.md) 대체 기록
- `eda-transition-boundaries.md`에 경계, DB 소유권, 정적 기준선, rollback 기준 기록
- `eda-event-contracts.md`에 구현과 옵트인 이벤트 및 P2 설계 이벤트의 topic, key, eventId, schemaVersion, ordering, DLQ, 호환 시험 기록
- `domain-ordering-and-freshness.md`에 동기 API 유지와 이벤트 전환 대상 분류
- production 코드, migration, 기본 설정 변경 0건

## 검증

- `python3 scripts/coupling-audit.py imports|tx-static|sql` 실행 결과를 `eda-transition-boundaries.md` 기준선에 반영
- `./gradlew :Atlas-application:test --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.ModularDataOwnershipTest'` 통과
- Markdown lint 통과
- CI와 PR 본문에 실행 결과 기록

## 한계

- 본 결정은 전환 프로그램 착수 결정이며 성능과 비용 이득 측정 결과 아님
- P2 설계 이벤트의 topic, retention, payload 필드는 구현 전 계약 시험과 함께 확정
- P0 기준선은 정적 소스와 SQL literal 계측이며 런타임 호출 빈도와 실제 운영 부하 미반영
