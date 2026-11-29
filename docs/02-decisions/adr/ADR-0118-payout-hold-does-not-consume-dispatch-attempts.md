# ADR-0118: 보류된 지급은 송금 시도 한도를 쓰지 않고 보류 나이에 비례한 간격(1분~1시간)으로 다시 확인하며, PayPal에 넘기기 전 지급에는 60일 보류 나이 한도를 둔다

- 상태: Accepted(사용자 지시 "스스로 정한다"에 따른 에이전트 결정. 사용자 승인 여부는 확인하지 못함)
- 날짜: 2026-11-30
- 관련 결정: [ADR-0112](ADR-0112-seller-suspension-stops-sales-and-holds-payouts.md)(보류 계약 `PayoutHoldCheck`, 계정 정지 보류), [ADR-0115](ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md)(분쟁 보류 `OPEN_DISPUTE`), [ADR-0116](ADR-0116-chargeback-credit-back-refund-race-and-dispute-hold-read-cost.md)(분쟁 보류 판정 비용), [ADR-0057](ADR-0057-financial-operation-outbox-and-payout-reconciliation.md)(`sender_batch_id` 30일 중복 방지)
- 근거: 이슈 [#785](https://github.com/Neo1228/ATLAS/issues/785), PR [#758](https://github.com/Neo1228/ATLAS/pull/758) `관측 근거 갱신 (2026-11-30)`, 회귀 시험 `HeldPayoutReleaseIntegrationTest`(2건), `PayoutDispatchWorkerTest`(보류 3개 메서드, 4건), D-205

## 문제

송금 worker(`PayoutDispatchWorker`)는 outbox 행을 청구할 때 `attempt_count`를 1 올린다. 보류 판정(`PayoutHoldCheck`)이 사유를 돌려주면 PayPal을 부르지 않고 행을 미루지만, 그 청구도 시도 한 번으로 남았다. 미루는 간격은 실패 재시도와 같은 1, 2, 4, … 초였다. 그래서 기본 시도 한도 8(`max-attempts`)이면 보류된 지급이 승인 뒤 약 151초에 `NEEDS_REVIEW`(`MAX_ATTEMPTS_OR_AGE`)가 됐다(PR #758 표: +141초 시도 7, +151초 시도 8에서 `NEEDS_REVIEW`). 그 뒤 판매자가 이기거나 정지가 풀려도 운영자가 requeue하기 전에는 송금되지 않았다.

수정 전 코드에서 회귀 시험 2건이 모두 실패한다(`expected: PENDING but was: NEEDS_REVIEW`, 분쟁과 정지 모두). 돈이 잘못 나가는 문제는 아니다. 보류 중에도, 검토로 넘어간 뒤에도 PayPal 호출은 0건이었다(PR #758).

나이 한도에도 같은 종류의 공백이 있었다. PayPal 배치가 없는 행은 승인 뒤 29일(`max-unknown-age`)이 지나면 검토로 갔다. 이 29일은 PayPal이 같은 `sender_batch_id`를 30일 동안 중복으로 거절하는 창에서 나왔다(ADR-0057). 결과를 모르는 생성 요청을 그 창 밖에서 다시 보내면 두 번 송금될 수 있기 때문이다. 그런데 보류된 지급은 PayPal에 한 번도 가지 않았을 수 있고, PayPal 분쟁은 아래처럼 29일보다 길 수 있다.

## 확인한 사실

| 사실 | 출처 |
|---|---|
| "The buyer and merchant have up to 20 days to resolve the disputes amicably. If either party escalates the dispute to PayPal, it will review the case and adjudicate within 10 days" | [PayPal disputes overview](https://developer.paypal.com/disputes/overview)(`fetch-doc.py`로 읽음) |
| "Both merchants and buyers can appeal unfavorable decisions." 항소 기간은 이 문서에 없다 | 같은 문서 |
| `sender_batch_id`는 30일 동안 중복 방지 식별자다. 그 뒤에도 결과가 모호하면 새 ID로 다시 보내지 않고 `NEEDS_REVIEW`로 둔다 | ADR-0057 |
| 지급 상태를 `APPROVED`에서 옮기는 송금 쪽 경로는 `beginDispatch` 하나다. worker는 그것이 성공한 뒤에만 `createBatch`를 부른다 | `SettlementPayoutServiceImpl.beginDispatch`, `PayoutDispatchWorker.process` |
| 분쟁 보류 판정 한 번은 7문장, 진행 중 분쟁 10건과 1,000건에서 중앙값 22 ms와 41 ms다 | ADR-0116 3절 |
| 기본 worker는 5초마다 1행을 청구한다(`poll-interval` PT5S, `batch-size` 1). 한 인스턴스가 시간당 청구할 수 있는 행은 720개다 | `application.yml` |

판단: 지급이 아직 `APPROVED`이면 `beginDispatch`가 성공한 적이 없으므로 PayPal은 그 `sender_batch_id`를 본 적이 없다. 이런 행에는 30일 창이 아직 시작되지 않았다. 반대로 `DISPATCHING`, `UNKNOWN`, requeue된 `NEEDS_REVIEW`는 생성 요청이 PayPal에 닿았을 수 있으므로 29일 한도를 그대로 둔다.

## 결정

1. **보류는 시도가 아니다.** worker가 보류 사유를 받으면 `PayoutDispatchOutcomeService.held` → `PayoutDispatchStore.deferHeld`가 행을 `PENDING`으로 돌린다. 같은 UPDATE가 청구 때 올린 `attempt_count`를 1 되돌린다. 조건은 `status='LEASED' AND lease_token=? AND provider_batch_id IS NULL`이다. `last_error_code`에는 보류 사유를 남긴다. 실패 재시도(`retry`)와 달리 지급 상태를 바꾸지 않는다(`markProviderUnknown`을 부르지 않음).
2. **다시 확인하는 간격은 시도 횟수가 아니라 보류 나이에 비례한다.** 승인 뒤 지난 시간의 10%이고, 최소 1분, 최대 `hold-recheck-max-interval`(기본 `PT1H`)이다. 지급마다 80~120%로 흩는다(기존 backoff와 같은 지급 id 해시). 보류 한 건의 확인 빈도는 다음과 같다.
   - 처음 10분: 1분(48~72초)마다, 10번
   - 10분부터 10시간까지: 간격이 1분에서 1시간으로 늘어난다. 이 구간에서 약 41번 확인한다
   - 10시간 뒤: 1시간(48~72분)마다. 시간당 1번, 하루 24번
   - 흩기를 빼고 센 누적 확인 수: 1시간 28번, 1일 66번, 3일 114번, 30일 762번, 60일 1,482번
   - 확인 한 번의 DB 작업: 청구 UPDATE 1, 지급 조회 1, 보류 판정(계정 정지 1문장, 분쟁 7문장), `deferHeld` UPDATE 1. 분쟁 판정 문장 수는 ADR-0116에서 잰 값이고, 나머지는 코드를 읽어 센 값이다.
   - 풀린 뒤 송금까지 걸리는 시간: 그 시점 간격 이하. 즉 72초, 보류 시간의 12%, 72분 중 해당하는 값에 worker 간격 5초를 더한다.
3. **보류는 PayPal에 넘기기 전에만 판단하고, 나이 한도는 PayPal이 그 지급을 봤을 수 있는지로 고른다.** 배치가 없는 행을 처리할 때 worker는 먼저 지급을 읽는다.
   - 지급이 `APPROVED`(넘기기 전): 승인 뒤 `max-hold-age`(기본 `P60D`)가 지나면 `NEEDS_REVIEW`(`MAX_HOLD_AGE`)
   - 그 밖: 지금처럼 승인 뒤 `max-unknown-age`(29일)가 지나면 `NEEDS_REVIEW`(`MAX_ATTEMPTS_OR_AGE`)
   - 시도 한도(`max-attempts`)는 실제 송금 시도와 오류만 센다. 확인 중 DB 오류(`DISPATCH_ERROR`)가 나면, 그 오류가 `beginDispatch` 전에 났을 때만 60일 한도로 판단한다.
4. **취소된 지급은 보류하지 않는다.** 보류 중 지급이 취소됐으면 미루지 않고 기존 fence(`beginDispatch`가 false)로 outbox를 `CANCELLED`로 닫는다. 수정 전에는 보류가 이어지는 동안 취소된 행이 계속 다시 확인됐다.
5. **분쟁과 정지는 같은 길이다.** worker는 사유 코드를 구분하지 않는다. 새 보류 이유도 `PayoutHoldCheck` 빈 하나만 더하면 같은 규칙을 따른다(ADR-0112 결정 5 유지).
6. 마이그레이션을 만들지 않는다. 기존 `attempt_count`, `available_at`, `first_enqueued_at`과 지급 상태만 쓴다.

## 대안과 기각 이유

| 안 | 근거 | 결정 |
|---|---|---|
| (a) 보류가 시도를 쓰지 않고, 상한이 있는 간격으로 다시 확인 | 보류가 풀리는 길은 분쟁 해결 하나가 아니다. 계정 정지 해제(`releaseAccount`), 판매자 잔액 증가(새 capture로 지급 가능액 + 보류금이 분쟁 금액 이상), 다른 분쟁의 종료도 보류를 푼다. 다시 확인하는 방식은 어떤 길로 풀렸든 다음 확인에서 송금한다. 마이그레이션이 없고 worker 한 곳만 바뀐다 | ✓ 채택(결정 1~2) |
| (a′) (a)와 같되 15분 고정 간격 | 3일 보류에 288번 확인해 비례 간격(114번)의 2.5배다. 짧은 보류(PR #758처럼 수십 초)는 15분 기다린다. 기본 worker(시간당 720행)에서 보류 144~180건(흩기 범위)이면 청구 자리가 모두 찬다. 비례 간격은 10시간 넘은 보류가 시간당 약 1번이라 그 지점이 약 720건이다 | ✗ 기각 |
| (b) `HELD` 상태로 두고 분쟁 해결이 깨움 | 상태 CHECK를 바꾸는 마이그레이션이 필요하다. 깨우는 쪽이 풀림의 모든 길을 알아야 한다. 분쟁 해결(payment·order), 정지 해제(account), 잔액 증가(settlement의 모든 capture 분개)가 각각 정산 outbox를 알아야 하고, 하나라도 빠지면 그 지급은 아무 신호 없이 영원히 멈춘다. 분쟁 판정은 "분쟁 금액 > 지급 가능액 + 보류금"이라는 여러 값의 함수여서 사건 하나로 풀림을 판단할 수 없다. 깨움에 대비한 주기 확인까지 두면 결국 (a)에 깨움을 더한 것이고, 얻는 것은 풀린 뒤 지연(최대 72분)뿐이다 | ✗ 기각 |
| (c) 보류 전용 나이 한도만 둠(시도 계산은 그대로) | 시도 한도가 151초에 먼저 걸리므로 나이 한도만으로는 문제가 그대로다 | ✗ 기각(단독) |
| (c′) (a)에 더해, PayPal에 넘기기 전 지급에만 60일 보류 나이 한도 | 29일(`sender_batch_id` 창)은 PayPal이 본 적 없는 지급에는 근거가 없다. 문서상 분쟁은 협의 20일 + 판정 10일 = 30일까지 가므로 29일은 짧다. 반면 한도가 없으면 승인 때 정한 환율 스냅샷과 수취인 프로필 버전으로 몇 달 뒤 송금하게 되고, 아무도 보지 않는다. 60일은 문서상 30일의 두 배로, 항소 기간(문서에 없음)을 덮는 가정이다 | ✓ 채택(결정 3) |
| 29일 한도를 모든 보류에 그대로 둠 | 30일 가까이 걸린 분쟁의 지급이 검토로 간다. requeue는 `first_enqueued_at`을 바꾸지 않으므로 다음 청구에서 바로 다시 검토로 간다(아래 결과 참고) | ✗ 기각 |
| 보류를 풀 때 `first_enqueued_at`을 새로 씀 | 넘긴 적 있는 지급(`UNKNOWN`)이면 30일 창 판단을 잃어 두 번 송금될 수 있다 | ✗ 기각 |

## 변이 시험

결정마다 그 부분만 되돌리고 `HeldPayoutReleaseIntegrationTest`와 `PayoutDispatchWorkerTest`를 돌렸다.

| 되돌린 것 | 결과 |
|---|---|
| `deferHeld`가 `attempt_count`를 되돌리지 않음 | ✓ 잡힘. 통합 시험 2건이 시도 한도에서 `NEEDS_REVIEW`(분쟁, 정지 모두) |
| 보류 간격을 실패 backoff로 둠 | ✓ 잡힘. 통합 시험 2건에서 다음 확인까지 0.86~1.18초, 단위 시험의 간격 범위 불일치 |
| 보류를 `retry`로 미룸(시도로 셈) | ✓ 잡힘. 통합 시험 2건 `NEEDS_REVIEW`, 단위 시험 `held` 호출 없음 |
| 넘기기 전 판단을 늘 거짓으로 둠(29일 한도 유지) | ✓ 잡힘. 40일 된 보류가 미뤄지지 않고 검토로 감, 60일 사유 불일치 |
| 넘기기 전 지급의 나이 한도 없앰 | ✓ 잡힘. 60일 된 `APPROVED` 지급이 검토로 가지 않음 |
| 취소 아닌 모든 지급을 넘기기 전으로 봄 | ✓ 잡힘. 29일 된 `UNKNOWN` 지급이 검토로 가지 않음(30일 창을 넘어 다시 보낼 수 있게 됨) |
| 취소된 지급도 보류 | ✓ 잡힘. outbox `cancel` 호출 없음 |
| 60일 검토 사유를 `MAX_ATTEMPTS_OR_AGE`로 둠 | ✓ 잡힘. 사유 불일치 |
| 보류 간격의 1분 하한 없앰 | ✓ 잡힘. 통합 시험 2건에서 다음 확인까지 0.02~0.03초 |
| 보류 간격의 상한 없앰 | ✓ 잡힘. 40일 된 보류의 간격이 48~72분 범위 밖(약 4일) |
| `deferHeld`의 `provider_batch_id IS NULL` 조건 없앰 | ✗ 살아남음. worker는 배치가 없는 행에만 `held`를 부르므로 이 조건은 다른 호출자를 막는 방어선이다. 시험이 지나가는 경로가 없고, 구현 세부를 고정하는 시험은 더하지 않았다 |

## 결과

- 분쟁이나 정지로 보류된 지급은 풀리면 운영자 조치 없이 한 번 송금된다. 회귀 시험은 시도 한도(8)보다 많은 12번을 확인한 뒤에도 `PENDING`, `attempt_count = 0`, PayPal 송금 요청 0건을 보고, 풀린 다음 확인에서 `COMPLETED`·`CONFIRMED`·송금 요청 1건을 본다. 한 번 더 확인해도 1건 그대로다.
- 관측: 보류된 행은 `last_error_code`에 사유가 남은 `PENDING` 행이다. `payout.dispatch.outcomes{result=held}`는 확인 횟수다. 보류 행 수는 `SELECT last_error_code, count(*) FROM settlement_payout_dispatch_outbox WHERE status = 'PENDING' AND last_error_code IN ('OPEN_DISPUTE','SELLER_ACCOUNT_DISABLED') GROUP BY 1`로 본다. 검토 사유 `MAX_HOLD_AGE`는 PayPal에 한 번도 넘기지 않은 지급이다.
- 운영자: `MAX_HOLD_AGE`나 나이 때문에 생긴 `MAX_ATTEMPTS_OR_AGE`는 requeue로 풀리지 않는다. requeue가 `attempt_count`만 0으로 되돌리고 `first_enqueued_at`은 그대로 두므로, 다음 청구에서 다시 검토로 간다. 이것은 기존 동작이고 이 ADR에서 바꾸지 않았다. 코드를 읽어 확인했고 시험은 없다. PayPal에 배치가 없음을 확인하고 `resolve-provider-review`(`NOT_PAID`, 4-eyes)로 닫아 지급을 `FAILED`로 만든 뒤, 판매자가 다시 지급을 요청한다.
- 비용: 보류된 지급은 이제 검토로 빠지지 않고 남는다. 보류 N건은 시간당 약 N번 청구 자리를 쓴다(10시간 넘은 보류 기준). 기본 worker 한 인스턴스는 시간당 720행이므로 N이 수백 건이 되면 보통 지급의 청구가 늦어진다. 성능은 재지 않았다.
- 환율: 넘기기 전 지급이 최대 60일 보류될 수 있다. 송금 금액(USD)과 판매자 차감 원화는 승인 때 정해지므로 판매자 몫은 변하지 않는다. 그 사이 환율 변동은 플랫폼이 진다. 이전에는 29일이 상한이었다.

## 롤백

- 코드만 되돌리면 된다. 스키마는 바뀌지 않았다. 되돌리면 보류가 다시 시도로 세어져 약 2분 30초 뒤 `NEEDS_REVIEW`가 된다. 그동안 남아 있던 보류 행(`attempt_count`가 낮은 `PENDING`)은 이전 규칙으로 처리된다.
- 설정만 바꿀 수도 있다. `ATLAS_PAYPAL_PAYOUT_WORKER_HOLD_RECHECK_MAX_INTERVAL`로 간격 상한을, `ATLAS_PAYPAL_PAYOUT_WORKER_MAX_HOLD_AGE`로 넘기기 전 보류 나이 한도를 바꾼다. `MAX_HOLD_AGE=P29D`이면 나이 한도가 예전 29일과 같아진다.

## 재검토 조건

- 보류된 outbox 행(위 질의)이 100건을 넘거나, `payout.dispatch.outcomes{result=held}`가 worker 청구의 절반을 넘을 때: `batch-size`를 올리거나 간격 상한을 늘린다. 보류 행만 따로 청구하는 질의도 검토한다.
- 분쟁이 아직 진행 중(`payment_provider_adjustment.status = 'HOLD'`)인데 `MAX_HOLD_AGE`로 검토에 간 지급이 생길 때: 항소 기간을 PayPal 문서나 실제 사례로 확인해 60일을 다시 정한다.
- 풀린 지급이 늦게 나간다는 민원이 생길 때: 분쟁 해결과 정지 해제에서 깨우는 신호를 (a) 위에 더한다. 주기 확인은 남긴다.
