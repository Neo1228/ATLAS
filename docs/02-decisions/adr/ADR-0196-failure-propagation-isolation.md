# ADR-0196 장애 전파 방지와 격리 경계

- 상태: 채택
- 날짜: 2026-12-16
- 관련: [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md), [ADR-0130](ADR-0130-checkout-claim-rejection-compensation-and-finalizer-fencing.md), [ADR-0138](ADR-0138-multi-provider-llm-failover.md), [ADR-0169](ADR-0169-notification-event-outbox-and-consumer.md), [#1327](https://github.com/Neo1228/ATLAS/issues/1327)
- 관련 실험: [EXP-217](../../03-experiments/EXP-217-failure-propagation-verification.md)

## 문제 정의

- 결제 복구와 구독 청구, 알림 전송과 원장 드리프트 스캔의 single-thread scheduler 공유
- PayPal 일일 대조와 payout worker의 기본 4-thread scheduler 점유, 1초 주기 만료 sweep 지연 위험
- 결제 복구 poll의 만료 정리·승인 재개 실패 시 `claimNextDue` 미호출, 복구 전체 정지
- finalizer `remoteClaimsReleased`의 RESERVED workflow cancel 뒤 환불, ADR-0130 결정 1 위반
- PayPal webhook·pull 대조 transaction 안 원격 restock HTTP 호출, DB 연결과 row lock 유지
- 원격 checkout 만료·취소 API의 로컬 `inventory.releaseAll` 호출, 없는 로컬 예약에서 실패
- Kafka publish 실패의 account notification SMTP 시도 횟수 소진, 20분 장애 뒤 영구 FAILED
- Kafka 알림 consumer 3회·약 3초 재시도, 일시적 SMTP 장애의 즉시 DLQ 이동
- 관리자 admission gate의 location HTTP 실패를 Redis 장애로 분류, 무관한 SKU breaker 차단

## 결정

1. **scheduler 격리**
   - `subscriptionBillingTaskScheduler`, `reconciliationScannerTaskScheduler`, `paypalReconciliationTaskScheduler`(2 threads), `payoutDispatchTaskScheduler`, `expirySweepTaskScheduler`(3 threads) 분리
   - 결제 복구 poll의 `expireExhausted`·`resumeExpiredApprovalWaits` 실패 기록만 남기고 due job claim 계속
2. **row 단위 실패 격리**
   - 주문·checkout 만료 sweep, 예약 workflow recovery, 원격 restock recovery에서 한 row의 RuntimeException이 같은 batch의 다른 row를 막지 않게 보강
3. **원격 claim 보상 계약 복원**
   - `remoteClaimsReleased`는 workflow `FAILED`/`CANCELLED`와 location `RELEASED`/`FAILED`만 읽고 `cancel` 호출 0건
   - 원격 checkout 만료·취소는 `CANCEL_PENDING` intent를 남기고 `finishRemoteCancellation`으로 수렴
4. **transaction 밖 외부 I/O**
   - 환불 최종화에서 상위 transaction active 동안 원격 restock dispatch 생략, `LocationRestockScheduler`의 commit 뒤 실행
5. **알림 재시도 예산 분리**
   - Kafka publish 실패는 `attempts`를 되돌리고 PENDING으로 재대기, SMTP 전달 실패만 시도 횟수 소진
   - Kafka 알림 consumer 기본값 `max-poll-records=5`, `max-attempts=5`, `initial-backoff=PT5S`, `max-backoff=PT1M` 확대
6. **의존성 오류 분류**
   - `StockAdmissionGate`는 `LocationClientException`을 Redis breaker로 전파하지 않고 `location_unavailable` 사유로 기록
   - FX cold cache backoff 동안 delegate 호출을 반복하지 않고 빠른 `PAYMENT_PROVIDER_UNAVAILABLE` 실패
   - 상품 변경 consumer는 필수 필드 누락·version/status 오류를 read model upsert 전에 DLQ로 분류
7. **설정 도달성**
   - ad frequency cap, 주문, 상품, 정산 event relay의 하이픈 키를 `application.yml`의 `${ENV:기본값}`로 연결
   - 정산·검색 read model 기본 JDBC URL에 statement/lock/idle-in-transaction timeout 옵션 추가

## 5W1H

| 항목 | 내용 |
|---|---|
| Who | 주문, 결제, 계약, 광고, 검색 read model의 scheduler와 worker |
| What | scheduler 격리, row 실패 격리, transaction 경계 복원, 알림 retry 예산 분리, 의존성 오류 분류 |
| When | 의존성 장애, poison row, 외부 HTTP 지연, Kafka/SMTP 장애, Redis/location 오류 시 |
| Where | `Atlas-order`, `Atlas-payment`, `Atlas-account`, `Atlas-application` |
| Why | 한 의존성 실패가 무관한 기능의 스레드, row, retry 예산, 상태를 소진하지 않게 보호 |
| How | 전용 pool·per-row catch, transaction active 여부 확인, retry 종류 분리, 예외 클래스별 breaker 분기 |

## 대안과 절충

- 모든 job에 별도 pool: 운영 thread 수 증가와 유휴 자원 발생. 외부 I/O, 장기 대조, 1초 sweep만 분리
- finalizer의 live reservation cancel: 빠른 정리 기대와 달리 캡처된 정상 결제를 환불로 뒤집고 ADR-0130 위반
- 실패 row의 batch 전체 rollback: 단순하지만 poison row가 partition·sweep head를 영구 점유
- Kafka consumer 재시도 무한: SMTP 복구 보장과 달리 max poll interval 위반과 rebalance 위험. 5회와 75초 상한 채택
- transaction 안 restock 즉시 호출: 빠른 응답과 달리 rollback 뒤 원격 재고만 반영되는 불일치 위험

## 검증과 한계

- 검증: `CheckoutBehaviorTest`, `OrderRefundServiceImplTest`, `PaymentRecoverySchedulerTest`, `CachingExchangeRateProviderTest`, `StockAdmissionGateTest`, `AccountNotificationOutboxIntegrationTest`, `ProductChangeEventConsumerIntegrationTest`, `RemoteReservationCheckoutIntegrationTest`
- 결과와 전후 수치는 [EXP-217](../../03-experiments/EXP-217-failure-propagation-verification.md)에 기록
- 한계: PayPal bulkhead·circuit breaker 기본값, callback DNS/IP pinning, 정산 projection poison 정책, 전용 DB pool 예산 합산은 후속 후보
