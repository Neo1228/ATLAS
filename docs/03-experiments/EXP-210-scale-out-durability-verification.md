# EXP-210 스케일 아웃·내구성 코드·설정 검증

- 상태: 검증 완료
- 날짜: 2026-12-16
- 관련: [ADR-0189](../02-decisions/adr/ADR-0189-scale-out-lifecycle-and-lease-durability.md), [scalability-durability-system-design](../02-decisions/scalability-durability-system-design.md), [#1316](https://github.com/Neo1228/ATLAS/issues/1316)

## 목적

시스템 설계 면접 관점에서 확장성·내구성 공백을 조사한 뒤, 코드·설정 변경이 기본 동작과 경계를 깨지 않는지 확인한다.

## 선행 외부 조사

| REF | 출처 | 확인한 내용 | 반영 |
|---|---|---|---|
| REF-169 | AWS Builders' Library, Workload isolation using shuffle-sharding | 전용 shard 조합으로 장애·과부하 영향 범위를 줄이는 isolation | hot tenant 격리 후보와 후속 조건 명시 |
| REF-170 | AWS Builders' Library, Avoiding insurmountable queue backlogs | backlog의 양뿐 아니라 age·first-attempt·backpressure·우선순위·DLQ 관측이 필요 | queue age·DLQ timestamp·graceful lifecycle 기준 |
| REF-171 | Google SRE, Distributed Periodic Scheduling with Cron | 분산 cron은 ownership·failover·partial launch·idempotency를 다뤄야 함 | claim/lease/fencing과 제한적 leader 경계 |
| REF-172 | Meta Engineering, Scaling services with Shard Manager | stateless web과 상태 있는 shard의 소유·failover·rebalance 차이 | DB state owner·claimable worker·향후 shard ownership 조건 |

## 변경 검증

- `server.shutdown: graceful`, `spring.lifecycle.timeout-per-shutdown-phase`, management health probes enabled 설정을 YAML 파싱·애플리케이션 컨텍스트 시험으로 확인한다.
- `AccountNotificationRepository`의 claim·reschedule은 DB `clock_timestamp()`를 사용하고 `lease_owner` 조건부 완료·재예약을 유지한다. `:Atlas-account:test` 통과.
- `ProductSearchReadPoolConfigurationTest`: 읽기 전용 routed transaction만 read pool로 가고 쓰기·다른 read transaction은 app pool로 가는 계약 유지. 공개 `searchProducts`·`listProductsPage`·`findProduct`를 기본 routed 목록에 추가.
- `SettlementEntryEventConsumerTest`, `EventEnvelopeHeadersTest`, `EventDeadLetterOperatorServiceTest`, `EventDeadLetterOperatorSecurityTest`, `ServiceLayerBoundaryTest`, `ModuleBoundaryTest` 통과.
- `ModularDataOwnershipTest`: application 교차 소유 read 허용 2건·write 1건 유지.

## 실행 명령

```sh
JAVA_HOME=/opt/homebrew/opt/openjdk@25 ./gradlew :Atlas-account:test :Atlas-catalog:test \
  --tests 'com.atlas.catalog.config.ProductSearchReadPoolConfigurationTest' --console=plain
JAVA_HOME=/opt/homebrew/opt/openjdk@25 ./gradlew :Atlas-application:test \
  --tests 'com.atlas.application.service.EventDeadLetterOperatorServiceTest' \
  --tests 'com.atlas.application.EventDeadLetterOperatorSecurityTest' \
  --tests 'com.atlas.application.service.SettlementEntryEventConsumerTest' \
  --tests 'com.atlas.application.service.EventEnvelopeHeadersTest' \
  --tests 'com.atlas.ServiceLayerBoundaryTest' --tests 'com.atlas.ModuleBoundaryTest' --console=plain
```

## 결과와 한계

- 위 targeted 테스트가 통과하는 것으로 코드·설정 계약을 확인한다. 전체 CI 결과는 PR 체크로 기록한다.
- 이 실험은 부하·장애 재측정이 아니다. read replica lag, queue age, DLQ age의 운영 분포, graceful shutdown 중 in-flight 손실 0은 실제 replica·Kafka·부하 환경에서 별도 실측이 필요하다.
- 기존 EXP-037/038/118의 multi-instance 측정과 scaling-bottleneck-map의 로컬 수치를 재사용하며 새 성능 배수를 주장하지 않는다.

## 정정: 읽기 routing 기본값

2026-12-16 [ADR-0190](../02-decisions/adr/ADR-0190-domain-ordering-freshness-and-terminology.md)에서 공개 상품 목록·상세를 기본 routed transaction에 넣은 결정을 정정했다.

| 항목 | 정정 전 | 정정 후 | 근거 |
|---|---|---|---|
| 기본 routed transaction | `searchProducts`, `listProductsPage`, `findProduct` | `searchProducts`만 | replica lag 중 공개 목록·상세가 오래된 가격·상태를 보여 줄 수 있음 |
| 목록·상세 조회 | read replica 후보 | primary DB | 사용자 행동에 직접 영향 |
| 검색 cache·read model | version/TTL 기반 eventual | 유지 | 주문 가능 판정과 분리 |

정정 후 `ProductSearchReadPoolConfigurationTest`와 컴파일 검증을 다시 실행하고 PR CI에서 확인한다.

## 후속 정정

- 공개 상품 read pool 기본 routed transaction은 [ADR-0190](../02-decisions/adr/ADR-0190-domain-ordering-freshness-and-terminology.md)에서 `searchProducts` 1개로 제한, 목록·상세를 기본에 넣은 위 "변경 검증" 서술은 이전 상태 기록
- graceful shutdown, health probe, readiness include와 기본 datasource URL 프로토콜 옵션은 `PlatformConfigurationTest`가 YAML로 확인, read pool 기본값 자체는 `application.yml` 문자열과 `ProductSearchReadPoolConfigurationTest`가 별도 검증
