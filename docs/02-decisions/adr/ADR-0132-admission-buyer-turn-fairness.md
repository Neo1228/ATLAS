# ADR-0132: admission queue의 buyer-turn 공정성

- 상태: Accepted
- 날짜: 2026-12-07
- 관련:
  - [#1054](https://github.com/Neo1228/ATLAS/issues/1054)
  - [ADR-0124](ADR-0124-hot-sku-admission-queue-and-waiting-ux.md)
  - [ADR-0088](ADR-0088-admission-tombstone-purge-and-live-ticket-limit.md)
  - D-019, D-021

## 배경

Seller-SKU queue는 서버 `sequence` 오름차순 FIFO다(D-019). 이 규칙은 이미 ticket을 받은 구매자 사이에서는 공정하지만, 한 구매자가 checkout을 마친 뒤 같은 wave에서 곧바로 다시 join하면 새 구매자보다 앞선 sequence를 받을 수 있다. 판매 재고가 한 wave에 소진되는 hot SKU에서는 같은 구매자가 반복해서 slot을 가져가고, 처음 온 구매자는 `QUEUE_FULL`로 밀린다.

또한 join이 빈 slot을 먼저 차지한 뒤에야 기존 대기자를 승격하면, 대기자가 있는데도 새 join이 slot을 가져가는 순서 역전이 생긴다.

## 결정

**queue wave마다 구매자 한 명에게 한 turn을 보장하고, 새 join은 기존 대기자보다 먼저 slot을 가져가지 않는다.**

1. `admission_ticket.buyer_priority`를 둔다. `0`은 이번 wave에서 아직 slot을 받지 않은 구매자, `1`은 이미 받은 구매자다.
2. 승격 순서는 `(buyer_priority, sequence)` 오름차순이다. 같은 class 안에서는 기존 FIFO를 유지한다.
3. wave 경계는 `admission_counter.wave_started_at`에 저장한다.
   - live ticket이 없으면 다음 join이 새 wave를 시작한다.
   - live ticket이 있으면 기존 wave를 이어 간다.
   - `checkout_slot_acquired_at >= wave_started_at`인 ticket을 가진 구매자는 이번 wave에서 이미 turn을 받은 것으로 본다.
4. join은 기존 대기자를 먼저 승격한 뒤 빈 slot을 다시 센다. 대기자가 있으면 새 join은 `WAITING`이 된다.
5. `position`과 `waitingAhead`는 승격과 같은 `(buyer_priority, sequence)` tuple로 계산하고, 만료됐지만 sweep 전인 `WAITING`은 제외한다.
6. 이 규칙은 Campaign과 hot SKU ticket 모두에 적용한다. 두 channel은 같은 Seller-SKU queue를 공유한다(ADR-0124).

## 결과

- 같은 wave에서 이미 checkout한 구매자는 새 구매자 뒤에서 기다린다. 다만 live ticket 수 제한(기본 1)은 그대로다.
- wave가 완전히 비면 `buyer_priority`는 다시 `0`에서 시작하므로, 다음 판매 wave는 모든 구매자에게 같은 기회를 준다.
- 승격 query와 position query가 같은 tuple을 쓰므로 응답 position과 실제 승격 순서가 어긋나지 않는다.
- 새 column과 index는 additive migration이며, 기존 ticket은 `buyer_priority=0`으로 읽힌다.

## 검증

- `HotSkuQueueIntegrationTest.repeatBuyerWaitsBehindFirstTurnBuyerInTheSameWave`
- `HotSkuQueueIntegrationTest.joinPromotesAnExistingWaiterBeforeTakingTheFreeSlot`
- 기존 `HotSkuQueueIntegrationTest`의 FIFO·TTL·slot 동작

## 남은 범위

- `QUEUE_FULL`로 ticket을 받지 못한 구매자의 reservation intent는 이 결정에 포함하지 않는다. 그 구매자들은 여전히 queue 밖에서 재시도한다.
- `Retry-After`를 강제하는 join rate limit은 후속 결정이다.
