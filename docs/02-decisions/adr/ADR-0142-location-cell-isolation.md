# ADR-0142: inventory-location cell 격리

- 상태: 채택, circuit·bulkhead 기본 off(옵트인)
- 날짜: 2026-12-08
- 관련:
  - [ADR-0099](ADR-0099-location-call-bulkhead-opt-in.md)
  - [ADR-0059](ADR-0059-independent-inventory-location-service.md)
  - [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md)
  - [#1110](https://github.com/Neo1228/ATLAS/issues/1110)

## 맥락

ATLAS는 `Atlas-inventory-location`을 location별 독립 runtime과 PostgreSQL로 배포한다. application은 `locationId`별 endpoint로 예약, claim, release를 호출한다.

기존 `atlas.inventory.location.bulkhead`는 모든 location 호출이 하나의 semaphore를 공유했다. 느린 cell 하나가 permit을 오래 점유하면 정상 cell 호출까지 `INVENTORY_BUSY`로 거절된다. 이는 location을 나눈 이유인 장애 격리를 무너뜨리는 noisy-neighbor다.

cell 간 transaction은 원래 없다. 재고 정본은 각 cell의 row lock과 조건부 UPDATE가 소유하고, 주문은 order DB의 workflow·idempotency key로 분산 saga를 조정한다. 이 ADR은 그 transaction 경계를 바꾸지 않고 **호출 격리**만 추가한다.

## 결정

- `RemoteLocationClient.CellGuard`
  - `locationId`별 semaphore, `max-concurrent-calls`를 cell 상한으로 해석
  - 요청 스레드와 복구 worker가 같은 cell permit 공유
  - 초과 호출: 전송 전 `RETRYABLE_UNKNOWN`(`INVENTORY_BUSY`)
- cell circuit breaker(옵트인)
  - 설정: `atlas.order-inventory-reservation.circuit-breaker.enabled` 기본 false, `failure-threshold` 3, `open-duration` PT10S
  - `RETRYABLE_UNKNOWN` 연속 실패만 집계
  - open 동안 전송 0건, `INVENTORY_CIRCUIT_OPEN`으로 거절
  - cooldown 뒤 probe 1회. 성공 close, 실패 재open
  - `DEFINITIVE_REJECTION`·`PERMANENT`는 cell 응답으로 보고 close
- 관측
  - `atlas.inventory.location.bulkhead.rejected{location}`
  - `atlas.inventory.location.circuit.rejected{location}`
  - `atlas.inventory.location.circuit.open{location}`
  - `atlas.inventory.location.calls{location,outcome}`
- transaction·lock 계약
  - cell 안 재고 변경: 기존 row lock, 조건부 UPDATE, idempotency key 유지
  - cell 간: 2PC·분산 lock 추가 0건. order workflow와 보상 호출이 정본
  - circuit 거절: 아직 원격 반영 전이므로 재시도 가능. 이미 반영된 호출의 응답 유실은 기존 idempotency key가 흡수
  - circuit 상태: 인스턴스 메모리, 공유 0. Redis 분산 circuit은 새 의존·일관성 비용으로 기각

## 결과

- 느린 cell A permit 점유: cell B 호출 영향 0
- circuit on: 죽은 cell 호출의 Tomcat thread 소진 전 fast fail
- 실패: 기존 `RETRYABLE_UNKNOWN` 경로, workflow attempt·backoff 처리 경로
- cell별 metric: 느린 location 분리 관측
- 기본 off: ADR-0099 운영 게이트와 기존 동작 보존, 운영 지표에서 상한 필요 확인 시 on

## 대안

| 대안 | 결과 |
|---|---|
| global bulkhead 유지 | cell 격리 목적과 충돌, noisy-neighbor |
| cell별 상한을 기본 20으로 켬 | 운영 지연 측정 없음, ADR-0099 게이트 위반 |
| Redis 공유 circuit | 인스턴스 간 일관성·새 의존, cell 장애와 무관한 공유 장애면 추가 |
| circuit 없이 timeout만 | 죽은 cell 호출마다 2초 연결·읽기 대기, 스레드 소진 |
| cell별 DB transaction | 별도 DB라 이미 불가능. saga·idempotency로 대체 |

## 검증

- `RemoteLocationClientCellGuardTest`
  - cell A permit 점유 중 cell B 호출 성공
  - 동시 실패 2회 뒤 circuit open, 전송 0건
  - cooldown 뒤 probe 성공, 이후 정상 호출
- `HttpLocationClientTest`
  - 기존 unknown status·bulkhead 거절 계약 유지
- `./gradlew :Atlas-application:test --tests 'com.atlas.application.service.impl.*Location*'`
- 한계: 실제 다중 cell 지연·장애 부하 측정은 별도 실험. circuit 기본 on 전 운영 지표 확인 선행

## 외부 기준

- Alibaba Cloud, [How to Process Hot Spot Data in E-commerce Scenarios](https://www.alibabacloud.com/blog/how-to-process-hot-spot-data-in-e-commerce-scenarios_596491): hot spot을 전체 평균과 분리해 격리
- Flipkart Tech Blog, [When Good Locks Go Bad](https://blog.flipkart.tech/when-good-locks-go-bad-diagnosing-a-system-meltdown-under-load-0b168c363143): tail latency와 lock queue를 평균 처리량과 분리 관찰
- 기존 bulkhead 근거: [EXP-109](03-experiments/EXP-109-resilience-reapproach.md)
