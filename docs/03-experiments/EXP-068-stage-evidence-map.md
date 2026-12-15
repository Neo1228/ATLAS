# EXP-068: 5·6·7·8단계 시나리오의 테스트 근거

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 질문: 계획 5~8단계 시나리오의 테스트 확인 범위와 빈 곳
  - 5단계: 결제 결과 불명 조정
  - 6단계: 비동기 이벤트
  - 7단계: 분할 출고, 부분 취소, 환불
  - 8단계: 장애 주입
- 상태: 조사, 코드·테스트 신규 생성 0건
- 방법: 테스트 이름은 소스 추출 실제 메서드 이름, 통과 여부는 2026-11-24 전체 검사(777건, 실패 0) 근거
- 날짜: 2026-11-24
- 관련: [ADR-0010](../02-decisions/adr/ADR-0010-order-fulfillment-lifecycle.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [ADR-0067](../02-decisions/adr/ADR-0067-event-log-kafka-relay.md)
- 관련: [EXP-050](EXP-050-toxiproxy-postgres-fault-probe.md), [EXP-064](EXP-064-location-fault-convergence.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 777 tests |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Evidence mapping; no experiment executed |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 배경

- 문제: 남은 단계마다 테스트 신규 추가 시 저장소 부담 증가
- 순서: 기존 근거를 시나리오별 대응, 대응 없는 곳만 후속 작업

## 방법

- 추출: 관련 테스트 클래스의 `@Test` 메서드 이름을 소스에서 추출, 시나리오에 수동 대응
- 한계: 이름만 보고 대응, 충분한 단언 여부는 일부만 읽어 확인(아래 "확인 수준")
- 대상: 결제 9개 클래스 53건, 출고·환불 12개 클래스 78건

## 5단계: 결제 결과가 불명한 상황

| 시나리오 | 대응하는 테스트 |
| --- | --- |
| 승인 응답 유실 | `PaymentLifecycleIntegrationTest.lostAuthorizationResponseIsUnknownAndRecoversWithTheSameProviderRequestId` |
| 매입 응답 유실 | `PaymentLifecycleIntegrationTest.lostCaptureResponseIsRecoveredFromThePayPalOrder` |
| 환불 응답 유실 | `PaymentWorkflowCrashWindowIntegrationTest.lostRefundResponseIsRecoveredAndAppliedExactlyOnce`, `OrderRefundLifecycleIntegrationTest.lostRefundResponseStaysUnknownAndSameKeyReplayReusesProviderRequestId` |
| 지연된 성공(승인 마감 뒤) | `PaymentApprovalAbandonmentIntegrationTest.lateApprovalAfterTheDeadlineStillConvergesToCaptureWithoutReleasingInventory` |
| 중복 통지 | `PaymentLifecycleIntegrationTest.webhookSignatureIsVerifiedAndDuplicateCaptureEventIsIdempotent`, `sameCaptureWebhookRedeliveryRetriesOrderReconciliationAfterEventCommit` |
| 결제 성공과 예약 만료 경쟁 | `RemoteReservationCheckoutIntegrationTest.expiredRemoteReservationVoidsAuthorizationInsteadOfCapturing`, `CheckoutCaptureFencePostgresIntegrationTest.committedFenceBeatsConcurrentCaptureReservation` |
| 취소와 매입 경쟁 | `PaymentCaptureCancellationFenceTest.cancellationFenceStopsAnotherServiceInstanceFromReservingCapture` |
| 여러 인스턴스, worker 동시 처리 | `PaymentRecoveryIntegrationTest.onlyOneConcurrentWorkerClaimsAnOperationAndExpiredLeaseFencesStaleCompletion`, `ConcurrentPaymentPreparationIntegrationTest.concurrentPreparationCreatesExactlyOneAttempt` |
| 프로세스 중단 뒤 재개 | `PaymentWorkflowCrashWindowIntegrationTest.intentCommittedBeforeProviderDispatchIsRetriedByTheDurableJob`, `persistedCaptureWithoutOwnerApplicationIsAppliedOnceByTheRecoveryWorker` |

- 미구현: 계획의 "독립된 가상 결제 시스템"
- 대체: 저장소는 실제 PayPal Sandbox를 외부 결제 시스템으로 사용([ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md)), 테스트는 `MockWebServer` 기반 PayPal 대역 사용
- 판단 차이: 대체가 계획 의도(상태 저장소 보유 독립 외부 시스템에서 결과 불명 재현)를 충족하는지
- 미비교 항목: `MockWebServer` 대역 응답 규칙과 실제 PayPal의 동일성(이후 [EXP-081](EXP-081-paypal-double-vs-sandbox.md)에서 비교)

실 Sandbox 근거([EXP-050](EXP-050-toxiproxy-postgres-fault-probe.md), 복구 worker 비활성, n=3)

- capture 응답 12초 지연(클라이언트 read timeout 10초 초과) 시 3/3에서 `PAYMENT_UNKNOWN`
- PayPal에는 capture 1건, reconcile 호출 뒤 3/3이 `PAID/CAPTURED`로 수렴
- PayPal capture 1건에 ATLAS의 capture / payment / order / amount / ledger가 각각 1건 일치

## 6단계: 비동기 이벤트

| 시나리오 | 근거 |
| --- | --- |
| 이벤트 유실 0건(커밋 순서 역전) | `ReservationEventReadIntegrationTest`, [EXP-061](EXP-061-event-log-fanout-and-replay.md) |
| 상태 변화마다 정확히 한 건, 연속 version | `ReservationEventTriggerIntegrationTest` |
| 전송 실패 뒤 cursor 보존과 재전달 | `ReservationEventKafkaIntegrationTest` |
| relay의 broker 중단 중 누락 0, cursor 정지, 복구 수렴, 중복 크기 | [EXP-089](EXP-089-kafka-outage-repeated.md), [EXP-091](EXP-091-kafka-first-delivery-order.md), [EXP-100](EXP-100-kafka-first-delivery-fix-real-stack.md) |
| 읽기 순서, 재읽기, 단조 cursor, 그룹 독립 | `ReservationEventConsumerContractIntegrationTest`(EXP-067, PR #518) |
| 중복 제거, 같은 그룹 두 인스턴스(리밸런스), 재시작, 재전달, 브로커 중단 뒤 복구 | `ReservationEventConsumerKafkaIntegrationTest`([EXP-082](EXP-082-event-consumer-contract.md), [ADR-0076](../02-decisions/adr/ADR-0076-reference-consumer-in-tests-only.md)) |

- relay 중단: [EXP-089](EXP-089-kafka-outage-repeated.md), `load-tests/kafka-outage/`, 조건 10종 × n=5, 로컬 단일 broker
- 첫 전달 순서: [EXP-091](EXP-091-kafka-first-delivery-order.md), 첫 전달 순서 역행 원인 규명과 덩어리 전송 수정
- [EXP-091] 수치: 운영 클래스 수정 전 11/144, 수정 후 0/144 시행-단계, 리밸런스+역행 입력 시험 7회, 재현기는 DB 없는 메모리 로그
- 실 스택: [EXP-100](EXP-100-kafka-first-delivery-fix-real-stack.md), 앱 2대, PostgreSQL, lease에서 `pause20` 조건당 35회
- [EXP-100] 결과: 수정 전 2/35 대 수정 후 0/35(차이 단독 p = 0.49), 정상 부하 처리량 동일, 포화 처리량은 설계상 제외(정상 부하만 측정)
- 읽기 계약: `ReservationEventConsumerContractIntegrationTest`(EXP-067, PR #518에서 병합 대기)
- 소비자 조건: 테스트 전용 참조 구현, 운영 소비자 부재
- 규모: 파티션 2개, 소비자 2개, 이벤트 18~36건

## 7단계: 분할 출고, 부분 취소, 환불

| 시나리오 | 대응하는 테스트 |
| --- | --- |
| 단일 창고 대 분할 출고의 수용 가능 주문 수(30 대 65) | `SplitAllocationCheckoutIntegrationTest.singleLocationPolicyStopsAtThirtyWhileSplitReachesSixtyFive` |
| 창고별 출고 | `SplitAllocationCheckoutIntegrationTest.splitOrderShipsPerLocationWithinEachAllocation` |
| 부분 환불과 증분 출고 | `OrderShipmentIntegrationTest.partialRefundAllowsIncrementalShipmentsAndReturnOnlyAfterNetDelivery` |
| 품목, 수량 단위 환불, 재입고 | `OrderRefundLifecycleIntegrationTest.partialAndFullRefundsReplayAndRestoreOnlyRequestedUnitsWithoutChangingPaidState`, `mixedInspectionRefundsOnlyPassedLineAndFailedQuantityRemainsUnavailable` |
| 누적 반품 수량 한도 | `returnQuantityLimitIncludesEarlierRefundsAndPassedReturnsAcrossCases` |
| 환불 금액 한도(매입 USD 초과 금지, 반올림) | `PaymentLifecycleIntegrationTest.partialRefundsReuseFxSnapshotAndCapRoundingAtCapturedUsdAmount` |
| 동시 환불, 반품, 출고 | `concurrentRetryCreatesOneRefundAndRestoresStockOnce`, `concurrentDeliveredReturnRequestsCannotClaimSameUnitsTwice`, `OrderShipmentIntegrationTest.concurrentFinalRefundAndDispatchSerializeOnOrder` |
| 환불 결과 불명 | `unknownRefundRetainsQuantityUntilProviderGetConfirmsCompletion` |
| 정산 실패 시 환불 상태 롤백 | `settlementFailureRollsBackRefundStateInventoryAndReversalBeforeRetry` |
| 반품 재입고를 원 출고 위치로 | `RemoteReservationCheckoutIntegrationTest.inspectedReturnRestocksAtItsSourceShipmentReservation` |
| 반품 기간(출고별 delivered_at 7일, 경계 포함, 409 `RETURN_WINDOW_EXPIRED`) | `OrderReturnWindowIntegrationTest.windowBoundaryIsInclusiveAndRejectionIsStableWithoutSideEffects`, `splitShipmentsAreJudgedPerShipmentAndAMixedRequestIsAllOrNothing`, `sameKeyReplayAfterExpiryReturnsTheOriginalButANewKeyIsRejected`, `requestWaitingForTheOrderLockIsJudgedAtTheClockAfterTheLockIsAcquired`, `ReturnPolicyTest`([EXP-093](EXP-093-return-window-and-inspection-deadline.md)) |
| 검수 마감(5영업일, 표시, gauge만, 늦은 검수 허용) | `OrderReturnWindowIntegrationTest.overdueInspectionIsOnlyFlaggedAndALateInspectionStillRefundsTheSameAmount`, `ReturnPolicyTest`([EXP-093](EXP-093-return-window-and-inspection-deadline.md)) |
| 반품 기간 롤백(`window-enforced=false`) | `OrderReturnWindowIntegrationTest.disablingWindowEnforcementRestoresUnboundedReturnsAndEnablingRestoresTheRejection` |

## 8단계: 장애 주입

| 장애 | 근거 | 수준 |
| --- | --- | --- |
| location 요청, 응답 유실, 503 | [EXP-064](EXP-064-location-fault-convergence.md) | 메모리 모델, seed 5개 |
| 동시 claim, cancel | EXP-065 | 메모리 모델 |
| order DB 연결 반복 끊김 | EXP-066(PR #515) | 조건별 n=1, 코드 미공개 |
| PostgreSQL 커밋 경계, PayPal 매입 응답 유실 | [EXP-050](EXP-050-toxiproxy-postgres-fault-probe.md) | 단일 쿼리, 소표본 |
| 프로세스 종료 | [EXP-053](EXP-053-inventory-location-failure-load.md) | 1회 |
| 컨테이너 kill, pause, 네트워크 지연, 손실 | EXP-070, EXP-071(PR #548) | 조건별 n=1, 코드 미공개 |
| 디스크 가득 참, 애플리케이션 2대, 같은 key 재시도 | [EXP-087](EXP-087-fault-injection-network-disk-multi-app.md) | 각 n=5, 위반 0 |
| `pg_wal` 가득 참, 동시 key, lease 2대, SYN 드롭, DNS | [EXP-095](EXP-095-fault-injection-deep-cells.md) | 131회, 조건별 n=5 |
| 음성 대조군, 교차 중복, PT15S 경계, 고부하, 약한 주입 | [EXP-104](EXP-104-fault-injection-closeout.md) | 대조군 5/5 반응 |
| CPU, 메모리 스트레스 | [EXP-085](EXP-085-fault-injection-repeated.md) | 각 n=5, 위반 0 |
| PostgreSQL 재시작(WAL 재생) | [EXP-085](EXP-085-fault-injection-repeated.md) | 각 n=5, 위반 0 |
| 브로커(Kafka) 중단 | [EXP-089](EXP-089-kafka-outage-repeated.md), EXP-072(PR #548) | 조건 10종 × n=5, 누락 0 |

- 반복 상향: location 서버 `kill`과 order DB `kill`은 [EXP-085](EXP-085-fault-injection-repeated.md)가 각 n=5로 반복(`load-tests/fault-injection/`)
- 반복 상향: location B 네트워크 분리(6, 40초 블랙홀), application↔location B 지연·손실
- 반복 상향: application `kill`은 [EXP-087](EXP-087-fault-injection-network-disk-multi-app.md)이 각 n=5로 확인(위반 0), `pause`는 n=1
- [EXP-087] 디스크: 128MiB tmpfs(PostgreSQL 유지, PANIC 0), 2대는 클라이언트 라운드 로빈
- [EXP-087] 재시도: `kill`, OOM, CPU 하드 한도 3종 15회에서 재전송의 새 예약 생성 0건
- [EXP-087] 환경: 단일 호스트, 공유 VM
- [EXP-095] 범위: 131회 모두 실행(조건별 n=5, DNS 재시작, 재생성 n=3), 네 불변식 위반 0
- [EXP-095] 같은 key 동시 쌍: 3변형 각 4000쌍, 이중 201 0
- [EXP-095] 2대+12초 `pause`: PT30S 중복 0(5/5), PT15S 3/5
- [EXP-095] 2대+12초 `pause`: PT10S·PT7S는 5/5 중복이지만 이중 201 0(35초 정지는 PT30S도 중복)
- [EXP-095] `pg_wal` 가득 참: 세그먼트 경계를 넘으면 10/10 PANIC, 서버 종료, 재시작 정책이 있으면 반복 재시작 뒤 자동 복구
- [EXP-095] DNS 지연: 정지 ≥31초에서만(8.1~8.75초), `negative.ttl=0`은 불충분해 미기재
- [EXP-095] 통과: 응답, 요청, SYN 드롭, DB `pause`
- [EXP-095] 음성 대조군: PLANT_DUP 2/5 반응은 하네스 결함(원인 access log 버퍼링), [EXP-104](EXP-104-fault-injection-closeout.md)가 수정해 5/5 반응으로 종결
- [EXP-104] 대조군: `a-ctl-L7` 5/5 반응(원인 access log 버퍼링)
- [EXP-104] 정지 없는 교차 key: 호스트 CPU 기아에서 10/10 재현(lease 인수 72%, 재시도 28%), 기아 없음 0/10
- [EXP-104] PT15S 정지: 12.5초 0/5, 13초 0/5, 14초 1/5
- [EXP-104] PT15S 정지: 15초 5/5, 16초 5/5 중복(이중 201 0, 깨끗한 부하 n=5)
- [EXP-104] strong hog 12초 정지: PT15S, PT30S 각 5/5 중복
- [EXP-104] lease 인수 2,638건 모두 이전 lease 만료 뒤, 기본값 PT30S 유지
- [EXP-104] SYN 드롭: connection pool을 비운 뒤 `SYN-SENT` 12, 18, 요청 드롭 엄격 window B 요청 0건
- [EXP-104] n: 칸마다 상이(표 참조)
- [EXP-085] CPU·메모리: application 컨테이너에 CPU 바쁜 루프, CPU 하드 한도, 메모리 한도 근처, OOM
- [EXP-085] CPU·메모리: 각 n=5, 위반 0
- [EXP-085] PostgreSQL 재시작: `docker restart`(WAL 재생 없음, 정상 종료), 컨테이너 `kill`
- [EXP-085] PostgreSQL 재시작: WAL writer `kill -9`(크래시 복구, 로그 5/5 확인) 각 n=5, 위반 0
- [EXP-085] 범위: 프로세스 크래시만, 정전·fsync 아님
- [EXP-089] 조건: stop, kill -9, pause 8/20/45초
- [EXP-089] 조건: kill 45초, 지연 2/6초, 손실 25%, 대조군
- [EXP-089] 규모: 10종 × n=5, 파티션 3개, 누락 0, 단일 broker
- 첫 전달 순서 역행: [EXP-091](EXP-091-kafka-first-delivery-order.md)에서 원인(한 파티션의 여러 producer batch 부분 만료)을 규명하고 수정([#644](https://github.com/Neo1228/ATLAS/issues/644))

## 비어 있는 것(후속 후보)

1. 운영 소비자: 제품 요구가 없어 미구현
   - 근거: 테스트 전용 참조 소비자가 중복 제거, 같은 그룹 두 인스턴스, 재시작, 브로커 중단 확인([EXP-082](EXP-082-event-consumer-contract.md))
   - 전제: 실제 소비자의 부수 효과가 DB 밖이면 적용 표시와 효과의 한 트랜잭션 결합 불가, 이 근거 성립 불가
2. PayPal 대역 응답 규칙과 실제 Sandbox 동일성: [EXP-081](EXP-081-paypal-double-vs-sandbox.md)에서 비교
   - 영향: 어긋나면 5단계 근거 중 대역 기반 단위·통합 테스트가 흔들림
   - 실 Sandbox 근거: EXP-050의 capture 응답 유실 3건과 worker 활성 조건 매트릭스
3. 창고 선택 정책(계획 3.3): 출고 용량, 배송 기한, 배송 비용, 창고별 실패율
   - 근거: `CartCheckoutServiceImpl.AllocationPolicy`는 위 표의 재고 기반 테스트만 보유
   - 설계상 제외: 용량, 기한, 비용, 실패율 입력(정책 입력 정의는 이 조사 범위 밖, 재고 기반 테스트만 존재)
4. 설계상 제외 조건: 컨테이너 수준 장애(Pumba), PostgreSQL 컨테이너 kill, 내부 프로세스 크래시, Kafka 중단
   - 근거: EXP-070, 071, 072(PR #548)에서 조건별 n=1
   - Kafka 중단: relay가 이벤트를 잃지 않음, 중복은 `pause`에서만
   - 재실행: [EXP-089](EXP-089-kafka-outage-repeated.md)에서 하네스 상향, 조건별 n=5(누락 0, 중복은 `pause`·큰 지연, 파티션 3개)
   - location·order DB 컨테이너 장애 일부: [EXP-085](EXP-085-fault-injection-repeated.md)에서 n=5로 재실행
   - 네트워크 지연, 손실, 디스크 가득 참: [EXP-087](EXP-087-fault-injection-network-disk-multi-app.md)이 location B 구간에서 n=5, `pause`는 여전히 n=1
   - 추가 검증: relay를 가진 application의 kill(파티션 3개는 EXP-089에서 다룸)
5. 배송 실패와 carrier 연동: [ADR-0010](../02-decisions/adr/ADR-0010-order-fulfillment-lifecycle.md)에 carrier 연동이 범위 밖으로 기재된 것으로 읽음, 해당 문장 재검증은 미실시

## 확인 수준과 한계

- 대응 방식: 테스트 이름과 시나리오를 사람이 이름으로 판단
- 한계: 실제 경쟁·장애 유발 여부는 `lostCaptureResponseIsRecoveredFromThePayPalOrder` 등 몇 개 이름과 클래스 구성만 확인
- 범위: 53건과 78건 전부는 미독
- "통과"의 근거: 전체 검사 777건 통과, 개별 테스트 안정성(반복 실행 시 재현 여부)은 설계상 제외(전체 검사 777건 통과만 근거)
- 표의 의미: "존재"만 표시, "충분함"은 미표시. 한 시나리오에 테스트 1건이 모든 조합을 덮는다는 뜻이 아님

## 검증 상태

- `측정`: 2026-11-24 전체 검사 777건 통과(실패 0), 실 Sandbox capture 12초 지연 3/3 `PAYMENT_UNKNOWN`([EXP-050](EXP-050-toxiproxy-postgres-fault-probe.md))
- `측정`: [EXP-095](EXP-095-fault-injection-deep-cells.md) 131회 네 불변식 위반 0, [EXP-104](EXP-104-fault-injection-closeout.md) 대조군 5/5 반응
- `설계상 제외`: 개별 테스트 반복 안정성, 테스트 이름 기반 대응의 충분성, Pumba 등 컨테이너 수준 장애 일부(EXP-085 / 087 / 089가 부분 대체)
- `추가 검증`: 운영 소비자(제품 요구 없음), PayPal 대역 동일성([EXP-081](EXP-081-paypal-double-vs-sandbox.md)), 창고 선택 정책 입력(계획 3.3), relay 보유 application `kill`([EXP-089](EXP-089-kafka-outage-repeated.md))
- `가정`: 계획 5~8단계 시나리오 목록과 테스트 이름 대응
