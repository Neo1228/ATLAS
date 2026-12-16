# EXP-217 장애 전파 방지 검증

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — 코드, 단위, PostgreSQL/Kafka 통합 검증, 새 부하 run 0건
- 상태: 검증 완료(단위, 통합)
- 날짜: 2026-12-16
- 관련: [ADR-0196](../02-decisions/adr/ADR-0196-failure-propagation-isolation.md), [#1327](https://github.com/Neo1228/ATLAS/issues/1327)

## 문제 정의

- 한 의존성 실패가 다른 도메인의 scheduler, sweep row, transaction, retry 예산을 소진하는 경로 점검
- 원격 호출이 DB transaction 안에 남아 rollback 뒤 외부 상태만 바뀌는 경계 점검
- Redis, location, Kafka, SMTP 실패 분류와 consumer poison 처리 점검

## 조건

- 정적 코드·config 감사 4개 병렬 에이전트(HTTP, scheduler, infra, domain flow)
- 단위, 통합 검증: JDK 25, Spring Boot 4.1.2, Testcontainers PostgreSQL, Redis, Kafka
- 새 부하 실험 0건, 운영 latency 분포 미측정

## 결과

### 1. 수정 전 문제와 수정 후 동작

| 영역 | 수정 전 | 수정 후 | 검증 |
|---|---|---|---|
| finalizer claim 보상 | RESERVED workflow를 cancel한 뒤 환불 가능 | terminal+released 조건만 확인, cancel 호출 0건 | `CheckoutBehaviorTest` |
| 원격 restock 경계 | webhook transaction 안에서 원격 HTTP 호출 | 상위 transaction active 시 dispatch 생략, worker가 commit 뒤 처리 | `OrderRefundServiceImplTest` |
| 원격 checkout 만료·취소 | 로컬 `inventory.releaseAll` 호출로 `NOT_FOUND` | CANCEL_PENDING intent와 원격 취소 경로 사용 | `RemoteReservationCheckoutIntegrationTest` |
| 결제 복구 유지보수 실패 | 정리 stage 실패 시 claimNextDue 미호출 | 실패 기록 후 due job claim 계속 | `PaymentRecoverySchedulerTest` |
| scheduler 공유 | 구독청구가 결제 복구 pool, 스캔이 알림 pool, PayPal 대조, payout, 1초 sweep이 기본 pool 공유 | 전용 pool 5개 추가, 분리 | config·테스트 |
| Kafka publish 실패 | 실패 시 attempts 증가, 10회 뒤 FAILED | attempts 되돌림, PENDING 재대기 | `AccountNotificationOutboxIntegrationTest` |
| Kafka 알림 SMTP retry | 3회, 약 3초 뒤 DLQ | 5회, 5초→1분, 약 75초 뒤 DLQ, poll batch 5 | `NotificationEventConfigurationTest`, config |
| admission gate | location 실패를 Redis breaker로 오분류 | `location_unavailable`로 분리, breaker 유지 | `StockAdmissionGateTest` |
| FX cold cache | backoff 중에도 delegate 호출 반복 | backoff 중 빠른 `PAYMENT_PROVIDER_UNAVAILABLE` | `CachingExchangeRateProviderTest` |
| 상품 변경 poison | 필수 필드 누락 event가 read model upsert에서 실패해 rewind 무한 반복 | 필수 필드 누락 event를 DLQ로 분류 | `ProductChangeEventConsumerIntegrationTest` |
| env 설정 도달성 | ad frequency cap·3개 relay env가 config에 미도달 | `${ENV:기본값}` 매핑 추가, read model DB timeout 추가 | `ConfigEnvVarReachabilityTest` |

### 2. 정량 검증 포인트

- `StockAdmissionGateTest`: location 실패 1회 뒤 `fail_open{reason=location_unavailable}=1`, `breaker_open=0`, 다음 정상 요청 승인
- `CachingExchangeRateProviderTest`: 콜드 캐시 실패 뒤 20회 요청에서 delegate 호출 1회, 각 요청 빠른 `PaymentException`
- `AccountNotificationOutboxIntegrationTest`: publish 실패 뒤 outbox row 1건 유지, attempts 0
- `CheckoutBehaviorTest`: RESERVED workflow 보상 대기에서 `coordinator.cancel` 호출 0건, 상태 `INVENTORY_CLAIM_PENDING` 유지
- `OrderRefundServiceImplTest`: 활성 외부 transaction에서 `restock.dispatch` 호출 0건

## 개선 전후

| 항목 | 개선 전 | 개선 후 | 근거 |
|---|---:|---:|---|
| 공유 scheduler pool로 인한 장기 작업 차단 위험 | 0개 격리 | 전용 pool 5개 | `SchedulingConfiguration` |
| poison row가 같은 batch를 중단 | 주문, checkout, 예약, 재입고 4개 경로 | per-row catch 4개 경로 | 코드, 테스트 |
| publish 실패가 SMTP 예산 소진 | FAILED 전환 가능 | PENDING 유지, attempts 0 | 통합 검증 |
| 알림 consumer SMTP 재시도 창 | 약 3초 | 약 75초 | config·단위 |
| location 실패의 Redis breaker 전파 | 전체 SKU breaker open | breaker 유지, 사유 분리 | 통합 검증 |
| FX cold cache backoff 호출 | 요청마다 delegate 호출 | 20회 요청에 delegate 1회 | 단위 |
| 상품 변경 필수 필드 누락 | upsert 실패, 무한 rewind | DLQ 1건, 나머지 계속 | Kafka 통합 |
| env 미도달 키 | 0개 매핑 | 4개 블록 매핑 | config 검증 |

## GUI

![failure-propagation-evidence](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-133x/failure-propagation-evidence.png)

- 실제 JUnit XML 결과를 요약한 terminal 캡처, 1500x360, sha256 `b8b5d22fd74c9159c60e89b47e0456eddb82366d538796e628f1466618915cd6`, 2026-12-16 UTC
- 생성 명령: `vhs` terminal 녹화, `ffmpeg -sseof -0.5` 최종 frame PNG 추출
- 대상: CheckoutBehaviorTest, OrderRefundServiceImplTest, PaymentRecoverySchedulerTest, CachingExchangeRateProviderTest, StockAdmissionGateTest, AccountNotificationOutboxIntegrationTest, ProductChangeEventConsumerIntegrationTest, RemoteReservationCheckoutIntegrationTest
- Grafana 캡처 0건: 새 부하 실험 0건의 단위·통합 검증이며 Grafana 패널 지표 0건, 실제 테스트 결과 terminal 캡처로 대체

## 검증

| 검증 | 명령 | 결과 |
|---|---|---|
| 주문, 환불, 복구 단위 | `./gradlew :Atlas-order:test --tests 'com.atlas.order.service.impl.CheckoutBehaviorTest' --tests 'com.atlas.order.service.impl.OrderRefundServiceImplTest' :Atlas-application:test --tests '*PaymentRecoverySchedulerTest'` | 통과 |
| FX backoff | `./gradlew :Atlas-payment:test --tests '*CachingExchangeRateProviderTest'` | 통과 |
| 통합 | `./gradlew --no-daemon :Atlas-application:test --tests '*AccountNotificationOutboxIntegrationTest' --tests '*StockAdmissionGateTest' --tests '*ProductChangeEventConsumerIntegrationTest' --tests '*RemoteReservationCheckoutIntegrationTest'` | 통과 |
| config | `./gradlew :Atlas-application:test --tests '*ConfigEnvVarReachabilityTest'` | 통과 |
| 문서 lint | markdownlint, doc-style | 통과 |

## 한계

- 새 부하·장애 주입 실험 0건, 실제 운영 장애 시 drop 분포 미측정
- PayPal bulkhead·circuit breaker 기본값, callback DNS 재검증, 정산 projection poison 정책, read model pool budget 합산은 후속
- Kafka 알림 consumer 재시도 상한은 안전한 장애 창이 아니라 75초 실무 상한
- env 매핑은 목록의 4개 블록이며 모든 하이픈 키의 자동 강제 0건
