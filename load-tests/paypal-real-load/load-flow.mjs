// 실제 PayPal Sandbox 부하와 장애 실험(EXP-233): cutover 뒤 order, checkout, refund process manager 가 결제 결과를 반영하는 경로를
// 실제 provider 호출과 함께 돌린다. EXP-231 은 provider 호출 0건이라 이 경로를 지나지 않았다.
//
// 전제(run-local.sh 참고): 앱 PostgreSQL 컨테이너, Mailpit, 실제 Sandbox 로 직접 나가는 호스트 ATLAS 가 떠 있어야 한다.
// - stub, MockWebServer, fake provider 는 없다. 구매자 승인은 Sandbox 구매자 계정으로 headless Chromium 이 수행한다.
// - 자격 증명, 토큰, 승인 URL, PayPal 식별자는 출력하거나 결과 파일에 남기지 않는다.
// - FX 스냅샷만 SYNTHETIC_FIXTURE 로 명시해 넣는다(sandbox-session.mjs 참고).
//
// PHASES(쉼표 구분, 기본 load):
//   load     N_ORDERS 건을 CONCURRENCY 개 worker 로 순차 처리(checkout, 결제 제출, 승인, capture)한 뒤 REFUND_EVERY 번째마다 환불
//   dbpause  구매자 3명씩 2 wave 의 주문. 첫 wave 의 capture 요청 뒤 provider 호출 claim 이 DB 에 잡힌 순간 앱 PostgreSQL 컨테이너를
//            DB_PAUSE_SECONDS 동안 docker pause, 전 주문 수렴 뒤 4건의 환불을 동시에 요청하고 환불 provider 호출 claim 이 잡힌 순간 다시 pause
//   crash    위와 같은 순서에서 pause 대신 앱 JVM 을 kill -9 하고 같은 환경으로 재기동
//   redeploy ROLLBACK_JAR(이전 release jar)가 필요하다. 현재 jar 로 주문 1건을 PAID 까지 만든 뒤 앱을 정상 종료하고 같은 DB 에 이전 jar 를 띄워
//            기동 여부(Flyway 가 앞선 migration 을 받아들이는지)와, 떴다면 그 주문의 환불과 새 주문 1건이 수렴하는지 관찰한다
// 각 단계의 끝에서 DB 와 PayPal 직접 조회로 수렴과 중복을 검사하고 check() 로 pass/fail 을 기록한다.
import { execFileSync, spawn } from 'node:child_process';
import { loadavg } from 'node:os';
import { openSync, writeFileSync, mkdirSync, readFileSync, readdirSync } from 'node:fs';
import { createSandboxSession, now, sleep, uuidOnly } from '../paypal-real-fault/sandbox-session.mjs';

const ROOT = new URL('../../', import.meta.url).pathname;
const BASE = process.env.BASE_URL;
const MAIL = process.env.MAIL_API_URL;
const PRIVATE = process.env.PRIVATE_DIR;
const PG_CONTAINER = process.env.PG_CONTAINER;
const RESULTS_DIR = process.env.RESULTS_DIR;
const PHASES = (process.env.PHASES || 'load').split(',').map((s) => s.trim()).filter(Boolean);
const N_ORDERS = Number(process.env.N_ORDERS || 30);
const CONCURRENCY = Number(process.env.CONCURRENCY || 3);
const REFUND_EVERY = Number(process.env.REFUND_EVERY || 3);
const DB_PAUSE_SECONDS = Number(process.env.DB_PAUSE_SECONDS || 15);
const CONVERGE_MS = Number(process.env.CONVERGE_MS || 240_000);
const UNIT_PRICE_WON = Number(process.env.UNIT_PRICE_WON || 1_000);
const RUN = `rload-${Date.now().toString(36)}`;
for (const [name, value] of Object.entries({ BASE_URL: BASE, MAIL_API_URL: MAIL, PRIVATE_DIR: PRIVATE, PG_CONTAINER, RESULTS_DIR })) {
  if (!value) throw new Error(`${name} 가 필요하다`);
}
if (process.env.REAL_SANDBOX_OPT_IN !== 'YES') throw new Error('REAL_SANDBOX_OPT_IN=YES 가 필요하다');
if (!Number.isInteger(N_ORDERS) || N_ORDERS < 1 || N_ORDERS > 60) throw new Error('N_ORDERS 는 1-60 사이여야 한다(Sandbox rate limit 보호)');
if (!Number.isInteger(CONCURRENCY) || CONCURRENCY < 1 || CONCURRENCY > 4) throw new Error('CONCURRENCY 는 1-4 사이여야 한다');
for (const phase of PHASES) if (!['load', 'dbpause', 'crash', 'redeploy'].includes(phase)) throw new Error(`알 수 없는 단계: ${phase}`);
mkdirSync(RESULTS_DIR, { recursive: true });

const log = (...xs) => console.error(new Date().toISOString().slice(11, 19), ...xs);
const rid = (v) => uuidOnly(v);

// ---------- DB ----------
function psql(query) {
  return execFileSync('docker', ['exec', '-i', PG_CONTAINER, 'psql', '-q', '-U', 'atlas', '-d', 'atlas', '-v', 'ON_ERROR_STOP=1', '-At', '-F', '\t'],
    { input: query, encoding: 'utf8', timeout: 30_000 }).replace(/\r?\n$/, '');
}
const sql = psql;
/** DB 가 멈춰 있거나(docker pause) 재시작 중일 때는 null 을 돌려준다. */
function trySql(query) { try { return psql(query); } catch { return null; } }
const rows = (text) => (text ? text.split('\n').map((r) => r.split('\t')) : []);

const session = createSandboxSession({ root: ROOT, base: BASE, mail: MAIL, privateDir: PRIVATE, sql, run: RUN, unitPriceWon: UNIT_PRICE_WON,
  initialStock: 2_000, productName: 'real PayPal load', productDescription: 'EXP-233 실제 PayPal 부하와 장애' });
const { api, expect, paypalDirect, account, setupCatalog, createCheckout, approve, closeBrowser } = session;

// ---------- 통계와 검증 기록 ----------
const pct = (values, p) => {
  const v = values.filter((x) => Number.isFinite(x)).sort((a, b) => a - b);
  if (!v.length) return null;
  return v[Math.min(v.length - 1, Math.ceil((p / 100) * v.length) - 1)];
};
const stat = (values) => ({ n: values.filter(Number.isFinite).length, p50: pct(values, 50), p95: pct(values, 95), max: pct(values, 100) });
const checks = [];
const observations = [];
const observe = (step, what, value) => { observations.push({ step, what, value }); log('OBSERVE', step, what, JSON.stringify(value)); };
function check(step, claim, expected, actual) {
  const pass = JSON.stringify(expected) === JSON.stringify(actual);
  checks.push({ step, claim, expected, actual, pass });
  log(pass ? 'PASS' : 'FAIL', step, claim, pass ? '' : `expected=${JSON.stringify(expected)} actual=${JSON.stringify(actual)}`);
  return pass;
}

// ---------- Grafana 패널 캡처(EVIDENCE=1) ----------
function capture(label, from, to) {
  if (process.env.EVIDENCE !== '1') return;
  mkdirSync(`${RESULTS_DIR}/evidence`, { recursive: true });
  for (const [panel, name, height] of [[1, 'pending', 400], [2, 'done', 400], [3, 'app-gauges', 400], [4, 'http-max', 400], [5, 'hikari-up', 400], [6, 'failed', 400], [7, 'final-state', 520]]) {
    try {
      execFileSync('bash', [`${ROOT}load-tests/evidence/render-panel.sh`, 'paypal-real-load', String(panel), String(from), String(to),
        `${RESULTS_DIR}/evidence/${label}-${name}.png`], { env: { ...process.env, RENDER_WIDTH: '1600', RENDER_HEIGHT: String(height) }, stdio: ['ignore', 'ignore', 'inherit'] });
    } catch (error) { log('캡처 실패', label, name, error.message.slice(0, 120)); }
  }
}

// ---------- backlog 표본(1초 간격) ----------
const QUEUE_SQL = `SELECT
  (SELECT count(*) FROM checkout_payment_process WHERE status = 'PENDING'),
  (SELECT count(*) FROM order_payment_process WHERE status = 'PENDING'),
  (SELECT count(*) FROM refund_payment_process WHERE status = 'PENDING'),
  (SELECT count(*) FROM refund_payment_preparation WHERE status = 'PENDING'),
  (SELECT count(*) FROM refund_payment_outbox WHERE status <> 'DONE'),
  (SELECT count(*) FROM payment_refund_result_outbox WHERE status <> 'DONE')`;
const QUEUE_COLUMNS = ['checkoutProcess', 'orderProcess', 'refundProcess', 'refundPreparation', 'refundOutbox', 'refundResultOutbox'];
function startSampler() {
  const samples = [];
  let stop = false;
  const loop = (async () => {
    while (!stop) {
      const t = Date.now();
      const r = trySql(QUEUE_SQL);
      const load1 = Math.round(loadavg()[0] * 100) / 100;
      if (r) samples.push({ atMs: t, load1, ...Object.fromEntries(r.split('\t').map((v, i) => [QUEUE_COLUMNS[i], Number(v)])) });
      else samples.push({ atMs: t, load1, unavailable: true });
      await sleep(Math.max(100, 1000 - (Date.now() - t)));
    }
  })();
  return { samples, stop: async () => { stop = true; await loop; } };
}
const maxOf = (samples, key) => Math.max(0, ...samples.filter((s) => !s.unavailable).map((s) => s[key]));
const loadStats = (samples) => ({ first: samples[0]?.load1 ?? null, max: Math.max(0, ...samples.map((x) => x.load1 ?? 0)) });

/** 앱 로그의 WARN 과 ERROR 마지막 줄(원인 진단용). 긴 영숫자 토큰과 URL 은 가리고 줄당 220자만 남긴다. */
function appLogDigest(lines = 40) {
  try {
    const files = readdirSync(PRIVATE).filter((f) => /^application(-restart-\d+|-redeploy)?\.log$/.test(f)).sort();
    const picked = [];
    for (const file of files) for (const line of readFileSync(`${PRIVATE}/${file}`, 'utf8').split('\n')) if (/\b(WARN|ERROR)\b/.test(line)) picked.push(`${file.replace('application', 'app')}: ${line}`);
    return picked.slice(-lines).map((l) => l.replace(/https?:\/\/\S+/g, '<url>').replace(/\b(?=[A-Za-z0-9_-]*\d)[A-Za-z0-9_-]{16,}\b/g, '<id>').slice(0, 260)).join('\n');
  } catch (error) { return `(앱 로그를 읽지 못함: ${error.message})`; }
}

// ---------- 앱 재기동(kill -9) ----------
const APP_PORT = new URL(BASE).port;
/** 앱 JVM 의 실제 PID. 포트를 listen 하는 프로세스를 lsof 로 찾는다(다른 에이전트의 같은 이름 JVM 을 건드리지 않는다). */
const listenerPid = () => Number(execFileSync('lsof', ['-ti', `tcp:${APP_PORT}`, '-sTCP:LISTEN'], { encoding: 'utf8' }).trim().split('\n')[0]);
let appPid = listenerPid();
let restarts = 0;
const healthy = async (timeoutMs) => {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try { if ((await fetch(`${BASE}/actuator/health`, { signal: AbortSignal.timeout(2000) })).ok) return true; } catch { /* 아직 기동 중 */ }
    await sleep(500);
  }
  return false;
};
function spawnApp(extraEnv = {}, logName = `application-restart-${restarts}.log`) {
  const out = openSync(`${PRIVATE}/${logName}`, 'a', 0o600);
  const child = spawn('bash', [`${ROOT}load-tests/paypal-real-fault/start-app.sh`], { env: { ...process.env, ...extraEnv }, stdio: ['ignore', out, out], detached: true });
  child.unref();
  appPid = child.pid;
  writeFileSync(`${PRIVATE}/app.pid`, String(appPid), { mode: 0o600 });
}
const alive = (pid) => { try { process.kill(pid, 0); return true; } catch { return false; } };
async function killAndRestart() {
  appPid = listenerPid();
  const killedAtMs = Date.now();
  process.kill(appPid, 'SIGKILL');
  for (let i = 0; i < 40; i += 1) { if (!alive(appPid)) break; await sleep(250); }
  log('KILL -9');
  restarts += 1;
  spawnApp();
  if (!(await healthy(180_000))) throw new Error('재기동한 ATLAS 가 180초 안에 healthy 가 되지 않았다');
  return { killedAtMs, healthyAtMs: Date.now() };
}
async function stopApp() {
  appPid = listenerPid();
  process.kill(appPid, 'SIGTERM');
  for (let i = 0; i < 120; i += 1) { if (!alive(appPid)) return true; await sleep(250); }
  process.kill(appPid, 'SIGKILL');
  return false;
}
/** 기동 로그에서 Flyway 와 시작 실패 줄만 남기고 긴 토큰과 URL 은 가린다. */
function startupDigest(logName, lines = 8) {
  try {
    return readFileSync(`${PRIVATE}/${logName}`, 'utf8').split('\n').filter((l) => /Flyway|flywaydb|DbValidate|DbMigrate|igration|Detected|APPLICATION FAILED|Validate failed|Description:|\bERROR\b/.test(l))
      .slice(0, lines).map((l) => l.replace(/https?:\/\/\S+/g, '<url>').replace(/\b(?=[A-Za-z0-9_-]*\d)[A-Za-z0-9_-]{24,}\b/g, '<id>').slice(0, 220));
  } catch (error) { return [`(로그를 읽지 못함: ${error.message})`]; }
}
const pauseDb = () => execFileSync('docker', ['pause', PG_CONTAINER], { stdio: 'ignore' });
const unpauseDb = () => execFileSync('docker', ['unpause', PG_CONTAINER], { stdio: 'ignore' });

// ---------- 주문 한 건 ----------
const ORDER_STATE_SQL = (checkoutId) => `SELECT c.state, COALESCE(o.state, ''), COALESCE(cp.status, ''), COALESCE(cp.outcome, ''), COALESCE(cp.attempts, -1),
    COALESCE(op.status, ''), COALESCE(op.attempts, -1), COALESCE(a.state, ''), COALESCE(a.provider_capture_id IS NOT NULL, false), COALESCE(o.order_id::text, '')
  FROM buyer_checkout c
  LEFT JOIN purchase_order o ON o.checkout_id = c.checkout_id
  LEFT JOIN checkout_payment_process cp ON cp.checkout_id = c.checkout_id
  LEFT JOIN order_payment_process op ON op.order_id = o.order_id
  LEFT JOIN payment_attempt a ON a.checkout_id = c.checkout_id
  WHERE c.checkout_id = '${rid(checkoutId)}'`;
function orderState(checkoutId) {
  const r = trySql(ORDER_STATE_SQL(checkoutId));
  if (!r) return null;
  const [checkout, order, cpStatus, cpOutcome, cpAttempts, opStatus, opAttempts, attempt, hasCapture, orderId] = r.split('\n')[0].split('\t');
  return { checkout, order, cpStatus, cpOutcome, cpAttempts: Number(cpAttempts), opStatus, opAttempts: Number(opAttempts), attempt, hasCapture: hasCapture === 't', orderId };
}
// order_payment_process 는 주문 단위 결제(campaign ticket 등) 경로의 표다. checkout 경로는 checkout_payment_process 만 쓰므로 행이 없으면('') 정상이다.
const orderConverged = (s) => s && s.checkout === 'PAID' && s.order === 'PAID' && s.cpStatus === 'DONE' && (s.opStatus === '' || s.opStatus === 'DONE');
async function waitUntil(produce, accept, timeoutMs) {
  const deadline = Date.now() + timeoutMs;
  let value = produce();
  while (!accept(value) && Date.now() < deadline) { await sleep(400); value = produce(); }
  return { value, ok: accept(value) };
}

/** checkout, 결제 제출, 구매자 승인까지(capture 직전). 단계별 시간을 rec 에 쓴다. */
async function prepareOrder(rec, catalog, buyer, n) {
  const t0 = now();
  try {
    const tokens = await buyer.relogin();
    const live = { ...buyer, accessToken: tokens.accessToken };
    const item = await createCheckout(catalog, live, n);
    rec.checkoutId = item.checkoutId;
    rec.checkoutMs = now() - t0;
    const t1 = now();
    const submit = await api('POST', `/api/checkouts/${item.checkoutId}/payment`, { token: live.accessToken });
    rec.submitMs = now() - t1;
    rec.submitStatus = submit.status;
    const approvalUrl = submit.json?.paymentApprovalUrl;
    if (submit.status !== 200 || !approvalUrl) throw new Error(`결제 제출 실패: HTTP ${submit.status} ${submit.json?.code ?? ''} paymentState=${submit.json?.paymentState ?? ''} state=${submit.json?.state ?? ''}`);
    const t2 = now();
    try {
      rec.returnPath = await approve(approvalUrl);
    } catch (error) {
      rec.approveRetried = true;
      rec.approveFirstError = error.message.slice(0, 120);
      rec.returnPath = await approve(approvalUrl);
    }
    rec.approveMs = now() - t2;
    rec.preparedAtMs = Date.now();
  } catch (error) {
    rec.error = `prepare: ${error.message.slice(0, 200)}`;
  }
}
/** 승인 return 호출(실제 capture)과 수렴 대기. */
async function captureOrder(rec, { converge = true } = {}) {
  const t0 = now();
  rec.captureStartedAtMs = Date.now();
  const ret = await api('GET', rec.returnPath, { timeoutMs: 120_000 });
  rec.captureMs = now() - t0;
  rec.captureStatus = ret.status;
  rec.captureBody = `${ret.json?.state ?? ''}/${ret.json?.paymentState ?? ''}`;
  if (converge) await convergeOrder(rec, t0);
}
async function convergeOrder(rec, t0, timeoutMs = CONVERGE_MS) {
  const { value, ok } = await waitUntil(() => orderState(rec.checkoutId), orderConverged, timeoutMs);
  rec.final = value;
  rec.converged = ok;
  rec.applyMs = ok ? now() - t0 - (rec.captureMs ?? 0) : null;
  rec.convergedMs = ok ? now() - t0 : null;
  rec.orderId = value?.orderId || rec.orderId;
}

async function runOrder(rec, catalog, buyer, n) {
  await prepareOrder(rec, catalog, buyer, n);
  if (rec.error) return rec;
  await captureOrder(rec);
  if (!rec.converged) rec.error = `capture: 수렴 실패 checkout=${rec.final?.checkout} order=${rec.final?.order} cp=${rec.final?.cpStatus} op=${rec.final?.opStatus} http=${rec.captureStatus}`;
  return rec;
}

// ---------- 환불 ----------
const REFUND_STATE_SQL = (orderId) => `SELECT r.refund_id, r.refund_status, r.payment_refund_status, COALESCE(rp.status, ''), COALESCE(rp.outcome, ''), COALESCE(rp.attempts, -1),
    COALESCE(ro.refund_state, ''), COALESCE(ob.status, ''), COALESCE(pr.status, ''), COALESCE(po.status, '')
  FROM order_refund_request r
  LEFT JOIN refund_payment_process rp ON rp.refund_id = r.refund_id
  LEFT JOIN payment_refund_operation ro ON ro.refund_operation_id = r.payment_refund_operation_id
  LEFT JOIN payment_refund_result_outbox ob ON ob.refund_operation_id = ro.refund_operation_id
  LEFT JOIN refund_payment_preparation pr ON pr.refund_id = r.refund_id
  LEFT JOIN refund_payment_outbox po ON po.refund_id = r.refund_id
  WHERE r.order_id = '${rid(orderId)}' ORDER BY r.created_at`;
function refundState(orderId) {
  const r = trySql(REFUND_STATE_SQL(orderId));
  if (r === null) return null;
  return rows(r).map(([refundId, refundStatus, paymentStatus, rpStatus, rpOutcome, rpAttempts, opState, outboxStatus, prepStatus, payOutboxStatus]) =>
    ({ refundId, refundStatus, paymentStatus, rpStatus, rpOutcome, rpAttempts: Number(rpAttempts), opState, outboxStatus, prepStatus, payOutboxStatus }));
}
const refundConverged = (rs) => rs && rs.length >= 1 && rs.every((r) => r.paymentStatus === 'COMPLETED' && r.rpStatus === 'DONE'
  && r.opState === 'COMPLETED' && (r.outboxStatus === '' || r.outboxStatus === 'DONE'));

/** 환불 요청에 필요한 입력(판매자 토큰, orderItemId)을 미리 만든다. 장애를 요청 도중에 걸려면 요청 전 준비 단계에 DB 접근이 없어야 한다. */
async function prepareRefund(rec, catalog) {
  rec.refundSellerToken = (await catalog.seller.relogin()).accessToken;
  rec.refundOrderItemId = rid(sql(`SELECT order_item_id FROM order_item WHERE order_id = '${rid(rec.orderId)}'`));
}
async function requestRefund(rec, catalog, key) {
  if (!rec.refundSellerToken) await prepareRefund(rec, catalog);
  const t0 = now();
  rec.refundRequestedAtMs = Date.now();
  const res = await api('POST', `/api/sellers/${catalog.sellerId}/orders/${rec.orderId}/refund-records`,
    { token: rec.refundSellerToken, headers: { 'Idempotency-Key': key }, body: { items: [{ orderItemId: rec.refundOrderItemId, quantity: 1 }] }, timeoutMs: 120_000 });
  rec.refundApiMs = now() - t0;
  if (rec.refundFirstStatus === undefined) { rec.refundFirstStatus = res.status; rec.refundFirstApiMs = rec.refundApiMs; }
  rec.refundStatus = res.status;
  rec.refundResponse = `${res.json?.paymentStatus ?? ''}/${res.json?.refundStatus ?? ''}${res.json?.code ? `/${res.json.code}` : ''}`;
  rec.refundKey = key;
  rec.refundT0 = t0;
  return res;
}
async function convergeRefund(rec, timeoutMs = CONVERGE_MS) {
  const { value, ok } = await waitUntil(() => refundState(rec.orderId), refundConverged, timeoutMs);
  rec.refundFinal = value;
  rec.refundConverged = ok;
  rec.refundConvergedMs = ok ? now() - rec.refundT0 : null;
}

// ---------- 감사: 중복과 정체 검사 ----------
const providerCounts = async (rec) => {
  const row = sql(`SELECT provider_order_id FROM payment_attempt WHERE checkout_id = '${rid(rec.checkoutId)}'`);
  if (!row) return null;
  const order = await paypalDirect(`/v2/checkout/orders/${encodeURIComponent(row)}`);
  const payments = order.purchase_units?.[0]?.payments ?? {};
  const captures = payments.captures ?? [];
  const refunds = payments.refunds ?? [];
  return {
    orderStatus: order.status,
    // 전액 환불된 capture 는 상태가 REFUNDED 로 바뀌므로 상태와 무관하게 capture 객체 수를 센다.
    completedCaptures: captures.length,
    captureStatuses: captures.map((c) => c.status),
    refundsCompleted: refunds.filter((r) => r.status === 'COMPLETED').length,
    refundsAll: refunds.length,
  };
};
function dbDuplicates(recs) {
  const ids = recs.map((r) => `'${rid(r.checkoutId)}'`).join(',');
  if (!ids) return { attemptsPerCheckoutOver1: 0, captureJournalsOver1: 0, operationsPerRefundOver1: 0, refundsPerKeyOver1: 0 };
  const num = (q) => Number(sql(q));
  return {
    attemptsPerCheckoutOver1: num(`SELECT count(*) FROM (SELECT checkout_id FROM payment_attempt WHERE checkout_id IN (${ids}) GROUP BY 1 HAVING count(*) > 1) t`),
    captureJournalsOver1: num(`SELECT count(*) FROM (SELECT checkout_id FROM settlement_journal WHERE checkout_id IN (${ids}) AND source_refund_id IS NULL AND source_payout_id IS NULL GROUP BY 1 HAVING count(*) > 1) t`),
    operationsPerRefundOver1: num(`SELECT count(*) FROM (SELECT a.attempt_id FROM payment_attempt a JOIN payment_refund_operation o ON o.attempt_id = a.attempt_id
      WHERE a.checkout_id IN (${ids}) GROUP BY a.attempt_id, a.checkout_id
      HAVING count(*) > (SELECT count(*) FROM order_refund_request r JOIN purchase_order po ON po.order_id = r.order_id WHERE po.checkout_id = a.checkout_id)) t`),
    refundsPerKeyOver1: num(`SELECT count(*) FROM (SELECT r.order_id, r.idempotency_key FROM order_refund_request r JOIN purchase_order po ON po.order_id = r.order_id
      WHERE po.checkout_id IN (${ids}) GROUP BY 1, 2 HAVING count(*) > 1) t`),
  };
}
function stuckRows() {
  return Object.fromEntries(QUEUE_COLUMNS.map((name, i) => [name, Number(sql(QUEUE_SQL).split('\t')[i])]));
}
const processFailedRows = () => Object.fromEntries(['checkout_payment_process', 'order_payment_process', 'refund_payment_process']
  .map((t) => [t, Number(sql(`SELECT count(*) FROM ${t} WHERE status = 'FAILED'`))]));

async function audit(label, recs, { expectedRefunds }) {
  const paid = recs.filter((r) => r.checkoutId);
  const providers = [];
  for (const rec of paid) {
    try { providers.push({ rec, truth: await providerCounts(rec) }); } catch (error) { providers.push({ rec, truth: null, error: error.message.slice(0, 80) }); }
  }
  const dup = dbDuplicates(paid);
  const captured = providers.filter((p) => p.truth && p.truth.completedCaptures >= 1);
  const result = {
    orders: paid.length,
    providerCaptures: { exactlyOne: providers.filter((p) => p.truth?.completedCaptures === 1).length, over1: providers.filter((p) => (p.truth?.completedCaptures ?? 0) > 1).length,
      zero: providers.filter((p) => p.truth?.completedCaptures === 0).length, unread: providers.filter((p) => !p.truth).length },
    providerRefunds: { orders: providers.filter((p) => p.truth && p.truth.refundsAll > 0).length, over1PerOrder: providers.filter((p) => (p.truth?.refundsAll ?? 0) > 1).length,
      total: providers.reduce((s, p) => s + (p.truth?.refundsAll ?? 0), 0), completed: providers.reduce((s, p) => s + (p.truth?.refundsCompleted ?? 0), 0) },
    orderPaymentProcessRows: Number(sql(`SELECT count(*) FROM order_payment_process`)), checkoutPaymentProcessDone: Number(sql(`SELECT count(*) FROM checkout_payment_process WHERE status = 'DONE'`)),
    db: dup, stuck: stuckRows(), failedProcessRows: processFailedRows(), capturedOrders: captured.length,
  };
  check(label, `Sandbox capture 중복 0 (주문 ${paid.length}건 중 2건 이상 capture 된 주문)`, 0, result.providerCaptures.over1);
  check(label, 'DB 중복 0: checkout 당 payment_attempt 2행 이상, capture journal 2건 이상', [0, 0], [dup.attemptsPerCheckoutOver1, dup.captureJournalsOver1]);
  check(label, 'DB 중복 0: 같은 key 환불 요청 2행 이상, 환불 요청 수를 넘는 payment_refund_operation 이 있는 attempt', [0, 0], [dup.refundsPerKeyOver1, dup.operationsPerRefundOver1]);
  check(label, `Sandbox 환불 중복 0: 환불 요청 ${expectedRefunds}건, 주문당 환불 2건 이상 0`, [expectedRefunds, 0], [result.providerRefunds.total, result.providerRefunds.over1PerOrder]);
  check(label, '수렴 뒤 PENDING 으로 남은 process 와 outbox 행 0', Object.fromEntries(QUEUE_COLUMNS.map((c) => [c, 0])), result.stuck);
  check(label, 'FAILED process 행 0', { checkout_payment_process: 0, order_payment_process: 0, refund_payment_process: 0 }, result.failedProcessRows);
  return result;
}

const summarizeOrders = (recs) => {
  const ok = recs.filter((r) => r.converged);
  return {
    attempted: recs.length, converged: ok.length, failed: recs.length - ok.length,
    errors: recs.filter((r) => r.error).map((r) => r.error),
    approveRetried: recs.filter((r) => r.approveRetried).length,
    ms: {
      checkout: stat(recs.map((r) => r.checkoutMs)), submit: stat(recs.map((r) => r.submitMs)), approve: stat(recs.map((r) => r.approveMs)),
      capture: stat(recs.map((r) => r.captureMs)), apply: stat(ok.map((r) => r.applyMs)),
      // checkout 생성부터 PAID 수렴까지. 구매자 승인(브라우저)은 앱이 통제하지 못하는 시간이라 제외한 값도 낸다.
      endToEnd: stat(ok.map((r) => (r.checkoutMs ?? 0) + (r.submitMs ?? 0) + (r.approveMs ?? 0) + (r.convergedMs ?? 0))),
      endToEndWithoutApproval: stat(ok.map((r) => (r.checkoutMs ?? 0) + (r.submitMs ?? 0) + (r.convergedMs ?? 0))),
    },
    captureHttp: Object.fromEntries([...new Set(recs.map((r) => r.captureStatus))].map((s) => [String(s), recs.filter((r) => r.captureStatus === s).length])),
  };
};
const summarizeRefunds = (recs) => {
  const rs = recs.filter((r) => r.refundKey);
  const ok = rs.filter((r) => r.refundConverged);
  return {
    requested: rs.length, converged: ok.length,
    apiHttp: Object.fromEntries([...new Set(rs.map((r) => r.refundStatus))].map((s) => [String(s), rs.filter((r) => r.refundStatus === s).length])),
    ms: { api: stat(rs.map((r) => r.refundApiMs)), converge: stat(ok.map((r) => r.refundConvergedMs)) },
    finalStates: rs.map((r) => (r.refundFinal ?? []).map((f) => `${f.paymentStatus}/${f.rpStatus}/${f.opState}/${f.outboxStatus || '-'}`).join(',')),
  };
};
const publicRec = (r) => ({ ...r, returnPath: undefined, returnPathSet: Boolean(r.returnPath) });

// ---------- 단계: load ----------
async function phaseLoad() {
  const startedAtMs = Date.now();
  const catalog = await setupCatalog();
  const buyers = [];
  for (let i = 0; i < CONCURRENCY; i += 1) buyers.push(await account('buyer', i));
  const sampler = startSampler();
  const recs = Array.from({ length: N_ORDERS }, (_, i) => ({ n: i + 1 }));
  let next = 0;
  const loadStart = now();
  const loadStartedAtMs = Date.now();
  await Promise.all(buyers.map(async (buyer) => {
    while (next < recs.length) {
      const rec = recs[next]; next += 1;
      await runOrder(rec, catalog, buyer, rec.n);
      log(`order ${rec.n}/${N_ORDERS}`, rec.error ? `ERROR ${rec.error}` : `ok e2e=${Math.round((rec.checkoutMs ?? 0) + rec.submitMs + rec.approveMs + rec.convergedMs)}ms`);
    }
  }));
  const ordersDoneMs = now() - loadStart;
  const ordersDoneAtMs = Date.now();
  // 환불: REFUND_EVERY 번째 주문, 한 번에 CONCURRENCY 건씩
  const refundTargets = recs.filter((r) => r.converged && r.n % REFUND_EVERY === 0);
  const refundStartedAtMs = Date.now();
  const queue = [...refundTargets];
  await Promise.all(Array.from({ length: CONCURRENCY }, async () => {
    while (queue.length) {
      const rec = queue.shift();
      await requestRefund(rec, catalog, `${RUN}-refund-${rec.n}`);
      await convergeRefund(rec);
      log(`refund order ${rec.n}`, rec.refundConverged ? `ok ${Math.round(rec.refundConvergedMs)}ms` : `NOT CONVERGED http=${rec.refundStatus}`);
    }
  }));
  const refundsDoneAtMs = Date.now();
  await sleep(4000);
  await sampler.stop();
  const finishedAtMs = Date.now();
  const orders = summarizeOrders(recs);
  const refunds = summarizeRefunds(recs);
  check('L1', `주문 ${N_ORDERS}건 전부 PAID 와 process DONE 수렴`, N_ORDERS, orders.converged);
  check('L2', `환불 ${refundTargets.length}건 전부 COMPLETED 와 refund process DONE 수렴`, refundTargets.length, refunds.converged);
  const auditResult = await audit('L3', recs, { expectedRefunds: refundTargets.length });
  const backlog = Object.fromEntries(QUEUE_COLUMNS.map((c) => [c, maxOf(sampler.samples, c)]));
  const lastActivityMs = Math.max(...recs.map((r) => (r.captureStartedAtMs ?? 0) + (r.captureMs ?? 0)), ...refundTargets.map((r) => (r.refundRequestedAtMs ?? 0) + (r.refundApiMs ?? 0)));
  // 마지막 요청 응답 뒤 모든 큐가 0 이 된 첫 표본까지
  const drainSample = sampler.samples.find((s) => s.atMs >= lastActivityMs && !s.unavailable && QUEUE_COLUMNS.every((c) => s[c] === 0));
  capture('load', startedAtMs, finishedAtMs + 2000);
  const result = {
    phase: 'load', params: { N_ORDERS, CONCURRENCY, REFUND_EVERY, unitPriceWon: UNIT_PRICE_WON },
    ordersWallSeconds: ordersDoneMs / 1000, ordersPerMinute: (N_ORDERS / (ordersDoneMs / 1000)) * 60,
    refundWallSeconds: (refundsDoneAtMs - refundStartedAtMs) / 1000,
    hostLoad1: loadStats(sampler.samples), orders, refunds, audit: auditResult, maxBacklog: backlog, drainAfterLastResponseMs: drainSample ? drainSample.atMs - lastActivityMs : null,
    window: { loadStartedAtMs, ordersDoneAtMs, refundStartedAtMs, refundsDoneAtMs, finishedAtMs },
  };
  writeFileSync(`${RESULTS_DIR}/load-orders.json`, JSON.stringify(recs.map(publicRec), null, 1), { mode: 0o600 });
  writeFileSync(`${RESULTS_DIR}/load-backlog-samples.json`, JSON.stringify(sampler.samples), { mode: 0o600 });
  return result;
}

// ---------- 단계: dbpause, crash ----------
async function phaseFault(kind) {
  const startedAtMs = Date.now();
  const catalog = await setupCatalog();
  const sampler = startSampler();
  const recs = Array.from({ length: 6 }, (_, i) => ({ n: i + 1, wave: i < 3 ? 'fault' : 'control' }));
  const buyers = [];
  for (let i = 0; i < recs.length; i += 1) buyers.push(await account('buyer', i));
  const events = [];
  const event = (name, extra = {}) => { events.push({ name, atMs: Date.now(), ...extra }); log('EVENT', name, JSON.stringify(extra)); };

  /**
   * 장애를 건다. 시각이 아니라 DB 의 provider 호출 claim(ADR-0060: 외부 호출 전에 claim 을 저장)이 잡힌 순간을 트리거로 쓴다.
   * 호스트 부하로 docker exec 가 느려져도 "외부 호출이 진행 중인 때" 라는 조건이 유지된다. 5초 안에 claim 을 못 보면 그냥 건다(trigger=timeout).
   */
  async function injectFault(label, claimSql) {
    const t0 = Date.now();
    let trigger = 'timeout';
    let claims = 0;
    while (Date.now() - t0 < 5000) {
      const r = trySql(claimSql);
      claims = Number(r ?? 0);
      if (claims > 0) { trigger = 'claim'; break; }
      await sleep(30);
    }
    const queueBefore = sampler.samples.filter((x) => !x.unavailable).at(-1) ?? null;
    if (kind === 'dbpause') {
      pauseDb();
      event(`${label}:db-paused`, { trigger, claims, waitedMs: Date.now() - t0, lastSampleAgeMs: queueBefore ? Date.now() - queueBefore.atMs : null, queueBefore });
      await sleep(DB_PAUSE_SECONDS * 1000);
      unpauseDb();
      event(`${label}:db-unpaused`);
    } else {
      event(`${label}:kill`, { trigger, claims, waitedMs: Date.now() - t0, lastSampleAgeMs: queueBefore ? Date.now() - queueBefore.atMs : null, queueBefore });
      const r = await killAndRestart();
      event(`${label}:restarted`, { downMs: r.healthyAtMs - r.killedAtMs });
    }
  }

  // wave 1(fault): 3건을 승인까지 준비한 뒤 return(capture)을 동시에 보내고 provider 호출 claim 이 잡히면 장애
  const wave1 = recs.slice(0, 3);
  await Promise.all(wave1.map((rec, i) => prepareOrder(rec, catalog, buyers[i], rec.n)));
  for (const rec of wave1) if (rec.error) log('prepare 실패', rec.n, rec.error);
  const live1 = wave1.filter((r) => !r.error);
  event('wave1:capture-fired', { orders: live1.length });
  const captures = live1.map((rec) => captureOrder(rec, { converge: false }));
  const idList = live1.map((r) => `'${rid(r.checkoutId)}'`).join(',');
  await injectFault('wave1', `SELECT count(*) FROM payment_attempt WHERE checkout_id IN (${idList}) AND provider_call_claim_until > now()`);
  await Promise.allSettled(captures);
  // return 응답이 앱 재기동으로 끊긴 주문은 구매자가 새로고침하지 않으면 capture 를 안 하므로 먼저 복구 worker 에게 시간을 주고, 그래도 안 되면 한 번 재시도한다.
  for (const rec of live1) {
    const first = await waitUntil(() => orderState(rec.checkoutId), orderConverged, 75_000);
    rec.convergedWithoutRetry = first.ok;
    if (!first.ok) {
      rec.retriedReturn = true;
      const again = await api('GET', rec.returnPath, { timeoutMs: 120_000 });
      rec.retryReturnStatus = again.status;
    }
    await convergeOrder(rec, now() - (Date.now() - rec.captureStartedAtMs));
  }
  event('wave1:settled');

  // wave 2(control): 같은 절차에서 장애 없음
  const wave2 = recs.slice(3);
  await Promise.all(wave2.map((rec, i) => prepareOrder(rec, catalog, buyers[i + 3], rec.n)));
  const live2 = wave2.filter((r) => !r.error);
  await Promise.all(live2.map((rec) => captureOrder(rec)));
  event('wave2:settled');

  // 환불 4건(wave 1 에서 2건, wave 2 에서 2건)을 동시에 요청하고 provider 호출 claim 이 잡히면 장애
  const refundTargets = [...live1.filter((r) => r.converged).slice(0, 2), ...live2.filter((r) => r.converged).slice(0, 2)];
  for (const rec of refundTargets) await prepareRefund(rec, catalog);
  event('refund:fired', { requests: refundTargets.length });
  const refundCalls = refundTargets.map((rec) => requestRefund(rec, catalog, `${RUN}-refund-${rec.n}`).catch((error) => { rec.refundError = error.message.slice(0, 120); }));
  const orderList = refundTargets.map((r) => `'${rid(r.orderId)}'`).join(',');
  await injectFault('refund', `SELECT count(*) FROM payment_refund_operation o JOIN payment_attempt a ON a.attempt_id = o.attempt_id
    JOIN purchase_order po ON po.checkout_id = a.checkout_id WHERE po.order_id IN (${orderList}) AND o.provider_call_claim_until > now()`);
  await Promise.allSettled(refundCalls);
  // 응답이 끊긴 환불 요청은 같은 Idempotency-Key 로 한 번 재시도한다(판매자 클라이언트의 정상 재시도).
  for (const rec of refundTargets) {
    const first = await waitUntil(() => refundState(rec.orderId), refundConverged, 75_000);
    rec.refundConvergedWithoutRetry = first.ok;
    if (!first.ok || !rec.refundKey || rec.refundStatus !== 200) {
      rec.refundRetried = true;
      const t = rec.refundT0;
      const res = await requestRefund(rec, catalog, rec.refundKey ?? `${RUN}-refund-${rec.n}`);
      rec.refundRetryStatus = res.status;
      rec.refundT0 = t;
    }
    await convergeRefund(rec);
  }
  event('refund:settled');
  await sleep(4000);
  await sampler.stop();
  const finishedAtMs = Date.now();

  const orders = summarizeOrders([...live1, ...live2]);
  const label = kind === 'dbpause' ? 'D' : 'K';
  check(`${label}1`, `장애 wave 주문 ${live1.length}건 수렴`, live1.length, live1.filter((r) => r.converged).length);
  check(`${label}2`, `대조 wave 주문 ${live2.length}건 수렴`, live2.length, live2.filter((r) => r.converged).length);
  check(`${label}3`, `환불 ${refundTargets.length}건 수렴`, refundTargets.length, refundTargets.filter((r) => r.refundConverged).length);
  const auditResult = await audit(`${label}4`, recs, { expectedRefunds: refundTargets.length });
  capture(kind, startedAtMs, finishedAtMs + 2000);
  writeFileSync(`${RESULTS_DIR}/${kind}-orders.json`, JSON.stringify(recs.map(publicRec), null, 1), { mode: 0o600 });
  writeFileSync(`${RESULTS_DIR}/${kind}-backlog-samples.json`, JSON.stringify(sampler.samples), { mode: 0o600 });
  return {
    phase: kind, params: { DB_PAUSE_SECONDS, CONVERGE_MS }, events, orders,
    wave1: live1.map((r) => ({ n: r.n, captureHttp: r.captureStatus ?? 'none', convergedWithoutRetry: r.convergedWithoutRetry, retriedReturn: Boolean(r.retriedReturn), retryReturnStatus: r.retryReturnStatus, converged: r.converged,
      attempts: r.final ? { checkoutProcess: r.final.cpAttempts, orderProcess: r.final.opAttempts } : null })),
    refunds: summarizeRefunds(refundTargets),
    refundDetail: refundTargets.map((r) => ({ n: r.n, firstApiHttp: r.refundFirstStatus ?? 'none', firstApiMs: r.refundFirstApiMs, apiHttp: r.refundStatus ?? 'none', error: r.refundError, convergedWithoutRetry: r.refundConvergedWithoutRetry, retried: Boolean(r.refundRetried), retryHttp: r.refundRetryStatus,
      converged: r.refundConverged, attempts: r.refundFinal?.map((f) => f.rpAttempts) })),
    hostLoad1: loadStats(sampler.samples), audit: auditResult, maxBacklog: Object.fromEntries(QUEUE_COLUMNS.map((c) => [c, maxOf(sampler.samples, c)])),
    unavailableSamples: sampler.samples.filter((s) => s.unavailable).length, restarts,
  };
}


// ---------- 단계: redeploy ----------
async function phaseRedeploy() {
  const rollbackJar = process.env.ROLLBACK_JAR;
  if (!rollbackJar) throw new Error('ROLLBACK_JAR 가 필요하다(이전 release jar)');
  const startedAtMs = Date.now();
  const catalog = await setupCatalog();
  const buyers = [await account('buyer', 0), await account('buyer', 1)];
  const recA = { n: 1, wave: 'current-jar' };
  await runOrder(recA, catalog, buyers[0], 1);
  check('R1', '현재 jar 로 주문 1건 PAID 와 process DONE 수렴', true, Boolean(recA.converged));
  const schemaVersion = () => sql(`SELECT max(version::int) || '/' || count(*) FROM flyway_schema_history WHERE version IS NOT NULL`);
  observe('R2', '현재 jar 가 만든 flyway_schema_history 최대 version/적용 건수', schemaVersion());
  // 정상 종료(SIGTERM) 뒤 같은 DB 에 이전 release jar 를 띄운다.
  const graceful = await stopApp();
  observe('R2', '현재 jar 정상 종료(SIGTERM) 30초 안', graceful);
  restarts += 1;
  const downAtMs = Date.now();
  spawnApp({ ATLAS_APP_JAR: rollbackJar }, 'application-redeploy.log');
  const up = await healthy(150_000);
  observe('R2', '이전 release jar 가 같은 DB 에서 150초 안에 healthy', up);
  observe('R2', '이전 jar 기동 소요 ms', Date.now() - downAtMs);
  const digest = startupDigest('application-redeploy.log', 12);
  if (up) observe('R2', '이전 jar 기동 뒤 flyway_schema_history 최대 version/적용 건수', schemaVersion());
  observe('R2', '이전 jar 기동 로그(Flyway, 오류 줄만)', digest);
  const result = { phase: 'redeploy', params: { }, startedHealthy: up, startupDigest: digest, orderOnCurrentJar: { converged: recA.converged } };
  if (up) {
    const recB = { n: 2, wave: 'previous-jar' };
    // 이전 jar 에서 현재 jar 가 만든 주문의 환불
    await requestRefund(recA, catalog, `${RUN}-refund-1`);
    await convergeRefund(recA);
    await runOrder(recB, catalog, buyers[1], 2);
    check('R3', '이전 jar: 현재 jar 가 만든 주문 환불 수렴', true, Boolean(recA.refundConverged));
    check('R4', '이전 jar: 새 주문 PAID 수렴', true, Boolean(recB.converged));
    result.refundOfCurrentJarOrder = { http: recA.refundStatus, converged: recA.refundConverged, finalStates: summarizeRefunds([recA]).finalStates };
    result.orderOnPreviousJar = summarizeOrders([recB]);
    result.audit = await audit('R5', [recA, recB], { expectedRefunds: 1 });
  }
  writeFileSync(`${RESULTS_DIR}/redeploy-orders.json`, JSON.stringify([recA].map(publicRec), null, 1), { mode: 0o600 });
  return result;
}

// ---------- 실행 ----------
const results = [];
let exitCode = 0;
try {
  for (const phase of PHASES) {
    log('단계 시작', phase);
    results.push(phase === 'load' ? await phaseLoad() : phase === 'redeploy' ? await phaseRedeploy() : await phaseFault(phase));
  }
} catch (error) {
  exitCode = 1;
  log('중단', error.stack?.split('\n').slice(0, 4).join(' | '));
  const healthyNow = await healthy(3000);
  let tail = '';
  try { tail = readFileSync(`${PRIVATE}/application.log`, 'utf8').split('\n').slice(-12).map((l) => l.replace(/https?:\/\/\S+/g, '<url>').slice(0, 220)).join('\n'); } catch { /* 로그 없음 */ }
  results.push({ aborted: error.message.slice(0, 300), appHealthyAfterAbort: healthyNow, appPidAlive: (() => { try { return alive(listenerPid()); } catch { return false; } })(), originalLogTail: tail });
} finally {
  try { unpauseDb(); } catch { /* 이미 풀려 있다 */ }
  await closeBrowser();
  writeFileSync(`${RESULTS_DIR}/app-log-digest.txt`, appLogDigest(), { mode: 0o600 });
  const failed = checks.filter((c) => !c.pass);
  writeFileSync(`${RESULTS_DIR}/summary.json`, JSON.stringify({ run: RUN, phases: PHASES, results, observations, checks, passed: checks.length - failed.length, failed: failed.length }, null, 1), { mode: 0o600 });
  log(`검증 ${checks.length - failed.length}/${checks.length} 통과`);
  if (failed.length) exitCode = 1;
}
process.exit(exitCode);
