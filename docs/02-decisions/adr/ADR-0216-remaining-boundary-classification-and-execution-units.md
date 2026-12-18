# ADR-0216: 잔여 경계 분류와 실행 단위

- 상태: 채택
- 날짜: 2026-12-17
- 관련: [#1363](https://github.com/Neo1228/ATLAS/issues/1363), [ADR-0141](ADR-0141-module-table-ownership.md), [ADR-0168](ADR-0168-catalog-search-read-model-event-sync.md), [ADR-0190](ADR-0190-domain-ordering-freshness-and-terminology.md), [ADR-0221](ADR-0221-readmodel-separate-runtime-result.md)
- 관련 결정: [D-304](../../00-governance/decision-log.md)

## 문제

- 남은 모듈 간 의존의 성격(읽기, 명령, 상태 전파)이 문서마다 흩어져 전환 순서와 실행 단위 판단 근거 부재
- application의 `AdmissionTombstonePurgeRepository`가 `admission_ticket`과 `purchase_order`를 한 SQL로 접근하는 교차 소유 SQL 1건 잔존

## 측정: coupling-audit, main b2525611

| 항목 | 값 |
|---|---|
| 도메인 모듈 양방향 import 쌍 | 0 |
| application 교차 소유 SQL(변경 전) | 2지점(admission 읽기·쓰기, order 읽기) |
| application 교차 소유 SQL(변경 후) | 0지점 |
| 교차 모듈 호출 transaction 영역 | order 21, application 13, catalog 1 |

## 경계 분류

| 경계 | import 수 | 성격 | 결정 |
|---|---|---|---|
| catalog → inventory, SKU 등록 뒤 pool 생성 | 2 | 상태 전파 | [ADR-0215](ADR-0215-checkout-prepare-and-sku-pool-transaction-split.md) outbox, [ADR-0219](ADR-0219-cross-module-transaction-split.md) cutover로 flag 삭제와 기본 경로 |
| admission → catalog, 주문 가능 SKU | 5 | 즉시 read | API 계약 유지, read model은 freshness 한도가 필요한 검색에만 적용 |
| ad → order, 전환과 귀속 | 8 | 일 마감 read | `OrderService` 계약 유지, 일 단위 배치라 staleness 허용 |
| ai → order, catalog, payment | 21 | 읽기와 권고 입력 | 기본 꺼짐 모듈, 읽기 계약 유지 |
| application → 도메인 | 390 | 조립 | 허용 목록은 `ModularDataOwnershipTest`, 교차 소유 SQL 0건으로 고정 |
| admission tombstone 정리 | - | 교차 소유 SQL | 이번 변경에서 3단계 계약으로 분리 |
| order → catalog, inventory, payment, settlement, admission | 93 | 주문 흐름의 동기 API 계약 | transaction 밖 명시적 모듈 계약 유지, transaction 영역은 [ADR-0219](ADR-0219-cross-module-transaction-split.md)로 분리 |

## 결정

1. tombstone 정리를 세 단계로 분리하고 application 예외 2건을 삭제
   - `AdmissionTombstoneService.candidates`: admission이 자기 table에서 후보 선택(read-only transaction)
   - `OrderService.referencedTicketIds`: order가 주문이 참조하는 ticket id 반환(read-only)
   - `AdmissionTombstoneService.delete`: admission이 후보 조건(상태, `checkout_started_at IS NULL`)을 다시 확인하고 `SKIP LOCKED`로 삭제
   - 변경 전 한 SQL의 원자성은 사라지고 단계 사이 경쟁 구간 1곳
   - 방어: 종료 상태이며 checkout을 시작한 적 없는 ticket에는 주문이 생기지 않는 도메인 불변식과 삭제 시점 재확인
2. `APPLICATION_WRITE_EXCEPTIONS`와 `APPLICATION_READ_EXCEPTIONS`를 비움, 새 예외는 이 ADR 개정 없이는 추가 불가
3. read model 재색인은 원본 `product` 전체 스캔과 version-gated upsert, `ProductSearchReindexIntegrationTest`로 유실 복구와 재실행 멱등을 검증

## 실행 단위 조건표

| 조건 | 단위 |
|---|---|
| 소유권만 분리, 독립 배포와 부하와 장애 격리 요구 0건 | 같은 JVM과 DB cluster, table 소유권 manifest로 유지 |
| pool, CPU 경합이 다른 경계 p95에 전파되는 측정 근거 존재 | 해당 경계만 JVM 또는 pool 분리(역할 설정) |
| 독립 migration, backup, 복구 주기 요구 | 독립 DB 후보(`inventory-location`, 검색 read model, 정산 조회 투영 3건이 현재 이 형태). 3건 모두 별도 JVM과 DB 정지, 시작, 수렴 실행 증거 확보: `inventory-location`은 [ADR-0220](ADR-0220-separate-runtime-execution-result.md), 검색 read model과 정산 조회 투영은 [ADR-0221](ADR-0221-readmodel-separate-runtime-result.md) |
| 데이터 적고 조회 단순 | read model과 별도 브로커 추가 0건 |

현재 별도 DB 3건 외 추가 분리 0건, 새 분리는 측정 근거 없이 결정하지 않음

## 한계

- tombstone 정리의 단계 사이 경쟁은 통합 시험에서 재현 0건, 삭제 시점 조건 재확인에 의존
- 별도 JVM과 DB 기동, 중지, rollback 시험은 기존 역할 설정 시험 범위, 본 PR에서 신규 실행 0건(`inventory-location`의 정지와 시작 실행은 [ADR-0220](ADR-0220-separate-runtime-execution-result.md), 검색 read model과 정산 조회 투영은 [ADR-0221](ADR-0221-readmodel-separate-runtime-result.md)에서 추가)
