// saga crash 복구 실스택 검증(EXP-186): 실제 PayPal Sandbox + 실제 location runtime 2개 위에서 앱 JVM 을 kill -9 하고 재기동한다.
//
// 전제(run-local.sh, CRASH_FLOW=1): Toxiproxy 가 PayPal capture 호출(paypal-capture)과 location A 호출(location-a)을 중계한다.
// 응답을 붙잡는 toxic 으로 "상대는 처리했고 앱은 응답을 저장하기 전"을 만든 뒤 PID 를 kill -9 한다.
// - K1: capture 요청이 PayPal 에 도달해 capture 가 만들어졌지만 응답이 앱에 닿기 전에 죽는다(돈이 이미 움직임).
// - K2a: 환불이 끝나고 location A 가 restock 을 적용했지만 응답이 앱에 닿기 전에 죽는다.
// - K2b: 환불이 끝나고 restock 의도는 저장됐지만 location A 에 요청이 닿기 전에 죽는다.
// 재기동한 앱의 복구 worker 가 같은 request ID·restock key 로 수렴시키는지, 이중 capture·환불·restock 이 0인지 확인한다.
// 자격 증명·토큰·승인 URL·PayPal 식별자는 출력하거나 결과 파일에 남기지 않는다.
import { spawn, execFileSync } from 'node:child_process';
import net from 'node:net';
import { openSync, writeFileSync, mkdirSync } from 'node:fs';
import {
  sleep, ROOT, BASE, PRIVATE, LOC, EXPECT_A, EXPECT_B, BUY_QTY, UNIT_PRICE_WON, RUN, SETTLE_WAIT_MS, RESULTS_DIR,
  capture, appLogDigest, createSession, uuid, sql, checks, check, stock, waitFor, log,
  workflowState, refundRows, restockRows, locationRestockLedger, ledger, placePaidSplitOrder, refundOperations,
} from './stack.mjs';


// PayPal capture용 TLS passthrough relay. 평소에는 모든 바이트를 그대로 흘려보낸다(K2 의 정상 결제 capture 도 이 relay 를 지난다).
// K1 이 hold() 를 부른 뒤에 열린 연결만, handshake 와 요청은 그대로 흘려보내 capture 가 실제로 만들어지게 하고
// 그 뒤 서버→클라이언트 바이트를 붙잡아 "PayPal은 처리했고 앱은 응답을 저장하기 전"을 만든다.
// 연결별로 센다. 이전 구현은 바이트 수와 holding 이 전역이라 hold() 를 부르지 않은 정상 capture 응답까지 붙잡아
// 결제가 UNKNOWN 으로 끝났다(2026-12-10 실행: K2a 의 S2 가 PAYMENT_UNKNOWN).
function startCaptureRelay(port) {
  const state = { armed: false, buffered: [], conns: new Set() };
  const server = net.createServer((client) => {
    const upstream = net.connect(443, 'api-m.sandbox.paypal.com');
    // 새 연결은 handshake 바이트(약 600)를 지나 요청이 가야 하므로 1500 바이트 뒤부터, 무장 전에 열린(재사용) 연결은 요청 첫 바이트부터 센다.
    const conn = { client, upstream, armed: state.armed, threshold: 1500, clientBytes: 0, holding: false };
    state.conns.add(conn);
    client.on('data', (chunk) => { conn.clientBytes += chunk.length; upstream.write(chunk); });
    upstream.on('data', (chunk) => {
      // handshake 응답은 그대로 흘려보낸다. 무장한 연결에서 클라이언트가 요청을 보낸 뒤의 응답만 붙잡는다.
      if (conn.armed && !conn.holding && conn.clientBytes > conn.threshold) { conn.holding = true; }
      if (conn.holding) { state.buffered.push({ client, chunk }); return; }
      client.write(chunk);
    });
    const close = () => { client.destroy(); upstream.destroy(); state.conns.delete(conn); };
    client.on('error', close); upstream.on('error', close);
    client.on('close', () => { upstream.destroy(); state.conns.delete(conn); });
    upstream.on('close', () => { client.destroy(); state.conns.delete(conn); });
  });
  server.listen(port, '127.0.0.1');
  return {
    hold() {
      state.armed = true; state.buffered = [];
      for (const conn of state.conns) { conn.armed = true; conn.threshold = 0; conn.clientBytes = 0; }
    },
    release() {
      state.armed = false;
      for (const conn of state.conns) conn.holding = false;
      for (const { client, chunk } of state.buffered) { try { client.write(chunk); } catch { /* 이미 닫힌 연결 */ } }
      state.buffered = [];
    },
    close() { for (const { client, upstream } of state.conns) { client.destroy(); upstream.destroy(); } server.close(); },
  };
}

// OBS_EXTRA=1: 앱 로그(Loki)와 복구 worker trace(Jaeger) 캡처. 실패해도 검증 결과에 영향이 없다.
const obs = process.env.OBS_EXTRA === '1' ? await import('./obs-extra.mjs') : null;
const TOXI = process.env.TOXI_API_URL;
const CAPTURE_RELAY = startCaptureRelay(Number(process.env.CAPTURE_RELAY_PORT || 19484));
let appPid = Number(process.env.APP_PID);
if (!TOXI || !appPid) throw new Error('TOXI_API_URL 과 APP_PID 가 필요하다(run-local.sh CRASH_FLOW=1)');
const HOLD_MS = 90_000;
const CONVERGE_MS = 240_000;

const session = createSession('EXP-186 saga crash recovery');
const { api, paypalDirect, closeBrowser } = session;
const timeline = [];
const mark = (name) => timeline.push({ name, atMs: Date.now() });
let restarts = 0;

async function toxi(method, path, body) {
  const res = await fetch(`${TOXI}${path}`, { method, headers: { 'Content-Type': 'application/json' }, body: body ? JSON.stringify(body) : undefined });
  if (!res.ok && !(method === 'DELETE' && res.status === 404)) throw new Error(`toxiproxy ${method} ${path}: ${res.status}`);
}
// PayPal capture는 TLS라 latency toxic(90s)를 downstream에 걸면 handshake 자체가 끝나지 않아 요청이 도착하지 않는다.
// 대역폭 toxic은 handshake를 몇 초에 통과시키고 응답만 아주 느리게 흘려, capture는 만들어지고 앱은 제한 시간 안에 못 받는다.
const hold = (proxy, stream, kind = 'latency') => toxi('POST', `/proxies/${proxy}/toxics`,
  { name: `hold-${stream}`, type: kind, stream, toxicity: 1,
    attributes: kind === 'bandwidth' ? { rate: 1 } : { latency: HOLD_MS, jitter: 0 } });
const release = (proxy, stream) => toxi('DELETE', `/proxies/${proxy}/toxics/hold-${stream}`);

async function healthy(timeoutMs) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try { if ((await fetch(`${BASE}/actuator/health`, { signal: AbortSignal.timeout(2000) })).ok) return true; } catch { /* 아직 기동 중 */ }
    await sleep(500);
  }
  return false;
}

/** kill -9 로 즉사시키고 같은 환경으로 다시 띄운다. 재기동한 PID 는 run-local.sh 의 정리가 읽는 파일에 적는다. */
async function killAndRestart(label) {
  const killedAtMs = Date.now();
  // start-app.sh 가 exec 으로 JVM 이 되므로 보통 같은 PID다. PID가 사라졌으면 jar로 다시 찾는다.
  const alive = (pid) => { try { process.kill(pid, 0); return true; } catch { return false; } };
  if (!alive(appPid)) {
    try { appPid = Number(execFileSync('pgrep', ['-f', 'atlas-application.jar'], { encoding: 'utf8' }).trim().split('\n')[0]); } catch { /* 아래 kill이 실패하면 그대로 알린다 */ }
  }
  process.kill(appPid, 'SIGKILL');
  for (let i = 0; i < 40; i += 1) { try { process.kill(appPid, 0); await sleep(250); } catch { break; } }
  log('KILL -9', label);
  restarts += 1;
  const out = openSync(`${PRIVATE}/application-restart-${restarts}.log`, 'a', 0o600);
  const child = spawn('bash', [`${ROOT}load-tests/paypal-real-fault/start-app.sh`], { env: process.env, stdio: ['ignore', out, out], detached: true });
  child.unref();
  appPid = child.pid;
  writeFileSync(`${PRIVATE}/app.pid`, String(appPid), { mode: 0o600 });
  const restartedAtMs = Date.now();
  const up = await healthy(180_000);
  if (!up) throw new Error('재기동한 ATLAS 가 180초 안에 healthy 가 되지 않았다');
  const healthyAtMs = Date.now();
  annotate(label, killedAtMs, healthyAtMs);
  return { killedAtMs, restartedAtMs, healthyAtMs };
}

function annotate(text, from, to) {
  if (process.env.EVIDENCE !== '1') return;
  try {
    execFileSync('bash', [`${ROOT}load-tests/evidence/annotate.sh`, 'fault', String(from), String(to), text],
      { env: { ...process.env }, stdio: ['ignore', 'ignore', 'inherit'] });
  } catch { /* 주석 실패가 검증을 막지 않는다 */ }
}

const checkoutState = (checkoutId) => sql(`SELECT state FROM buyer_checkout WHERE checkout_id = '${uuid(checkoutId)}'`);
const attemptRow = (checkoutId) => sql(`SELECT state, coalesce(provider_order_id, ''), coalesce(provider_capture_id, ''), provider_amount_minor
  FROM payment_attempt WHERE checkout_id = '${uuid(checkoutId)}'`).split('\t');
const jobStatuses = (checkoutId) => sql(`SELECT coalesce(string_agg(DISTINCT j.work_stage || '/' || j.status, ','), '') FROM payment_recovery_job j
  LEFT JOIN payment_attempt a ON a.attempt_id = j.payment_attempt_id
  LEFT JOIN payment_refund_operation o ON o.refund_operation_id = j.payment_refund_operation_id
  LEFT JOIN payment_attempt r ON r.attempt_id = o.attempt_id
  WHERE a.checkout_id = '${uuid(checkoutId)}' OR r.checkout_id = '${uuid(checkoutId)}'`);
const abandonedClaims = (checkoutId) => Number(sql(`SELECT coalesce(sum(j.abandoned_claim_count), 0) FROM payment_recovery_job j
  JOIN payment_attempt a ON a.attempt_id = j.payment_attempt_id WHERE a.checkout_id = '${uuid(checkoutId)}'`));
const leasesHeld = (checkoutId) => Number(sql(`SELECT
    (SELECT count(*) FROM payment_attempt WHERE checkout_id = '${uuid(checkoutId)}' AND provider_call_claim_until > now())
  + (SELECT count(*) FROM buyer_checkout WHERE checkout_id = '${uuid(checkoutId)}' AND finalizer_lease_until > now())
  + (SELECT count(*) FROM payment_recovery_job j JOIN payment_attempt a ON a.attempt_id = j.payment_attempt_id
       WHERE a.checkout_id = '${uuid(checkoutId)}' AND j.lease_until > now())`));

const PROM = process.env.PROM_URL || 'http://127.0.0.1:19990';

/**
 * 질의가 from~to 사이에 시계열을 돌려주고 값이 실제로 변할 때만 캡처한다. 0건(No data)이거나 값이 한 번도 변하지 않는 평평한 선이면
 * 캡처하지 않고 로그만 남긴다. 변하지 않는 선은 복구가 일어났다는 증거가 못 된다.
 */
async function captureIfHasData(label, panels, expr, fromMs, toMs) {
  const url = `${PROM}/api/v1/query_range?query=${encodeURIComponent(expr)}&start=${fromMs / 1000}&end=${toMs / 1000}&step=2`;
  const body = await (await fetch(url)).json();
  const series = (body?.data?.result ?? []).map((s) => (s.values ?? []).map(([, v]) => Number(v)).filter((v) => Number.isFinite(v)));
  const nonEmpty = series.filter((values) => values.length > 0);
  if (nonEmpty.length === 0) { log('SKIP capture (no data)', label, expr); return false; }
  if (!nonEmpty.some((values) => Math.max(...values) !== Math.min(...values))) { log('SKIP capture (flat)', label, expr); return false; }
  capture(label, panels, fromMs, { to: toMs, height: 720 });
  log('capture', label, 'series', nonEmpty.length, 'samples', nonEmpty[0].length);
  return true;
}

/** EVIDENCE=1 일 때 캡처 패널이 의존하는 지표 이름이 Prometheus 에 실제로 있는지 시나리오 전에 확인해 로그로 남긴다. */
async function preflightMetrics() {
  if (process.env.EVIDENCE !== '1') return;
  const names = ['atlas_crash_recovery_jobs_jobs', 'atlas_crash_leases_held_leases', 'atlas_crash_restock_intents_intents',
    'atlas_crash_checkouts_open_checkouts'];
  const deadline = Date.now() + 60_000;
  for (const name of names) {
    let count = 0;
    while (Date.now() < deadline) {
      try { count = (await (await fetch(`${PROM}/api/v1/query?query=${encodeURIComponent(name)}`)).json())?.data?.result?.length ?? 0; } catch { count = 0; }
      if (count > 0) break;
      await sleep(2000);
    }
    log('preflight', name, 'series', count);
  }
  try {
    const all = (await (await fetch(`${PROM}/api/v1/label/__name__/values`)).json())?.data ?? [];
    log('preflight atlas_crash* names:', all.filter((n) => n.startsWith('atlas_crash')).join(','));
  } catch { /* 진단 로그만 */ }
}

async function providerCaptures(providerOrderId) {
  const order = await paypalDirect(`/v2/checkout/orders/${encodeURIComponent(providerOrderId)}`);
  const payments = order.purchase_units?.[0]?.payments ?? {};
  const captures = (payments.captures ?? []).filter((c) => c.status === 'COMPLETED' || c.status === 'PARTIALLY_REFUNDED' || c.status === 'REFUNDED');
  return { count: captures.length, minor: captures.reduce((s, c) => s + Math.round(Number(c.amount.value) * 100), 0),
    authorizations: (payments.authorizations ?? []).map((a) => a.status), refunds: (payments.refunds ?? []).filter((r) => r.status === 'COMPLETED') };
}

// ------------------------------------------------------------------------------------------------
// K1: capture 응답 유실 중 kill -9
// ------------------------------------------------------------------------------------------------
async function k1() {
  const scenarioStartMs = Date.now();
  mark('k1-start');
  const placed = await placePaidSplitOrder(session, { mark, stopAfterReserve: true, sku: `${RUN}-k1`, index: 1 });
  const { checkoutId, orderId, buyer, sellerId, skuId } = placed;
  const submit = await api('POST', `/api/checkouts/${checkoutId}/payment`, { token: buyer.accessToken });
  const approvalUrl = submit.json?.paymentApprovalUrl;
  check('K1.0', '결제 제출이 승인 URL 을 반환', [200, true], [submit.status, Boolean(approvalUrl)]);
  // 승인 URL 이 없으면(PayPal create-order 가 UNKNOWN 으로 끝난 경우 등) 응답의 상태 필드만 남기고 이 시나리오를 멈춘다.
  // 승인 URL·토큰 같은 값은 남기지 않는다.
  if (!approvalUrl) throw new Error(`K1 승인 URL 없음: status=${submit.status}, state=${submit.json?.state}, paymentState=${submit.json?.paymentState}, keys=${Object.keys(submit.json ?? {}).join(',')}\n${appLogDigest()}`);
  const returnPath = await session.approve(approvalUrl);
  CAPTURE_RELAY.hold();
  mark('k1-capture-held');
  const returning = api('GET', returnPath, { timeoutMs: HOLD_MS + 30_000 }); // 앱이 capture 응답을 기다리며 묶인다. 기다리지 않는다.
  returning.catch(() => {});
  const providerOrderId = await waitFor('provider-order', async () => attemptRow(checkoutId)[1], (v) => Boolean(v), 30_000);
  const truthAtKill = await waitFor('capture-at-paypal', () => providerCaptures(providerOrderId), (t) => t.count === 1, 60_000);
  const rowAtKill = attemptRow(checkoutId);
  mark('k1-capture-created');
  check('K1.1', 'kill 직전: PayPal 에는 capture 1건이 이미 있다', 1, truthAtKill.count);
  check('K1.1', 'kill 직전: 앱 DB 는 capture 응답을 저장하기 전(CAPTURE_PENDING, capture id 없음)', ['CAPTURE_PENDING', ''], [rowAtKill[0], rowAtKill[2]]);
  check('K1.1', 'kill 직전: checkout 은 PAID 가 아니다', true, checkoutState(checkoutId) !== 'PAID');
  const stockBefore = { A: await stock('A', sellerId, skuId), B: await stock('B', sellerId, skuId) };
  check('K1.1', 'kill 직전: 두 location 은 claim 이 끝나 있다(capture 전 claim)', [EXPECT_A, EXPECT_B], [stockBefore.A.claimed, stockBefore.B.claimed]);

  mark('k1-kill');
  const times = await killAndRestart('K1 capture 응답 유실 중 kill -9');
  CAPTURE_RELAY.release();
  mark('k1-restarted');
  const state = await waitFor('k1-converged', async () => ({ checkout: checkoutState(checkoutId), attempt: attemptRow(checkoutId)[0], jobs: jobStatuses(checkoutId) }),
    (s) => s.checkout === 'PAID' && s.jobs === 'APPLY/COMPLETED', CONVERGE_MS);
  const convergedAtMs = Date.now();
  mark('k1-converged');
  check('K1.2', '재기동 뒤 복구 worker 가 checkout 을 PAID 로 수렴시킨다', ['PAID', 'CAPTURED', 'APPLY/COMPLETED'], [state.checkout, state.attempt, state.jobs]);
  const rowAfter = attemptRow(checkoutId);
  const truthAfter = await providerCaptures(providerOrderId);
  check('K1.2', 'PayPal capture 는 여전히 1건(이중 capture 0)', 1, truthAfter.count);
  check('K1.2', 'PayPal capture 금액 = 앱이 저장한 금액', Number(rowAfter[3]), truthAfter.minor);
  check('K1.2', '저장된 capture id 가 있다(응답 유실 뒤 같은 요청 ID 로 같은 capture 를 되찾음)', true, Boolean(rowAfter[2]));
  check('K1.2', 'PayPal authorization 은 CAPTURED 1건, void 0', ['CAPTURED'], truthAfter.authorizations);
  const settled = await waitFor('k1-ledger', async () => ledger(checkoutId, orderId), (l) => l.capture > 0, SETTLE_WAIT_MS);
  check('K1.2', '정산 capture gross = checkout 총액(1회만 기록)', BUY_QTY * UNIT_PRICE_WON, settled.capture);
  check('K1.2', '정산 journal 차대 균형', 0, settled.unbalanced);
  check('K1.2', 'workflow CLAIMED', 'CLAIMED', workflowState(orderId));
  const stockAfter = { A: await stock('A', sellerId, skuId), B: await stock('B', sellerId, skuId) };
  check('K1.2', 'location 재고 보존: claimed=할당, reserved 0, initial=available+reserved+claimed', [EXPECT_A, EXPECT_B, 0, 0, true, true],
    [stockAfter.A.claimed, stockAfter.B.claimed, stockAfter.A.reserved, stockAfter.B.reserved,
      stockAfter.A.initial === stockAfter.A.available + stockAfter.A.reserved + stockAfter.A.claimed,
      stockAfter.B.initial === stockAfter.B.available + stockAfter.B.reserved + stockAfter.B.claimed]);
  check('K1.2', '수렴한 뒤 lease 가 남지 않는다', 0, leasesHeld(checkoutId));
  const abandoned = abandonedClaims(checkoutId);
  log('K1 시간: kill→healthy', times.healthyAtMs - times.killedAtMs, 'ms, healthy→수렴', convergedAtMs - times.healthyAtMs, 'ms, abandoned claim', abandoned);
  await sleep(4000);
  // 패널은 사전에 Prometheus 질의로 시계열이 있는지 확인하고, 없으면 캡처하지 않는다(No data 이미지를 증거로 남기지 않는다).
  // 앱 JVM 이 죽어도 끊기지 않는 DB 직접 집계(postgres-exporter 의 `<질의 이름>_<컬럼 이름>` 지표)만 캡처한다.
  await captureIfHasData('k1-jobs', [[10, 'db-recovery-jobs']],
    'sum by (status) (atlas_crash_recovery_jobs_jobs)', times.killedAtMs - 20_000, Date.now());
  await captureIfHasData('k1-leases', [[11, 'db-leases']],
    'sum by (holder) (atlas_crash_leases_held_leases)', times.killedAtMs - 20_000, Date.now());
  return { scenarioStartMs, ...times, convergedAtMs, abandonedClaims: abandoned, capturedMinor: truthAfter.minor };
}

// ------------------------------------------------------------------------------------------------
// K2: 환불 뒤 restock 경계에서 kill -9 (a: location 이 적용한 뒤 응답 유실, b: location 에 닿기 전)
// ------------------------------------------------------------------------------------------------
async function k2(variant) {
  const applied = variant === 'a';
  const scenarioStartMs = Date.now();
  mark(`k2${variant}-start`);
  const placed = await placePaidSplitOrder(session, { mark, sku: `${RUN}-k2${variant}`, index: applied ? 2 : 3 });
  const { checkoutId, orderId, orderItemId, sellerId, skuId, sellerToken, initial, afterCapture } = placed;
  const tok = await sellerToken();
  const ledgerBefore = [locationRestockLedger('A'), locationRestockLedger('B')];
  const stream = applied ? 'downstream' : 'upstream';
  await hold('location-a', stream);
  mark(`k2${variant}-hold`);
  const body = [{ orderItemId, quantity: EXPECT_A, fulfillmentLocationId: LOC.A.id }];
  const cancelling = api('POST', `/api/sellers/${sellerId}/orders/${orderId}/cancellations`,
    { token: tok, headers: { 'Idempotency-Key': `${RUN}-k2${variant}` }, body: { items: body }, timeoutMs: HOLD_MS + 30_000 });
  cancelling.catch(() => {});
  // 환불은 PayPal 에서 끝나고 주문 쪽에 반영되어 restock 의도가 PENDING 으로 남은 시점을 기다린다.
  const atHold = await waitFor('refund-applied', async () => ({ refunds: refundRows(orderId), restock: restockRows(orderId) }),
    (s) => s.refunds.length === 1 && s.refunds[0].paymentStatus === 'COMPLETED' && s.restock.length === 1, 90_000);
  const ledgerAtKill = applied
    ? await waitFor('location-applied', async () => locationRestockLedger('A'), (v) => v >= ledgerBefore[0] + EXPECT_A, 60_000)
    : locationRestockLedger('A');
  check(`K2${variant}.1`, 'kill 직전: 환불 COMPLETED, 주문 쪽 restock 의도 1건이 아직 COMPLETED 가 아니다', ['COMPLETED', 1, true],
    [atHold.refunds[0]?.paymentStatus, atHold.restock.length, atHold.restock.every((r) => r.state !== 'COMPLETED')]);
  check(`K2${variant}.1`, applied ? 'kill 직전: location A 는 restock 을 이미 적용(ledger +할당량)' : 'kill 직전: location A 에는 restock 이 닿지 않았다(ledger 불변)',
    applied ? ledgerBefore[0] + EXPECT_A : ledgerBefore[0], ledgerAtKill);
  mark(`k2${variant}-kill`);
  const times = await killAndRestart(`K2${variant} restock ${applied ? '응답 유실' : '요청 미도달'} 중 kill -9`);
  await release('location-a', stream);
  mark(`k2${variant}-restarted`);
  const state = await waitFor(`k2${variant}-converged`, async () => ({ restock: restockRows(orderId), ledger: locationRestockLedger('A'), jobs: jobStatuses(checkoutId) }),
    (s) => s.restock.length === 1 && s.restock.every((r) => r.state === 'COMPLETED') && s.ledger >= ledgerBefore[0] + EXPECT_A, CONVERGE_MS);
  const convergedAtMs = Date.now();
  mark(`k2${variant}-converged`);
  await sleep(5000); // 늦게 도착하는 요청이 이중 restock 을 만들지 않는지 한 번 더 본다.
  const afterA = await stock('A', sellerId, skuId);
  const afterB = await stock('B', sellerId, skuId);
  check(`K2${variant}.2`, '재기동 뒤 restock 의도가 COMPLETED 로 수렴', [{ location: 'A', state: 'COMPLETED', quantity: EXPECT_A, keys: 1 }], state.restock);
  check(`K2${variant}.2`, 'location A restock ledger 는 정확히 할당량 1회분(이중 restock 0)', ledgerBefore[0] + EXPECT_A, locationRestockLedger('A'));
  check(`K2${variant}.2`, 'location B 는 영향 없음', [ledgerBefore[1], afterCapture.B], [locationRestockLedger('B'), afterB]);
  check(`K2${variant}.2`, 'location A 재고가 초기값으로 복원(available=초기, claimed 0)', [initial.A.available, 0], [afterA.available, afterA.claimed]);
  const [opCount, opCompleted, , opMinor] = refundOperations(checkoutId);
  check(`K2${variant}.2`, 'PayPal 환불은 1건만 만들어졌고 합계가 저장 합계와 같다', [1, 1], [opCount, opCompleted]);
  const truth = await providerCaptures(attemptRow(checkoutId)[1]);
  check(`K2${variant}.2`, 'PayPal COMPLETED refund 1건(중복 환불 0), 금액 = 저장 금액', [1, opMinor], [truth.refunds.length, truth.refunds.reduce((s, r) => s + Math.round(Number(r.amount.value) * 100), 0)]);
  const settled = await waitFor(`k2${variant}-ledger`, async () => ledger(checkoutId, orderId), (l) => l.refundJournals === 1, SETTLE_WAIT_MS);
  check(`K2${variant}.2`, '정산: capture − refund = 남은 판매 KRW, refund journal 1건, 불균형 0',
    [BUY_QTY * UNIT_PRICE_WON - EXPECT_A * UNIT_PRICE_WON, 1, 0], [settled.capture - settled.refund, settled.refundJournals, settled.unbalanced]);
  check(`K2${variant}.2`, '수렴한 뒤 lease 가 남지 않는다', 0, leasesHeld(checkoutId));
  log(`K2${variant} 시간: kill→healthy`, times.healthyAtMs - times.killedAtMs, 'ms, healthy→수렴', convergedAtMs - times.healthyAtMs, 'ms');
  await captureIfHasData(`k2${variant}-restock`, [[12, 'db-restock-intents']],
    'sum by (state) (atlas_crash_restock_intents_intents)', times.killedAtMs - 20_000, Date.now());
  await captureIfHasData(`k2${variant}-jobs`, [[10, 'db-recovery-jobs']],
    'sum by (status) (atlas_crash_recovery_jobs_jobs)', times.killedAtMs - 20_000, Date.now());
  if (obs) {
    await obs.pushAppLogs();
    await obs.captureLogs(`k2${variant}-logs`, times.killedAtMs - 5_000, Date.now());
    await obs.captureRecoveryTrace(`k2${variant}-restock`, times.healthyAtMs, Date.now(), '/restock');
  }
  return { scenarioStartMs, ...times, convergedAtMs };
}

// ------------------------------------------------------------------------------------------------
let exitCode = 0;
const results = {};
const startedAtMs = Date.now();
try {
  // 한 시나리오가 실패해도 나머지는 계속 돌려 각 증거(kill 시점·수렴 시각)를 따로 얻는다.
  await preflightMetrics();
  const errors = {};
  for (const [name, scenario] of [['k2a', () => k2('a')], ['k2b', () => k2('b')], ['k1', k1]]) {
    try { results[name] = await scenario(); } catch (error) {
      errors[name] = error.message; console.error(`${name} 실패:`, error.message);
      CAPTURE_RELAY.release(); // 실패한 시나리오가 붙잡아 둔 응답이 다음 시나리오에 섞이지 않게 한다.
    }
  }
  if (Object.keys(errors).length) exitCode = 1;
  const failed = checks.filter((c) => !c.pass);
  mkdirSync(RESULTS_DIR, { recursive: true });
  writeFileSync(`${RESULTS_DIR}/summary.json`, JSON.stringify({ run: RUN, startedAtMs, finishedAtMs: Date.now(), timeline, results, errors, checks }, null, 2));
  console.log(`\n${checks.length - failed.length}/${checks.length} checks passed`);
  if (failed.length) { exitCode = 1; for (const f of failed) console.log(`FAIL ${f.step} ${f.claim}: expected=${JSON.stringify(f.expected)} actual=${JSON.stringify(f.actual)}`); }
} catch (error) {
  exitCode = 1;
  console.error('실행 실패:', error.message);
  mkdirSync(RESULTS_DIR, { recursive: true });
  writeFileSync(`${RESULTS_DIR}/summary.json`, JSON.stringify({ run: RUN, error: error.message, timeline, results, checks }, null, 2));
} finally {
  try { mkdirSync(RESULTS_DIR, { recursive: true }); writeFileSync(`${RESULTS_DIR}/app-log-digest.txt`, `${appLogDigest(400)}\n`); writeFileSync(`${RESULTS_DIR}/app-log-all.masked.txt`, `${appLogDigest(100000, { all: true })}\n`); } catch { /* 진단 파일 실패는 결과에 영향 없음 */ }
  CAPTURE_RELAY.close();
  await closeBrowser();
}
process.exit(exitCode);
