# EXP-206 EDA relay와 분산 경계 보강 검증

- 상태: 검증 완료
- 날짜: 2026-12-16
- 관련: [ADR-0184](../02-decisions/adr/ADR-0184-lease-clock-and-relay-fencing.md), [#1297](https://github.com/Neo1228/ATLAS/issues/1297)

## 검증 명령과 결과

- com.atlas.catalog.ProductChangeEventIntegrationTest — lease token fencing, stale token 거부, publish가 transaction 밖에서 실행되는지 검증. 통과.
- com.atlas.application.service.ReservationWebhookSchedulerTest, PaymentRecoverySchedulerTest — lease Duration·retry delay·DB 기준 API mock 검증. 통과.
- com.atlas.application.filter.RedisGlobalConcurrencyGateTest, com.atlas.application.provider.ad.RedisAdFrequencyCapTest — Redis 서버 시각 Lua로 전역 한도·빈도 창 통과.
- com.atlas.admission.service.impl.AdmissionServiceTest, com.atlas.admission.AdmissionExpiryTransactionIntegrationTest, com.atlas.ScheduledExpiryMultiInstanceIntegrationTest — BUSY pair cursor 재시도와 다중 인스턴스 expiry 통과.
- com.atlas.order.service.impl.CheckoutBehaviorTest, com.atlas.order.LocationReservationServiceIntegrationTest — finalizer lease DB 시각·renew, reservation webhook outbox DB 시각 claim 통과.
- com.atlas.schema.BaselineSchemaIntegrationTest — V62/V63 migration 적용과 table 수 105 확인.
- com.atlas.application.service.ProductChangeEventConsumerIntegrationTest — Kafka 중복·역전·malformed 레코드 수렴 통과.
- `JAVA_HOME=/opt/homebrew/opt/openjdk@25 ./gradlew :Atlas-application:test ... --console=plain` 등 대상 테스트 통과.

## 한계

- 부하·장애 주입 재측정은 하지 않았다. Kafka send 중 DB transaction 비점유와 fencing은 구조 시험, 다중 replica 중복 전송 방지는 DB 조건 시험으로 확인했다.
- checkout finalizer remote 호출 중 lease 만료 시 중복 원격 호출 가능성은 여전히 외부 idempotency key와 owner 확인에 의존한다.
- Redis `TIME` 명령을 허용하지 않는 관리형 Redis는 배포 전 확인이 필요하다.
- admission cursor는 replica별로 남아 중복 스캔 비용이 있을 수 있다.
