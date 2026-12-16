# EXP-208 잔여 EDA·분산 한계 검증과 실측

- 상태: 검증 완료
- 날짜: 2026-12-16
- 관련: [ADR-0186](../02-decisions/adr/ADR-0186-ad-dispute-allocation-and-daily-snapshot.md), [ADR-0187](../02-decisions/adr/ADR-0187-eda-event-contract-dlq-replay-and-owner-reads.md), [#1312](https://github.com/Neo1228/ATLAS/issues/1312)

## 조건

- JDK 25, Testcontainers PostgreSQL 18.6, Redis 7.4, Docker Colima socket.
- 광고 보정 probe: 600개 `CHARGED` 예약·`CONVERSION` 이벤트·항목 스냅숏·`COMPLETED` 환불 1건을 실제 PostgreSQL에 넣고 `AdServingService.reconcileConversionAdjustments()` 두 번 실행. probe 테스트는 일회성으로 실행하고 저장소에서 제거했다.
- admission 후보 조회: 별도 PostgreSQL 18.6에 `admission_ticket` 1,000,000행(만료 500,000, 미래 500,000)과 `admission_ticket_expiry_idx(expires_at, ticket_id)` 부분 인덱스를 만든 뒤 `VACUUM ANALYZE`와 `EXPLAIN (ANALYZE, BUFFERS, TIMING)`을 같은 세션에서 두 번 실행.

## 결과

### 광고 전환 보정 처리량

| 실행 | 전환 수 | 결과 | 시간 | 처리량 |
|---|---:|---|---:|---:|
| 첫 reconciliation | 600 | 보정 600건 | 4,450.4ms | 134.8건/s |
| 같은 데이터 재실행 | 600 | 신규 보정 0건 | 1,591.1ms | 멱등 |

- EXP-205 가정(전환 100/s, 10% 환불, 2행/건 = 20건/s, 30초 poll, batch 200)에서 30초 backlog 600건을 한 번에 처리하는 시간이 4.45초다. poll 간격을 더한 단순 상한은 약 34.5초로 60초 목표 아래지만, 이는 p95 분포가 아니라 clean 단건 완료 시간이다.
- 원 전환 불변, refund·dispute·reversal 잔여 상한, 일별 스냅숏 고정은 `AdServingIntegrationTest` 15개 이상 항목이 통과했다.

### Admission 만료 후보 조회 비용

| 실행 | 실행 시간 | 버퍼 | 계획 |
|---|---:|---|---|
| 첫 조회 | 0.859ms | hit 76 / read 128 / written 55 | `Index Scan using admission_ticket_expiry_idx`, `Limit`, Sort 없음 |
| 같은 세션 두 번째 조회 | 0.078ms | hit 204 | 동일 index scan, Sort 없음 |

- 100만 행에서도 만료 후보 200건 조회가 1ms 미만이고 `Seq Scan`·`Sort`가 없다. JVM cursor 제거 뒤 매 tick 처음부터 조회해도 이 비용 범위다.

### EDA 계약·DLQ·소유권

- `ModularDataOwnershipTest`와 `ModuleBoundaryTest` 통과. `coupling-audit.py sql`의 application 교차 소유 read는 11건에서 2건(`admission_ticket`, `purchase_order` — ADR-0141 tombstone purge 허용)으로 줄고 write는 1건만 남았다.
- `EventDeadLetterOperatorServiceTest`·`EventDeadLetterOperatorSecurityTest`: 이벤트 id/schema header, DLQ inspect/replay bounded batch, header 보존, 권한 분리 검증 통과.
- `ProductChangeEventIntegrationTest`, `NotificationEventConfigurationTest`, `EventBrokerPublishersEnvelopeTest`, `ReconciliationFindingServiceTest` 통과.

## 한계

- 광고 보정 probe는 단일 JVM·소규모 600건 clean 실행이며 지연 p95/p99 분포를 측정하지 않았다. 운영 규모에서는 poll 간격·DB 경합을 함께 측정해야 한다.
- admission 조회 비용은 synthetic index-only table 기준이고 실제 동시 write·lock 경합은 포함하지 않는다.
- DLQ 재처리 API는 실제 Kafka end-to-end 운영 시험이 아니라 unit/service 경계와 보안 시험으로 검증했다. Kafka retention 14일은 토픽 설정 계약이며 브로커 정책이 적용됐는지는 배포 환경에서 확인해야 한다.
