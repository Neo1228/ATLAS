// split-location e2e(EXP-183): 승인 뒤 원격 claim 직전에 location B를 내리고, B가 돌아온 뒤 saga가 수렴하는지 잰다.
//
// 흐름: 분할 checkout(RESERVED) → 실제 PayPal Sandbox 승인 → location B 정지 → 승인 return(원격 claim 실패 경로)
//       → DOWN_S초 뒤 B 시작 → payment recovery가 같은 reservation ID로 재claim → 매입 → PAID.
// 검증: PayPal capture 1건, location 재고 claim = 할당, 중복 capture 0, ledger capture = 결제 금액.
// 시계: 모든 시각은 이 프로세스의 Date.now()(호스트). 비밀·승인 URL·PayPal 식별자는 출력하지 않는다.
import { execFileSync } from 'node:child_process';
import { writeFileSync, mkdirSync } from 'node:fs';
import {
  sleep, LOC, STOCK_A, STOCK_B, BUY_QTY, EXPECT_A, EXPECT_B, RESULTS_DIR, capture, createSession, uuid, sql, checks, check,
  checkTrue, stock, waitFor, workflowState, ledger, num, location, allocations,
} from './stack.mjs';

const DOWN_S = Number(process.env.DOWN_S || 15);
const session = createSession('EXP-183 location outage saga');
const { api, account, setupCatalog, createCheckout, approve, paypalDirect, closeBrowser } = session;
const timeline = {};
const stamp = (name) => { timeline[name] = Date.now(); };

function containerOf(service) {
  const ids = execFileSync('docker', ['ps', '-aq', '--filter', `label=com.docker.compose.service=${service}`], { encoding: 'utf8' })
    .split('\n').filter(Boolean);
  if (ids.length !== 1) throw new Error(`${service} 컨테이너가 정확히 1개여야 한다: ${ids.length}`);
  return ids[0];
}
const containerB = containerOf('inventory-location-b');

let exitCode = 0;
try {
  stamp('setup-start');
  const catalog = await setupCatalog(null, undefined);
  const { sellerId, skuId } = catalog;
  sql(`INSERT INTO inventory_location(location_id, seller_id, location_code, name, priority, active) VALUES
    ('${uuid(LOC.A.id)}', '${uuid(sellerId)}', 'E2E-A', 'A', 0, TRUE), ('${uuid(LOC.B.id)}', '${uuid(sellerId)}', 'E2E-B', 'B', 1, TRUE)
    ON CONFLICT (location_id) DO UPDATE SET seller_id = EXCLUDED.seller_id`);
  await location('PUT', 'A', `/stock/${sellerId}/${encodeURIComponent(skuId)}`, { sellerId, initialCapacity: STOCK_A });
  await location('PUT', 'B', `/stock/${sellerId}/${encodeURIComponent(skuId)}`, { sellerId, initialCapacity: STOCK_B });
  const buyer = await account('buyer', 0);
  stamp('checkout');
  const item = await createCheckout(catalog, buyer, 1, BUY_QTY);
  const checkoutId = item.checkoutId;
  const reserved = await waitFor('reserved', () => sql(`SELECT state FROM buyer_checkout WHERE checkout_id = '${checkoutId}'`), (s) => s === 'RESERVED', 40_000);
  stamp('reserved');
  check('O1', 'checkout 분할 예약 후 RESERVED', 'RESERVED', reserved);
  const orderId = sql(`SELECT order_id FROM purchase_order WHERE checkout_id = '${checkoutId}'`).split('\n').filter(Boolean)[0];
  check('O1', `workflow 할당 A=${EXPECT_A} B=${EXPECT_B}`, { A: EXPECT_A, B: EXPECT_B, other: 0 }, allocations(orderId));

  const submit = await api('POST', `/api/checkouts/${checkoutId}/payment`, { token: buyer.accessToken });
  const approvalUrl = submit.json?.paymentApprovalUrl;
  check('O2', '결제 제출이 승인 URL 을 반환', [200, true], [submit.status, Boolean(approvalUrl)]);
  if (!approvalUrl) throw new Error('승인 URL 없음');
  const returnPath = await approve(approvalUrl);
  stamp('approved');

  // 장애 주입: 승인은 끝났고 원격 claim과 매입이 아직 일어나기 전.
  execFileSync('docker', ['stop', '-t', '0', containerB], { stdio: 'ignore' });
  stamp('b-stopped');
  const startTimer = setTimeout(() => { execFileSync('docker', ['start', containerB], { stdio: 'ignore' }); stamp('b-started'); }, DOWN_S * 1000);
  const ret = await api('GET', returnPath, { timeoutMs: 60_000 });
  stamp('return-done');
  timeline.returnState = `${ret.status}:${ret.json?.state}/${ret.json?.paymentState}`;
  check('O3', 'B 정지 중 승인 return 은 PAID 가 아니다(claim 불확실 → 승인 유지)', true, ret.json?.state !== 'PAID');
  while (!timeline['b-started']) await sleep(200);
  clearTimeout(startTimer);

  const paid = await waitFor('paid', () => sql(`SELECT state FROM buyer_checkout WHERE checkout_id = '${checkoutId}'`), (s) => s === 'PAID', 120_000);
  stamp('paid');
  check('O4', 'B 복귀 뒤 checkout PAID 로 수렴', 'PAID', paid);
  const attempt = sql(`SELECT state, provider_order_id, provider_amount_minor FROM payment_attempt WHERE checkout_id = '${checkoutId}'`).split('\t');
  check('O4', 'payment_attempt CAPTURED', 'CAPTURED', attempt[0]);
  const providerOrder = await paypalDirect(`/v2/checkout/orders/${encodeURIComponent(attempt[1])}`);
  const captures = (providerOrder.purchase_units?.[0]?.payments?.captures ?? []).filter((c) => c.status === 'COMPLETED');
  check('O4', 'PayPal capture COMPLETED 정확히 1건(중복 capture 0)', 1, captures.length);
  check('O4', 'workflow CLAIMED', 'CLAIMED', workflowState(orderId));
  const a = await stock('A', sellerId, skuId);
  const b = await stock('B', sellerId, skuId);
  check('O4', 'location A claimed=할당, reserved 0', [EXPECT_A, 0], [a.claimed, a.reserved]);
  check('O4', 'location B claimed=할당, reserved 0', [EXPECT_B, 0], [b.claimed, b.reserved]);
  const l = await waitFor('ledger', async () => ledger(checkoutId, orderId), (x) => x.capture > 0, 60_000);
  check('O4', 'ledger capture 분개 합 = 결제 금액, 불균형 0', [BUY_QTY * 1000, 0], [l.capture, l.unbalanced]);
  const attempts = sql(`SELECT count(*) FROM order_inventory_location_command WHERE workflow_id = (SELECT workflow_id FROM order_inventory_reservation_workflow WHERE order_id = '${uuid(orderId)}')`);
  timeline.locationCommands = attempts;
  capture('outage', [[2, 'location-stock'], [3, 'location-restock']], timeline.checkout, { to: Date.now() + 1000 });
} catch (error) {
  exitCode = 1;
  console.error('FAIL', error.message);
} finally {
  try { execFileSync('docker', ['start', containerB], { stdio: 'ignore' }); } catch { /* 이미 실행 중 */ }
  await closeBrowser?.();
  mkdirSync(RESULTS_DIR, { recursive: true });
  const derived = {
    downSeconds: DOWN_S,
    killToPaidSeconds: timeline.paid && timeline['b-stopped'] ? (timeline.paid - timeline['b-stopped']) / 1000 : null,
    startToPaidSeconds: timeline.paid && timeline['b-started'] ? (timeline.paid - timeline['b-started']) / 1000 : null,
  };
  writeFileSync(`${RESULTS_DIR}/summary.json`, JSON.stringify({ timeline, derived, checks }, null, 1));
  const failed = checks.filter((c) => !c.pass).length;
  console.error(`${checks.length - failed}/${checks.length} checks passed; ${JSON.stringify(derived)}`);
  if (failed) exitCode = 1;
  process.exit(exitCode);
}
