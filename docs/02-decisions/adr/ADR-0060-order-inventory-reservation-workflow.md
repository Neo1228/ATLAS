# ADR-0060: 주문 재고 예약 workflow 영속화와 복구

- 상태: Accepted — independent location service의 첫 order-side recovery layer
- 날짜: 2026-11-20
- 관련 결정: [ADR-0041](ADR-0041-bounded-admission-expiry-sweep.md)(bounded `SKIP LOCKED` sweep), [ADR-0046](ADR-0046-order-payment-transactional-outbox.md)(외부 결과와 owner 적용 분리)
- 관련 결정: [ADR-0058](ADR-0058-distributed-fulfillment-stage-one-baseline.md)(단일 저장소 기준선), [ADR-0059](ADR-0059-independent-inventory-location-service.md)(location별 독립 inventory runtime)
- 관련 결정: [ADR-0063](ADR-0063-order-inventory-write-batching.md)(lease-fenced submit write batching), [ADR-0064](ADR-0064-order-inventory-just-in-time-lease-claims.md)(recovery just-in-time claim)

## 문제

두 fulfillment location 재고 예약에서 한 location만 성공하는 부분 실패
성공 commit 응답 유실, 다른 location 응답 대기 중 선행 예약 만료 위험

메모리 전용 추적은 coordinator 종료 뒤 부분 예약 탐색, 안전 정리 불가
재고 없는 주문의 결제, 출고 차단 조건: 재시도, 취소 이후 workflow 복구 가능 상태

## 가정과 성공 기준

- 합성 목표 입력
  - 1,000 order/s, order당 평균 3 SKU line, order당 최대 2 location call
  - 최대 fan-out 시 location service 초당 2,000 RPC
  - 운영 트래픽 측정값과 무관한 용량 가정
- location reservation TTL 초기 로컬 기본값: 2분
- coordinator `minimum-reservation-remaining` 기본값: 10초
  - 기본 read timeout 2초의 5배를 남기는 초기 안전 여유
  - clock skew, 호출 latency, 후속 payment 동작 전체를 증명하지 않는 입력값
  - workload 결과에 따라 조정 대상
- 성공 표시 조건: 모든 location 예약의 TTL 여유 확보 시에만 `RESERVED`
- 부분 실패, 응답 유실, 프로세스 재시작 시 같은 idempotency key 복구 또는 전체 예약 보상
  - 결과 미확정 작업의 성공 추정 금지
- Inventory service 처리량 측정: [ADR-0059](ADR-0059-independent-inventory-location-service.md), [EXP-053](../../03-experiments/EXP-053-inventory-location-failure-load.md)
- Coordinator 동기 service-level submit: [EXP-058](../../03-experiments/EXP-058-order-reservation-submit-capacity.md), concurrency 1–32
  - 최대 관측값 528.99 workflow/s
- 측정 0건 항목
  - public HTTP ingress
  - production inventory DB, network
  - 실제 multi-process scale-out
  - 운영 p99

## 결정

1. `atlas-order`의 주문별 workflow, location별 명령, SKU allocation을 같은 PostgreSQL에 기록
   - workflow, location 명령: remote HTTP 호출보다 앞선 단일 transaction 생성
   - V62: intent, 상태, lease 저장
   - V63: 원격 reservation의 `remote_expires_at` 저장
   - V64: 런타임 테이블명을 `order_inventory_*`로 정리
   - 적용 완료 V62/V63: Flyway history, checksum 보존을 위해 미수정, V64에서 개명
   - 번호 기준: main 병합 뒤 재번호 값, 병합 전 branch 문서·이력의 V50~V52와 불일치
2. location별 remote command: `workflowId:fulfillmentLocationId` idempotency key
   - timeout 결과 미확정 시 `RETRY_PENDING` 유지, 동일 key 재호출
   - provider 호출: DB transaction 밖 실행
3. coordinator의 location UUID 순서 순차 예약
   - 재고 부족 확정 실패: 성공·불확정 나머지 location에 같은 key cancel 전송, `COMPENSATING` 전이
   - Inventory service cancel tombstone: 늦은 reserve보다 빠른 보상 명령 도착도 차단
4. 원격 reservation 만료 시각 영속화, location별 `expiresAt` API 응답 노출
   - 잔여 TTL 10초 이하 또는 성공 직후 조건 충족: `RESERVED` 승격 없이 취소 보상
   - 다음 location 응답 대기 뒤 전체 예약 잔여 TTL 재확인
   - 만료·취소 예약의 동일 key replay: 확정 실패
5. recovery batch size: poll당 work upper bound, batch 전체 사전 lease 미부여
   - worker: poll 시작 시 due cutoff 고정, `FOR UPDATE SKIP LOCKED`로 workflow 1건 atomic claim 직후 실행
   - 해당 poll 중 신규 retry: 다음 poll에서만 재선택
   - Remote 호출: transaction 밖 실행
   - 동일 token 유효 lease만 half-life threshold에서 연장, 만료 token 부활 금지
   - 설정 시작 검사: half lease > connect timeout + read timeout + 1초 safety margin
   - exponential backoff+jitter, 최대 8회 후 `NEEDS_REVIEW` 전이 유지
6. `/api/internal/order-inventory/**` 보호: 별도 service token, feature flag 기본 비활성
   - Compose 정의: `load-tests/compose-order-coordinator.yaml` 추적
   - service token env 파일: git-ignore 로컬 산출물 디렉터리에만 배치
   - coordinator DB: 기존 root PostgreSQL volume과 분리
   - 기존 account module SMTP bean 구성용 loopback-only Mailpit sink 기동
   - Mailpit: 이 workflow의 업무 의존성과 무관
7. 메시지 broker, Saga framework 미도입
   - 현 단일 coordinator의 durable state table, bounded worker로 commit 후 응답 유실, 부분 실패, 재시작 증명
   - broker 비교 시점: 독립 consumer fan-out, event replay, 처리량 측정 요구 발생
   - 원 계획 6단계 질문: "동기 호출의 지연, 장애 전파를 비동기로 개선할 필요성"
   - EXP-053 분해 측정: 원격 location을 즉시 응답 stub으로 교체해도 처리율 동일 포화
   - 지배 비용: order당 약 7.8개 개별 DB transaction
   - 결론: 병목은 동기 원격 호출이 아닌 주문 DB 쓰기
   - broker 도입 시 같은 쓰기의 consumer 쪽 이동에 그침
   - 복구 경로: 예약 workflow, checkout 확정, 환불 재입고, payment recovery
   - 복구 방식: DB 상태 bounded batch polling, 재시작·중복 처리 내성
   - broker 재비교 조건: consumer별 독립 수신 요구(배송, 알림, 정산 분리), polling 비용 측정 확인
8. Buyer cart checkout: feature flag on 시에만 workflow 연결
   - flag off 기본 경로: 기존 `InventoryService.reserveAll`을 checkout transaction 안에서 호출
   - flag on checkout transaction 단일 commit 항목
     - cart lock, SellerOrder, item snapshot
     - SellerOrder별 workflow intent(`stage`, 원격 호출 없음)
     - `purchase_order.reservation_workflow_id`(V66)
   - commit 후 `CheckoutFinalizationService`: transaction 밖 workflow 실행
   - checkout `RESERVED` 승격 조건: 모든 location의 잔여 TTL 보유 `RESERVED`
   - cart 비움 조건: staging snapshot과 동일 시
   - SellerOrder 확정 실패: 형제 workflow 취소, 전체 해제 뒤 checkout `FAILED`
   - 결과 불확실: `RESERVATION_PENDING` 유지, recovery worker의 `recoverDue` 뒤 `finalizeDue` 재확인
   - 원격 예약 checkout 결제 순서: 승인, 원격 claim, 매입(V69 `CLAIMED`)
     - `submitCheckoutAuthorization`/`reconcileCheckoutAuthorization`: PayPal 승인에서 정지
     - 전체 workflow `CLAIMED` 시에만 기존 `reconcileCheckout` 매입
     - claim 확정 거절(`RESERVATION_EXPIRED` 등): 매입 대신 승인 void, 잔여 예약 취소, checkout `FAILED`
     - claim 응답 불확실: 승인 유지 `PAYMENT_PENDING`, payment recovery의 동일 reservation ID 재claim
     - 재claim 근거: 원격 claim 멱등
     - 매입 결과 불확실: claim 재고 미복원
     - claim 뒤 취소: 원격 `restore`(CLAIMED→RELEASED)로 판매 가능 수량 복원
     - PayPal POST 헤더: `Prefer: return=representation`
     - 기본(minimal) capture 응답: `amount` 부재로 완료 매입도 금액 대조 실패 `UNKNOWN`
     - 위 확인: Sandbox 헤더 유무 비교, [EXP-053](../../03-experiments/EXP-053-inventory-location-failure-load.md)
   - checkout location 선택 근거: transaction 밖 조회 원격 location 판매 가능 수량
     - 원격 모드: 원격 예약만 재고 차감, 로컬 `inventory_pool` 미반영
     - 로컬 값 선택: 매진 location 반복 routing([EXP-054](../../03-experiments/EXP-054-location-split-allocation.md))
     - 우선순위 순 전체 line 처리 가능한 단일 location 우선
     - 단일 location 부재 시 `split-allocation-enabled`에서만 SKU 수량 분할(기본 비활성)
     - 분할 주문: `fulfillmentLocationId` 공백, location별 내역 workflow 기록
9. 이름, package: 모듈 소유와 기존 계층 준수
   - `atlas-application`: `RemoteLocationClient`, 내부 HTTP, 보안 adapter 소유
   - `atlas-order`: `LocationClient`, coordinator, workflow repository 소유
   - `LocationClientException`: 기존 `OrderException`과 같은 `com.atlas.order.exception` 배치
   - `CheckoutFinalizationService`: coordinator와 같은 `com.atlas.order.service` 배치
   - `atlas-inventory-location`: `com.atlas.inventorylocation` 아래 `controller/service/dto/repository/exception/security` package
   - `InventoryLocationLayerBoundaryTest`: 의존 방향 검증
   - 모듈 횡단 범용 service 계층 미추가
10. 취소: 실패 보상과 다른 상태로 기록
    - `cancel(workflowId)` 선행 전이: V67 `CANCEL_PENDING`, lease 초기화로 진행 중 reserve worker fencing
    - 전체 location 동일 idempotency key cancel 후 `CANCELLED` 종료
    - 원격 결과 불확실: `CANCEL_PENDING` 유지, recovery worker backoff 재시도
    - 반복 `cancel` 호출: 원격 호출 미추가
    - 상태 의미: `FAILED`는 시스템 보상 실패, `CANCELLED`는 요청 취소, 조회·정산에서 구분
11. SKU 식별자: `seller_sku` 기본키와 같은 `(seller_id, sku_id)`
    - 근거: 서로 다른 Seller의 동일 SKU 문자열 사용 허용
    - inventory-location V3, order V65: 재고, 예약 item, workflow item 키에 `seller_id` 추가
    - 기존 row: 실제 Seller 추측 배정 없이 legacy sentinel `00000000-0000-0000-0000-000000000000` 보존
12. 원격 재고 판매 주문의 환불 재입고: 환불 확정 transaction에서 `order_inventory_restock`(V70)에 의도만 저장
    - commit 뒤, recovery worker: 원격 `POST /reservations/{id}/restock`을 `refund-restock:{refundId}` key로 호출
    - 원격 서비스 restock ledger(V4): key별 1회 적용, item별 누적 수량 ≤ 판매 수량
    - 일부 재입고 판매분의 전체 `restore`: 거절
    - 일시 실패: backoff 재시도
    - 확정 거절, 최대 재시도 초과: 수량 추정 보정 없이 `NEEDS_REVIEW`
13. 분할 주문 출고: location 단위
    - 출고 요청 `fulfillmentLocationId`(V71): workflow 해당 location 할당 SKU 수량 내 허용
    - 단일 location 주문: 미지정 허용, 지정 시 할당 location 일치 필수
    - 근거: 출고 위치와 할당 불일치 → 원격 재고, 실제 출고, 환불 재입고 위치 불일치
14. bounded worker 분리: 예약 command 복구, checkout 확정, 환불 재입고의 처리 지연·실패 원인 상이
    - 단일 scheduled method 순차 실행: 느린 원격 command batch가 checkout 확정·환불 재입고 지연
    - 전용 3-thread scheduler 공유, 각자 fixed-delay poll
    - 각 worker 공통: batch 1–1000, 개별 cadence, batch override
    - 관측 항목: 단계별 poll count, duration, failure metric
    - 기존 PayPal webhook retry: default expiry/auth scheduler와 분리, 1-thread pool 실행
    - scheduler 종료: in-flight 작업 최대 10초 대기
    - 단계 격리: 한 단계 예외가 다른 단계 실행 미차단
    - 동일 단계: local fixed-delay로 중복 미발생
    - 여러 replica 중복 claim: 각 durable repository DB lease, `SKIP LOCKED` 방지
    - 관측 대상: batch, lease, due age, 같은 queue 다음 poll 지연

## 대안과 trade-off

| 대안 | 장점 | 제외, 선택 근거 |
|---|---|---|
| controller 안 순차 HTTP 호출만 | 코드 작음, 초기 성공 경로 빠름 | 프로세스 종료 시 진행 intent 부재, commit 뒤 응답 유실 복구 불가 |
| 메모리 retry queue | DB 접근 없는 재시도 | 재시작, 배포 시 queue 소실, safety/liveness 증명 불가 |
| Kafka/outbox 즉시 도입 | 독립 consumer, event replay 확장 유리 | coordinator recovery consumer 부재, 운영 요소 증가, DB workflow 선행 |
| Saga framework/TCC 라이브러리 | 표준 branch transaction abstraction | 현 계약 직접 표현, Seata TCC 교훈 적용, framework 비용 보류 |
| 예약 성공 즉시 완료 처리 | 경로, 상태 수 감소 | 응답 지연 중 TTL 종료 reservation 완료 오인 위험, expiry 저장, 최종 TTL 검사 선택 |
| checkout transaction 내 `submit` 원격 예약 | 호출 경로 단일 | DB connection, cart lock 점유, rollback 시 고아 예약, 호출 commit 뒤 |
| 취소도 `COMPENSATING`/`FAILED` 표현 | 상태 수 감소 | 요청 취소, 시스템 실패 구분 불가, 재시도 중 보상 경로 혼입, `CANCEL_PENDING`/`CANCELLED` 분리 |
| 매입 후 원격 claim, 실패 시 환불 | 기존 local 흐름과 동일 순서 | 만료 재고 실 capture, 환불 실패 신규 경로, AUTHORIZE 승인/매입 분리 활용 |
| 환불 transaction 내 원격 restock | 환불 상태, 재고 동시 정합으로 오인 | 원격 지연 중 DB transaction 점유, rollback 시 재고만 증가, 호출은 commit 뒤 |

## 실패 시나리오와 검증 결과

- `LocationReservationServiceIntegrationTest` 15건 통과(2026-11-23 no-cache 실행)
  - 부분 실패 보상, 취소·반복 취소
  - 불확실 취소 결과의 `CANCEL_PENDING` 유지
  - claim 응답 유실 뒤 취소(restore)
  - admission gate 거절 시 workflow 미생성
  - 운영자 release
  - TTL 여유 부족 보상
  - coordinator 재생성 뒤 lost-response 복구
  - service-token 요구
  - Lease 회귀 검증 항목
    - active lease 선점 방지, 후속 workflow just-in-time claim
    - poll 중 신규 retry 재실행 방지, fan-out 중 lease renewal
    - expired token 부활 거부
    - cancellation 중 buffered 결과 전체 rollback
- `RemoteReservationCheckoutIntegrationTest` 15건 통과(2026-11-23 no-cache, flag on, MockWebServer)
  - 예약 승격, 만료 취소, 불확실 결과 recovery, 대기 중 취소
  - 원격 거절 시 쿠폰 해제
  - 위치 조회 실패(재시도 가능)와 재고 0(409) 구분
  - PayPal 승인, claim, capture 순서
  - 만료 시 승인 void, 불확실 claim
  - capture 재고 보호
  - claim workflow 취소 시 restore
  - restock 늦은 worker 덮어쓰기 방지
  - 불확실 restock 재시도, 반품 source shipment restock
  - 건수 정정: 초기 본문 19건, 테스트 정리 뒤 현재 15건
- `InventoryReservationIntegrationTest` 13건(2026-11-23 no-cache), restore 검증 추가
  - CLAIMED만 RELEASED 복귀, replay 멱등
  - RESERVED 예약 restore 거절
  - `available + reserved + claimed = initial` 유지
- Local Toxiproxy/process-kill run
  - location A remote commit 뒤 response 절단
  - coordinator 응답 `RETRY_PENDING`, stock `available 0 / reserved 1 / claimed 0`
  - proxy 복구, coordinator JVM 강제 종료·재기동: persisted workflow `RESERVED` 도달
  - kill 직전~수렴 10초(벽시계 1초 해상도), app healthy 이후 추가 대기 0초
  - 최종 stock `0/1/0`, 단일 로컬 실행, 운영 SLO 미해당
- `minimum-reservation-remaining=10s`: 2초 read timeout의 5배인 정책상 초기 여유
  - 실측 clock skew, payment 완료 시간 상한 미입증
  - 실제 Buyer checkout 연결 시 TTL 내 claim/renewal 정책, payment 지연 분포 측정 대상
- Local 2-location profile 250 order/s × 30초
  - 완료 7,356건(244.9/s), p95 865 ms, p99 1.14 s
  - 전 workflow `RESERVED` 수렴, nonterminal 0
- 같은 환경 1,000 order/s × 30초
  - 완료 11,673건(360.9/s), p99 3.39 s
  - dropped iteration 18,238건
  - 안전성 유지, 로컬 1,000 order/s 처리량 미달
  - k6 1,000 VU 상한 도달, server·client 생성기 한계 미분리
- 두 profile: [EXP-053](../../03-experiments/EXP-053-inventory-location-failure-load.md)에 각 1회 탐색 실행 기록, production SLO 미해당
- EXP-053 역사적 1,000 order/s 분해
  - token 없는 route 999.96/s, drop 0(p99 4.51 ms), 1 location
  - 즉시 응답 stub 311.7/s, 343.9/s
  - Hikari 60(+25.5%), maxVUs 4,000(+7.1%), snapshot N+1 단일 JOIN화(+9.0%)
  - 당시 최선 470.9/s, 지배 비용 order당 약 7.8개 DB transaction
  - Remote 호출 transaction 밖 유지, [ADR-0063](ADR-0063-order-inventory-write-batching.md) lease-fenced local write batching 적용
  - [EXP-058](../../03-experiments/EXP-058-order-reservation-submit-capacity.md) Testcontainers/MockWebServer service probe
  - concurrency 32 최고 528.99/s, p95 95.49 ms, p99 109.212 ms
  - 합성 1,000 order/s 목표 미달, 해당 probe의 운영 capacity 미증명
- recovery worker 기본 batch 100/1초
  - poll cadence 내 완료 가정의 instance당 최대 100 scan/claim/s 이론 상한
  - [EXP-056](../../03-experiments/EXP-056-order-inventory-recovery-capacity.md) 안전 just-in-time claim matrix, same JVM 최고 poller object 32개
  - batch50 775.00 workflow/s(1.290초, remote request 2,000건, 전건 `RESERVED`)
  - 합성 1,000/s 미달, fixed-delay scheduler·별도 process/replica 측정 0건
  - worker 기본값 유지
- compensation 실패: `COMPENSATION_REQUIRED` 재시도, 최대 재시도 후 `NEEDS_REVIEW`
  - 이미 출고·결제된 주문의 물리적 보상: 이 단계 범위 밖

## main 통합 뒤 감사와 통합 테스트로 찾아 고친 결함

main 18커밋(#421~#443) 통합 뒤 읽기 전용 감사 3건, 통합 테스트로 확인
결함마다 실패 회귀 테스트 선재현 후 수정

| 증상 | 원인 | 수정 | 재현 테스트(수정 전 결과) |
| --- | --- | --- | --- |
| 원격 claim 응답 유실 뒤 취소 시 `NEEDS_REVIEW` 종료 | 로컬 `RESERVED`, 원격 `CLAIMED`, 원격 cancel의 `INVALID_STATE` 거부, 클라이언트 PERMANENT 분류 | PERMANENT `INVALID_STATE` 거부 시에만 `restore` 전환, `restore`도 `CLAIMED` 외 거부, 그 밖 상태 `NEEDS_REVIEW` 유지 | `cancelAfterLostClaimResponseRestoresRemoteClaimedStockInsteadOfNeedingReview` (`CANCELLED` 기대, `NEEDS_REVIEW` 실제) |
| 위치 재고 조회 일시 실패를 "재고 없음"(409)으로 응답 | `remoteCandidates`가 조회 실패 위치를 생략, 후보 공백 시 재고 부족과 구분 불가 | `RETRYABLE_UNKNOWN` 발생 seller 계획 공백 시 503 `INVENTORY_UNAVAILABLE`, 엔드포인트 없는 위치(PERMANENT)는 생략 유지 | `unconfirmedAvailabilityIsRetryable...`, `confirmedZeroAvailabilityRemainsAConflict...` |
| 늦은 restock worker가 신규 claim 결과를 `NEEDS_REVIEW`로 덮어씀 | `finish`가 `PENDING`만 확인, claim 소유권 확인 0건, claim은 `next_attempt_at` 시각 lease만 사용 | claim별 증가 `attempt_count`를 소유권 토큰으로 사용, `finish` 일치 시에만 갱신, 스키마 미변경 | `staleRestockClaimantCannotOverwriteTheNewerClaimsOutcome` (`PENDING` 기대, `NEEDS_REVIEW` 실제) |

- 영향 판단: 세 번째 결함의 재고 중복 증가 미발생(restockKey 멱등)
- 피해: 거짓 `NEEDS_REVIEW` 경보, 중간 심각도
- 한계: 첫 번째·두 번째는 MockWebServer 원격 응답 재현, 실제 location 서비스 프로세스 검증 미실시

## main #443 claim-before-capture 결합

통합 중 충돌을 main 쪽으로 해소, 기존 테스트 3건 실패

- 실패 테스트: `unknownClaimKeepsAuthorization...`, `expiredRemoteReservationVoids...`, `unknownCaptureAfterClaim...`
- 원인: main `reconcileCheckout`의 `AUTHORIZED` 즉시 capture, claim보다 capture 선행
- 비취소 경로: 승인까지만 진행하는 `reconcileCheckoutAuthorization` 유지
- 취소 경로: main `reconcileCheckoutForCancellation`(capture fence) 사용
- 메서드 미통합 근거: 한쪽은 capture 차단, 다른 쪽은 claim 이후 capture만 허용하는 상이한 불변식
- 이력: 자체 메서드의 호출처 부재 오판으로 1회 삭제, 테스트로 복원

## 앞당겨진 7단계 요소와 증거

- 분할 할당: EXP-054의 단일 위치 허용 대비 분할 허용 주문 수락 차이 측정
  - 앞당김 근거: 재고가 위치에 흩어진 3단계 상황 재현
- 출고 위치 기준 반품 재입고([ADR-0061](ADR-0061-return-restock-source-shipment.md))
  - 앞당김 근거: 분할 출고 뒤 반품 재고의 출고 위치 복귀 필수, 위치별 재고 보존 정합성
- 부분 취소·부분 환불 위치 증거(7단계)
  - `LocationReservationServiceIntegrationTest.secondLocationStockFailureCompensatesEarlierReservation`: B 재고 실패 시 A 예약 cancel 보상
  - `LocationReservationServiceIntegrationTest.cancelReleasesEveryReservedLocationAndRepeatedCancelIsNoOp`: A/B 예약 모두 release, 반복 cancel no-op
  - `SplitAllocationCheckoutIntegrationTest.splitOrderShipsPerLocationWithinEachAllocation`: W1 반품 refund/restock, W2 재고 0 유지
  - 실행: `TESTCONTAINERS_RYUK_DISABLED=true ./gradlew :atlas-application:test --tests com.atlas.order.LocationReservationServiceIntegrationTest --tests com.atlas.order.SplitAllocationCheckoutIntegrationTest`
  - 결과: 통과(2026-12-08)
- 남은 미구현: 독립 결제 시스템(5단계)
- 범위 한계: PayPal unknown-result 복구, claim-before-capture 테스트 보유
  - 단, 결제 별도 시스템 분리 근거는 아님

## 재검토 조건

- feature flag 실제 Buyer checkout 활성화 전 end-to-end 검증
  - PayPal authorization, remote claim, capture 순서
  - payment 지연 중 reservation TTL
  - 사용자 취소 경쟁
  - 실제 inventory runtime, 고정 자원
- 같은 조건 end-to-end local workload 지속 확인
  - coordinator, recovery 성공률
  - p95/p99, backlog drain/age
- 현재 service probe 범위: public ingress, 실 inventory DB, 다중 process 미포함
- 1,000 order/s 주장 전 고정 자원 분리 측정
  - SQL/lock wait, connection wait
  - remote latency, poller cadence
- 처리량 목표 미달만을 이유로 broker 도입, worker 기본값 변경 금지
- TTL margin이 configured downstream timeout 5배 미확보 또는 clock 차이 오판 관찰 시 margin/clock 계약 재설계

## 참고 자료

- Alibaba Cloud, [How to Process Hot Spot Data in E-commerce Scenarios](https://www.alibabacloud.com/blog/how-to-process-hot-spot-data-in-e-commerce-scenarios_596491) — hot-SKU contention을 평균 처리량과 분리해 검증하는 배경
- Apache Seata, [TCC Mode](https://seata.apache.org/docs/user/mode/tcc/) — Try/Confirm/Cancel 경계의 비교 자료; framework 미도입
- Alibaba Cloud, [Seata TCC idempotence, empty rollback and suspension](https://www.alibabacloud.com/blog/599647) — cancel-before-reserve와 늦은 Try를 함께 다뤄야 하는 근거
- Flipkart Tech Blog, [When Good Locks Go Bad: Diagnosing a System Meltdown Under Load](https://blog.flipkart.tech/when-good-locks-go-bad-diagnosing-a-system-meltdown-under-load-0b168c363143) — tail latency와 lock queue를 평균 처리량과 별도로 관찰하는 배경

## 검증 상태

- `측정`: 통합 테스트 15+15+13건, 2026-11-23 no-cache 통과
- `측정`: Local Toxiproxy/process-kill, 응답 절단 뒤 `RETRY_PENDING`과 재기동 뒤 `RESERVED`, 수렴 10초
- `계산`: 250 order/s profile 7,356건(244.9/s), 1,000 order/s 11,673건(360.9/s)
- `설계상 제외`: production inventory DB, network, multi-process scale-out, 운영 p99
- `추가 검증`: public ingress와 고정 자원 분리 측정, ADR-0060 재검토 조건
