// split-location e2e(EXP-232): 분리 runtime(JVM + 전용 PostgreSQL)을 checkout 도중 정지하고, 재시작 뒤 해제 경로가 수렴하는지 잰다.
//
// 흐름(시나리오마다 새 seller·SKU·분할 checkout):
//   분할 checkout(RESERVED) → location B 의 JVM 과 DB 를 둘 다 정지 → 해제 트리거 → DOWN_S초 대기
//   → B DB, B JVM 순서로 시작 → process manager 가 REMOTE_RELEASE 를 재시도해 같은 reservation ID 로 수렴.
//   R1: 구매자 취소(outcome CANCELLED).  R2: 만료 sweep(outcome EXPIRED, 만료 시각을 과거로 당긴 픽스처).
// 검증: process DONE(required=completed, REMOTE_RELEASE 비트 포함), checkout 과 order 종결, workflow CANCELLED,
//       location A·B 재고 원복(reserved=claimed=0), PayPal 호출 0건(결제 시도 NOT_STARTED, provider 주문 없음),
//       capture·환불·정산 분개 0건, 같은 취소 key 재호출이 재고를 다시 바꾸지 않음.
// 교차 모듈 transaction: 앱 DB 의 transaction 나이를 0.5초 간격으로 표집해 최댓값을 기록한다(정지 구간 포함 전체).
//   정적 건수는 scripts/coupling-audit.py tx-static 이 정본이고 이 표집은 보조 관측이다.
// 시계: 모든 시각은 이 프로세스의 Date.now()(호스트). 비밀·승인 URL·PayPal 식별자는 출력하지 않는다.
import { execFileSync, spawn } from 'node:child_process';
import { writeFileSync, mkdirSync } from 'node:fs';
import {
  sleep, LOC, STOCK_A, STOCK_B, BUY_QTY, EXPECT_A, EXPECT_B, RESULTS_DIR, APP_PG, RUN, capture, createSession, uuid,
  sql, locSql, checks, check, checkTrue, stock, waitFor, workflowState, num, location, allocations, log,
} from './stack.mjs';

const DOWN_S = Number(process.env.DOWN_S || 20);
const LONG_TX_MS = Number(process.env.LONG_TX_MS || 1500);
const STEP_REMOTE_RELEASE = 64;
const session = createSession('EXP-232 separate runtime stop');
const { api, account, setupCatalog, createCheckout, closeBrowser } = session;
const timeline = {};
const stamp = (name) => { timeline[name] = Date.now(); };

function containerOf(service) {
  const ids = execFileSync('docker', ['ps', '-aq', '--filter', `label=com.docker.compose.service=${service}`], { encoding: 'utf8' })
    .split('\n').filter(Boolean);
  if (ids.length !== 1) throw new Error(`${service} 컨테이너가 정확히 1개여야 한다: ${ids.length}`);
  return ids[0];
}
const jvmB = containerOf('inventory-location-b');
const dbB = containerOf('inventory-postgres-b');
const docker = (...args) => execFileSync('docker', args, { stdio: 'ignore' });

function stopRuntimeB() { docker('stop', '-t', '0', jvmB); docker('stop', '-t', '0', dbB); }
async function startRuntimeB() {
  docker('start', dbB);
  for (let i = 0; i < 60; i++) {
    try { execFileSync('docker', ['exec', dbB, 'pg_isready', '-U', 'atlas_inventory', '-d', LOC.B.db], { stdio: 'ignore' }); break; } catch { await sleep(500); }
  }
  docker('start', jvmB);
  // 토큰 없는 요청이 401 이면 HTTP 서버가 뜬 것이다(run-local.sh 의 준비 판정과 같다).
  for (let i = 0; i < 240; i++) {
    const res = await fetch(`${LOC.B.url}/internal/v1/fulfillment-locations/${LOC.A.id}/stock/x/y`, { signal: AbortSignal.timeout(2000) }).catch(() => null);
    if (res?.status === 401) return;
    await sleep(1000);
  }
  throw new Error('location B runtime 이 240초 안에 준비되지 않았다');
}

// 앱 DB transaction 나이 표집. 정지 구간에 원격 호출이 앱 transaction 을 붙잡으면 최댓값이 커진다.
const txSamples = { count: 0, maxAgeMs: 0, overThreshold: 0 };
const sampler = spawn('docker', ['exec', '-i', APP_PG, 'psql', '-q', '-U', 'atlas', '-d', 'atlas', '-At', '-F', '|'], { stdio: ['pipe', 'pipe', 'ignore'] });
sampler.stdout.setEncoding('utf8');
let samplerBuffer = '';
sampler.stdout.on('data', (chunk) => {
  samplerBuffer += chunk;
  const lines = samplerBuffer.split('\n');
  samplerBuffer = lines.pop();
  for (const line of lines) {
    if (!/^\d+(\.\d+)?$/.test(line.trim())) continue;
    const ms = Math.round(Number(line) * 1000);
    txSamples.count += 1;
    txSamples.maxAgeMs = Math.max(txSamples.maxAgeMs, ms);
    if (ms >= LONG_TX_MS) txSamples.overThreshold += 1;
  }
});
sampler.stdin.write(`SELECT coalesce(max(extract(epoch FROM now() - xact_start)), 0)::numeric(10,3)
  FROM pg_stat_activity WHERE datname = 'atlas' AND backend_type = 'client backend' AND pid <> pg_backend_pid()
  AND xact_start IS NOT NULL AND application_name <> 'psql';
\\watch 0.5
`);

async function seedCheckout(index) {
  const catalog = await setupCatalog(`${RUN}-stop-release-seller-${index}@example.test`, `${RUN}-stop-release-sku-${index}`);
  const { sellerId, skuId } = catalog;
  sql(`INSERT INTO inventory_location(location_id, seller_id, location_code, name, priority, active) VALUES
    ('${uuid(LOC.A.id)}', '${uuid(sellerId)}', 'E2E-A', 'A', 0, TRUE), ('${uuid(LOC.B.id)}', '${uuid(sellerId)}', 'E2E-B', 'B', 1, TRUE)
    ON CONFLICT (location_id) DO UPDATE SET seller_id = EXCLUDED.seller_id`);
  await location('PUT', 'A', `/stock/${sellerId}/${encodeURIComponent(skuId)}`, { sellerId, initialCapacity: STOCK_A });
  await location('PUT', 'B', `/stock/${sellerId}/${encodeURIComponent(skuId)}`, { sellerId, initialCapacity: STOCK_B });
  const buyer = await account('buyer', 100 + index, `${RUN}-stop-release-buyer-${index}@example.test`);
  const item = await createCheckout(catalog, buyer, 100 + index, BUY_QTY);
  const checkoutId = item.checkoutId;
  const reserved = await waitFor('reserved', () => sql(`SELECT state FROM buyer_checkout WHERE checkout_id = '${checkoutId}'`), (s) => s === 'RESERVED', 40_000);
  const orderId = sql(`SELECT order_id FROM purchase_order WHERE checkout_id = '${checkoutId}'`).split('\n').filter(Boolean)[0];
  return { catalog, sellerId, skuId, buyer, checkoutId, orderId, reserved };
}

const processRow = (checkoutId) => {
  const row = sql(`SELECT outcome, status, required_steps, completed_steps, attempts, coalesce(last_error_code, '') FROM checkout_payment_process WHERE checkout_id = '${uuid(checkoutId)}'`);
  if (!row) return null;
  const [outcome, status, required, completed, attempts, lastError] = row.split('\t');
  return { outcome, status, required: num(required), completed: num(completed), attempts: num(attempts), lastError };
};
const checkoutState = (checkoutId) => sql(`SELECT state FROM buyer_checkout WHERE checkout_id = '${uuid(checkoutId)}'`);
const orderState = (orderId) => sql(`SELECT state FROM purchase_order WHERE order_id = '${uuid(orderId)}'`);
// 같은 스택의 앞 시나리오가 남긴 CLAIMED 행과 섞이지 않도록 이 주문의 reservation 만 본다.
const locationReservations = (key, orderId) => locSql(key, `SELECT status, count(*) FROM inventory_reservation WHERE order_id = '${uuid(orderId)}' GROUP BY 1 ORDER BY 1`).replaceAll('\t', ':').replaceAll('\n', ',');
const locationReservationCount = (key, orderId) => num(locSql(key, `SELECT count(*) FROM inventory_reservation WHERE order_id = '${uuid(orderId)}'`));

async function scenario(tag, index, outcome, trigger) {
  const t = {};
  const s = await seedCheckout(index);
  const { sellerId, skuId, checkoutId, orderId, buyer } = s;
  check(tag, 'checkout 분할 예약 후 RESERVED', 'RESERVED', s.reserved);
  check(tag, `workflow 할당 A=${EXPECT_A} B=${EXPECT_B}`, { A: EXPECT_A, B: EXPECT_B, other: 0 }, allocations(orderId));
  const reservedStock = { A: await stock('A', sellerId, skuId), B: await stock('B', sellerId, skuId) };
  check(tag, 'location 재고 reserved=할당(정지 전)', [EXPECT_A, EXPECT_B], [reservedStock.A.reserved, reservedStock.B.reserved]);
  const bRowsBefore = locationReservationCount('B', orderId);
  const cancelKey = `${checkoutId}-stop-release`;

  stamp(`${tag}-stop`); t.stopAt = Date.now();
  stopRuntimeB();
  let triggerInfo;
  if (trigger === 'cancel') {
    const res = await api('POST', `/api/checkouts/${checkoutId}/cancel`, { token: buyer.accessToken, headers: { 'Idempotency-Key': cancelKey }, timeoutMs: 60_000 });
    triggerInfo = `cancel HTTP ${res.status} state=${res.json?.state ?? '-'} ${res.ms}ms`;
    check(tag, 'B 정지 중 취소 요청은 CANCELLED 로 끝나지 않는다(원격 해제 불확실 → CANCEL_PENDING 유지)', true, res.json?.state !== 'CANCELLED');
  } else {
    // 만료 sweep 이 RESERVED 후보를 고르도록 만료 시각만 과거로 당긴다. 그 뒤 EXPIRED 전이는 앱의 sweep 이 수행한다(1초 poll).
    sql(`UPDATE purchase_order SET checkout_expires_at = now() - interval '1 second' WHERE checkout_id = '${uuid(checkoutId)}'`);
    triggerInfo = 'expiry timestamp moved to past';
    await sleep(3000);
  }
  log(tag, triggerInfo);
  t.trigger = triggerInfo;

  // 정지 구간 관측: process 행과 checkout 상태가 종결되지 않아야 한다.
  const downObserved = [];
  const downDeadline = t.stopAt + DOWN_S * 1000;
  while (Date.now() < downDeadline) {
    downObserved.push({ s: Math.round((Date.now() - t.stopAt) / 1000), checkout: checkoutState(checkoutId), process: processRow(checkoutId) });
    await sleep(2000);
  }
  t.downObserved = downObserved;
  const terminal = new Set(['CANCELLED', 'EXPIRED', 'FAILED']);
  checkTrue(tag, 'B 정지 구간 동안 checkout 이 종결 상태가 아니다', downObserved.every((o) => !terminal.has(o.checkout)),
    JSON.stringify(downObserved.map((o) => `${o.s}s:${o.checkout}/${o.process?.status}/${o.process?.attempts}/${o.process?.lastError}`)));
  const proc = processRow(checkoutId);
  checkTrue(tag, `process outcome ${outcome}, REMOTE_RELEASE 단계가 필요 단계에 포함`, proc?.outcome === outcome && (proc.required & STEP_REMOTE_RELEASE) !== 0, JSON.stringify(proc));
  checkTrue(tag, '정지 구간 동안 REMOTE_RELEASE 단계 미완료', proc && (proc.completed & STEP_REMOTE_RELEASE) === 0, JSON.stringify(proc));

  await startRuntimeB(); stamp(`${tag}-start`); t.startAt = Date.now();
  const converged = await waitFor('converged', () => ({ checkout: checkoutState(checkoutId), process: processRow(checkoutId) }),
    (v) => v.process?.status === 'DONE' && v.checkout === outcome, 180_000);
  stamp(`${tag}-converged`); t.convergedAt = Date.now();
  check(tag, `재시작 뒤 checkout ${outcome} 로 수렴`, outcome, converged.checkout);
  const done = converged.process;
  checkTrue(tag, 'process DONE, 필요 단계를 모두 완료', done?.status === 'DONE' && done.completed === done.required, JSON.stringify(done));
  check(tag, `order ${outcome}`, outcome, orderState(orderId));
  check(tag, 'workflow CANCELLED', 'CANCELLED', workflowState(orderId));
  const after = { A: await stock('A', sellerId, skuId), B: await stock('B', sellerId, skuId) };
  check(tag, 'location A 재고 원복(available=초기, reserved=claimed=0)', [STOCK_A, 0, 0], [after.A.available, after.A.reserved, after.A.claimed]);
  check(tag, 'location B 재고 원복(DB 를 정지했다 시작한 뒤에도 같은 값)', [STOCK_B, 0, 0], [after.B.available, after.B.reserved, after.B.claimed]);
  check(tag, 'location B reservation 행 수 유지(정지 전후 동일, 1건 이상)', [true, bRowsBefore], [bRowsBefore > 0, locationReservationCount('B', orderId)]);
  checkTrue(tag, 'location B reservation 에 RESERVED/CLAIMED 잔존 0', !/RESERVED|CLAIMED/.test(locationReservations('B', orderId)), locationReservations('B', orderId));
  // 결제·정산 부작용 0건: PayPal 을 부른 적이 없고 capture·환불·분개가 없다.
  const payment = sql(`SELECT state, coalesce(provider_order_id, ''), coalesce(provider_capture_id, '') FROM payment_attempt WHERE checkout_id = '${uuid(checkoutId)}'`).split('\n').filter(Boolean).map((r) => r.split('\t'));
  checkTrue(tag, 'payment_attempt 가 CAPTURED 아님, provider 주문·capture ID 없음(PayPal 호출 0건)',
    payment.every(([state, orderRef, captureRef]) => state !== 'CAPTURED' && !orderRef && !captureRef), JSON.stringify(payment.map((p) => p[0])));
  check(tag, 'payment_refund_operation 0건', 0, num(sql(`SELECT count(*) FROM payment_refund_operation o JOIN payment_attempt a ON a.attempt_id = o.attempt_id WHERE a.checkout_id = '${uuid(checkoutId)}'`)));
  check(tag, 'order_refund_request 0건', 0, num(sql(`SELECT count(*) FROM order_refund_request WHERE order_id = '${uuid(orderId)}'`)));
  check(tag, 'settlement_journal 0건', 0, num(sql(`SELECT count(*) FROM settlement_journal WHERE checkout_id = '${uuid(checkoutId)}' OR source_order_id = '${uuid(orderId)}'`)));
  if (trigger === 'cancel') {
    const replay = await api('POST', `/api/checkouts/${checkoutId}/cancel`, { token: buyer.accessToken, headers: { 'Idempotency-Key': cancelKey }, timeoutMs: 60_000 });
    check(tag, '같은 취소 key 재호출은 CANCELLED 를 그대로 반환', [200, 'CANCELLED'], [replay.status, replay.json?.state]);
    const replayStock = { A: await stock('A', sellerId, skuId), B: await stock('B', sellerId, skuId) };
    check(tag, '재호출 뒤 재고 불변(이중 해제 0)', [after.A.available, after.B.available], [replayStock.A.available, replayStock.B.available]);
  }
  t.process = done;
  t.stopToConvergedSeconds = (t.convergedAt - t.stopAt) / 1000;
  t.startToConvergedSeconds = (t.convergedAt - t.startAt) / 1000;
  return t;
}

let exitCode = 0;
const scenarios = {};
try {
  stamp('start');
  scenarios.R1 = await scenario('R1', 1, 'CANCELLED', 'cancel');
  scenarios.R2 = await scenario('R2', 2, 'EXPIRED', 'expire');
  capture('stop-release', [[2, 'location-stock'], [3, 'location-restock']], timeline.start, { to: Date.now() + 1000 });
} catch (error) {
  exitCode = 1;
  console.error('FAIL', error.message);
} finally {
  sampler.kill('SIGTERM');
  try { docker('start', dbB); docker('start', jvmB); } catch { /* 이미 실행 중 */ }
  await closeBrowser?.();
  checkTrue('X1', `앱 DB transaction 나이 최댓값이 ${LONG_TX_MS}ms 미만(표집, 정지 구간 포함)`, txSamples.count > 0 && txSamples.overThreshold === 0, JSON.stringify(txSamples));
  mkdirSync(RESULTS_DIR, { recursive: true });
  const derived = {
    downSeconds: DOWN_S,
    txSamples,
    R1: scenarios.R1 && { stopToConvergedSeconds: scenarios.R1.stopToConvergedSeconds, startToConvergedSeconds: scenarios.R1.startToConvergedSeconds },
    R2: scenarios.R2 && { stopToConvergedSeconds: scenarios.R2.stopToConvergedSeconds, startToConvergedSeconds: scenarios.R2.startToConvergedSeconds },
  };
  writeFileSync(`${RESULTS_DIR}/summary.json`, JSON.stringify({ timeline, scenarios, derived, checks }, null, 1));
  const failed = checks.filter((c) => !c.pass).length;
  console.error(`${checks.length - failed}/${checks.length} checks passed; ${JSON.stringify(derived)}`);
  if (failed) exitCode = 1;
  process.exit(exitCode);
}
