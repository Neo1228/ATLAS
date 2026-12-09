// split-location remote e2e(EXP-177): ADR-0158 location별 부분 취소 + EXP-054의 분할 예약 + 실제 PayPal Sandbox 결제.
//
// 전제(run-local.sh 참고): location runtime 2개(각자 PostgreSQL), 앱 PostgreSQL, Mailpit, 그리고
// order-inventory-reservation·split-allocation 을 켠 호스트 ATLAS 가 떠 있어야 한다.
// - stub, MockWebServer, fake provider 는 없다. PayPal 은 실제 Sandbox 이고 구매자 승인은 headless Chromium 이 한다.
// - 자격 증명·토큰·승인 URL·PayPal 식별자는 출력하거나 결과 파일에 남기지 않는다.
// - 모든 검증은 check()로 기록하고, 하나라도 실패하면 종료 코드 1로 끝낸다.
import { execFileSync } from 'node:child_process';
import { mkdirSync, writeFileSync } from 'node:fs';
import { createSandboxSession, sleep } from '../paypal-real-fault/sandbox-session.mjs';

const ROOT = new URL('../../', import.meta.url).pathname;
const BASE = process.env.BASE_URL;
const MAIL = process.env.MAIL_API_URL;
const PRIVATE = process.env.PRIVATE_DIR;
const RESULTS_DIR = process.env.RESULTS_DIR;
const APP_PG = process.env.PG_CONTAINER;
const LOC = {
  A: { id: process.env.LOCATION_A_ID, url: process.env.LOCATION_A_URL, pg: process.env.LOCATION_PG_A_CONTAINER, db: 'atlas_inventory_a' },
  B: { id: process.env.LOCATION_B_ID, url: process.env.LOCATION_B_URL, pg: process.env.LOCATION_PG_B_CONTAINER, db: 'atlas_inventory_b' },
};
const SERVICE_TOKEN = process.env.INVENTORY_LOCATION_SERVICE_TOKEN;
const STOCK_A = Number(process.env.STOCK_A || 2);
const STOCK_B = Number(process.env.STOCK_B || 3);
const BUY_QTY = Number(process.env.BUY_QTY || 4);
const UNIT_PRICE_WON = Number(process.env.UNIT_PRICE_WON || 1_000);
// 분할 정책은 location 우선순위·ID 순으로 채우므로 A 를 전부 쓰고 나머지를 B 가 받는다.
const EXPECT_A = Math.min(STOCK_A, BUY_QTY);
const EXPECT_B = BUY_QTY - EXPECT_A;
const CANCEL_B_QTY = Number(process.env.CANCEL_B_QTY || 1);
const RUN = `split-${Date.now().toString(36)}`;
const SETTLE_WAIT_MS = 60_000;

for (const [name, value] of Object.entries({ BASE_URL: BASE, MAIL_API_URL: MAIL, PRIVATE_DIR: PRIVATE, RESULTS_DIR, PG_CONTAINER: APP_PG,
  LOCATION_A_ID: LOC.A.id, LOCATION_B_ID: LOC.B.id, LOCATION_A_URL: LOC.A.url, LOCATION_B_URL: LOC.B.url,
  LOCATION_PG_A_CONTAINER: LOC.A.pg, LOCATION_PG_B_CONTAINER: LOC.B.pg, INVENTORY_LOCATION_SERVICE_TOKEN: SERVICE_TOKEN })) {
  if (!value) throw new Error(`${name} 가 필요하다`);
}
if (process.env.REAL_SANDBOX_OPT_IN !== 'YES') throw new Error('REAL_SANDBOX_OPT_IN=YES 가 필요하다');
if (EXPECT_A < 1 || EXPECT_B < 1 || STOCK_A >= BUY_QTY || STOCK_B >= BUY_QTY) {
  throw new Error('어느 location 도 혼자 BUY_QTY 를 채울 수 없어야 분할 예약이 일어난다');
}
if (CANCEL_B_QTY < 1 || CANCEL_B_QTY >= EXPECT_B) throw new Error('B 부분 취소 수량은 B 할당량보다 작아야 한다');

// EVIDENCE=1: 같은 스택의 실제 Grafana(공식 image renderer)로 표 패널을 그 시점의 값으로 캡처한다.
function capture(label, panels) {
  if (process.env.EVIDENCE !== '1') return;
  mkdirSync(`${RESULTS_DIR}/evidence`, { recursive: true });
  for (const [panel, name] of panels) {
    execFileSync('bash', [`${ROOT}load-tests/evidence/render-panel.sh`, 'split-location-e2e', String(panel), String(startedAtMs), String(Date.now() + 1000),
      `${RESULTS_DIR}/evidence/${label}-${name}.png`], { env: { ...process.env, RENDER_WIDTH: '1600', RENDER_HEIGHT: '400' }, stdio: ['ignore', 'ignore', 'inherit'] });
  }
}

const log = (...xs) => console.error(new Date().toISOString().slice(11, 19), ...xs);

function psql(container, user, db, query) {
  return execFileSync('docker', ['exec', '-i', container, 'psql', '-q', '-U', user, '-d', db, '-v', 'ON_ERROR_STOP=1', '-At', '-F', '\t'],
    { input: query, encoding: 'utf8' }).replace(/\r?\n$/, '');
}
const sql = (query) => psql(APP_PG, 'atlas', 'atlas', query);
const locSql = (key, query) => psql(LOC[key].pg, 'atlas_inventory', LOC[key].db, query);

const session = createSandboxSession({ root: ROOT, base: BASE, mail: MAIL, privateDir: PRIVATE, sql, run: RUN, unitPriceWon: UNIT_PRICE_WON,
  productName: 'split-location e2e', productDescription: 'EXP-177 split-location remote e2e' });
const { api, expect, account, setupCatalog, createCheckout, approve, paypalDirect, closeBrowser } = session;
const uuid = (v) => { if (!/^[0-9a-f-]{36}$/i.test(v)) throw new Error('UUID 아님'); return v; };

// ---------- 검증 기록 ----------
const checks = [];
function check(step, claim, expected, actual, detail) {
  const pass = JSON.stringify(expected) === JSON.stringify(actual);
  checks.push({ step, claim, expected, actual, pass, ...(detail ? { detail } : {}) });
  log(pass ? 'PASS' : 'FAIL', step, claim, pass ? '' : `expected=${JSON.stringify(expected)} actual=${JSON.stringify(actual)}`);
  return pass;
}
const checkTrue = (step, claim, condition, detail) => check(step, claim, true, Boolean(condition), detail);

// ---------- location runtime(실제 HTTP) ----------
async function location(method, key, path, body) {
  const res = await fetch(`${LOC[key].url}/internal/v1/fulfillment-locations/${LOC[key].id}${path}`, {
    method, headers: { 'X-Atlas-Service-Token': SERVICE_TOKEN, 'Content-Type': 'application/json' }, body: body ? JSON.stringify(body) : undefined,
    signal: AbortSignal.timeout(15_000),
  });
  if (!res.ok) throw new Error(`location ${key} ${method} ${path}: HTTP ${res.status}`);
  return res.json();
}
async function stock(key, sellerId, skuId) {
  const s = await location('GET', key, `/stock/${sellerId}/${encodeURIComponent(skuId)}`);
  return { initial: s.initialCapacity, available: s.available, reserved: s.reserved, claimed: s.claimed };
}
async function waitFor(label, produce, accept, timeoutMs = 30_000) {
  const deadline = Date.now() + timeoutMs;
  let value = await produce();
  while (!accept(value) && Date.now() < deadline) { await sleep(500); value = await produce(); }
  return value;
}

// ---------- 앱 DB 조회 ----------
const num = (v) => Number(v);
function allocations(orderId) {
  const rows = sql(`SELECT i.fulfillment_location_id, sum(i.quantity) FROM order_inventory_location_item i
    JOIN order_inventory_reservation_workflow w ON w.workflow_id = i.workflow_id
    WHERE w.order_id = '${uuid(orderId)}' GROUP BY 1`);
  const out = { A: 0, B: 0, other: 0 };
  for (const row of rows ? rows.split('\n') : []) {
    const [id, qty] = row.split('\t');
    if (id === LOC.A.id) out.A += num(qty); else if (id === LOC.B.id) out.B += num(qty); else out.other += num(qty);
  }
  return out;
}
const workflowState = (orderId) => sql(`SELECT workflow_state FROM order_inventory_reservation_workflow WHERE order_id = '${uuid(orderId)}'`);
function refundRows(orderId) {
  const rows = sql(`SELECT r.refund_id, r.amount_won, r.refund_status, r.payment_refund_status,
      COALESCE((SELECT string_agg(ri.fulfillment_location_id::text || ':' || ri.quantity, ',' ORDER BY ri.fulfillment_location_id)
                FROM order_refund_request_item ri WHERE ri.refund_id = r.refund_id), '')
    FROM order_refund_request r WHERE r.order_id = '${uuid(orderId)}' ORDER BY r.created_at`);
  return (rows ? rows.split('\n') : []).map((row) => {
    const [refundId, amountWon, status, paymentStatus, items] = row.split('\t');
    return { refundId, amountWon: num(amountWon), status, paymentStatus,
      items: items ? items.split(',').map((i) => { const [loc, q] = i.split(':'); return { location: loc === LOC.A.id ? 'A' : loc === LOC.B.id ? 'B' : loc, quantity: num(q) }; }) : [] };
  });
}
function restockRows(orderId) {
  const rows = sql(`SELECT s.fulfillment_location_id, s.restock_state, COALESCE(sum(i.quantity), 0), count(DISTINCT s.restock_key)
    FROM order_inventory_restock s LEFT JOIN order_inventory_restock_item i ON i.restock_key = s.restock_key
    WHERE s.order_id = '${uuid(orderId)}' GROUP BY 1, 2 ORDER BY 1`);
  return (rows ? rows.split('\n') : []).map((row) => {
    const [loc, state, quantity, keys] = row.split('\t');
    return { location: loc === LOC.A.id ? 'A' : loc === LOC.B.id ? 'B' : loc, state, quantity: num(quantity), keys: num(keys) };
  });
}
const locationRestockLedger = (key) => num(locSql(key, 'SELECT COALESCE(sum(quantity), 0) FROM inventory_reservation_restock'));
const refundOperations = (checkoutId) => sql(`SELECT count(*), count(*) FILTER (WHERE o.refund_state = 'COMPLETED'),
    COALESCE(sum(o.amount_won) FILTER (WHERE o.refund_state = 'COMPLETED'), 0),
    COALESCE(sum(o.provider_amount_minor) FILTER (WHERE o.refund_state = 'COMPLETED'), 0)
  FROM payment_refund_operation o JOIN payment_attempt a ON a.attempt_id = o.attempt_id WHERE a.checkout_id = '${uuid(checkoutId)}'`)
  .split('\t').map(num);
function ledger(checkoutId, orderId) {
  // 같은 checkout 의 capture journal 과 이 주문의 refund journal. gross 합과 entry 차대 균형을 같이 본다.
  const capture = num(sql(`SELECT COALESCE(sum(gross_amount_won), 0) FROM settlement_journal WHERE checkout_id = '${uuid(checkoutId)}' AND source_refund_id IS NULL AND source_payout_id IS NULL`));
  const refund = num(sql(`SELECT COALESCE(sum(gross_amount_won), 0) FROM settlement_journal WHERE source_order_id = '${uuid(orderId)}' AND source_refund_id IS NOT NULL`));
  const refundJournals = num(sql(`SELECT count(*) FROM settlement_journal WHERE source_order_id = '${uuid(orderId)}' AND source_refund_id IS NOT NULL`));
  const unbalanced = num(sql(`SELECT count(*) FROM (SELECT j.journal_id FROM settlement_journal j JOIN settlement_entry e ON e.journal_id = j.journal_id
      WHERE j.checkout_id = '${uuid(checkoutId)}' OR j.source_order_id = '${uuid(orderId)}' GROUP BY j.journal_id
      HAVING sum(e.amount_won) FILTER (WHERE e.entry_side = 'DEBIT') <> sum(e.amount_won) FILTER (WHERE e.entry_side = 'CREDIT')) t`));
  return { capture, refund, refundJournals, unbalanced };
}
const reservations = (key) => locSql(key, 'SELECT status, count(*) FROM inventory_reservation GROUP BY 1 ORDER BY 1').replaceAll('\t', ':').replaceAll('\n', ',');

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
  // 1) seller·SKU 와 location 재고. 모놀리스 재고는 location 예약 모드에서 쓰이지 않는다.
  const catalog = await setupCatalog();
  const { sellerId, skuId } = catalog;
  const sellerToken = () => catalog.seller.relogin().then((t) => t.accessToken);
  // 앱의 seller 위치 표(inventory_location)에 runtime 의 고정 location ID 를 등록한다. 공개 API 는 위치 ID 를 새로 만들므로
  // (runtime 은 compose 에서 고정 ID 로 뜬다) SplitAllocationCheckoutIntegrationTest 와 같이 SQL 로 맞춘다. 재고와 예약은 runtime HTTP 만 쓴다.
  sql(`INSERT INTO inventory_location(location_id, seller_id, location_code, name, priority, active) VALUES
    ('${uuid(LOC.A.id)}', '${uuid(sellerId)}', 'E2E-A', 'A', 0, TRUE), ('${uuid(LOC.B.id)}', '${uuid(sellerId)}', 'E2E-B', 'B', 1, TRUE)`);
  await location('PUT', 'A', `/stock/${sellerId}/${encodeURIComponent(skuId)}`, { sellerId, initialCapacity: STOCK_A });
  await location('PUT', 'B', `/stock/${sellerId}/${encodeURIComponent(skuId)}`, { sellerId, initialCapacity: STOCK_B });
  const initial = { A: await stock('A', sellerId, skuId), B: await stock('B', sellerId, skuId) };
  check('S0', `재고 시딩 A=${STOCK_A} B=${STOCK_B}`, [STOCK_A, STOCK_B], [initial.A.available, initial.B.available]);
  check('S0', '시딩 직후 reserved/claimed 0', [0, 0, 0, 0], [initial.A.reserved, initial.A.claimed, initial.B.reserved, initial.B.claimed]);

  // 2) 분할 checkout: 어느 location 도 혼자 BUY_QTY 를 채우지 못한다.
  const buyer = await account('buyer', 0);
  mark('checkout');
  const item = await createCheckout(catalog, buyer, 1, BUY_QTY);
  const checkoutId = item.checkoutId;
  const reserved = await waitFor('reserved', () => sql(`SELECT state FROM buyer_checkout WHERE checkout_id = '${checkoutId}'`), (s) => s === 'RESERVED', 40_000);
  check('S1', 'checkout 이 분할 예약 후 RESERVED', 'RESERVED', reserved);
  const orderIds = sql(`SELECT order_id FROM purchase_order WHERE checkout_id = '${checkoutId}'`).split('\n').filter(Boolean);
  check('S1', 'SellerOrder 1건', 1, orderIds.length);
  const orderId = orderIds[0];
  const split = allocations(orderId);
  check('S1', `workflow 할당 A=${EXPECT_A} B=${EXPECT_B}, 다른 location 0`, { A: EXPECT_A, B: EXPECT_B, other: 0 }, split);
  const orderItemId = sql(`SELECT order_item_id FROM order_item WHERE order_id = '${uuid(orderId)}' AND sku_id = '${skuId}'`);
  check('S1', `order item 수량 ${BUY_QTY}`, BUY_QTY, num(sql(`SELECT quantity FROM order_item WHERE order_item_id = '${uuid(orderItemId)}'`)));
  const afterReserve = { A: await stock('A', sellerId, skuId), B: await stock('B', sellerId, skuId) };
  check('S1', 'location 재고 A: available 0, reserved=할당', [STOCK_A - EXPECT_A, EXPECT_A], [afterReserve.A.available, afterReserve.A.reserved]);
  check('S1', 'location 재고 B: available=남은량, reserved=할당', [STOCK_B - EXPECT_B, EXPECT_B], [afterReserve.B.available, afterReserve.B.reserved]);

  // 3) 실제 Sandbox 승인과 capture
  mark('payment');
  const submit = await api('POST', `/api/checkouts/${checkoutId}/payment`, { token: buyer.accessToken });
  const approvalUrl = submit.json?.paymentApprovalUrl;
  check('S2', '결제 제출이 승인 URL 을 반환', [200, true], [submit.status, Boolean(approvalUrl)]);
  if (!approvalUrl) throw new Error('승인 URL 없음');
  const returnPath = await approve(approvalUrl);
  const ret = await api('GET', returnPath, { timeoutMs: 60_000 });
  check('S2', '승인 return 이 PAID/CAPTURED', ['PAID', 'CAPTURED'], [ret.json?.state, ret.json?.paymentState]);
  const attempt = sql(`SELECT state, provider_order_id, provider_capture_id, provider_amount_minor FROM payment_attempt WHERE checkout_id = '${checkoutId}'`).split('\t');
  const [attemptState, providerOrderId, providerCaptureId] = attempt;
  const capturedMinor = num(attempt[3]);
  check('S2', 'payment_attempt CAPTURED', 'CAPTURED', attemptState);
  check('S2', 'workflow CLAIMED', 'CLAIMED', workflowState(orderId));
  const paid = await waitFor('paid', async () => ({ order: sql(`SELECT state FROM purchase_order WHERE order_id = '${uuid(orderId)}'`), checkout: sql(`SELECT state FROM buyer_checkout WHERE checkout_id = '${checkoutId}'`) }),
    (s) => s.order === 'PAID' && s.checkout === 'PAID');
  check('S2', '주문·checkout PAID', ['PAID', 'PAID'], [paid.order, paid.checkout]);
  const afterCapture = { A: await stock('A', sellerId, skuId), B: await stock('B', sellerId, skuId) };
  check('S2', 'capture 후 A claimed=할당', [EXPECT_A, 0], [afterCapture.A.claimed, afterCapture.A.reserved]);
  check('S2', 'capture 후 B claimed=할당', [EXPECT_B, 0], [afterCapture.B.claimed, afterCapture.B.reserved]);
  const providerOrder = await paypalDirect(`/v2/checkout/orders/${encodeURIComponent(providerOrderId)}`);
  const providerCaptures = (providerOrder.purchase_units?.[0]?.payments?.captures ?? []).filter((c) => c.status === 'COMPLETED');
  check('S2', 'PayPal capture COMPLETED 1건, 금액=저장 금액', [1, capturedMinor],
    [providerCaptures.length, providerCaptures.reduce((s, c) => s + Math.round(Number(c.amount.value) * 100), 0)]);
  const ledgerAfterCapture = await waitFor('capture-ledger', async () => ledger(checkoutId, orderId), (l) => l.capture > 0, SETTLE_WAIT_MS);
  check('S2', 'ledger capture gross = checkout 총액', BUY_QTY * UNIT_PRICE_WON, ledgerAfterCapture.capture);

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
  capture('after-cancel-a', [[2, 'location-stock'], [3, 'location-restock-ledger'], [4, 'refund-items']]);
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
  capture('final', [[2, 'location-stock']]);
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
  // 증거 캡처가 같은 데이터를 보도록 식별자(비밀 아님)를 남긴다.
  writeFileSync(`${RESULTS_DIR}/ids.env`, `SELLER_ID=${sellerId}\nSKU_ID=${skuId}\nORDER_ID=${orderId}\nCHECKOUT_ID=${checkoutId}\nFROM_MS=${startedAtMs}\nCANCEL_FROM_MS=${timeline.find((t) => t.name === 'rejections').atMs - 2000}\nTO_MS=${Date.now()}\n`);
} catch (error) {
  exitCode = 1;
  console.error('실행 실패:', error.message);
  mkdirSync(RESULTS_DIR, { recursive: true });
  writeFileSync(`${RESULTS_DIR}/summary.json`, JSON.stringify({ run: RUN, error: error.message, checks }, null, 2));
} finally {
  await closeBrowser();
}
process.exit(exitCode);
