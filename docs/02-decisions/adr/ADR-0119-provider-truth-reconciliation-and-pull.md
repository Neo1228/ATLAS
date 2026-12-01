# ADR-0119: PayPal provider 사실은 정확한 ID로만 읽기 대조하고, 누락 webhook은 공유 DB lease 아래 pull로 복구하며, 대조 결과로 원장을 자동 posting하지 않는다

- 상태: Accepted(에이전트 결정. 사용자 승인 기록은 확인하지 못함)
- 날짜: 2026-11-30
- 이슈: [#797](https://github.com/Neo1228/ATLAS/issues/797)
- 관련 결정: D-208, D-209, [ADR-0026](ADR-0026-paypal-sandbox-payments.md)(Balance CSV `Record ID` 범용 crosswalk 없음, fuzzy/amount-only 금지), [ADR-0032](ADR-0032-paypal-webhook-retry-queue.md)(PostgreSQL lease 큐), [ADR-0038](ADR-0038-durable-payment-recovery-workflow.md), [ADR-0053](ADR-0053-shared-infra-adoption-gates.md)(broker, 외부 lock 도입 gate), [ADR-0107](ADR-0107-multi-instance-shared-state-guards.md)(조건부 UPDATE, lease token fencing), [ADR-0111](ADR-0111-provider-originated-refunds-and-disputes.md)(provider 시작 환불, 분쟁의 금전 경계)
- 실험: [EXP-128](../../03-experiments/EXP-128-paypal-transaction-and-webhook-pull-reconciliation.md)(시나리오, 호출량 산정. host 측정 없음)
- 근거: 브랜치 `fix/797-paypal-reconciliation`의 `PayPalReconciliationWorker`, `PayPalTransactionReconciliationService`, `PayPalPullReconciliationServiceImpl`, `PayPalReconciliationCheckpointRepository`, `PaymentProviderPullObservationRepository`, `PayPalRestClient`; 시험 `PayPalTransactionReconciliationServiceTest`, `PayPalReconciliationWorkerTest`, `PayPalReconciliationCheckpointRepositoryIntegrationTest`, `PayPalRestClientReconciliationTest`(이 세션에서는 실행하지 않음)

## 문제

우리는 PayPal capture/refund/dispute 사실을 webhook으로 받는다. webhook은 재시도를 하지만(ADR-0032) 끝내 유실될 수 있고, provider 쪽에서 시작된 환불, 분쟁은 우리가 요청하지 않았으므로 webhook이 유일한 입구다(ADR-0111). webhook이 하루에 0.1%만 유실돼도 하루 20,000 capture 시나리오에서 20건이 조용히 빠진다. 빠진 사실은 주문, 환불 상태와 정산 원장에 반영되지 않아, 결제는 됐는데 주문이 미결로 남거나 판매자 몫이 틀어진 채로 남는다.

동시에, 대조를 잘못 만들면 더 큰 문제가 생긴다. provider 보고서의 행을 우리 주문에 억지로 연결하면(fuzzy, 금액만 비교, 상위 order ID 재사용) 틀린 주문의 상태를 바꾼다. 대조 결과로 원장을 자동으로 posting하면 사람이 확인해야 할 차이를 코드가 임의로 메운다. 두 instance가 같은 날짜 창을 각자 돌면 provider 호출이 두 배가 되고, 늦게 끝난 쪽이 이미 처리한 사실을 다시 적용할 수 있다.

## 확인한 사실

| 사실 | 출처 |
|---|---|
| Transaction Search는 `GET /v1/reporting/transactions`이고 `start_date`/`end_date`가 필수이며 최대 범위는 31일, `page_size` 최대 500이다 | [PayPal Transaction Search API](https://developer.paypal.com/api/transaction-search/v1/), `PayPalRestClient.java:171-190` |
| Disputes 목록은 `GET /v1/customer/disputes`로 `update_time_after/before`가 180일 이내여야 하고 `page`/`page_size`가 각각 최대 50이며, 목록은 상세 사실을 주지 않아 dispute별 details 호출이 필요하다 | [PayPal Disputes API](https://developer.paypal.com/api/customer-disputes/v1/), `PayPalRestClient.java:205-243` |
| 환불은 `refund_id`로 단건 조회해 status, amount, currency를 얻는다 | `PayPalRestClient.java:254-258` |
| PayPal은 Balance CSV `Record ID`와 Orders/Payments resource ID의 범용 crosswalk를 보장하지 않는다. 정확한 같은 ID도 amount/currency/status와 함께 확인해야 하고 fuzzy, amount-only, 상위 order ID 연결은 금지다 | ADR-0026 D-085/D-087 |
| 다중 instance 공유 상태는 조건부 UPDATE, lease token fencing, 멱등 키로 방어하는 것이 기존 패턴이다 | ADR-0032, ADR-0107 |
| 분쟁 outcome 자체는 돈이 움직였다는 증거가 아니며 기존 dispute state machine이 금전 경계다 | ADR-0111 |
| 일일 거래 대조는 provider 행을 읽어 `MATCHED`/`UNMATCHED`/`MISMATCH`로 분류하고 로그만 남긴다. payment, ledger 쓰기 경로가 없다 | `PayPalTransactionReconciliationService.java:43-110` |
| checkpoint claim은 `lease_until`이 비었거나 만료됐고 `last_completed_at`이 24시간보다 오래됐을 때만 성공하며, lease는 60초이고 `complete`는 token 일치와 미만료 lease를 조건으로 한다 | `PayPalReconciliationCheckpointRepository.java:15-72` |
| pull 관측은 `(resource_type, provider_resource_id, facts_hash)` unique 키로 `ON CONFLICT DO NOTHING` 삽입되며 webhook event-ID 테이블을 쓰지 않는다 | `PaymentProviderPullObservationRepository.java:18-27`, `ProviderAdjustmentRecorder.java:174-181` |
| 2개 instance가 공유 lease 없이 같은 창을 돌면 Transaction Search 부분 호출이 40회/일에서 80회/일이 된다 | EXP-128 호출량 모델 |

## 결정

1. **일일 거래 대조는 읽기 전용이다.** worker가 UTC 하루(`start` = 마지막 성공 시각 또는 어제 00:00, `end = start + 1일`)를 Transaction Search로 전부 읽어 provider 행마다 `MATCHED`/`UNMATCHED`/`MISMATCH`와 사유를 남긴다(`PayPalReconciliationWorker.java:65-100`). 어떤 payment, refund, ledger 행도 이 경로에서 바뀌지 않는다. 차이는 WARN 로그로 최대 100건만 남기고 나머지는 건수로 요약한다. 자동 posting도, 상태 전이도 없다.
2. **연결은 정확한 provider ID로만 한다.** 한 provider transaction ID에 대한 우리 후보가 정확히 1건일 때만 비교하고, 후보가 없으면 `UNMATCHED: EXACT_PROVIDER_ID_MAPPING_NOT_FOUND`, 2건 이상이면 `MISMATCH: AMBIGUOUS_EXACT_PROVIDER_ID`, 같은 provider ID가 페이지들에서 중복되면 `MISMATCH: DUPLICATE_PROVIDER_TRANSACTION_ID`다. 금액만 같거나 이름이 비슷한 행을 붙이지 않는다. 정확히 연결된 뒤에도 confirmed 상태, amount minor unit, currency가 모두 같아야 하고, ledger source ID가 정산 분개에 실제로 있어야 `MATCHED`다(`PayPalTransactionReconciliationService.java:93-110`).
3. **누락 webhook 복구는 pull로만 하고, pull도 정확한 ID와 사실 일치를 요구한다.**
   - Disputes: 최근 179일 창에서 `update_time_after/before`로 목록을 읽고(겹침 5분), dispute마다 details를 조회한다. 응답 `dispute_id`가 요청 ID와 다르면 실패다. page가 50을 넘거나 50페이지 뒤에도 `hasMore`면 cursor를 전진시키지 않고 멈춘다
   - Refunds: 로컬에서 `PENDING`/`UNKNOWN`이고 provider refund ID가 이미 알려진 환불만 그 ID로 단건 조회한다. ID가 비었거나 응답 ID가 다르면 건너뛴다. provider amount/currency가 로컬 값과 다르면 적용하지 않는다(`PayPalPullReconciliationServiceImpl.java:55-85`)
   - 적용은 기존 도메인 경로를 그대로 쓴다. 완료/실패 환불은 `OrderRefundService.reconcilePayPalRefund`, 분쟁은 `ProviderAdjustmentRecorder`와 `applyProviderAdjustment`다. webhook이 왔을 때와 같은 불변식, 같은 분개를 쓰며, 새 posting 규칙을 만들지 않는다. 연결할 capture가 없거나 사실이 어긋난 분쟁은 `REVIEW`로 남긴다(`ProviderAdjustmentRecorder.java:183-186`)
4. **pull 관측 멱등성은 webhook event ID와 분리한다.** pull은 `payment_provider_pull_observation`에 `(resource_type, provider_resource_id, facts_hash)`를 남기고, 같은 facts hash의 재적용은 효과 0회다. facts hash는 64자리 소문자 hex만 받는다. pull 경로는 webhook event-ID 테이블에 삽입하지 않고 event ID를 합성하지도 않는다(`ProviderAdjustmentRecorder.java:174-181`). 같은 자원의 facts가 바뀌면 새 관측이 생기지만 terminal 상태(`COMPLETED`, `FAILED`)는 되살리지 않는다(`PayPalPullReconciliationServiceImpl.java:68-72`).
5. **실행 소유권은 공유 DB lease와 checkpoint가 갖는다.** JVM scheduler는 전역 상태를 소유하지 않는다. claim은 `INSERT ... ON CONFLICT DO UPDATE ... WHERE lease 만료 AND last_completed_at < now - 24시간`이고, lease 60초를 페이지, dispute마다 renew하며, `complete`는 `WHERE job_key = ? AND lease_token = ? AND lease_until > CURRENT_TIMESTAMP` 조건부 UPDATE로 cursor(`last_successful_at`)와 lease 해제를 한 문장에 쓴다(`PayPalReconciliationCheckpointRepository.java:15-72`). 이전 holder의 token은 cursor를 쓸 수 없고, 실패하면 `release`만 하고 cursor는 그대로다.
6. **cursor는 윈도우의 모든 페이지와 모든 항목이 성공한 뒤에만 전진한다.** Transaction Search는 `hasMore`가 false가 될 때까지, Disputes는 page cap과 ID 일치를 통과할 때까지, refund는 남은 후보가 없을 때까지 진행한 뒤에만 `complete`를 부른다. 거래 대조는 일별 윈도우를 끝낼 때마다 `advance`로 `last_successful_at`을 전진시키고(실행당 최대 31개 윈도우), 남은 윈도우가 없으면 `complete`로 lease를 닫는다(`PayPalTransactionReconciliationService.java:43-58`, `PayPalReconciliationWorker.java:125-198`). page 계약 위반(page 번호 불일치, page size 500 아님), dispute ID 불일치, 50페이지 초과, 179일보다 오래된 cursor gap은 모두 fail closed다.
7. **두 job은 서로 다른 키를 쓴다.** 거래 대조는 `paypal-transactions-daily`, 분쟁, 환불은 `paypal-disputes-refunds`다. lease가 하나여도 job별 checkpoint가 따로 있어 한쪽 실패가 다른 쪽 cursor를 막지 않는다.
8. **설정 경계는 기존과 같다.** worker는 `atlas.payment.provider=paypal`일 때만 빈으로 등록되고, 설정 키는 늘리지 않는다. 스키마 객체(`payment_provider_reconciliation_checkpoint`, `payment_provider_pull_observation`)는 이 결정의 일부이며 V23 마이그레이션이 만든다.

## 호출량 산정

시나리오 입력은 하루 capture 20,000건, webhook loss 0.1%, app instance 2대다. 0.1%는 계획 입력이지 관측값이 아니므로 누락 예상은 `20,000 × 0.001 = 20건/일`이다.

`R`을 Transaction Search가 반환하는 총 거래 행 수, `D`를 cursor 구간의 변경 dispute 수, `U`를 provider refund ID가 알려진 PENDING/UNKNOWN 로컬 환불 수라고 하면 일일 provider 호출은 다음과 같다.

```text
C_daily = ceil(R / 500) + ceil(D / 50) + D + U + retry_calls
```

- `R = 20,000`(모두 capture 가정)이면 Transaction Search만 `ceil(20,000/500) = 40` 페이지/일이다
- 공유 lease가 없으면 2 instance가 각자 돌아 이 부분이 80회/일이 된다. 결정 5의 lease가 있으면 정상 run은 40회/일이고, 다른 instance는 claim 실패로 호출하지 않는다
- 20건이 서로 다른 dispute면 `D = 20`이므로 목록 1페이지 + details 20회가 더해져 61회/일이다. 20건이 모두 알려진 refund ID면 `U = 20`으로 60회/일이다
- 61회/일은 평균 `61 / 86,400 ≈ 0.00071` request/s, 60회/일은 `≈ 0.00069` request/s, 40페이지/일은 `≈ 0.00046` request/s다. 이는 산술 평균이며 burst latency나 PayPal quota 검증이 아니다
- `D`, `U`, 재시도, 실제 거래 행 수가 달라지면 같은 식으로 다시 계산한다

## 대안과 기각 이유

| 안 | 근거 | 결정 |
|---|---|---|
| 정확한 provider ID + confirmed 상태 + amount/currency + ledger source로만 비교 | PayPal이 crosswalk를 보장하지 않고(ADR-0026), 틀린 연결은 다른 주문의 상태를 바꾼다. 애매한 경우를 `UNMATCHED`/`MISMATCH`로 남기면 사람이 보고 판단할 수 있다 | ✓ 채택(결정 2) |
| fuzzy/amount-only/상위 order ID로 미연결 행 추정 | 금액이 같은 다른 주문이 흔하고, 상위 order ID는 capture ID가 아니다. 잘못 붙이면 원장이 조용히 틀어진다 | ✗ 기각(ADR-0026 D-085/D-087) |
| 대조 결과로 원장 자동 posting | 대조의 목적은 차이 발견이지 차이의 임의 해소가 아니다. 금액, 소유자 판단은 운영자 검토와 기존 도메인 경로의 몫이다 | ✗ 기각(결정 1) |
| 누락 webhook에 webhook event ID를 합성/재사용 | event ID는 PayPal이 준 사실의 식별자다. 합성 ID는 재전송 dedupe와 감사 추적을 오염시키고, 같은 자원의 pull 관측을 webhook 처리로 오인하게 만든다 | ✗ 기각(결정 4) |
| PostgreSQL checkpoint + 60초 lease + token fencing | 추가 인프라 없이 2 instance 중 하나만 실행되고, stale owner는 cursor를 쓸 수 없다. provider 호출은 네트워크라 transaction 밖에서 하고 lease renew만 DB에서 한다. 이 경로의 병목 측정은 없다 | ✓ 채택(결정 5) |
| Redis distributed lock | PayPal 호출량을 줄이지 않는다(여전히 40+ pages/day). Redis lock만으로 DB commit과 cursor를 fence할 수 없어 DB token 검사를 중복 구현해야 하고, Redis 장애면 DB가 정상이어도 멈춘다. ADR-0053의 외부 lock gate(2대 이상 same-owner 대기가 latency 예산 초과 + 커넥션 점유 악화가 A/B로 확인될 때)를 통과하지 못했다 | ✗ 기각 |
| Kafka/RabbitMQ로 대조 이벤트 발행 | 페이지 이벤트는 하루 40건 수준(가정상 평균 0.00046 msg/s)이고 provider 호출은 그대로다. DB→broker dual-write, consumer dedupe/offset/replay/DLQ가 필요해 polling checkpoint를 대체하지 못한다. ADR-0053의 broker gate(가장 오래된 due job이 15분간 60초 초과이고 원인이 DB 큐/락일 때)를 통과하지 못했다 | ✗ 기각 |
| 새 scheduler/lock 서비스 도입 | provider request 수는 같고 2 worker의 상태, lease를 또 관리해야 한다. cursor/관측 원자성은 여전히 DB fencing이 필요하다. 비용 견적, 계측 자료가 없다 | ✗ 기각 |
| JVM 로컬 scheduler만으로 1 instance 실행 가정 | 배포, 재시작, 확장에서 instance 수를 보장할 수 없고, 2대가 되면 같은 창을 두 번 돈다(80 pages/day). 이 저장소는 이미 다중 instance를 전제로 한다(ADR-0107) | ✗ 기각 |

ADR-0053의 gate 문구와 lease 패턴 근거는 `ADR-0053:21-22,76-95`에 있다. 이 ADR은 새 인프라 도입을 주장하지 않는다.

## 검증 상태와 한계

- 코드, 시험은 전체 `clean check`(호스트 측정 lock 아래, no-cache)로 검증했다. 다만 host-timed 부하 측정, PayPal 실호출 지연, quota 측정, PostgreSQL 경합 실측은 하지 않았다. 시나리오 수치는 계획 입력이다
- 스키마 객체 두 개는 `V23__payment_provider_reconciliation_checkpoint_and_pull_observation.sql`이 만든다. V23 적용 뒤 기동과 통합 시험이 같은 스키마를 본다. V23 이전 상태에서 새 jar를 띄우면 Flyway가 V23을 적용하므로 별도 수동 작업은 없다
- 거래 대조의 차이는 로그에만 남는다. 운영자가 조회할 수 있는 표나 metric은 아직 없다
- 거래 대조는 실행 1회에 최대 31일까지 따라잡는다(일별 윈도우마다 `advance`). 31일을 넘는 공백은 다음 실행(24시간 뒤)이 이어서 처리하며, checkpoint가 없을 때 시작점은 어제 00:00 UTC라 그 이전 이력은 대조하지 않는다
- 20,000 captures/day와 0.1% loss는 계획 입력이다. 실제 webhook 유실률, PayPal 응답 지연, quota는 측정하지 않았다
- pull 복구는 webhook과 같은 도메인 경로를 쓰므로 완료 환불은 원장에 반영된다. 이는 "누락 webhook을 되돌린다"는 뜻이며, 대조 결과로 새 분개를 만드는 것과 다르다

## 롤백

- worker 빈과 두 scheduler를 제거하면 대조, pull 복구가 멈춘다. payment/ledger 코드 경로는 그대로이므로 웹훅 처리에는 영향이 없다
- 새 테이블 두 개는 worker 없이도 남아 있을 수 있다. 관측 이력은 감사 자료이므로 지우지 않는다. 되돌린 뒤 다시 켜면 checkpoint의 마지막 성공 시각부터 이어서 진행한다
- 설정으로 끄는 스위치는 따로 두지 않았다. 필요하면 `atlas.payment.provider`를 paypal이 아닌 값으로 두어 빈 등록을 막는다

## 재검토 조건

- webhook 유실률이 0.1% 가정과 크게 다르거나(예: 1% 이상), PayPal quota/응답 지연이 측정되어 일일 호출이 burst로 문제를 만들 때: 창 크기, 호출 시각, 재시도 정책을 다시 정한다
- 하루 provider 행이 100,000건을 넘어 200페이지 이상이 되거나 한 run이 60초 lease renew만으로 끝나지 않을 때: 1일 창을 더 작은 구간으로 나누거나 배치 크기를 조정한다
- 변경 dispute가 2,500건(50페이지)을 넘거나 179일보다 오래된 cursor gap이 실제로 생길 때: Disputes API의 대체 경로나 별도 backfill 절차를 검토한다
- 2대 이상에서 같은 창의 same-owner 대기가 관측되어 latency 예산 초과나 커넥션 점유 악화가 A/B로 확인될 때: ADR-0053의 외부 lock gate를 다시 검토한다(현재는 DB lease로 충분하다는 전제)
- 가장 오래된 due 작업이 15분간 60초를 넘고 원인이 PostgreSQL 큐 폴링/락으로 측정될 때: ADR-0053의 broker gate를 다시 검토한다
- 운영자가 대조 차이를 조회, 처리할 화면이나 표를 요구할 때: discrepancy를 영속화하고 검토 흐름을 붙인다. 지금은 로그 100건 제한이다
- pull로 적용한 환불, 분쟁이 webhook과 다른 결과를 내거나, 같은 사실이 두 번 반영되는 사례가 관측될 때: 관측 키와 도메인 경로의 경계를 다시 본다
- checkpoint가 31일보다 오래 뒤처져 한 실행으로 수렴하지 않거나 따라잡기가 운영 부담이 될 때: 실행당 창 수를 늘리거나 별도 backfill을 둔다
