# ADR-0132: admission buyer-turn 공정성

- 상태: Accepted
- 날짜: 2026-12-07
- 관련:
  - [#1054](https://github.com/Neo1228/ATLAS/issues/1054)
  - [ADR-0124](ADR-0124-hot-sku-admission-queue-and-waiting-ux.md)
  - [ADR-0088](ADR-0088-admission-tombstone-purge-and-live-ticket-limit.md)
  - D-019, D-021

## 배경

- 기존 Seller-SKU queue의 공정성 범위: ticket을 이미 받은 구매자 사이의 서버 `sequence` 오름차순
- 한 구매자의 checkout 완료 후 같은 wave 재진입: 새 구매자보다 앞선 sequence로 slot 재획득
- 재고가 한 wave에 소진되는 hot SKU: 반복 구매자의 slot 독점과 첫 구매자의 `QUEUE_FULL` 증가
- join의 빈 slot 선점: 대기자가 있어도 새 join이 slot을 먼저 차지하는 순서 역전

## 결정

**queue wave마다 구매자 한 명에게 한 turn을 보장하고, 새 join은 기존 대기자보다 먼저 slot을 가져가지 않는다.**

1. `admission_ticket.buyer_priority`: `0`은 이번 wave 미승격 구매자, `1`은 이번 wave 승격 구매자
2. 승격 순서: `(buyer_priority, sequence)` 오름차순, 같은 class 안의 기존 FIFO 유지
3. wave 경계: `admission_counter.wave_started_at`
   - live ticket 부재 시 다음 join의 새 wave 시작
   - live ticket 존재 시 기존 wave 유지
   - `checkout_slot_acquired_at >= wave_started_at`인 ticket 보유 구매자를 이번 wave 승격 구매자로 판정
4. join 순서: 기존 대기자 승격 후 빈 slot 재계산, 대기자 존재 시 새 join은 `WAITING`
5. `position`·`waitingAhead`: 승격과 같은 `(buyer_priority, sequence)` tuple 사용, sweep 전 만료 `WAITING` 제외
6. 적용 범위: Campaign과 hot SKU ticket 모두, Seller-SKU queue 공유(ADR-0124)

## 결과

- 같은 wave의 기존 checkout 구매자: 새 구매자 뒤에서 대기, live ticket 수 제한(기본 1)은 유지
- wave 완전 소진 후 다음 판매 wave: 모든 구매자의 `buyer_priority=0` 시작
- 승격 query와 position query의 tuple 일치: 응답 position과 실제 승격 순서의 불일치 제거
- additive migration: 기존 ticket의 `buyer_priority=0` 판독, column·index 추가

## 검증

- `HotSkuQueueIntegrationTest.repeatBuyerWaitsBehindFirstTurnBuyerInTheSameWave`
- `HotSkuQueueIntegrationTest.joinPromotesAnExistingWaiterBeforeTakingTheFreeSlot`
- 기존 `HotSkuQueueIntegrationTest`의 FIFO, TTL, slot 동작

## 남은 범위

- `QUEUE_FULL` 구매자의 reservation intent: 이 결정의 범위 밖, queue 밖 재시도 유지
- `Retry-After` 강제 join rate limit: 후속 결정
