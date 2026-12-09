// split-location remote e2e(EXP-177): ADR-0158 location별 부분 취소 + EXP-054의 분할 예약 + 실제 PayPal Sandbox 결제.
//
// 전제(run-local.sh 참고): location runtime 2개(각자 PostgreSQL), 앱 PostgreSQL, Mailpit, 그리고
// order-inventory-reservation·split-allocation 을 켠 호스트 ATLAS 가 떠 있어야 한다.
// - stub, MockWebServer, fake provider 는 없다. PayPal 은 실제 Sandbox 이고 구매자 승인은 headless Chromium 이 한다.
// - 자격 증명·토큰·승인 URL·PayPal 식별자는 출력하거나 결과 파일에 남기지 않는다.
// - 모든 검증은 check()로 기록하고, 하나라도 실패하면 종료 코드 1로 끝낸다.
import { writeFileSync, mkdirSync } from 'node:fs';
import {
  sleep, LOC, STOCK_A, STOCK_B, BUY_QTY, UNIT_PRICE_WON, EXPECT_A, EXPECT_B, RUN, SETTLE_WAIT_MS, RESULTS_DIR,
  capture, createSession, uuid, sql, checks, check, checkTrue, stock, waitFor,
  workflowState, refundRows, restockRows, locationRestockLedger, refundOperations, ledger, reservations, placePaidSplitOrder,
} from './stack.mjs';

const CANCEL_B_QTY = Number(process.env.CANCEL_B_QTY || 1);
if (CANCEL_B_QTY < 1 || CANCEL_B_QTY >= EXPECT_B) throw new Error('B 부분 취소 수량은 B 할당량보다 작아야 한다');

const session = createSession('EXP-177 split-location remote e2e');
const { api, paypalDirect, closeBrowser } = session;


async function cancel(sellerId, orderId, sellerToken, key, items) {
  return api('POST', `/api/sellers/${sellerId}/orders/${orderId}/cancellations`,
    { token: sellerToken, headers: { 'Idempotency-Key': key }, body: { items } });
}

// ---------- 시나리오 ----------
const startedAtMs = Date.now();
const timeline = [];
const mark = (name) => timeline.push({ name, atMs: Date.now() });
let exitCode = 0;
try {
  mark('setup-start');
  const { sellerId, skuId, sellerToken, initial, afterReserve, afterCapture, checkoutId, orderId, orderItemId,
    providerOrderId, providerCaptureId, capturedMinor } = await placePaidSplitOrder(session, { mark });
  // 4) 거절 경로: 상태를 바꾸지 않아야 한다.
  mark('rejections');
  const tok = await sellerToken();
  const tooMany = await cancel(sellerId, orderId, tok, `${RUN}-over`, [{ orderItemId, quantity: EXPECT_A + 1, fulfillmentLocationId: LOC.A.id }]);
  check('S3', `A 할당량(${EXPECT_A}) 초과 취소 → 409`, 409, tooMany.status);
  const unknown = await cancel(sellerId, orderId, tok, `${RUN}-unknown`, [{ orderItemId, quantity: 1, fulfillmentLocationId: '00000000-0000-0000-0000-0000000000ff' }]);
  check('S3', 'workflow 에 없는 location 취소 → 409', 409, unknown.status);
  check('S3', '거절된 요청은 refund·restock 을 만들지 않는다', [0, 0], [refundRows(orderId).length, restockRows(orderId).length]);

  // 5) A location 전량 취소
  mark('cancel-A');
  const keyA = `${RUN}-cancel-a`;
  const bodyA = [{ orderItemId, quantity: EXPECT_A, fulfillmentLocationId: LOC.A.id }];
  const first = await cancel(sellerId, orderId, tok, keyA, bodyA);
  check('S4', 'A 취소 200', 200, first.status);
  const expectedWon = Math.round(BUY_QTY * UNIT_PRICE_WON * EXPECT_A / BUY_QTY);
  check('S4', `환불 KRW 비례(${EXPECT_A}/${BUY_QTY})`, expectedWon, first.json?.refundAmountWon);
  check('S4', 'refund payment COMPLETED 와 provider refund id 존재', ['COMPLETED', true], [first.json?.paymentStatus, Boolean(first.json?.providerRefundId)]);
  const refundsA = refundRows(orderId);
  check('S4', 'refund item 이 fulfillmentLocationId=A 로 저장', [[{ location: 'A', quantity: EXPECT_A }]], refundsA.map((r) => r.items));
  const providerRefundA = first.json?.providerRefundId;
  const refundTruth = providerRefundA ? await paypalDirect(`/v2/payments/refunds/${encodeURIComponent(providerRefundA)}`) : null;
  const refundMinorA = refundTruth ? Math.round(Number(refundTruth.amount.value) * 100) : null;
  check('S4', 'PayPal refund COMPLETED', 'COMPLETED', refundTruth?.status);
  // 비례: 환불 USD minor * BUY_QTY ≈ capture USD minor * EXPECT_A (최소 단위 반올림 ±EXPECT_A 허용)
  checkTrue('S4', 'PayPal refund 금액이 capture 의 비례분(반올림 허용)',
    refundMinorA !== null && Math.abs(refundMinorA * BUY_QTY - capturedMinor * EXPECT_A) <= BUY_QTY, { refundMinorA, capturedMinor });
  const afterA = await waitFor('restockA', async () => ({ A: await stock('A', sellerId, skuId), B: await stock('B', sellerId, skuId), restock: restockRows(orderId) }),
    (s) => s.A.claimed === 0 && s.restock.every((r) => r.state === 'COMPLETED'));
  capture('after-cancel-a', [[2, 'location-stock'], [3, 'location-restock-ledger'], [4, 'refund-items']], startedAtMs);
  check('S4', 'restock 이 A 에만 반영: A available 복원, claimed 0', [STOCK_A, 0, 0], [afterA.A.available, afterA.A.claimed, afterA.A.reserved]);
  check('S4', 'B 는 취소 전과 동일', afterCapture.B, afterA.B);
  check('S4', 'order restock 행은 A 한 곳만, COMPLETED', [{ location: 'A', state: 'COMPLETED', quantity: EXPECT_A, keys: 1 }], afterA.restock);
  check('S4', 'location DB restock ledger: A=할당량, B=0', [EXPECT_A, 0], [locationRestockLedger('A'), locationRestockLedger('B')]);

  // 6) 같은 key 재전송과 충돌
  mark('replay');
  const replay = await cancel(sellerId, orderId, tok, keyA, bodyA);
  check('S5', '같은 key·같은 body 재전송 200 + 같은 refund', [200, first.json?.refundId], [replay.status, replay.json?.refundId]);
  check('S5', '재전송 뒤 refund 1건·restock 키 1건', [1, 1], [refundRows(orderId).length, restockRows(orderId).reduce((s, r) => s + r.keys, 0)]);
  const sameKeyOtherQty = await cancel(sellerId, orderId, tok, keyA, [{ orderItemId, quantity: EXPECT_A - 1, fulfillmentLocationId: LOC.A.id }]);
  check('S5', '같은 key·다른 수량 → 409', 409, sameKeyOtherQty.status);
  const sameKeyOtherLoc = await cancel(sellerId, orderId, tok, keyA, [{ orderItemId, quantity: EXPECT_A, fulfillmentLocationId: LOC.B.id }]);
  check('S5', '같은 key·다른 location → 409', 409, sameKeyOtherLoc.status);
  const exhausted = await cancel(sellerId, orderId, tok, `${RUN}-a-again`, [{ orderItemId, quantity: 1, fulfillmentLocationId: LOC.A.id }]);
  check('S5', 'A 를 전부 취소한 뒤 새 key 로 A 추가 취소 → 409', 409, exhausted.status);
  await sleep(3000); // 재전송이 늦게 restock 을 만들지 않는지 지켜본다
  const afterReplay = { A: await stock('A', sellerId, skuId), B: await stock('B', sellerId, skuId), ledgerA: locationRestockLedger('A'), ledgerB: locationRestockLedger('B') };
  check('S5', '재전송·거절 뒤 재고 불변(이중 restock 0)', [afterA.A, afterA.B, EXPECT_A, 0], [afterReplay.A, afterReplay.B, afterReplay.ledgerA, afterReplay.ledgerB]);

  // 7) B location 부분 수량 취소
  mark('cancel-B');
  const keyB = `${RUN}-cancel-b`;
  // 같은 key 를 동시에 3번 보낸다: 주문 단위 advisory lock 이 refund 와 restock 을 한 번만 만들어야 한다.
  const bodyB = [{ orderItemId, quantity: CANCEL_B_QTY, fulfillmentLocationId: LOC.B.id }];
  const racers = await Promise.all([0, 1, 2].map(() => cancel(sellerId, orderId, tok, keyB, bodyB)));
  const second = racers[0];
  check('S6', 'B 부분 취소: 같은 key 동시 3요청이 모두 200', [200, 200, 200], racers.map((r) => r.status));
  check('S6', '동시 3요청이 같은 refund 를 반환', 1, new Set(racers.map((r) => r.json?.refundId)).size);
  check('S6', `환불 KRW=${CANCEL_B_QTY}개 단가`, CANCEL_B_QTY * UNIT_PRICE_WON, second.json?.refundAmountWon);
  const afterB = await waitFor('restockB', async () => ({ A: await stock('A', sellerId, skuId), B: await stock('B', sellerId, skuId), restock: restockRows(orderId) }),
    (s) => s.restock.length === 2 && s.restock.every((r) => r.state === 'COMPLETED'));
  check('S6', 'B available 복원 +취소 수량, claimed 감소', [STOCK_B - EXPECT_B + CANCEL_B_QTY, EXPECT_B - CANCEL_B_QTY], [afterB.B.available, afterB.B.claimed]);
  check('S6', 'A 는 B 취소의 영향을 받지 않는다', afterReplay.A, afterB.A);
  check('S6', 'location DB restock ledger: A=할당량, B=취소 수량', [EXPECT_A, CANCEL_B_QTY], [locationRestockLedger('A'), locationRestockLedger('B')]);

  // 8) 불변식
  mark('invariants');
  const soldRemaining = EXPECT_B - CANCEL_B_QTY;
  check('INV', 'location available+reserved 합 = 초기 합 − 남은 판매량', STOCK_A + STOCK_B - soldRemaining,
    afterB.A.available + afterB.A.reserved + afterB.B.available + afterB.B.reserved);
  check('INV', 'location 별 initial = available+reserved+claimed', [true, true],
    [afterB.A, afterB.B].map((s) => s.initial === s.available + s.reserved + s.claimed));
  const refundsFinal = refundRows(orderId);
  const totalRefundWon = EXPECT_A * UNIT_PRICE_WON + CANCEL_B_QTY * UNIT_PRICE_WON;
  check('INV', 'refund 요청 2건(A, B), 합계 KRW', [2, totalRefundWon], [refundsFinal.length, refundsFinal.reduce((s, r) => s + r.amountWon, 0)]);
  const [opCount, opCompleted, opWon, opMinor] = refundOperations(checkoutId);
  check('INV', 'payment refund operation 2건 모두 COMPLETED, KRW 합 일치', [2, 2, totalRefundWon], [opCount, opCompleted, opWon]);
  const finalOrder = await paypalDirect(`/v2/checkout/orders/${encodeURIComponent(providerOrderId)}`);
  const providerRefunds = (finalOrder.purchase_units?.[0]?.payments?.refunds ?? []).filter((r) => r.status === 'COMPLETED');
  check('INV', 'PayPal 쪽 COMPLETED refund 2건(중복 환불 0), 합계=저장 operation 합', [2, opMinor],
    [providerRefunds.length, providerRefunds.reduce((s, r) => s + Math.round(Number(r.amount.value) * 100), 0)]);
  const finalLedger = await waitFor('ledger', async () => ledger(checkoutId, orderId), (l) => l.refundJournals === 2, SETTLE_WAIT_MS);
  check('INV', 'ledger: capture − refund = 남은 판매 KRW', BUY_QTY * UNIT_PRICE_WON - totalRefundWon, finalLedger.capture - finalLedger.refund);
  check('INV', 'ledger journal 차대 균형(불균형 0)', 0, finalLedger.unbalanced);
  const terminal = sql(`SELECT state FROM payment_attempt WHERE checkout_id = '${checkoutId}'`);
  check('INV', 'payment_attempt 종결 상태 CAPTURED', 'CAPTURED', terminal);
  check('INV', '주문 상태 PAID 유지(부분 취소), workflow CLAIMED 유지', ['PAID', 'CLAIMED'],
    [sql(`SELECT state FROM purchase_order WHERE order_id = '${uuid(orderId)}'`), workflowState(orderId)]);

  // 마지막 확인: 늦게 도착하는 restock·refund 가 없는지 기다린 뒤 한 번 더 읽는다(이중 restock 0).
  await sleep(5000);
  const settled = { A: await stock('A', sellerId, skuId), B: await stock('B', sellerId, skuId), ledgerA: locationRestockLedger('A'), ledgerB: locationRestockLedger('B'),
    refunds: refundRows(orderId).length, restockKeys: restockRows(orderId).reduce((s, r) => s + r.keys, 0) };
  check('INV', '5초 뒤에도 재고·restock ledger·refund 건수 불변', [afterB.A, afterB.B, EXPECT_A, CANCEL_B_QTY, 2, 2],
    [settled.A, settled.B, settled.ledgerA, settled.ledgerB, settled.refunds, settled.restockKeys]);

  // 9) 남은 B 수량까지 취소해 주문 전량을 환불한다. 환불마다 따로 반올림하면 센트 합이 capture 와 어긋나므로(PaymentRefundWorkflow),
  //    누적 반올림 뒤 provider 환불 합계가 capture 금액과 정확히 같아야 한다.
  mark('cancel-rest');
  const restQty = EXPECT_B - CANCEL_B_QTY;
  const third = await cancel(sellerId, orderId, tok, `${RUN}-cancel-b-rest`, [{ orderItemId, quantity: restQty, fulfillmentLocationId: LOC.B.id }]);
  check('S7', '남은 B 수량 취소 200', 200, third.status);
  check('S7', '환불 KRW=남은 수량 단가', restQty * UNIT_PRICE_WON, third.json?.refundAmountWon);
  const afterAll = await waitFor('restockAll', async () => ({ A: await stock('A', sellerId, skuId), B: await stock('B', sellerId, skuId), restock: restockRows(orderId) }),
    (st) => st.B.claimed === 0 && st.restock.every((r) => r.state === 'COMPLETED'));
  check('S7', '전량 환불 뒤 두 location 모두 초기 재고로 복원(available=초기, claimed 0)', [initial.A, initial.B], [afterAll.A, afterAll.B]);
  check('S7', 'location DB restock ledger: A=할당량, B=할당량', [EXPECT_A, EXPECT_B], [locationRestockLedger('A'), locationRestockLedger('B')]);
  capture('final', [[2, 'location-stock']], startedAtMs);
  const fullOrder = await paypalDirect(`/v2/checkout/orders/${encodeURIComponent(providerOrderId)}`);
  const fullRefunds = (fullOrder.purchase_units?.[0]?.payments?.refunds ?? []).filter((r) => r.status === 'COMPLETED');
  check('S7', 'PayPal COMPLETED refund 3건, 합계 = capture 금액(누적 반올림)', [3, capturedMinor],
    [fullRefunds.length, fullRefunds.reduce((sum, r) => sum + Math.round(Number(r.amount.value) * 100), 0)]);
  const captureTruth = await paypalDirect(`/v2/payments/captures/${encodeURIComponent(providerCaptureId)}`);
  check('S7', 'PayPal capture 상태 REFUNDED', 'REFUNDED', captureTruth.status);
  const fullLedger = await waitFor('ledger-full', async () => ledger(checkoutId, orderId), (l) => l.refundJournals === 3, SETTLE_WAIT_MS);
  check('S7', 'ledger capture − refund = 0, 불균형 0', [0, 0], [fullLedger.capture - fullLedger.refund, fullLedger.unbalanced]);
  const observedFinal = { order: sql(`SELECT state FROM purchase_order WHERE order_id = '${uuid(orderId)}'`), refundStatus: refundRows(orderId).map((r) => r.status) };

  const summary = {
    run: RUN, startedAtMs, finishedAtMs: Date.now(), timeline,
    scenario: { stockA: STOCK_A, stockB: STOCK_B, buyQty: BUY_QTY, unitPriceWon: UNIT_PRICE_WON, cancelAQty: EXPECT_A, cancelBQty: CANCEL_B_QTY },
    amounts: { capturedMinor, refundMinorA, refundMinorAfterAB: opMinor, refundMinorFinal: fullRefunds.reduce((sum, r) => sum + Math.round(Number(r.amount.value) * 100), 0), totalRefundWonAfterAB: totalRefundWon },
    stock: { initial, afterReserve, afterCapture, afterA: { A: afterA.A, B: afterA.B }, afterB: { A: afterB.A, B: afterB.B }, afterAll: { A: afterAll.A, B: afterAll.B } },
    observedFinal,
    refunds: refundRows(orderId).map(({ refundId: _refundId, ...rest }) => rest), restock: afterAll.restock, ledger: { afterAB: finalLedger, final: fullLedger },
    reservationStates: { A: reservations('A'), B: reservations('B') },
    checks,
  };
  mkdirSync(RESULTS_DIR, { recursive: true });
  writeFileSync(`${RESULTS_DIR}/summary.json`, JSON.stringify(summary, null, 2));
  const failed = checks.filter((c) => !c.pass);
  console.log(`\n${checks.length - failed.length}/${checks.length} checks passed`);
  if (failed.length) { exitCode = 1; for (const f of failed) console.log(`FAIL ${f.step} ${f.claim}: expected=${JSON.stringify(f.expected)} actual=${JSON.stringify(f.actual)}`); }
  // 시계열은 첫 취소 요청(counter 시작) 2초 전부터, 마지막 scrape(2초 간격) 뒤까지 자른다. setup 구간(counter 없음)을 넣으면 빈 구간이 생긴다.
  await sleep(4000);
  capture('cancel-requests', [[1, 'by-status']], timeline.find((t) => t.name === 'rejections').atMs - 2000, { to: Date.now(), height: 720 });
} catch (error) {
  exitCode = 1;
  console.error('실행 실패:', error.message);
  mkdirSync(RESULTS_DIR, { recursive: true });
  writeFileSync(`${RESULTS_DIR}/summary.json`, JSON.stringify({ run: RUN, error: error.message, checks }, null, 2));
} finally {
  await closeBrowser();
}
process.exit(exitCode);
