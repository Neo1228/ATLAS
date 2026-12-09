// split-location remote e2e, 출고 이후(EXP-182): ADR-0061 반품 재입고의 출처 shipment 결속 + ADR-0158 출고 전 취소 한계 +
// 분할 예약 + 실제 PayPal Sandbox 결제·환불.
//
// 전제와 제약은 flow.mjs·stack.mjs 와 같다(run-local.sh 의 FLOWS="flow-return.mjs"). stub, MockWebServer, fake provider 는 없고
// 구매자 승인은 headless Chromium 이 실제 PayPal 화면에서 한다. 자격 증명·토큰·승인 URL·PayPal 식별자는 출력하거나 남기지 않는다.
//
// 시나리오(A=2, B=3, 구매 4 → 분할 예약 A 2 + B 2):
//   결제 → 출고 규칙 거절 → A 출고 → (출고 이후 취소·환불 거절) → B 출고 → 일부만 배송 완료 상태의 반품 거절 → 전부 배송 완료
//   → B 출고분 반품(요청·replay·수령·권고·검수·환불) → A 출고분 반품 → 거절 경로 → 검수 실패 반품 → 불변식.
// B 출고분이 판별 케이스다: 환불 수량을 workflow location 순서(A 먼저)로 분배하면 A 로 재입고되고, 출처 shipment 의
// fulfillment location 에 결속하면 B 로 재입고된다.
import { writeFileSync, mkdirSync } from 'node:fs';
import {
  sleep, LOC, STOCK_A, STOCK_B, BUY_QTY, UNIT_PRICE_WON, EXPECT_A, EXPECT_B, RUN, SETTLE_WAIT_MS, RESULTS_DIR,
  capture, createSession, uuid, sql, locSql, checks, check, checkTrue, stock, waitFor, num,
  refundRows, restockRows, refundOperations, ledger, placePaidSplitOrder,
} from './stack.mjs';

const RETURN_QTY = 1;
if (EXPECT_A < 2 || EXPECT_B < 2) throw new Error('각 location 할당량이 2 이상이어야 부분 반품과 검수 실패 반품을 나눌 수 있다');

const session = createSession('EXP-182 split-location 출고 이후 반품 e2e');
const { api, paypalDirect, closeBrowser } = session;
const LOCATION_CASE = `CASE %s WHEN '${LOC.A.id}' THEN 'A' WHEN '${LOC.B.id}' THEN 'B' ELSE %s::text END`;
const locationCase = (column) => LOCATION_CASE.replaceAll('%s', column);

// ---------- 앱 DB 조회 ----------
const rows = (query) => { const out = sql(query); return out ? out.split('\n').map((line) => line.split('\t')) : []; };
const shipmentRows = (orderId) => rows(`SELECT ${locationCase('s.fulfillment_location_id')}, s.status, sum(i.quantity)
  FROM order_shipment s JOIN order_shipment_item i ON i.shipment_id = s.shipment_id
  WHERE s.order_id = '${uuid(orderId)}' GROUP BY s.shipment_id, s.fulfillment_location_id, s.status, s.shipped_at ORDER BY s.shipped_at`)
  .map(([location, status, quantity]) => ({ location, status, quantity: num(quantity) }));
const returnItemRows = (orderId) => rows(`SELECT r.return_status, ${locationCase('s.fulfillment_location_id')}, ri.quantity,
    COALESCE(ri.inspection_result, ''), (ri.refund_id IS NOT NULL)::text, COALESCE(ri.refund_amount_won, 0)
  FROM order_return r JOIN order_return_item ri ON ri.return_id = r.return_id JOIN order_shipment s ON s.shipment_id = ri.shipment_id
  WHERE r.order_id = '${uuid(orderId)}' ORDER BY r.requested_at`)
  .map(([status, source, quantity, result, refunded, amountWon]) => ({ status, source, quantity: num(quantity), result, refunded: refunded === 'true', amountWon: num(amountWon) }));
// 반품 환불마다 "출처 shipment 의 location"과 "restock 이 간 location"을 짝지어 읽는다.
const sourceVsRestock = (orderId) => rows(`SELECT ${locationCase('s.fulfillment_location_id')}, ${locationCase('k.fulfillment_location_id')}, ri.quantity, k.restock_state
  FROM order_return r JOIN order_return_item ri ON ri.return_id = r.return_id JOIN order_shipment s ON s.shipment_id = ri.shipment_id
  JOIN order_inventory_restock k ON k.refund_id = ri.refund_id WHERE r.order_id = '${uuid(orderId)}' ORDER BY r.requested_at`)
  .map(([source, restock, quantity, state]) => ({ source, restock, quantity: num(quantity), state }));
const count = (table, orderId) => num(sql(`SELECT count(*) FROM ${table} WHERE order_id = '${uuid(orderId)}'`));
const locationRestock = (key, skuId) => num(locSql(key, `SELECT COALESCE(sum(quantity), 0) FROM inventory_reservation_restock WHERE sku_id = '${skuId}'`));
const fulfillmentStatus = (orderId) => sql(`SELECT status FROM order_fulfillment WHERE order_id = '${uuid(orderId)}'`);

// ---------- 시나리오 ----------
const startedAtMs = Date.now();
const timeline = [];
const mark = (name) => timeline.push({ name, atMs: Date.now() });
let exitCode = 0;
try {
  mark('setup-start');
  const placed = await placePaidSplitOrder(session, { sku: `ret-${RUN}`, mark });
  const { sellerId, skuId, buyer, sellerToken, initial, afterCapture, checkoutId, orderId, orderItemId, providerOrderId, providerCaptureId, capturedMinor } = placed;
  // access token 수명은 10분이다. 로그인 요청을 줄이려고 4분 동안 재사용한다.
  const cached = (login) => { let token = null; let at = 0; return async () => { if (!token || Date.now() - at > 240_000) { token = await login(); at = Date.now(); } return token; }; };
  const buyerToken = cached(() => buyer.relogin().then((t) => t.accessToken));
  const sellerTokenCached = cached(() => sellerToken());
  const stocks = async () => ({ A: await stock('A', sellerId, skuId), B: await stock('B', sellerId, skuId) });
  const sellerCall = async (method, path, body, headers = {}) => api(method, `/api/sellers/${sellerId}/orders/${orderId}${path}`, { token: await sellerTokenCached(), headers, body });
  const buyerCall = async (method, path, body, headers = {}) => api(method, `/api/buyers/${encodeURIComponent(buyer.buyerRef)}/orders/${orderId}${path}`, { token: await buyerToken(), headers, body });
  const ship = (key, locationId, quantity) => sellerCall('POST', '/shipments', { carrierCode: 'E2E', trackingNumber: `${key}-trk`, items: [{ orderItemId, quantity }], ...(locationId ? { fulfillmentLocationId: locationId } : {}) }, { 'Idempotency-Key': key });
  const requestReturn = (key, quantity, shipmentId, reason = 'CHANGED_MIND') => buyerCall('POST', '/returns',
    { items: [{ orderItemId, quantity, ...(shipmentId ? { shipmentId } : {}) }], reason }, { 'Idempotency-Key': key });
  const sellerReturn = (path, method, body) => sellerCall(method, `/returns/${path}`, body);
  const unchanged = async (claim, step, before) => check(step, claim, before, { stocks: await stocks(), refunds: refundRows(orderId).length, restocks: restockRows(orderId).length });
  const baseline = async () => ({ stocks: await stocks(), refunds: refundRows(orderId).length, restocks: restockRows(orderId).length });

  // 4) 출고 전: 반품 거절, 출고 규칙 거절. 어느 것도 상태를 바꾸지 않아야 한다.
  mark('pre-shipment');
  const start = await sellerCall('POST', '/fulfillment/start');
  check('R0', '이행 시작 200, IN_PROGRESS', [200, 'IN_PROGRESS'], [start.status, start.json?.status]);
  const early = await requestReturn(`${RUN}-early`, RETURN_QTY);
  check('R0', '출고 전 반품 요청(배송 완료 아님) → 409', 409, early.status);
  const noLocation = await ship(`${RUN}-noloc`, null, 1);
  check('R0', '분할 주문 출고에 location 을 안 주면 → 400', 400, noLocation.status);
  const unknownLocation = await ship(`${RUN}-unknownloc`, '00000000-0000-0000-0000-0000000000ff', 1);
  check('R0', '할당되지 않은 location 으로 출고 → 400', 400, unknownLocation.status);
  const overAllocation = await ship(`${RUN}-over`, LOC.B.id, EXPECT_B + 1);
  check('R0', `B 할당량(${EXPECT_B}) 초과 출고 → 409`, 409, overAllocation.status);
  check('R0', '거절된 출고·반품은 shipment 를 만들지 않는다', [0, 0], [count('order_shipment', orderId), count('order_return', orderId)]);
  const before = await baseline();

  // 5) A 출고. 같은 key 재전송은 같은 shipment 를 돌려준다.
  mark('ship-A');
  const shipA = await ship(`${RUN}-ship-a`, LOC.A.id, EXPECT_A);
  check('R1', 'A 출고 200, SHIPPED, location A', [200, 'SHIPPED', LOC.A.id], [shipA.status, shipA.json?.status, shipA.json?.fulfillmentLocationId]);
  const shipAReplay = await ship(`${RUN}-ship-a`, LOC.A.id, EXPECT_A);
  check('R1', 'A 출고 같은 key 재전송 → 같은 shipment, shipment 1건', [200, shipA.json?.shipmentId, 1], [shipAReplay.status, shipAReplay.json?.shipmentId, count('order_shipment', orderId)]);
  check('R1', 'A 출고 뒤 이행 상태 PARTIALLY_SHIPPED', 'PARTIALLY_SHIPPED', fulfillmentStatus(orderId));
  const cancelAfterShip = await sellerCall('POST', '/cancellations', { items: [{ orderItemId, quantity: 1, fulfillmentLocationId: LOC.B.id }] }, { 'Idempotency-Key': `${RUN}-cancel-after-ship` });
  check('R1', '출고가 시작된 뒤 location 취소(ADR-0158 는 출고 전 한정) → 409', 409, cancelAfterShip.status);
  const refundAfterShip = await sellerCall('POST', '/refund-records', { items: [{ orderItemId, quantity: 1 }] }, { 'Idempotency-Key': `${RUN}-refund-after-ship` });
  check('R1', '출고가 시작된 뒤 직접 환불 → 409', 409, refundAfterShip.status);
  await unchanged('출고 후 취소·환불 거절은 재고·refund·restock 을 바꾸지 않는다', 'R1', before);

  // 6) B 출고, A 만 배송 완료. 일부만 배송 완료된 주문의 반품은 거절된다.
  mark('ship-B');
  const shipB = await ship(`${RUN}-ship-b`, LOC.B.id, EXPECT_B);
  check('R2', 'B 출고 200, SHIPPED, location B', [200, 'SHIPPED', LOC.B.id], [shipB.status, shipB.json?.status, shipB.json?.fulfillmentLocationId]);
  check('R2', '두 shipment 가 location A, B 로 저장', [{ location: 'A', status: 'SHIPPED', quantity: EXPECT_A }, { location: 'B', status: 'SHIPPED', quantity: EXPECT_B }], shipmentRows(orderId));
  const deliverA = await sellerCall('PUT', `/shipments/${shipA.json.shipmentId}/delivery`);
  check('R2', 'A 배송 완료 200', [200, 'DELIVERED'], [deliverA.status, deliverA.json?.status]);
  check('R2', 'A 만 배송 완료면 이행 상태는 SHIPPED', 'SHIPPED', fulfillmentStatus(orderId));
  const returnDeliveredPart = await requestReturn(`${RUN}-ret-partial-delivery`, RETURN_QTY, shipA.json.shipmentId);
  check('R2', '배송 완료된 A 출고분이어도 주문이 전부 배송 완료가 아니면 반품 → 409', 409, returnDeliveredPart.status);
  const returnInTransit = await requestReturn(`${RUN}-ret-in-transit`, RETURN_QTY, shipB.json.shipmentId);
  check('R2', '배송 중인 B 출고분 반품 → 409', 409, returnInTransit.status);
  check('R2', '거절된 반품은 return 행을 만들지 않는다', 0, count('order_return', orderId));
  const deliverB = await sellerCall('PUT', `/shipments/${shipB.json.shipmentId}/delivery`);
  check('R2', 'B 배송 완료 200', [200, 'DELIVERED'], [deliverB.status, deliverB.json?.status]);
  const deliverBReplay = await sellerCall('PUT', `/shipments/${shipB.json.shipmentId}/delivery`);
  check('R2', 'B 배송 완료 재호출은 같은 응답(멱등)', [200, 'DELIVERED'], [deliverBReplay.status, deliverBReplay.json?.status]);
  check('R2', '전부 배송 완료 → 이행 상태 DELIVERED, 주문 PAID 유지', ['DELIVERED', 'PAID'], [fulfillmentStatus(orderId), sql(`SELECT state FROM purchase_order WHERE order_id = '${uuid(orderId)}'`)]);
  const buyerShipments = await buyerCall('GET', '/shipments');
  check('R2', '구매자 출고 조회에 location 별 shipment 2건', [[LOC.A.id, EXPECT_A], [LOC.B.id, EXPECT_B]],
    (buyerShipments.json ?? []).map((s) => [s.fulfillmentLocationId, s.items.reduce((sum, i) => sum + i.quantity, 0)]).sort((x, y) => (x[0] < y[0] ? -1 : 1)));
  const shippedStock = await stocks();
  check('R2', '출고·배송 완료는 location 재고를 바꾸지 않는다(claim 유지)', afterCapture, shippedStock);
  capture('shipped', [[6, 'location-stock'], [8, 'shipments']], startedAtMs);

  // 7) B 출고분 1개 반품: 요청 → replay·충돌·거절 → 수령 → 권고 → 검수(PASSED) → 환불 → B 에만 restock
  mark('return-B');
  const keyRB = `${RUN}-ret-b`;
  const retB = await requestReturn(keyRB, RETURN_QTY, shipB.json.shipmentId);
  check('R3', 'B 출고분 반품 요청 200, REQUESTED, 출처 shipment=B', [200, 'REQUESTED', shipB.json.shipmentId], [retB.status, retB.json?.status, retB.json?.items?.[0]?.shipmentId]);
  const retBId = retB.json?.returnId;
  const retBReplay = await requestReturn(keyRB, RETURN_QTY, shipB.json.shipmentId);
  check('R3', '같은 key·같은 사실 재전송 → 같은 return', [200, retBId], [retBReplay.status, retBReplay.json?.returnId]);
  const retBReplayNoSource = await requestReturn(keyRB, RETURN_QTY, null);
  check('R3', '같은 key 에서 출처 생략 재전송 → 최초 확정 출처의 재시도로 취급(같은 return)', [200, retBId], [retBReplayNoSource.status, retBReplayNoSource.json?.returnId]);
  const retBOtherQty = await requestReturn(keyRB, RETURN_QTY + 1, shipB.json.shipmentId);
  check('R3', '같은 key·다른 수량 → 409', 409, retBOtherQty.status);
  const retBOtherSource = await requestReturn(keyRB, RETURN_QTY, shipA.json.shipmentId);
  check('R3', '같은 key·다른 출처 shipment → 409', 409, retBOtherSource.status);
  const ambiguous = await requestReturn(`${RUN}-ret-ambiguous`, RETURN_QTY, null);
  check('R3', 'A·B 어느 출고분이든 가능한 반품에 출처를 생략하면 → 409(출처 모호)', 409, ambiguous.status);
  const overShipment = await requestReturn(`${RUN}-ret-over-b`, EXPECT_B, shipB.json.shipmentId);
  check('R3', `B 출고분 잔여(${EXPECT_B - RETURN_QTY})를 넘는 반품 → 409`, 409, overShipment.status);
  const wrongShipment = await requestReturn(`${RUN}-ret-wrong`, RETURN_QTY, '00000000-0000-0000-0000-0000000000ee');
  check('R3', '이 주문에 없는 shipment 를 출처로 지정 → 409', 409, wrongShipment.status);
  check('R3', '거절 요청은 return 을 더 만들지 않는다(1건)', 1, count('order_return', orderId));
  const inspectEarly = await sellerReturn(`${retBId}/inspection`, 'PUT', { items: [{ orderItemId, result: 'PASSED' }] });
  check('R3', '수령 전 검수 → 409', 409, inspectEarly.status);
  const receiveB = await sellerReturn(`${retBId}/receipt`, 'PUT');
  check('R3', 'B 반품 수령 200, RECEIVED', [200, 'RECEIVED'], [receiveB.status, receiveB.json?.status]);
  const receiveBReplay = await sellerReturn(`${retBId}/receipt`, 'PUT');
  check('R3', '수령 재호출은 같은 상태(멱등)', [200, 'RECEIVED'], [receiveBReplay.status, receiveBReplay.json?.status]);
  const recB = await sellerReturn(`${retBId}/recommendation`, 'POST', { items: [{ orderItemId, condition: 'UNOPENED' }] });
  check('R3', '권고(UNOPENED): 전액 승인, PASSED, 환불액=단가', [200, 'APPROVE_FULL', 'PASSED', RETURN_QTY * UNIT_PRICE_WON],
    [recB.status, recB.json?.decision, recB.json?.items?.[0]?.suggestedResult, recB.json?.items?.[0]?.refundAmountWon]);
  await unchanged('권고는 돈과 재고를 바꾸지 않는다', 'R3', before);
  const inspectB = await sellerReturn(`${retBId}/inspection`, 'PUT', { items: [{ orderItemId, result: recB.json?.items?.[0]?.suggestedResult ?? 'PASSED' }] });
  check('R3', 'B 검수 PASSED 200, REFUND_RECORDED, 환불 COMPLETED', [200, 'REFUND_RECORDED', 'COMPLETED'], [inspectB.status, inspectB.json?.status, inspectB.json?.paymentStatus]);
  check('R3', '검수 응답이 환불 ID 와 금액을 돌려준다', [true, RETURN_QTY * UNIT_PRICE_WON], [Boolean(inspectB.json?.items?.[0]?.refundId), inspectB.json?.items?.[0]?.refundAmountWon]);
  const afterB = await waitFor('restockB', async () => ({ ...await stocks(), restock: restockRows(orderId) }),
    (s) => s.restock.length === 1 && s.restock.every((r) => r.state === 'COMPLETED'), SETTLE_WAIT_MS);
  check('R3', 'restock 이 B 에만 반영: B available +1, claimed −1', [afterCapture.B.available + RETURN_QTY, afterCapture.B.claimed - RETURN_QTY, afterCapture.B.reserved],
    [afterB.B.available, afterB.B.claimed, afterB.B.reserved]);
  check('R3', 'A 는 B 반품의 영향을 받지 않는다(workflow 순서 greedy 였다면 A 로 갔을 판별 케이스)', afterCapture.A, afterB.A);
  check('R3', 'order restock 행은 B 한 곳, COMPLETED, 수량 1', [{ location: 'B', state: 'COMPLETED', quantity: RETURN_QTY, keys: 1 }], afterB.restock);
  check('R3', 'location DB restock ledger(이 SKU): A=0, B=1', [0, RETURN_QTY], [locationRestock('A', skuId), locationRestock('B', skuId)]);
  const inspectBReplay = await sellerReturn(`${retBId}/inspection`, 'PUT', { items: [{ orderItemId, result: 'PASSED' }] });
  check('R3', '같은 검수 재호출 → 같은 결과·같은 refund(멱등)', [200, inspectB.json?.items?.[0]?.refundId], [inspectBReplay.status, inspectBReplay.json?.items?.[0]?.refundId]);
  const inspectBChange = await sellerReturn(`${retBId}/inspection`, 'PUT', { items: [{ orderItemId, result: 'FAILED' }] });
  check('R3', '끝난 검수를 다른 결과로 변경 → 409', 409, inspectBChange.status);
  const returnBReplayAfter = await requestReturn(keyRB, RETURN_QTY, shipB.json.shipmentId);
  check('R3', '환불 뒤 같은 return key 재전송 → 같은 return, 새 return 0', [200, retBId, 1], [returnBReplayAfter.status, returnBReplayAfter.json?.returnId, count('order_return', orderId)]);
  await sleep(3000); // 재호출이 늦게 환불·restock 을 만들지 않는지 지켜본다
  const settledB = { ...await stocks(), restock: restockRows(orderId), refunds: refundRows(orderId).length, ledgerA: locationRestock('A', skuId), ledgerB: locationRestock('B', skuId) };
  check('R3', '재호출 3초 뒤에도 재고·restock·refund 불변(이중 restock 0)', [afterB.A, afterB.B, afterB.restock, 1, 0, RETURN_QTY], [settledB.A, settledB.B, settledB.restock, settledB.refunds, settledB.ledgerA, settledB.ledgerB]);
  capture('after-b-return', [[6, 'location-stock'], [7, 'location-restock-ledger'], [9, 'returns']], startedAtMs);

  // 8) A 출고분 1개(출고분 2개 중 일부) 반품: A 에만 restock
  mark('return-A');
  const keyRA = `${RUN}-ret-a`;
  const retA = await requestReturn(keyRA, RETURN_QTY, shipA.json.shipmentId);
  check('R4', 'A 출고분 부분 반품 요청 200, 출처 shipment=A', [200, shipA.json.shipmentId], [retA.status, retA.json?.items?.[0]?.shipmentId]);
  const retAId = retA.json?.returnId;
  check('R4', '수령 200', 200, (await sellerReturn(`${retAId}/receipt`, 'PUT')).status);
  // 같은 검수를 동시에 3번 보낸다: 환불·restock 은 한 번만 만들어져야 한다. 응답은 같은 환불을 가리키는 200 이거나 진행 중 충돌 409 다.
  const inspectARace = await Promise.all([0, 1, 2].map(() => sellerReturn(`${retAId}/inspection`, 'PUT', { items: [{ orderItemId, result: 'PASSED' }] })));
  const inspectA = inspectARace.find((r) => r.status === 200) ?? inspectARace[0];
  const raceStatuses = inspectARace.map((r) => r.status).sort();
  checkTrue('R4', '같은 검수 동시 3요청: 모든 응답이 200 또는 409, 200 은 1건 이상', raceStatuses.every((c) => c === 200 || c === 409) && raceStatuses.includes(200), { raceStatuses });
  check('R4', '동시 검수의 200 응답은 같은 환불 하나를 가리킨다', 1, new Set(inspectARace.filter((r) => r.status === 200).map((r) => r.json?.items?.[0]?.refundId)).size);
  check('R4', 'A 검수 PASSED 200, REFUND_RECORDED, 환불 COMPLETED', [200, 'REFUND_RECORDED', 'COMPLETED'], [inspectA.status, inspectA.json?.status, inspectA.json?.paymentStatus]);
  const afterA = await waitFor('restockA', async () => ({ ...await stocks(), restock: restockRows(orderId) }),
    (s) => s.restock.length === 2 && s.restock.every((r) => r.state === 'COMPLETED'), SETTLE_WAIT_MS);
  check('R4', 'restock 이 A 에만 반영: A available +1, claimed −1', [afterCapture.A.available + RETURN_QTY, afterCapture.A.claimed - RETURN_QTY, afterCapture.A.reserved],
    [afterA.A.available, afterA.A.claimed, afterA.A.reserved]);
  check('R4', 'B 는 A 반품의 영향을 받지 않는다', afterB.B, afterA.B);
  check('R4', 'location DB restock ledger(이 SKU): A=1, B=1', [RETURN_QTY, RETURN_QTY], [locationRestock('A', skuId), locationRestock('B', skuId)]);
  capture('after-a-return', [[6, 'location-stock'], [7, 'location-restock-ledger'], [9, 'returns']], startedAtMs);

  // 9) 두 출고분 모두 잔여 1개. 한도 초과·출처 모호·출고 이후 환불 경로는 거절된다.
  mark('rejections');
  const beforeReject = await baseline();
  const overA = await requestReturn(`${RUN}-ret-over-a`, EXPECT_A, shipA.json.shipmentId);
  check('R5', `A 출고분 잔여(${EXPECT_A - RETURN_QTY})를 넘는 반품 → 409`, 409, overA.status);
  const ambiguousAgain = await requestReturn(`${RUN}-ret-ambiguous-2`, RETURN_QTY, null);
  check('R5', '두 출고분 모두 잔여가 있는데 출처 생략 → 409', 409, ambiguousAgain.status);
  const overOrder = await requestReturn(`${RUN}-ret-over-order`, BUY_QTY, shipB.json.shipmentId);
  check('R5', '주문 수량 전체(남은 적격 수량 초과) 반품 → 409', 409, overOrder.status);
  const cancelDelivered = await sellerCall('POST', '/cancellations', { items: [{ orderItemId, quantity: 1, fulfillmentLocationId: LOC.A.id }] }, { 'Idempotency-Key': `${RUN}-cancel-delivered` });
  check('R5', '배송 완료 뒤 location 취소 → 409', 409, cancelDelivered.status);
  const refundDelivered = await sellerCall('POST', '/refund-records', { items: [{ orderItemId, quantity: 1 }] }, { 'Idempotency-Key': `${RUN}-refund-delivered` });
  check('R5', '배송 완료 뒤 직접 환불(반품 경로 우회) → 409', 409, refundDelivered.status);
  check('R5', '거절 요청은 return 을 더 만들지 않는다(2건)', 2, count('order_return', orderId));
  await unchanged('거절 요청은 재고·refund·restock 을 바꾸지 않는다', 'R5', { ...beforeReject });

  // 10) B 출고분 나머지 1개: 검수 실패(NOT_RETURNED) → 환불·restock 없음, 출고분 한도는 소모된다.
  mark('return-B-failed');
  const retB2 = await requestReturn(`${RUN}-ret-b2`, RETURN_QTY, shipB.json.shipmentId);
  check('R6', 'B 출고분 나머지 1개 반품 요청 200', 200, retB2.status);
  const retB2Id = retB2.json?.returnId;
  await sellerReturn(`${retB2Id}/receipt`, 'PUT');
  const recB2 = await sellerReturn(`${retB2Id}/recommendation`, 'POST', { items: [{ orderItemId, condition: 'NOT_RETURNED' }] });
  check('R6', '권고(NOT_RETURNED): 거절, FAILED', [200, 'REJECT', 'FAILED'], [recB2.status, recB2.json?.decision, recB2.json?.items?.[0]?.suggestedResult]);
  const inspectB2 = await sellerReturn(`${retB2Id}/inspection`, 'PUT', { items: [{ orderItemId, result: 'FAILED' }] });
  check('R6', '검수 FAILED 200, INSPECTION_FAILED, 환불 ID 없음', [200, 'INSPECTION_FAILED', null], [inspectB2.status, inspectB2.json?.status, inspectB2.json?.items?.[0]?.refundId ?? null]);
  await sleep(3000);
  const afterFailed = { ...await stocks(), restock: restockRows(orderId), refunds: refundRows(orderId).length, ledgerA: locationRestock('A', skuId), ledgerB: locationRestock('B', skuId) };
  check('R6', '검수 실패는 재고·restock·refund 를 바꾸지 않는다', [afterA.A, afterA.B, afterA.restock, 2, RETURN_QTY, RETURN_QTY],
    [afterFailed.A, afterFailed.B, afterFailed.restock, afterFailed.refunds, afterFailed.ledgerA, afterFailed.ledgerB]);
  const overFailed = await requestReturn(`${RUN}-ret-b3`, RETURN_QTY, shipB.json.shipmentId);
  check('R6', '검수 실패 줄은 B 출고분 반품 한도를 소모한다 → 같은 출고분 추가 반품 409', 409, overFailed.status);

  // 10-1) 마지막 남은 A 1개를 두 요청이 동시에 가져가려 한다(서로 다른 key). 주문 행 잠금이 직렬화해 정확히 하나만 성공한다.
  mark('return-race');
  const raceReturns = await Promise.all([`${RUN}-ret-race-1`, `${RUN}-ret-race-2`].map((key) => requestReturn(key, RETURN_QTY, shipA.json.shipmentId)));
  check('R7', '남은 1개에 대한 동시 반품 요청 2건(다른 key) → 200 하나, 409 하나', [200, 409], raceReturns.map((r) => r.status).sort());
  const raceWinner = raceReturns.find((r) => r.status === 200);
  check('R7', '동시 요청 뒤 return 행은 4건(B 환불, A 환불, B 실패, 경쟁 승자)', 4, count('order_return', orderId));
  await sellerReturn(`${raceWinner.json.returnId}/receipt`, 'PUT');
  const raceInspect = await sellerReturn(`${raceWinner.json.returnId}/inspection`, 'PUT', { items: [{ orderItemId, result: 'FAILED' }] });
  check('R7', '경쟁 승자를 검수 FAILED 로 닫는다(INSPECTION_FAILED, 환불 없음)', [200, 'INSPECTION_FAILED'], [raceInspect.status, raceInspect.json?.status]);
  const exhausted = await requestReturn(`${RUN}-ret-exhausted`, RETURN_QTY, null);
  check('R7', '적격 수량이 0 이 된 뒤 출처 생략 반품 → 409', 409, exhausted.status);

  // 11) 불변식
  mark('invariants');
  const finalStock = await stocks();
  const keptUnits = BUY_QTY - 2 * RETURN_QTY;
  check('INV', '출처 shipment 의 location = restock 이 간 location (반품 환불마다)', [{ source: 'B', restock: 'B', quantity: RETURN_QTY, state: 'COMPLETED' }, { source: 'A', restock: 'A', quantity: RETURN_QTY, state: 'COMPLETED' }], sourceVsRestock(orderId));
  check('INV', '반품 행: B 환불·A 환불·B 검수 실패·A 검수 실패(경쟁 승자), 출처 location 이 각 shipment', [
    { status: 'REFUND_RECORDED', source: 'B', quantity: RETURN_QTY, result: 'PASSED', refunded: true, amountWon: RETURN_QTY * UNIT_PRICE_WON },
    { status: 'REFUND_RECORDED', source: 'A', quantity: RETURN_QTY, result: 'PASSED', refunded: true, amountWon: RETURN_QTY * UNIT_PRICE_WON },
    { status: 'INSPECTION_FAILED', source: 'B', quantity: RETURN_QTY, result: 'FAILED', refunded: false, amountWon: 0 },
    { status: 'INSPECTION_FAILED', source: 'A', quantity: RETURN_QTY, result: 'FAILED', refunded: false, amountWon: 0 }], returnItemRows(orderId));
  check('INV', 'location available+reserved 합 = 초기 합 − 보유 수량(구매 − 환불 반품)', STOCK_A + STOCK_B - keptUnits,
    finalStock.A.available + finalStock.A.reserved + finalStock.B.available + finalStock.B.reserved);
  check('INV', 'location 별 initial = available+reserved+claimed', [true, true], [finalStock.A, finalStock.B].map((s) => s.initial === s.available + s.reserved + s.claimed));
  check('INV', '최종 재고: A 는 반품 1개 복원·1개 보유, B 도 같다', [[STOCK_A - EXPECT_A + RETURN_QTY, EXPECT_A - RETURN_QTY, 0], [STOCK_B - EXPECT_B + RETURN_QTY, EXPECT_B - RETURN_QTY, 0]],
    [[finalStock.A.available, finalStock.A.claimed, finalStock.A.reserved], [finalStock.B.available, finalStock.B.claimed, finalStock.B.reserved]]);
  const refundsFinal = refundRows(orderId);
  const totalRefundWon = 2 * RETURN_QTY * UNIT_PRICE_WON;
  check('INV', 'refund 요청 2건(반품마다), 합계 KRW, payment 상태 COMPLETED', [2, totalRefundWon, ['COMPLETED', 'COMPLETED']],
    [refundsFinal.length, refundsFinal.reduce((s, r) => s + r.amountWon, 0), refundsFinal.map((r) => r.paymentStatus)]);
  const [opCount, opCompleted, opWon, opMinor] = refundOperations(checkoutId);
  check('INV', 'payment_refund_operation 2건 모두 COMPLETED, KRW 합 일치', [2, 2, totalRefundWon], [opCount, opCompleted, opWon]);
  const finalOrder = await paypalDirect(`/v2/checkout/orders/${encodeURIComponent(providerOrderId)}`);
  const providerRefunds = (finalOrder.purchase_units?.[0]?.payments?.refunds ?? []).filter((r) => r.status === 'COMPLETED');
  const providerRefundMinor = providerRefunds.reduce((s, r) => s + Math.round(Number(r.amount.value) * 100), 0);
  check('INV', 'PayPal COMPLETED refund 2건(중복 0), 합계 = 저장 operation 합', [2, opMinor], [providerRefunds.length, providerRefundMinor]);
  checkTrue('INV', 'PayPal refund 합계 <= capture 센트(부분 환불이라 capture 보다 작다)', providerRefundMinor <= capturedMinor && providerRefundMinor > 0, { providerRefundMinor, capturedMinor });
  checkTrue('INV', 'PayPal refund 가 capture 의 비례분(최소 단위 반올림 허용)', Math.abs(providerRefundMinor * BUY_QTY - capturedMinor * 2 * RETURN_QTY) <= BUY_QTY, { providerRefundMinor, capturedMinor });
  const captureTruth = await paypalDirect(`/v2/payments/captures/${encodeURIComponent(providerCaptureId)}`);
  check('INV', 'PayPal capture 상태 PARTIALLY_REFUNDED', 'PARTIALLY_REFUNDED', captureTruth.status);
  const finalLedger = await waitFor('ledger', async () => ledger(checkoutId, orderId), (l) => l.refundJournals === 2, SETTLE_WAIT_MS);
  check('INV', 'ledger: capture − refund = 남은 판매 KRW(보유 수량 단가)', BUY_QTY * UNIT_PRICE_WON - totalRefundWon, finalLedger.capture - finalLedger.refund);
  check('INV', 'ledger journal 2건, 차대 균형(불균형 0)', [2, 0], [finalLedger.refundJournals, finalLedger.unbalanced]);
  check('INV', 'payment attempt CAPTURED(종결), 주문 PAID, 이행 DELIVERED', ['CAPTURED', 'PAID', 'DELIVERED'],
    [sql(`SELECT state FROM payment_attempt WHERE checkout_id = '${checkoutId}'`), sql(`SELECT state FROM purchase_order WHERE order_id = '${uuid(orderId)}'`), fulfillmentStatus(orderId)]);
  check('INV', 'restock 행 2건(B, A), 모두 COMPLETED, PENDING·NEEDS_REVIEW 0', [{ location: 'A', state: 'COMPLETED', quantity: RETURN_QTY, keys: 1 }, { location: 'B', state: 'COMPLETED', quantity: RETURN_QTY, keys: 1 }],
    restockRows(orderId));
  // 마지막 확인: 늦게 도착하는 restock·refund 가 없는지 기다린 뒤 한 번 더 읽는다(이중 restock 0).
  await sleep(5000);
  const settled = { ...await stocks(), restocks: restockRows(orderId).reduce((s, r) => s + r.keys, 0), refunds: refundRows(orderId).length, ledgerA: locationRestock('A', skuId), ledgerB: locationRestock('B', skuId) };
  check('INV', '5초 뒤에도 재고·restock 키·refund·ledger 불변', [finalStock.A, finalStock.B, 2, 2, RETURN_QTY, RETURN_QTY], [settled.A, settled.B, settled.restocks, settled.refunds, settled.ledgerA, settled.ledgerB]);
  capture('final', [[6, 'location-stock'], [8, 'shipments'], [9, 'returns']], startedAtMs);

  const summary = {
    run: RUN, startedAtMs, finishedAtMs: Date.now(), timeline,
    scenario: { stockA: STOCK_A, stockB: STOCK_B, buyQty: BUY_QTY, unitPriceWon: UNIT_PRICE_WON, shipA: EXPECT_A, shipB: EXPECT_B, returnQty: RETURN_QTY },
    amounts: { capturedMinor, providerRefundMinor, totalRefundWon },
    stock: { initial, afterCapture, afterB: { A: afterB.A, B: afterB.B }, afterA: { A: afterA.A, B: afterA.B }, final: finalStock },
    shipments: shipmentRows(orderId), returns: returnItemRows(orderId), sourceVsRestock: sourceVsRestock(orderId),
    refunds: refundRows(orderId).map(({ refundId: _refundId, ...rest }) => rest), restock: restockRows(orderId), ledger: finalLedger,
    checks,
  };
  mkdirSync(RESULTS_DIR, { recursive: true });
  writeFileSync(`${RESULTS_DIR}/summary.json`, JSON.stringify(summary, null, 2));
  const failed = checks.filter((c) => !c.pass);
  console.log(`\n${checks.length - failed.length}/${checks.length} checks passed`);
  if (failed.length) { exitCode = 1; for (const f of failed) console.log(`FAIL ${f.step} ${f.claim}: expected=${JSON.stringify(f.expected)} actual=${JSON.stringify(f.actual)}`); }
  // 시계열은 첫 출고 전 거절(counter 시작) 2초 전부터, 마지막 scrape(2초 간격) 뒤까지 자른다. setup 구간(counter 없음)을 넣으면 빈 구간이 생긴다.
  await sleep(4000);
  capture('return-api-requests', [[5, 'by-status']], timeline.find((t) => t.name === 'pre-shipment').atMs - 2000, { to: Date.now(), height: 720 });
} catch (error) {
  exitCode = 1;
  console.error('실행 실패:', error.message);
  mkdirSync(RESULTS_DIR, { recursive: true });
  writeFileSync(`${RESULTS_DIR}/summary.json`, JSON.stringify({ run: RUN, error: error.message, checks }, null, 2));
} finally {
  await closeBrowser();
}
process.exit(exitCode);
