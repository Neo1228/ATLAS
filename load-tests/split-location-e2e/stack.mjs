// split-location e2e 하네스 공용 도구: 스택 연결(앱·location 각 PostgreSQL·location runtime HTTP), 검증 기록(check),
// 앱 DB 조회, Grafana 표 패널 캡처. flow.mjs(EXP-177 출고 전 취소)와 flow-return.mjs(출고 이후 반품)가 같이 쓴다.
//
// 전제(run-local.sh 참고): location runtime 2개(각자 PostgreSQL), 앱 PostgreSQL, Mailpit, 그리고
// order-inventory-reservation·split-allocation 을 켠 호스트 ATLAS 가 떠 있어야 한다.
// - stub, MockWebServer, fake provider 는 없다. PayPal 은 실제 Sandbox 이고 구매자 승인은 headless Chromium 이 한다.
// - 자격 증명·토큰·승인 URL·PayPal 식별자는 출력하거나 결과 파일에 남기지 않는다.
import { execFileSync, spawn } from 'node:child_process';
import { mkdirSync, readdirSync, readFileSync } from 'node:fs';
import { createSandboxSession, sleep } from '../paypal-real-fault/sandbox-session.mjs';

export { sleep };

export const ROOT = new URL('../../', import.meta.url).pathname;
export const BASE = process.env.BASE_URL;
export const MAIL = process.env.MAIL_API_URL;
export const PRIVATE = process.env.PRIVATE_DIR;
export const RESULTS_DIR = process.env.RESULTS_DIR;
export const APP_PG = process.env.PG_CONTAINER;
export const LOC = {
  A: { id: process.env.LOCATION_A_ID, url: process.env.LOCATION_A_URL, pg: process.env.LOCATION_PG_A_CONTAINER, db: 'atlas_inventory_a' },
  B: { id: process.env.LOCATION_B_ID, url: process.env.LOCATION_B_URL, pg: process.env.LOCATION_PG_B_CONTAINER, db: 'atlas_inventory_b' },
};
export const SERVICE_TOKEN = process.env.INVENTORY_LOCATION_SERVICE_TOKEN;
export const STOCK_A = Number(process.env.STOCK_A || 2);
export const STOCK_B = Number(process.env.STOCK_B || 3);
export const BUY_QTY = Number(process.env.BUY_QTY || 4);
export const UNIT_PRICE_WON = Number(process.env.UNIT_PRICE_WON || 1_000);
// 분할 정책은 location 우선순위·ID 순으로 채우므로 A 를 전부 쓰고 나머지를 B 가 받는다.
export const EXPECT_A = Math.min(STOCK_A, BUY_QTY);
export const EXPECT_B = BUY_QTY - EXPECT_A;
export const RUN = `split-${Date.now().toString(36)}`;
export const SETTLE_WAIT_MS = 60_000;

for (const [name, value] of Object.entries({ BASE_URL: BASE, MAIL_API_URL: MAIL, PRIVATE_DIR: PRIVATE, RESULTS_DIR, PG_CONTAINER: APP_PG,
  LOCATION_A_ID: LOC.A.id, LOCATION_B_ID: LOC.B.id, LOCATION_A_URL: LOC.A.url, LOCATION_B_URL: LOC.B.url,
  LOCATION_PG_A_CONTAINER: LOC.A.pg, LOCATION_PG_B_CONTAINER: LOC.B.pg, INVENTORY_LOCATION_SERVICE_TOKEN: SERVICE_TOKEN })) {
  if (!value) throw new Error(`${name} 가 필요하다`);
}
if (process.env.REAL_SANDBOX_OPT_IN !== 'YES') throw new Error('REAL_SANDBOX_OPT_IN=YES 가 필요하다');
if (EXPECT_A < 1 || EXPECT_B < 1 || STOCK_A >= BUY_QTY || STOCK_B >= BUY_QTY) {
  throw new Error('어느 location 도 혼자 BUY_QTY 를 채울 수 없어야 분할 예약이 일어난다');
}

// EVIDENCE=1: 같은 스택의 실제 Grafana(공식 image renderer)로 패널을 캡처한다. 표 패널은 그 시점의 DB 값이고
// 시계열은 [from, to] 구간이다. to 기본값은 지금이고, 시계열은 마지막 scrape(2초 간격) 뒤에 호출한다.
export function capture(label, panels, from, { to = Date.now() + 1000, height = 400 } = {}) {
  if (process.env.EVIDENCE !== '1') return;
  mkdirSync(`${RESULTS_DIR}/evidence`, { recursive: true });
  for (const [panel, name] of panels) {
    execFileSync('bash', [`${ROOT}load-tests/evidence/render-panel.sh`, 'split-location-e2e', String(panel), String(from), String(to),
      `${RESULTS_DIR}/evidence/${label}-${name}.png`], { env: { ...process.env, RENDER_WIDTH: '1600', RENDER_HEIGHT: String(height) }, stdio: ['ignore', 'ignore', 'inherit'] });
  }
}

/**
 * 앱 로그의 WARN·ERROR 마지막 몇 줄(실패 원인 진단용). 긴 영숫자 토큰(PayPal ID, 토큰, URL 조각)은 가리고 줄당 200자만 남긴다.
 * 자격 증명·승인 URL·PayPal 식별자는 출력하지 않는다는 이 하네스의 원칙을 지킨다.
 */
export function appLogDigest(lines = 8, { all = false } = {}) {
  try {
    const files = readdirSync(PRIVATE).filter((f) => /^application(-restart-\d+)?\.log$/.test(f)).sort();
    const picked = [];
    for (const file of files) {
      for (const line of readFileSync(`${PRIVATE}/${file}`, 'utf8').split('\n')) {
        if (all || /\b(WARN|ERROR)\b/.test(line)) picked.push(line);
      }
    }
    return picked.slice(-lines).map((line) => line.replace(/https?:\/\/\S+/g, '<url>').replace(/\b(?=[A-Za-z0-9_-]*\d)[A-Za-z0-9_-]{16,}\b/g, '<id>').slice(0, 200)).join('\n');
  } catch (error) {
    return `(앱 로그를 읽지 못함: ${error.message})`;
  }
}

export const log = (...xs) => console.error(new Date().toISOString().slice(11, 19), ...xs);

export function psql(container, user, db, query) {
  return execFileSync('docker', ['exec', '-i', container, 'psql', '-q', '-U', user, '-d', db, '-v', 'ON_ERROR_STOP=1', '-At', '-F', '\t'],
    { input: query, encoding: 'utf8' }).replace(/\r?\n$/, '');
}
export const sql = (query) => psql(APP_PG, 'atlas', 'atlas', query);
export const locSql = (key, query) => psql(LOC[key].pg, 'atlas_inventory', LOC[key].db, query);

export function createSession(productDescription) {
  return createSandboxSession({ root: ROOT, base: BASE, mail: MAIL, privateDir: PRIVATE, sql, run: RUN, unitPriceWon: UNIT_PRICE_WON,
    productName: 'split-location e2e', productDescription });
}
export const uuid = (v) => { if (!/^[0-9a-f-]{36}$/i.test(v)) throw new Error('UUID 아님'); return v; };

// ---------- 검증 기록 ----------
export const checks = [];
export function check(step, claim, expected, actual, detail) {
  const pass = JSON.stringify(expected) === JSON.stringify(actual);
  checks.push({ step, claim, expected, actual, pass, ...(detail ? { detail } : {}) });
  log(pass ? 'PASS' : 'FAIL', step, claim, pass ? '' : `expected=${JSON.stringify(expected)} actual=${JSON.stringify(actual)}`);
  return pass;
}
export const checkTrue = (step, claim, condition, detail) => check(step, claim, true, Boolean(condition), detail);

// ---------- location runtime(실제 HTTP) ----------
export async function location(method, key, path, body) {
  const res = await fetch(`${LOC[key].url}/internal/v1/fulfillment-locations/${LOC[key].id}${path}`, {
    method, headers: { 'X-Atlas-Service-Token': SERVICE_TOKEN, 'Content-Type': 'application/json' }, body: body ? JSON.stringify(body) : undefined,
    signal: AbortSignal.timeout(15_000),
  });
  if (!res.ok) throw new Error(`location ${key} ${method} ${path}: HTTP ${res.status}`);
  return res.json();
}
export async function stock(key, sellerId, skuId) {
  const s = await location('GET', key, `/stock/${sellerId}/${encodeURIComponent(skuId)}`);
  return { initial: s.initialCapacity, available: s.available, reserved: s.reserved, claimed: s.claimed };
}
export async function waitFor(label, produce, accept, timeoutMs = 30_000) {
  const deadline = Date.now() + timeoutMs;
  let value = await produce();
  while (!accept(value) && Date.now() < deadline) { await sleep(500); value = await produce(); }
  return value;
}

// ---------- 앱 DB 조회 ----------
export const num = (v) => Number(v);
export function allocations(orderId) {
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
export const workflowState = (orderId) => sql(`SELECT workflow_state FROM order_inventory_reservation_workflow WHERE order_id = '${uuid(orderId)}'`);
export function refundRows(orderId) {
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
export function restockRows(orderId) {
  const rows = sql(`SELECT s.fulfillment_location_id, s.restock_state, COALESCE(sum(i.quantity), 0), count(DISTINCT s.restock_key)
    FROM order_inventory_restock s LEFT JOIN order_inventory_restock_item i ON i.restock_key = s.restock_key
    WHERE s.order_id = '${uuid(orderId)}' GROUP BY 1, 2 ORDER BY 1`);
  return (rows ? rows.split('\n') : []).map((row) => {
    const [loc, state, quantity, keys] = row.split('\t');
    return { location: loc === LOC.A.id ? 'A' : loc === LOC.B.id ? 'B' : loc, state, quantity: num(quantity), keys: num(keys) };
  });
}
export const locationRestockLedger = (key) => num(locSql(key, 'SELECT COALESCE(sum(quantity), 0) FROM inventory_reservation_restock'));
export const refundOperations = (checkoutId) => sql(`SELECT count(*), count(*) FILTER (WHERE o.refund_state = 'COMPLETED'),
    COALESCE(sum(o.amount_won) FILTER (WHERE o.refund_state = 'COMPLETED'), 0),
    COALESCE(sum(o.provider_amount_minor) FILTER (WHERE o.refund_state = 'COMPLETED'), 0)
  FROM payment_refund_operation o JOIN payment_attempt a ON a.attempt_id = o.attempt_id WHERE a.checkout_id = '${uuid(checkoutId)}'`)
  .split('\t').map(num);
export function ledger(checkoutId, orderId) {
  // 같은 checkout 의 capture journal 과 이 주문의 refund journal. gross 합과 entry 차대 균형을 같이 본다.
  const capture = num(sql(`SELECT COALESCE(sum(gross_amount_won), 0) FROM settlement_journal WHERE checkout_id = '${uuid(checkoutId)}' AND source_refund_id IS NULL AND source_payout_id IS NULL`));
  const refund = num(sql(`SELECT COALESCE(sum(gross_amount_won), 0) FROM settlement_journal WHERE source_order_id = '${uuid(orderId)}' AND source_refund_id IS NOT NULL`));
  const refundJournals = num(sql(`SELECT count(*) FROM settlement_journal WHERE source_order_id = '${uuid(orderId)}' AND source_refund_id IS NOT NULL`));
  const unbalanced = num(sql(`SELECT count(*) FROM (SELECT j.journal_id FROM settlement_journal j JOIN settlement_entry e ON e.journal_id = j.journal_id
      WHERE j.checkout_id = '${uuid(checkoutId)}' OR j.source_order_id = '${uuid(orderId)}' GROUP BY j.journal_id
      HAVING sum(e.amount_won) FILTER (WHERE e.entry_side = 'DEBIT') <> sum(e.amount_won) FILTER (WHERE e.entry_side = 'CREDIT')) t`));
  return { capture, refund, refundJournals, unbalanced };
}
export const reservations = (key) => locSql(key, 'SELECT status, count(*) FROM inventory_reservation GROUP BY 1 ORDER BY 1').replaceAll('\t', ':').replaceAll('\n', ',');

// S0~S2: seller·SKU·location 재고 시딩 → 분할 checkout(RESERVED) → 실제 Sandbox 승인·capture → PAID. stopAfterReserve 면 RESERVED 에서 멈춘다.
// flow.mjs(출고 전 취소)와 flow-return.mjs(출고 이후 반품)가 같은 시작점을 쓴다. sku 로 SKU 를 구분한다.
export async function placePaidSplitOrder(session, { sku = undefined, mark, stopAfterReserve = false, index = 0 }) {
  const { api, account, setupCatalog, createCheckout, approve, paypalDirect } = session;
  // 1) seller·SKU 와 location 재고. 모놀리스 재고는 location 예약 모드에서 쓰이지 않는다.
  // 같은 세션에서 주문을 여러 번 만들면(crash-flow.mjs) 계정 이메일이 겹치지 않도록 index 로 구분한다.
  const catalog = await setupCatalog(index === 0 ? null : `${RUN}-seller-${index}@example.test`, sku);
  const { sellerId, skuId } = catalog;
  const sellerToken = () => catalog.seller.relogin().then((t) => t.accessToken);
  // 앱의 seller 위치 표(inventory_location)에 runtime 의 고정 location ID 를 등록한다. 공개 API 는 위치 ID 를 새로 만들므로
  // (runtime 은 compose 에서 고정 ID 로 뜬다) SplitAllocationCheckoutIntegrationTest 와 같이 SQL 로 맞춘다. 재고와 예약은 runtime HTTP 만 쓴다.
  // location_id 가 PK 라서 같은 스택에서 시나리오를 이어 돌리면(FLOWS) 앞 시나리오가 끝난 위치 행을 이번 seller 로 옮긴다.
  sql(`INSERT INTO inventory_location(location_id, seller_id, location_code, name, priority, active) VALUES
    ('${uuid(LOC.A.id)}', '${uuid(sellerId)}', 'E2E-A', 'A', 0, TRUE), ('${uuid(LOC.B.id)}', '${uuid(sellerId)}', 'E2E-B', 'B', 1, TRUE)
    ON CONFLICT (location_id) DO UPDATE SET seller_id = EXCLUDED.seller_id`);
  await location('PUT', 'A', `/stock/${sellerId}/${encodeURIComponent(skuId)}`, { sellerId, initialCapacity: STOCK_A });
  await location('PUT', 'B', `/stock/${sellerId}/${encodeURIComponent(skuId)}`, { sellerId, initialCapacity: STOCK_B });
  const initial = { A: await stock('A', sellerId, skuId), B: await stock('B', sellerId, skuId) };
  check('S0', `재고 시딩 A=${STOCK_A} B=${STOCK_B}`, [STOCK_A, STOCK_B], [initial.A.available, initial.B.available]);
  check('S0', '시딩 직후 reserved/claimed 0', [0, 0, 0, 0], [initial.A.reserved, initial.A.claimed, initial.B.reserved, initial.B.claimed]);

  // 2) 분할 checkout: 어느 location 도 혼자 BUY_QTY 를 채우지 못한다.
  const buyer = await account('buyer', index);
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

  // crash-flow.mjs(EXP-186)는 결제 단계의 중간(capture 응답 전)에서 앱을 죽여야 하므로 RESERVED 까지만 만들고 돌려준다.
  if (stopAfterReserve) return { catalog, buyer, sellerId, skuId, sellerToken, initial, afterReserve, checkoutId, orderId, orderItemId };

  // 3) 실제 Sandbox 승인과 capture
  mark('payment');
  const submit = await api('POST', `/api/checkouts/${checkoutId}/payment`, { token: buyer.accessToken });
  const approvalUrl = submit.json?.paymentApprovalUrl;
  check('S2', '결제 제출이 승인 URL 을 반환', [200, true], [submit.status, Boolean(approvalUrl)]);
  if (!approvalUrl) throw new Error(`승인 URL 없음: status=${submit.status}, paymentState=${submit.json?.paymentState}\n${appLogDigest()}`);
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

  return { catalog, buyer, sellerId, skuId, sellerToken, initial, afterReserve, afterCapture, checkoutId, orderId, orderItemId,
    providerOrderId, providerCaptureId, capturedMinor, ledgerAfterCapture };
}

// ---------- 공용 시나리오 도구(flow-location-stop-release.mjs, flow-location-partition.mjs) ----------
/** 앱 DB transaction 나이를 0.5초 간격으로 표집한다. 원격 호출이 앱 transaction 을 붙잡으면 최댓값이 커진다. */
export function startTxSampler(longTxMs = Number(process.env.LONG_TX_MS || 1500)) {
  const txSamples = { count: 0, maxAgeMs: 0, overThreshold: 0 };
  const sampler = spawn('docker', ['exec', '-i', APP_PG, 'psql', '-q', '-U', 'atlas', '-d', 'atlas', '-At', '-F', '|'], { stdio: ['pipe', 'pipe', 'ignore'] });
  sampler.stdout.setEncoding('utf8');
  let buffer = '';
  sampler.stdout.on('data', (chunk) => {
    buffer += chunk;
    const lines = buffer.split('\n');
    buffer = lines.pop();
    for (const line of lines) {
      if (!/^\d+(\.\d+)?$/.test(line.trim())) continue;
      const ms = Math.round(Number(line) * 1000);
      txSamples.count += 1;
      txSamples.maxAgeMs = Math.max(txSamples.maxAgeMs, ms);
      if (ms >= longTxMs) txSamples.overThreshold += 1;
    }
  });
  sampler.stdin.write(`SELECT coalesce(max(extract(epoch FROM now() - xact_start)), 0)::numeric(10,3)
  FROM pg_stat_activity WHERE datname = 'atlas' AND backend_type = 'client backend' AND pid <> pg_backend_pid()
  AND xact_start IS NOT NULL AND application_name <> 'psql';
\\watch 0.5
`);
  return { txSamples, longTxMs, stop: () => sampler.kill('SIGTERM') };
}

/** checkout_payment_process 행. 행이 없으면 null. */
export const processRow = (checkoutId) => {
  const row = sql(`SELECT outcome, status, required_steps, completed_steps, attempts, coalesce(last_error_code, '') FROM checkout_payment_process WHERE checkout_id = '${uuid(checkoutId)}'`);
  if (!row) return null;
  const [outcome, status, required, completed, attempts, lastError] = row.split('\t');
  return { outcome, status, required: num(required), completed: num(completed), attempts: num(attempts), lastError };
};
export const checkoutState = (checkoutId) => sql(`SELECT state FROM buyer_checkout WHERE checkout_id = '${uuid(checkoutId)}'`);
export const orderState = (orderId) => sql(`SELECT state FROM purchase_order WHERE order_id = '${uuid(orderId)}'`);
// 같은 스택의 앞 시나리오가 남긴 CLAIMED 행과 섞이지 않도록 이 주문의 reservation 만 본다.
export const locationReservations = (key, orderId) => locSql(key, `SELECT status, count(*) FROM inventory_reservation WHERE order_id = '${uuid(orderId)}' GROUP BY 1 ORDER BY 1`).replaceAll('\t', ':').replaceAll('\n', ',');
export const locationReservationCount = (key, orderId) => num(locSql(key, `SELECT count(*) FROM inventory_reservation WHERE order_id = '${uuid(orderId)}'`));

/** seller·SKU·location 재고 시딩 → 분할 checkout(RESERVED). 결제는 시작하지 않는다. tag 는 계정 이메일 접두사다. */
export async function seedSplitCheckout(session, tag, index) {
  const { account, setupCatalog, createCheckout } = session;
  const catalog = await setupCatalog(`${RUN}-${tag}-seller-${index}@example.test`, `${RUN}-${tag}-sku-${index}`);
  const { sellerId, skuId } = catalog;
  sql(`INSERT INTO inventory_location(location_id, seller_id, location_code, name, priority, active) VALUES
    ('${uuid(LOC.A.id)}', '${uuid(sellerId)}', 'E2E-A', 'A', 0, TRUE), ('${uuid(LOC.B.id)}', '${uuid(sellerId)}', 'E2E-B', 'B', 1, TRUE)
    ON CONFLICT (location_id) DO UPDATE SET seller_id = EXCLUDED.seller_id`);
  await location('PUT', 'A', `/stock/${sellerId}/${encodeURIComponent(skuId)}`, { sellerId, initialCapacity: STOCK_A });
  await location('PUT', 'B', `/stock/${sellerId}/${encodeURIComponent(skuId)}`, { sellerId, initialCapacity: STOCK_B });
  const buyer = await account('buyer', 100 + index, `${RUN}-${tag}-buyer-${index}@example.test`);
  const item = await createCheckout(catalog, buyer, 100 + index, BUY_QTY);
  const checkoutId = item.checkoutId;
  const reserved = await waitFor('reserved', () => sql(`SELECT state FROM buyer_checkout WHERE checkout_id = '${checkoutId}'`), (s) => s === 'RESERVED', 40_000);
  const orderId = sql(`SELECT order_id FROM purchase_order WHERE checkout_id = '${checkoutId}'`).split('\n').filter(Boolean)[0];
  return { catalog, sellerId, skuId, buyer, checkoutId, orderId, reserved };
}
