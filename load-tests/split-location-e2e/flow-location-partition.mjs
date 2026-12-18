// split-location e2e(EXP-235): 앱과 location B runtime 사이의 네트워크 단절을 Toxiproxy 로 만들어, 정지(연결 거절)와 다르게 동작하는지 잰다.
//
// 앱의 location B 호출만 proxy(location-b)를 거친다. PayPal 은 실제 Sandbox 로 직접 나가고, 시나리오 하네스의 재고 조회는 B 에 직접 붙는다.
// 단절 방식(FAULTS 로 고른다, 쉼표 구분):
//   hang     timeout toxic, timeout=0: 연결은 맺히고 요청 바이트는 B 에 닿지 않으며 응답은 오지 않는다(앱의 읽기 제한 시간이 끊는다)
//   refuse   proxy 를 disable: 접속 거절(EXP-232 의 정지와 같은 종류의 즉시 오류)
//   latency  latency toxic LATENCY_MS: 응답 지연. 앱 읽기 제한(2초)을 넘기는 값
//   slow     latency toxic SLOW_MS: 읽기 제한 안쪽의 지연(실패 없이 느려지는지)
// 시나리오(결함마다 새 seller·SKU·분할 checkout, 결함은 HANG_S 초 유지):
//   C(fault)  구매자 취소 도중 단절 → 단절 해제 → CANCELLED 수렴. PayPal 호출 0건.
//   P(hang)   승인 뒤 return(원격 claim) 도중 단절 → 해제 → PAID 수렴. PayPal capture 정확히 1건.
//   R(hang)   PAID 주문의 B 부분 취소(환불과 B 재입고) 도중 단절 → 해제 → 환불 1건, 재입고 1회.
// 검증: 수렴 상태, location 재고 원복(이중 해제 0), 중복 capture·환불 0, 단절 동안 process 의 attempts·last_error_code 표집,
//       앱 DB transaction 나이 표집(단절이 앱 transaction 을 붙잡는지).
// 시계: 모든 시각은 이 프로세스의 Date.now()(호스트). 비밀·승인 URL·PayPal 식별자는 출력하지 않는다.
import { writeFileSync, mkdirSync } from 'node:fs';
import {
  sleep, LOC, STOCK_A, STOCK_B, BUY_QTY, EXPECT_A, EXPECT_B, RUN, RESULTS_DIR, capture, createSession, uuid, sql, locSql,
  checks, check, checkTrue, stock, waitFor, workflowState, num, allocations, log, restockRows, refundRows, refundOperations,
  locationRestockLedger, ledger, placePaidSplitOrder, startTxSampler, processRow, checkoutState, orderState,
  locationReservations, locationReservationCount, seedSplitCheckout,
} from './stack.mjs';

const HANG_S = Number(process.env.HANG_S || 20);
const LATENCY_MS = Number(process.env.LATENCY_MS || 5000);
const SLOW_MS = Number(process.env.SLOW_MS || 1000);
const FAULTS = (process.env.FAULTS || 'hang,refuse,latency,slow').split(',').map((s) => s.trim()).filter(Boolean);
const PHASES = (process.env.PARTITION_SCENARIOS || 'cancel,pay,refund').split(',').map((s) => s.trim()).filter(Boolean);
const TOXI_API = process.env.TOXI_API_URL;
const PROXY = 'location-b';
if (!TOXI_API) throw new Error('TOXI_API_URL 이 필요하다(run-local.sh PARTITION_FLOW=1)');
for (const f of FAULTS) if (!['hang', 'refuse', 'latency', 'slow'].includes(f)) throw new Error(`알 수 없는 결함: ${f}`);
const session = createSession('EXP-235 network partition');
const { api, paypalDirect, closeBrowser } = session;
const { txSamples, longTxMs, stop: stopSampler } = startTxSampler();
const timeline = {};
const stamp = (name) => { timeline[name] = Date.now(); };
const observations = [];
const observe = (step, what, value) => { observations.push({ step, what, value }); log('OBSERVE', step, what, JSON.stringify(value)); };

// ---------- Toxiproxy ----------
async function toxi(method, path, body) {
  const res = await fetch(`${TOXI_API}${path}`, { method, headers: { 'Content-Type': 'application/json' }, body: body ? JSON.stringify(body) : undefined, signal: AbortSignal.timeout(10_000) });
  if (!res.ok) throw new Error(`toxiproxy ${method} ${path}: HTTP ${res.status}`);
  return res.status === 204 ? null : res.json().catch(() => null);
}
async function applyFault(fault) {
  if (fault === 'refuse') await toxi('POST', `/proxies/${PROXY}`, { enabled: false });
  else if (fault === 'hang') await toxi('POST', `/proxies/${PROXY}/toxics`, { name: 'partition', type: 'timeout', stream: 'upstream', toxicity: 1, attributes: { timeout: 0 } });
  else await toxi('POST', `/proxies/${PROXY}/toxics`, { name: 'partition', type: 'latency', stream: 'downstream', toxicity: 1, attributes: { latency: fault === 'latency' ? LATENCY_MS : SLOW_MS, jitter: 0 } });
}
async function clearFault(fault) {
  if (fault === 'refuse') await toxi('POST', `/proxies/${PROXY}`, { enabled: true });
  else await toxi('DELETE', `/proxies/${PROXY}/toxics/partition`);
}
async function resetProxy() {
  await toxi('POST', `/proxies/${PROXY}`, { enabled: true }).catch(() => {});
  await toxi('DELETE', `/proxies/${PROXY}/toxics/partition`).catch(() => {});
}

/** 단절 구간 동안 2초 간격으로 process 와 checkout 상태를 표집한다. */
async function observeWindow(seconds, sampleFn) {
  const startedAt = Date.now();
  const samples = [];
  while (Date.now() - startedAt < seconds * 1000) {
    samples.push({ s: Math.round((Date.now() - startedAt) / 1000), ...(await sampleFn()) });
    await sleep(2000);
  }
  return samples;
}
const attemptsOf = (samples) => ({ max: Math.max(0, ...samples.map((x) => x.process?.attempts ?? 0)), last: samples.at(-1)?.process?.attempts ?? null,
  errors: [...new Set(samples.map((x) => x.process?.lastError).filter(Boolean))] });
/** workflow 의 location 명령 상태("A:RELEASED,B:RELEASED")와 마지막 오류 코드. */
const commandRows = (orderId) => sql(`SELECT string_agg(CASE fulfillment_location_id WHEN '${LOC.A.id}' THEN 'A' WHEN '${LOC.B.id}' THEN 'B' ELSE 'other' END || ':' || command_state || ':' || coalesce(last_error_code, '-'), ',' ORDER BY fulfillment_location_id)
  FROM order_inventory_location_command c WHERE c.workflow_id = (SELECT workflow_id FROM order_inventory_reservation_workflow WHERE order_id = '${uuid(orderId)}')`);

// ---------- C: 구매자 취소 도중 단절 ----------
async function cancelScenario(fault, index) {
  const tag = `C-${fault}`;
  const t = { fault };
  const s = await seedSplitCheckout(session, `part-${fault}`, index);
  const { sellerId, skuId, checkoutId, orderId, buyer } = s;
  check(tag, 'checkout 분할 예약 후 RESERVED', 'RESERVED', s.reserved);
  check(tag, `workflow 할당 A=${EXPECT_A} B=${EXPECT_B}`, { A: EXPECT_A, B: EXPECT_B, other: 0 }, allocations(orderId));
  const bRowsBefore = locationReservationCount('B', orderId);
  const cancelKey = `${checkoutId}-partition-${fault}`;
  stamp(`${tag}-fault`); t.faultAt = Date.now();
  await applyFault(fault);
  const cancelCall = api('POST', `/api/checkouts/${checkoutId}/cancel`, { token: buyer.accessToken, headers: { 'Idempotency-Key': cancelKey }, timeoutMs: 120_000 });
  const window = await observeWindow(HANG_S, async () => ({ checkout: checkoutState(checkoutId), process: processRow(checkoutId) }));
  await clearFault(fault);
  stamp(`${tag}-clear`); t.clearAt = Date.now();
  const res = await cancelCall;
  t.cancelHttp = { status: res.status, state: res.json?.state ?? null, ms: Math.round(res.ms) };
  t.window = window;
  t.attemptsDuringFault = attemptsOf(window);
  const terminal = new Set(['CANCELLED', 'EXPIRED', 'FAILED']);
  const duringFaultTerminal = window.filter((o) => terminal.has(o.checkout)).map((o) => `${o.s}s:${o.checkout}`);
  t.terminalDuringFault = duringFaultTerminal;
  const converged = await waitFor('converged', () => ({ checkout: checkoutState(checkoutId), process: processRow(checkoutId) }),
    (v) => v.process?.status === 'DONE' && v.checkout === 'CANCELLED', 180_000);
  stamp(`${tag}-converged`); t.convergedAt = Date.now();
  t.clearToConvergedSeconds = (t.convergedAt - t.clearAt) / 1000;
  t.finalProcess = converged.process;
  check(tag, 'fault 해제 뒤 checkout CANCELLED 로 수렴', 'CANCELLED', converged.checkout);
  checkTrue(tag, 'process DONE, 필요 단계를 모두 완료', converged.process?.status === 'DONE' && converged.process.completed === converged.process.required, JSON.stringify(converged.process));
  check(tag, 'order CANCELLED', 'CANCELLED', orderState(orderId));
  check(tag, 'workflow CANCELLED', 'CANCELLED', workflowState(orderId));
  const after = { A: await stock('A', sellerId, skuId), B: await stock('B', sellerId, skuId) };
  check(tag, 'location A 재고 원복', [STOCK_A, 0, 0], [after.A.available, after.A.reserved, after.A.claimed]);
  check(tag, 'location B 재고 원복(단절 뒤에도 이중 해제 없음)', [STOCK_B, 0, 0], [after.B.available, after.B.reserved, after.B.claimed]);
  check(tag, 'location B reservation 행 수 유지, RESERVED/CLAIMED 잔존 0', [true, bRowsBefore, false],
    [bRowsBefore > 0, locationReservationCount('B', orderId), /RESERVED|CLAIMED/.test(locationReservations('B', orderId))]);
  const payment = sql(`SELECT state, coalesce(provider_order_id, ''), coalesce(provider_capture_id, '') FROM payment_attempt WHERE checkout_id = '${uuid(checkoutId)}'`).split('\n').filter(Boolean).map((r) => r.split('\t'));
  checkTrue(tag, 'PayPal 호출 0건(provider 주문·capture ID 없음)', payment.every(([state, orderRef, captureRef]) => state !== 'CAPTURED' && !orderRef && !captureRef), JSON.stringify(payment.map((p) => p[0])));
  check(tag, 'payment_refund_operation 0건, settlement_journal 0건', [0, 0], [
    num(sql(`SELECT count(*) FROM payment_refund_operation o JOIN payment_attempt a ON a.attempt_id = o.attempt_id WHERE a.checkout_id = '${uuid(checkoutId)}'`)),
    num(sql(`SELECT count(*) FROM settlement_journal WHERE checkout_id = '${uuid(checkoutId)}' OR source_order_id = '${uuid(orderId)}'`))]);
  const replay = await api('POST', `/api/checkouts/${checkoutId}/cancel`, { token: buyer.accessToken, headers: { 'Idempotency-Key': cancelKey }, timeoutMs: 60_000 });
  check(tag, '같은 취소 key 재호출은 CANCELLED 를 그대로 반환', [200, 'CANCELLED'], [replay.status, replay.json?.state]);
  const replayStock = { A: await stock('A', sellerId, skuId), B: await stock('B', sellerId, skuId) };
  check(tag, '재호출 뒤 재고 불변', [after.A.available, after.B.available], [replayStock.A.available, replayStock.B.available]);
  t.commandRows = commandRows(orderId);
  observe(tag, '결과', { cancelHttp: t.cancelHttp, attemptsDuringFault: t.attemptsDuringFault, finalAttempts: converged.process?.attempts, finalLastError: converged.process?.lastError || null,
    clearToConvergedSeconds: t.clearToConvergedSeconds, terminalDuringFault: duringFaultTerminal, commandRows: t.commandRows });
  return t;
}

// ---------- P: 승인 뒤 원격 claim 도중 단절 ----------
async function payScenario(index) {
  const tag = 'P-hang';
  const t = { fault: 'hang' };
  const placed = await placePaidSplitOrder(session, { sku: `part-pay-${RUN}`, mark: () => {}, stopAfterReserve: true, index });
  const { sellerId, skuId, buyer, checkoutId, orderId } = placed;
  const submit = await api('POST', `/api/checkouts/${checkoutId}/payment`, { token: buyer.accessToken });
  const approvalUrl = submit.json?.paymentApprovalUrl;
  check(tag, '결제 제출이 승인 URL 을 반환', [200, true], [submit.status, Boolean(approvalUrl)]);
  if (!approvalUrl) throw new Error('승인 URL 없음');
  const returnPath = await session.approve(approvalUrl);
  stamp(`${tag}-approved`);
  stamp(`${tag}-fault`); t.faultAt = Date.now();
  await applyFault('hang');
  const returnCall = api('GET', returnPath, { timeoutMs: 120_000 });
  const window = await observeWindow(HANG_S, async () => ({ checkout: checkoutState(checkoutId), process: processRow(checkoutId),
    attempt: sql(`SELECT state FROM payment_attempt WHERE checkout_id = '${uuid(checkoutId)}'`), workflow: workflowState(orderId) }));
  await clearFault('hang');
  stamp(`${tag}-clear`); t.clearAt = Date.now();
  const ret = await returnCall;
  t.returnHttp = { status: ret.status, state: ret.json?.state ?? null, paymentState: ret.json?.paymentState ?? null, ms: Math.round(ret.ms) };
  t.window = window;
  t.attemptsDuringFault = attemptsOf(window);
  checkTrue(tag, '단절 동안 checkout 이 PAID 가 아님(claim 불확실 → 승인 유지)', window.every((o) => o.checkout !== 'PAID'), JSON.stringify(window.map((o) => `${o.s}s:${o.checkout}/${o.attempt}/${o.workflow}`)));
  const paid = await waitFor('paid', () => checkoutState(checkoutId), (s) => s === 'PAID', 180_000);
  stamp(`${tag}-paid`); t.paidAt = Date.now();
  t.clearToPaidSeconds = (t.paidAt - t.clearAt) / 1000;
  check(tag, '해제 뒤 checkout PAID 로 수렴', 'PAID', paid);
  const attempt = sql(`SELECT state, provider_order_id, provider_amount_minor FROM payment_attempt WHERE checkout_id = '${uuid(checkoutId)}'`).split('\t');
  check(tag, 'payment_attempt CAPTURED', 'CAPTURED', attempt[0]);
  const providerOrder = await paypalDirect(`/v2/checkout/orders/${encodeURIComponent(attempt[1])}`);
  const captures = (providerOrder.purchase_units?.[0]?.payments?.captures ?? []).filter((c) => c.status === 'COMPLETED');
  check(tag, 'PayPal capture COMPLETED 정확히 1건(중복 capture 0)', 1, captures.length);
  check(tag, 'workflow CLAIMED', 'CLAIMED', workflowState(orderId));
  const a = await stock('A', sellerId, skuId);
  const b = await stock('B', sellerId, skuId);
  check(tag, 'location A·B claimed=할당, reserved 0', [EXPECT_A, 0, EXPECT_B, 0], [a.claimed, a.reserved, b.claimed, b.reserved]);
  const l = await waitFor('ledger', async () => ledger(checkoutId, orderId), (x) => x.capture > 0, 60_000);
  check(tag, 'ledger capture 분개 합 = 결제 금액, 불균형 0', [BUY_QTY * 1000, 0], [l.capture, l.unbalanced]);
  t.commandRows = commandRows(orderId);
  observe(tag, '결과', { returnHttp: t.returnHttp, attemptsDuringFault: t.attemptsDuringFault, clearToPaidSeconds: t.clearToPaidSeconds, finalProcess: processRow(checkoutId), commandRows: t.commandRows });
  return t;
}

// ---------- R: PAID 주문의 B 부분 취소(환불 + B 재입고) 도중 단절 ----------
async function refundScenario(index) {
  const tag = 'R-hang';
  const t = { fault: 'hang' };
  const placed = await placePaidSplitOrder(session, { sku: `part-refund-${RUN}`, mark: () => {}, index });
  const { sellerId, skuId, sellerToken, checkoutId, orderId, orderItemId, providerOrderId, afterCapture } = placed;
  const tok = await sellerToken();
  const cancelQty = 1;
  const key = `${RUN}-part-refund`;
  const body = [{ orderItemId, quantity: cancelQty, fulfillmentLocationId: LOC.B.id }];
  const ledgerBefore = locationRestockLedger('B');
  stamp(`${tag}-fault`); t.faultAt = Date.now();
  await applyFault('hang');
  const cancelCall = api('POST', `/api/sellers/${sellerId}/orders/${orderId}/cancellations`, { token: tok, headers: { 'Idempotency-Key': key }, body: { items: body }, timeoutMs: 120_000 });
  const window = await observeWindow(HANG_S, async () => ({ refunds: refundRows(orderId).map((r) => `${r.status}/${r.paymentStatus}`), restock: restockRows(orderId).map((r) => `${r.location}:${r.state}`), ops: refundOperations(checkoutId).slice(0, 2) }));
  await clearFault('hang');
  stamp(`${tag}-clear`); t.clearAt = Date.now();
  const res = await cancelCall;
  t.cancelHttp = { status: res.status, ms: Math.round(res.ms), refundPayment: res.json?.paymentStatus ?? null };
  t.window = window;
  const final = await waitFor('restock', async () => ({ B: await stock('B', sellerId, skuId), restock: restockRows(orderId) }),
    (s) => s.restock.length >= 1 && s.restock.every((r) => r.state === 'COMPLETED'), 180_000);
  stamp(`${tag}-converged`); t.convergedAt = Date.now();
  t.clearToConvergedSeconds = (t.convergedAt - t.clearAt) / 1000;
  const replay = await api('POST', `/api/sellers/${sellerId}/orders/${orderId}/cancellations`, { token: tok, headers: { 'Idempotency-Key': key }, body: { items: body }, timeoutMs: 120_000 });
  check(tag, '취소 요청이 최종적으로 성공(원 요청 또는 같은 key 재호출)', true, res.status === 200 || replay.status === 200);
  check(tag, 'refund 요청 1건', 1, refundRows(orderId).length);
  const [opCount, opCompleted] = refundOperations(checkoutId);
  check(tag, 'payment refund operation 1건 COMPLETED', [1, 1], [opCount, opCompleted]);
  const providerOrderFinal = await paypalDirect(`/v2/checkout/orders/${encodeURIComponent(providerOrderId)}`);
  const providerRefunds = (providerOrderFinal.purchase_units?.[0]?.payments?.refunds ?? []).filter((r) => r.status === 'COMPLETED');
  check(tag, 'PayPal COMPLETED refund 정확히 1건(중복 환불 0)', 1, providerRefunds.length);
  check(tag, 'order restock 키 1건, COMPLETED', [1, 'COMPLETED'], [final.restock.reduce((s, r) => s + r.keys, 0), final.restock[0]?.state]);
  check(tag, 'location B restock ledger 는 취소 수량만큼 1회(이중 재입고 0)', cancelQty, locationRestockLedger('B') - ledgerBefore);
  check(tag, 'location B available 복원 +취소 수량, claimed 감소', [STOCK_B - EXPECT_B + cancelQty, EXPECT_B - cancelQty], [final.B.available, final.B.claimed]);
  await sleep(4000);
  const settled = await stock('B', sellerId, skuId);
  check(tag, '4초 뒤에도 재고 불변(늦은 재입고 0)', [final.B.available, final.B.claimed], [settled.available, settled.claimed]);
  const a = await stock('A', sellerId, skuId);
  check(tag, 'location A 는 B 단절의 영향을 받지 않는다', afterCapture.A, a);
  observe(tag, '결과', { cancelHttp: t.cancelHttp, clearToConvergedSeconds: t.clearToConvergedSeconds, windowLast: window.at(-1), replayStatus: replay.status });
  return t;
}

let exitCode = 0;
const results = { cancel: {}, pay: null, refund: null };
try {
  stamp('start');
  await resetProxy();
  let index = 0;
  if (PHASES.includes('cancel')) {
    for (const fault of FAULTS) { index += 1; results.cancel[fault] = await cancelScenario(fault, index); }
  }
  if (PHASES.includes('pay')) results.pay = await payScenario(++index);
  if (PHASES.includes('refund')) results.refund = await refundScenario(++index);
  capture('partition', [[2, 'location-stock'], [3, 'location-restock']], timeline.start, { to: Date.now() + 1000 });
} catch (error) {
  exitCode = 1;
  console.error('FAIL', error.message);
} finally {
  stopSampler();
  await resetProxy();
  await closeBrowser?.();
  checkTrue('X1', `앱 DB transaction 나이 최댓값이 ${longTxMs}ms 미만(표집, 단절 구간 포함)`, txSamples.count > 0 && txSamples.overThreshold === 0);
  observe('X1', 'transaction 나이 표집', txSamples);
  mkdirSync(RESULTS_DIR, { recursive: true });
  writeFileSync(`${RESULTS_DIR}/summary.json`, JSON.stringify({ params: { HANG_S, LATENCY_MS, SLOW_MS, FAULTS, PHASES }, timeline, results, observations, checks }, null, 1));
  const failed = checks.filter((c) => !c.pass).length;
  console.error(`${checks.length - failed}/${checks.length} checks passed`);
  if (failed) exitCode = 1;
  process.exit(exitCode);
}
