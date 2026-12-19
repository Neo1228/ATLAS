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
//   dbpartition  같은 순서에서 pause 대신 앱과 DB 사이 Toxiproxy 에 timeout toxic(hang, 요청 방향)을 DB_PARTITION_SECONDS 동안 건다(run-local.sh dbpartition)
//   sigterm  같은 순서에서 앱 JVM 에 SIGTERM(정상 종료)을 보내고 종료 시간을 잰 뒤 같은 환경으로 재기동
//   crash    위와 같은 순서에서 pause 대신 앱 JVM 을 kill -9 하고 같은 환경으로 재기동
//   redeploy ROLLBACK_JAR(이전 release jar)가 필요하다. 현재 jar 로 주문 1건을 PAID 까지 만든 뒤 앱을 정상 종료하고 같은 DB 에 이전 jar 를 띄워
//            기동 여부(Flyway 가 앞선 migration 을 받아들이는지)와, 떴다면 그 주문의 환불과 새 주문 1건이 수렴하는지 관찰한다
//            REDEPLOY_KILL_AT_MS>0 이면 이전 jar 를 띄운 뒤 그 ms 뒤에 기동 중 JVM 을 kill -9 하고 같은 jar 를 다시 띄운다(재배포 도중 재시작)
//   kafka    run-local.sh KAFKA=1 필요(EXP-234). KAFKA_ORDERS 건 주문 뒤 KAFKA_REFUNDS 건 환불을 환불 command outbox, 환불 결과 event outbox 와 Kafka 로 돌린다.
//            환불 절반은 장애 없이, 나머지 절반은 provider 호출 claim 이 잡힌 순간 broker 를 KAFKA_PAUSE_SECONDS 동안 docker pause 한다
//   orderpay campaign ticket 주문(order_payment_process 를 쓰는 주문 단위 결제 경로)을 ORDERPAY_ORDERS 건 결제하고 ORDERPAY_REFUNDS 건 환불한다.
//            ORDERPAY_EXPIRE_NATURAL=1 이면 만료 시각을 과거로 옮기지 않고 checkout-window(PT10M)를 기다린다
//   redeploy REDEPLOY_UNDO_SQL=<sql> 이면 이전 jar 기동 전에 그 SQL을 DB에 실행한다(rollback 스크립트 재적용 시험)
//   saturation checkout 생성과 결제 제출을 SAT_WORKERS(기본 3,6,12,24) worker 수 단계별로 SAT_DURATION_S 초씩 돌려 처리량과 p95 를 잰다
//            429, 5xx, 연결 오류 비율이 SAT_STOP_ERROR_RATE(기본 0.01)를 넘는 단계에서 멈춘다. 이 경로는 Sandbox 주문 생성이 들어 있어 Sandbox 한도가 상한이다
//            SAT_FRESH_APP=1 이면 단계마다 앱을 정상 종료하고 다시 띄운다(adaptive load shedding limit 같은 앱 상태가 앞 단계에서 넘어오지 않게)
// FLAG_OFF=1: 이전 release jar 의 payment-process flag 를 false 로 둔 경로를 시험할 때 쓴다. checkout, refund process 행이 없는 것을 수렴으로 본다.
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
const KAFKA_CONTAINER = process.env.KAFKA_CONTAINER || '';
const KAFKA_ORDERS = Number(process.env.KAFKA_ORDERS || 20);
const KAFKA_REFUNDS = Number(process.env.KAFKA_REFUNDS || 10);
const KAFKA_PAUSE_SECONDS = Number(process.env.KAFKA_PAUSE_SECONDS || 15);
const KAFKA_STOP_CONTAINER = process.env.KAFKA_STOP_CONTAINER || '';
const KAFKA_STOP_CONTAINERS = (process.env.KAFKA_STOP_CONTAINERS || KAFKA_STOP_CONTAINER).split(',').map((s) => s.trim()).filter(Boolean);
const KAFKA_ADMIN_CONTAINER = process.env.KAFKA_ADMIN_CONTAINER || KAFKA_CONTAINER;
const KAFKA_STOP_CONTROLLER = process.env.KAFKA_STOP_CONTROLLER === '1';
const KAFKA_KILL = process.env.KAFKA_KILL === '1';
const KAFKA_NETWORK_ISOLATE = process.env.KAFKA_NETWORK_ISOLATE === '1';
const KAFKA_ACTIVE_CONTROLLER_NODE = process.env.KAFKA_ACTIVE_CONTROLLER_NODE ? Number(process.env.KAFKA_ACTIVE_CONTROLLER_NODE) : null;
const DB_PARTITION_SECONDS = Number(process.env.DB_PARTITION_SECONDS || 20);
const TOXI_API_URL = process.env.TOXI_API_URL || '';
const DB_PARTITION_PROXY = process.env.TOXI_DB_PROXY || 'app-postgres';
const ORDERPAY_ORDERS = Number(process.env.ORDERPAY_ORDERS || 6);
const ORDERPAY_REFUNDS = Number(process.env.ORDERPAY_REFUNDS || 2);
const ORDERPAY_CANCEL_ORDERS = Number(process.env.ORDERPAY_CANCEL_ORDERS || 0);
const ORDERPAY_EXPIRE_ORDERS = Number(process.env.ORDERPAY_EXPIRE_ORDERS || 0);
const ORDERPAY_EXPIRE_NATURAL = process.env.ORDERPAY_EXPIRE_NATURAL === '1';
const SAT_WORKERS = (process.env.SAT_WORKERS || '3,6,12,24').split(',').map((v) => Number(v.trim()));
const SAT_DURATION_S = Number(process.env.SAT_DURATION_S || 20);
const SAT_FRESH_APP = process.env.SAT_FRESH_APP === '1';
const SAT_STOP_ERROR_RATE = Number(process.env.SAT_STOP_ERROR_RATE || 0.01);
const REDEPLOY_KILL_AT_MS = Number(process.env.REDEPLOY_KILL_AT_MS || 0);
const FLAG_OFF = process.env.FLAG_OFF === '1';
const RUN = `rload-${Date.now().toString(36)}`;
for (const [name, value] of Object.entries({ BASE_URL: BASE, MAIL_API_URL: MAIL, PRIVATE_DIR: PRIVATE, PG_CONTAINER, RESULTS_DIR })) {
  if (!value) throw new Error(`${name} 가 필요하다`);
}
if (process.env.REAL_SANDBOX_OPT_IN !== 'YES') throw new Error('REAL_SANDBOX_OPT_IN=YES 가 필요하다');
if (!Number.isInteger(N_ORDERS) || N_ORDERS < 1 || N_ORDERS > 60) throw new Error('N_ORDERS 는 1-60 사이여야 한다(Sandbox rate limit 보호)');
if (!Number.isInteger(CONCURRENCY) || CONCURRENCY < 1 || CONCURRENCY > 4) throw new Error('CONCURRENCY 는 1-4 사이여야 한다');
for (const phase of PHASES) if (!['load', 'dbpause', 'dbpartition', 'sigterm', 'crash', 'redeploy', 'kafka', 'orderpay', 'saturation'].includes(phase)) throw new Error(`알 수 없는 단계: ${phase}`);
if (PHASES.includes('kafka') && !KAFKA_CONTAINER) throw new Error('kafka 단계는 KAFKA_CONTAINER 가 필요하다(run-local.sh 에 KAFKA=1)');
if (PHASES.includes('dbpartition') && !TOXI_API_URL) throw new Error('dbpartition 단계는 TOXI_API_URL 이 필요하다(run-local.sh PHASES 에 dbpartition 포함)');
if (!Number.isInteger(KAFKA_ORDERS) || KAFKA_ORDERS < 2 || KAFKA_ORDERS > 60) throw new Error('KAFKA_ORDERS 는 2-60 사이여야 한다');
if (!Number.isInteger(KAFKA_REFUNDS) || KAFKA_REFUNDS < 2 || KAFKA_REFUNDS > KAFKA_ORDERS) throw new Error('KAFKA_REFUNDS 는 2 이상 KAFKA_ORDERS 이하여야 한다');
if (!Number.isInteger(ORDERPAY_ORDERS) || ORDERPAY_ORDERS < 1 || ORDERPAY_ORDERS > 30) throw new Error('ORDERPAY_ORDERS 는 1-30 사이여야 한다');
if (!Number.isInteger(ORDERPAY_REFUNDS) || ORDERPAY_REFUNDS < 0 || ORDERPAY_REFUNDS > ORDERPAY_ORDERS) throw new Error('ORDERPAY_REFUNDS 는 0 이상 ORDERPAY_ORDERS 이하여야 한다');
if (!Number.isInteger(ORDERPAY_CANCEL_ORDERS) || ORDERPAY_CANCEL_ORDERS < 0 || ORDERPAY_CANCEL_ORDERS > 5) throw new Error('ORDERPAY_CANCEL_ORDERS 는 0-5 사이여야 한다');
if (!Number.isInteger(ORDERPAY_EXPIRE_ORDERS) || ORDERPAY_EXPIRE_ORDERS < 0 || ORDERPAY_EXPIRE_ORDERS > 5) throw new Error('ORDERPAY_EXPIRE_ORDERS 는 0-5 사이여야 한다');
if (SAT_WORKERS.some((w) => !Number.isInteger(w) || w < 1 || w > 48) || SAT_DURATION_S < 5 || SAT_DURATION_S > 120) throw new Error('SAT_WORKERS 는 1-48, SAT_DURATION_S 는 5-120 이어야 한다');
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
  initialStock: Number(process.env.INITIAL_STOCK || 2_000), productName: 'real PayPal load', productDescription: 'EXP-233, EXP-234 실제 PayPal 부하와 장애' });
const { api, expect, paypalDirect, account, setupCatalog, createCheckout, setupCampaign, startCampaignOrder, approve, closeBrowser } = session;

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

/** 앱 로그에서 정규식에 맞는 WARN, ERROR 줄 수(내용은 남기지 않는다). */
function appLogCount(pattern) {
  try {
    let count = 0;
    for (const file of readdirSync(PRIVATE).filter((f) => /^application(-restart-\d+|-redeploy)?\.log$/.test(f))) {
      for (const line of readFileSync(`${PRIVATE}/${file}`, 'utf8').split('\n')) if (/\b(WARN|ERROR)\b/.test(line) && pattern.test(line)) count += 1;
    }
    return count;
  } catch { return null; }
}
/** 앱 로그에서 로그 레벨과 무관하게 정규식에 맞는 줄 수(정상 종료 INFO 줄 확인용). */
function appLogCountAll(pattern) {
  try {
    let count = 0;
    for (const file of readdirSync(PRIVATE).filter((f) => /^application(-restart-\d+|-redeploy)?\.log$/.test(f))) {
      for (const line of readFileSync(`${PRIVATE}/${file}`, 'utf8').split('\n')) if (pattern.test(line)) count += 1;
    }
    return count;
  } catch { return null; }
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
// ---------- 앱 DB 네트워크 단절(Toxiproxy hang) ----------
const toxi = async (method, path, body) => {
  const res = await fetch(`${TOXI_API_URL}${path}`, { method, headers: { 'Content-Type': 'application/json' }, body: body ? JSON.stringify(body) : undefined, signal: AbortSignal.timeout(10_000) });
  if (!res.ok) throw new Error(`toxiproxy ${method} ${path}: HTTP ${res.status}`);
  return res.text();
};
const applyDbPartition = () => toxi('POST', `/proxies/${DB_PARTITION_PROXY}/toxics`, { name: 'db-partition', type: 'timeout', stream: 'upstream', toxicity: 1, attributes: { timeout: 0 } });
const clearDbPartition = () => toxi('DELETE', `/proxies/${DB_PARTITION_PROXY}/toxics/db-partition`);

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
// FLAG_OFF(이전 release 의 payment-process flag false)에서는 단일 transaction 경로라 checkout_payment_process 행이 없다.
const orderConverged = (s) => s && s.checkout === 'PAID' && s.order === 'PAID' && (s.cpStatus === 'DONE' || (FLAG_OFF && s.cpStatus === '')) && (s.opStatus === '' || s.opStatus === 'DONE');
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
const refundConverged = (rs) => rs && rs.length >= 1 && rs.every((r) => r.paymentStatus === 'COMPLETED' && (r.rpStatus === 'DONE' || (FLAG_OFF && r.rpStatus === ''))
  && r.opState === 'COMPLETED' && (r.outboxStatus === '' || r.outboxStatus === 'DONE') && (r.payOutboxStatus === '' || r.payOutboxStatus === 'DONE'));
/** Kafka 경로: 환불 command outbox 와 환불 결과 event outbox 가 둘 다 행이 있고 DONE 이어야 한다(행이 없으면 Kafka 경로를 지나지 않은 것). */
const refundConvergedKafka = (rs) => refundConverged(rs) && rs.every((r) => r.outboxStatus === 'DONE' && r.payOutboxStatus === 'DONE');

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
async function convergeRefund(rec, timeoutMs = CONVERGE_MS, accept = refundConverged) {
  const { value, ok } = await waitUntil(() => refundState(rec.orderId), accept, timeoutMs);
  rec.refundFinal = value;
  rec.refundConverged = ok;
  rec.refundConvergedMs = ok ? now() - rec.refundT0 : null;
}

// ---------- 감사: 중복과 정체 검사 ----------
const providerCounts = async (rec) => {
  const owner = rec.campaignOrder ? `order_id = '${rid(rec.orderId)}'` : `checkout_id = '${rid(rec.checkoutId)}'`;
  const row = sql(`SELECT provider_order_id FROM payment_attempt WHERE ${owner}`);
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
  const checkoutIds = recs.filter((r) => r.checkoutId && !r.campaignOrder).map((r) => `'${rid(r.checkoutId)}'`).join(',');
  const orderIds = recs.filter((r) => r.campaignOrder).map((r) => `'${rid(r.orderId)}'`).join(',');
  const total = { attemptsPerCheckoutOver1: 0, captureJournalsOver1: 0, operationsPerRefundOver1: 0, refundsPerKeyOver1: 0 };
  const num = (q) => Number(sql(q));
  if (checkoutIds) {
    total.attemptsPerCheckoutOver1 += num(`SELECT count(*) FROM (SELECT checkout_id FROM payment_attempt WHERE checkout_id IN (${checkoutIds}) GROUP BY 1 HAVING count(*) > 1) t`);
    total.captureJournalsOver1 += num(`SELECT count(*) FROM (SELECT checkout_id FROM settlement_journal WHERE checkout_id IN (${checkoutIds}) AND source_refund_id IS NULL AND source_payout_id IS NULL GROUP BY 1 HAVING count(*) > 1) t`);
    total.operationsPerRefundOver1 += num(`SELECT count(*) FROM (SELECT a.attempt_id FROM payment_attempt a JOIN payment_refund_operation o ON o.attempt_id = a.attempt_id
      WHERE a.checkout_id IN (${checkoutIds}) GROUP BY a.attempt_id, a.checkout_id
      HAVING count(*) > (SELECT count(*) FROM order_refund_request r JOIN purchase_order po ON po.order_id = r.order_id WHERE po.checkout_id = a.checkout_id)) t`);
    total.refundsPerKeyOver1 += num(`SELECT count(*) FROM (SELECT r.order_id, r.idempotency_key FROM order_refund_request r JOIN purchase_order po ON po.order_id = r.order_id
      WHERE po.checkout_id IN (${checkoutIds}) GROUP BY 1, 2 HAVING count(*) > 1) t`);
  }
  if (orderIds) {
    // campaign 주문은 payment_attempt 와 capture 분개가 order_id 소유다(source_order_id, source_attempt_id).
    total.attemptsPerCheckoutOver1 += num(`SELECT count(*) FROM (SELECT order_id FROM payment_attempt WHERE order_id IN (${orderIds}) GROUP BY 1 HAVING count(*) > 1) t`);
    total.captureJournalsOver1 += num(`SELECT count(*) FROM (SELECT source_order_id FROM settlement_journal WHERE source_order_id IN (${orderIds}) AND source_refund_id IS NULL AND source_payout_id IS NULL GROUP BY 1 HAVING count(*) > 1) t`);
    total.operationsPerRefundOver1 += num(`SELECT count(*) FROM (SELECT a.attempt_id FROM payment_attempt a JOIN payment_refund_operation o ON o.attempt_id = a.attempt_id
      WHERE a.order_id IN (${orderIds}) GROUP BY a.attempt_id, a.order_id
      HAVING count(*) > (SELECT count(*) FROM order_refund_request r WHERE r.order_id = a.order_id)) t`);
    total.refundsPerKeyOver1 += num(`SELECT count(*) FROM (SELECT order_id, idempotency_key FROM order_refund_request WHERE order_id IN (${orderIds}) GROUP BY 1, 2 HAVING count(*) > 1) t`);
  }
  return total;
}
function stuckRows() {
  return Object.fromEntries(QUEUE_COLUMNS.map((name, i) => [name, Number(sql(QUEUE_SQL).split('\t')[i])]));
}
const processFailedRows = () => Object.fromEntries(['checkout_payment_process', 'order_payment_process', 'refund_payment_process']
  .map((t) => [t, Number(sql(`SELECT count(*) FROM ${t} WHERE status = 'FAILED'`))]));

async function audit(label, recs, { expectedRefunds }) {
  const paid = recs.filter((r) => r.checkoutId || r.campaignOrder);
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

// ---------- 주문 일괄 처리와 병렬 도우미 ----------
/** buyers 한 명이 worker 하나. recs 를 앞에서부터 가져가 checkout 경로 주문을 끝까지(승인, capture, 수렴) 처리한다. */
async function runOrders(recs, catalog, buyers) {
  let next = 0;
  await Promise.all(buyers.map(async (buyer) => {
    while (next < recs.length) {
      const rec = recs[next]; next += 1;
      await runOrder(rec, catalog, buyer, rec.n);
      log(`order ${rec.n}/${recs.length}`, rec.error ? `ERROR ${rec.error}` : `ok e2e=${Math.round((rec.checkoutMs ?? 0) + rec.submitMs + rec.approveMs + rec.convergedMs)}ms`);
    }
  }));
}
/** items 를 limit 개씩 병렬로 fn 에 넘긴다. */
async function forEachLimited(items, limit, fn) {
  const queue = [...items];
  await Promise.all(Array.from({ length: Math.min(limit, queue.length) }, async () => {
    while (queue.length) await fn(queue.shift());
  }));
}
const buyerAccounts = async (count) => {
  const out = [];
  for (let i = 0; i < count; i += 1) out.push(await account('buyer', i));
  return out;
};

// ---------- 단계: load ----------
async function phaseLoad() {
  const startedAtMs = Date.now();
  const catalog = await setupCatalog();
  const buyers = [];
  for (let i = 0; i < CONCURRENCY; i += 1) buyers.push(await account('buyer', i));
  const sampler = startSampler();
  const recs = Array.from({ length: N_ORDERS }, (_, i) => ({ n: i + 1 }));
  const loadStart = now();
  const loadStartedAtMs = Date.now();
  await runOrders(recs, catalog, buyers);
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
  // 기본값 경로(outbox flag 기본 true)에서는 환불 대상의 두 outbox 행이 있어야 하고 전부 DONE 이어야 한다. flag false 경로는 행 0.
  const refundOrderIds = refundTargets.length === 0 ? '' : idList(refundTargets);
  const outboxStats = refundTargets.length === 0 ? [] : rows(sql(`SELECT 'refund_payment_outbox', status, count(*), max(attempts), count(*) FILTER (WHERE attempts > 1) FROM refund_payment_outbox
      WHERE order_id IN (${refundOrderIds}) GROUP BY status
    UNION ALL SELECT 'payment_refund_result_outbox', ob.status, count(*), max(ob.attempts), count(*) FILTER (WHERE ob.attempts > 1) FROM payment_refund_result_outbox ob
      JOIN order_refund_request r ON r.payment_refund_operation_id = ob.refund_operation_id WHERE r.order_id IN (${refundOrderIds}) GROUP BY ob.status`))
    .map(([table, status, count, maxAttempts, over1]) => ({ table, status, count: Number(count), maxAttempts: Number(maxAttempts), rowsWithAttemptsOver1: Number(over1) }));
  const inbox = rows(sql(`SELECT consumer, status, count(*), max(attempts) FROM event_inbox WHERE consumer IN ('refund-payment-event', 'payment-refund-result') GROUP BY consumer, status ORDER BY consumer, status`))
    .map(([consumer, status, count, maxAttempts]) => ({ consumer, status, count: Number(count), maxAttempts: Number(maxAttempts) }));
  observe('L', 'outbox 상태별 행 수와 attempts', outboxStats);
  observe('L', 'event_inbox', inbox);
  const outboxTotal = (table, doneOnly = false) => outboxStats.filter((r) => r.table === table && (!doneOnly || r.status === 'DONE')).reduce((a, r) => a + r.count, 0);
  if (outboxTotal('refund_payment_outbox') > 0 || outboxTotal('payment_refund_result_outbox') > 0) {
    check('L5', `outbox ${refundTargets.length}행 전부 DONE(refund command, result event)`,
      [{ rows: refundTargets.length, done: refundTargets.length }, { rows: refundTargets.length, done: refundTargets.length }],
      [{ rows: outboxTotal('refund_payment_outbox'), done: outboxTotal('refund_payment_outbox', true) },
        { rows: outboxTotal('payment_refund_result_outbox'), done: outboxTotal('payment_refund_result_outbox', true) }]);
  }
  if (FLAG_OFF) {
    // flag false 경로가 실제로 지났는지: 세 process 표에 행이 생기지 않아야 한다(행이 있으면 process manager 경로를 지난 것).
    const processRows = Object.fromEntries(['checkout_payment_process', 'order_payment_process', 'refund_payment_process'].map((t) => [t, Number(sql(`SELECT count(*) FROM ${t}`))]));
    check('L4', 'flag false 경로 확인: 세 process 표의 행 0', { checkout_payment_process: 0, order_payment_process: 0, refund_payment_process: 0 }, processRows);
  }
  const backlog = Object.fromEntries(QUEUE_COLUMNS.map((c) => [c, maxOf(sampler.samples, c)]));
  const lastActivityMs = Math.max(...recs.map((r) => (r.captureStartedAtMs ?? 0) + (r.captureMs ?? 0)), ...refundTargets.map((r) => (r.refundRequestedAtMs ?? 0) + (r.refundApiMs ?? 0)));
  // 마지막 요청 응답 뒤 모든 큐가 0 이 된 첫 표본까지
  const drainSample = sampler.samples.find((s) => s.atMs >= lastActivityMs && !s.unavailable && QUEUE_COLUMNS.every((c) => s[c] === 0));
  capture('load', startedAtMs, finishedAtMs + 2000);
  const result = {
    phase: 'load', params: { N_ORDERS, CONCURRENCY, REFUND_EVERY, unitPriceWon: UNIT_PRICE_WON, flagOff: FLAG_OFF },
    ordersWallSeconds: ordersDoneMs / 1000, ordersPerMinute: (N_ORDERS / (ordersDoneMs / 1000)) * 60,
    refundWallSeconds: (refundsDoneAtMs - refundStartedAtMs) / 1000,
    hostLoad1: loadStats(sampler.samples), orders, refunds, audit: auditResult, outbox: outboxStats, inbox, maxBacklog: backlog, drainAfterLastResponseMs: drainSample ? drainSample.atMs - lastActivityMs : null,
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
    } else if (kind === 'dbpartition') {
      await applyDbPartition();
      const appliedAtMs = Date.now();
      event(`${label}:db-partition-applied`, { trigger, claims, waitedMs: appliedAtMs - t0, lastSampleAgeMs: queueBefore ? Date.now() - queueBefore.atMs : null, queueBefore });
      // 단절 구간의 Hikari 상태(active, pending)를 1초 간격으로 표집한다.
      const hikari = { samples: 0, maxActive: 0, maxPending: 0, last: null };
      const deadline = Date.now() + DB_PARTITION_SECONDS * 1000;
      while (Date.now() < deadline) {
        const text = await prometheusText();
        const active = parseMetric(text, 'hikaricp_connections_active');
        const pending = parseMetric(text, 'hikaricp_connections_pending');
        if (active !== null || pending !== null) {
          hikari.samples += 1;
          hikari.maxActive = Math.max(hikari.maxActive, active ?? 0);
          hikari.maxPending = Math.max(hikari.maxPending, pending ?? 0);
          hikari.last = { active, pending };
        }
        await sleep(Math.max(100, Math.min(1000, deadline - Date.now())));
      }
      await clearDbPartition();
      event(`${label}:db-partition-cleared`, { heldMs: Date.now() - appliedAtMs, hikari });
    } else if (kind === 'sigterm') {
      appPid = listenerPid();
      const sentAtMs = Date.now();
      event(`${label}:sigterm-sent`, { trigger, claims, waitedMs: sentAtMs - t0, lastSampleAgeMs: queueBefore ? Date.now() - queueBefore.atMs : null, queueBefore });
      process.kill(appPid, 'SIGTERM');
      let exited = false;
      for (let i = 0; i < 180; i += 1) { if (!alive(appPid)) { exited = true; break; } await sleep(250); }
      const exitMs = Date.now() - sentAtMs;
      if (!exited) {
        process.kill(appPid, 'SIGKILL');
        for (let i = 0; i < 40; i += 1) { if (!alive(appPid)) break; await sleep(250); }
      }
      event(`${label}:sigterm-exited`, { exitMs, graceful: exited });
      restarts += 1;
      spawnApp();
      if (!(await healthy(180_000))) throw new Error('재기동한 ATLAS 가 180초 안에 healthy 가 되지 않았다');
      event(`${label}:restarted`, { downMs: Date.now() - sentAtMs });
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
  const label = kind === 'dbpause' ? 'D' : kind === 'dbpartition' ? 'P' : kind === 'sigterm' ? 'T' : 'K';
  check(`${label}1`, `장애 wave 주문 ${live1.length}건 수렴`, live1.length, live1.filter((r) => r.converged).length);
  check(`${label}2`, `대조 wave 주문 ${live2.length}건 수렴`, live2.length, live2.filter((r) => r.converged).length);
  check(`${label}3`, `환불 ${refundTargets.length}건 수렴`, refundTargets.length, refundTargets.filter((r) => r.refundConverged).length);
  const auditResult = await audit(`${label}4`, recs, { expectedRefunds: refundTargets.length });
  capture(kind, startedAtMs, finishedAtMs + 2000);
  writeFileSync(`${RESULTS_DIR}/${kind}-orders.json`, JSON.stringify(recs.map(publicRec), null, 1), { mode: 0o600 });
  writeFileSync(`${RESULTS_DIR}/${kind}-backlog-samples.json`, JSON.stringify(sampler.samples), { mode: 0o600 });
  return {
    phase: kind, params: { DB_PAUSE_SECONDS, DB_PARTITION_SECONDS, CONVERGE_MS }, events, orders,
    logCounts: kind === 'dbpartition' || kind === 'sigterm' ? {
      connectionNotAvailable: appLogCount(/Connection is not available/),
      cannotGetJdbc: appLogCount(/CannotGetJdbcConnectionException/),
      sqlTransient: appLogCount(/SQLTransientConnectionException/),
      gracefulShutdownStart: appLogCountAll(/Commencing graceful shutdown/),
      gracefulShutdownComplete: appLogCountAll(/Graceful shutdown complete/),
    } : undefined,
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
  if (process.env.REDEPLOY_UNDO_SQL) {
    // 이전 release jar 를 띄우기 전에 DB rollback 스크립트를 실행한 뒤 같은 jar 가 다시 적용하는지 관찰한다(EXP-242).
    execFileSync('docker', ['exec', '-i', PG_CONTAINER, 'psql', '-q', '-U', 'atlas', '-d', 'atlas', '-v', 'ON_ERROR_STOP=1'],
      { input: readFileSync(process.env.REDEPLOY_UNDO_SQL), timeout: 60_000 });
    observe('R2', '이전 jar 기동 전 rollback SQL 실행 파일', process.env.REDEPLOY_UNDO_SQL);
  }
  spawnApp({ ATLAS_APP_JAR: rollbackJar }, 'application-redeploy.log');
  let redeployKill = null;
  if (REDEPLOY_KILL_AT_MS > 0) {
    // 이전 jar 기동 구간(포트 listen 전 또는 기동 중)에 JVM 을 kill -9 하고 같은 jar 를 다시 띄운다.
    await sleep(REDEPLOY_KILL_AT_MS);
    const healthyBefore = await fetch(`${BASE}/actuator/health`, { signal: AbortSignal.timeout(1000) }).then((r) => r.ok).catch(() => false);
    let listener = null;
    try { listener = listenerPid(); } catch { /* 아직 listen 전 */ }
    const target = listener ?? appPid;
    const aliveBefore = alive(target);
    process.kill(target, 'SIGKILL');
    const killedAtMs = Date.now();
    for (let i = 0; i < 40 && alive(target); i += 1) await sleep(250);
    redeployKill = { atMs: killedAtMs - downAtMs, healthyBefore, listeningBefore: Boolean(listener), pidSource: listener ? 'listener' : 'spawn', aliveBefore, stoppedMs: Date.now() - killedAtMs };
    observe('R2', '이전 jar 기동 중 kill -9(재배포 시작 뒤 ms, listen/healthy 여부, 종료 소요 ms)', redeployKill);
    restarts += 1;
    spawnApp({ ATLAS_APP_JAR: rollbackJar }, 'application-redeploy.log');
  }
  const up = await healthy(150_000);
  observe('R2', '이전 release jar 가 같은 DB 에서 150초 안에 healthy', up);
  observe('R2', '이전 jar 기동 소요 ms', Date.now() - downAtMs);
  const digest = startupDigest('application-redeploy.log', 12);
  if (up) observe('R2', '이전 jar 기동 뒤 flyway_schema_history 최대 version/적용 건수', schemaVersion());
  observe('R2', '이전 jar 기동 로그(Flyway, 오류 줄만)', digest);
  const result = { phase: 'redeploy', params: { REDEPLOY_KILL_AT_MS }, startedHealthy: up, startupDigest: digest, redeployKill, orderOnCurrentJar: { converged: recA.converged } };
  let recB = null;
  if (up) {
    recB = { n: 2, wave: 'previous-jar' };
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
  capture('redeploy-kill', startedAtMs - 15_000, Date.now() + 3000);
  writeFileSync(`${RESULTS_DIR}/redeploy-orders.json`, JSON.stringify([recA, recB].filter((r) => r && r.checkoutId).map(publicRec), null, 1), { mode: 0o600 });
  return result;
}


// ---------- Kafka 도우미 ----------
const kafkaTool = (script, args) => execFileSync('docker', ['exec', KAFKA_ADMIN_CONTAINER, `/opt/kafka/bin/${script}`, '--bootstrap-server', 'localhost:9092', ...args], { encoding: 'utf8', timeout: 60_000 });
/** topic 의 모든 partition 끝 offset 합(= 지금까지 쓴 record 수, 보관 기간 안에서 삭제가 없다는 전제). */
const topicEndOffsets = (topic) => kafkaTool('kafka-get-offsets.sh', ['--topic', topic]).trim().split('\n').filter(Boolean).reduce((sum, line) => sum + Number(line.split(':')[2]), 0);
/** consumer group 의 partition 별 LAG 합. 할당이 없으면(`-`) 0 으로 센다. */
function groupLag(group) {
  const out = kafkaTool('kafka-consumer-groups.sh', ['--describe', '--group', group]);
  let lag = 0; let partitions = 0;
  for (const line of out.split('\n')) {
    const cols = line.trim().split(/\s+/);
    if (cols.length >= 6 && cols[0] === group && /^\d+$/.test(cols[2])) { partitions += 1; lag += /^\d+$/.test(cols[5]) ? Number(cols[5]) : 0; }
  }
  return { partitions, lag };
}
/**
 * topic 의 record 를 처음부터 읽어(group 없이) event-id header 별 개수를 센다. 같은 event-id 가 둘 이상이면 중복 발행이다(at-least-once 에서 허용되는 모양).
 * event-id 는 앱 내부 UUID 이고 PayPal 식별자와 payload 는 남기지 않는다.
 */
function topicEventIds(topic) {
  const out = execFileSync('docker', ['exec', KAFKA_ADMIN_CONTAINER, '/opt/kafka/bin/kafka-console-consumer.sh', '--bootstrap-server', 'localhost:9092', '--topic', topic, '--from-beginning',
    '--timeout-ms', '8000', '--property', 'print.partition=true', '--property', 'print.offset=true', '--property', 'print.headers=true'], { encoding: 'utf8', timeout: 60_000, stdio: ['ignore', 'pipe', 'ignore'] });
  const seen = new Map();
  for (const line of out.split('\n')) {
    const cols = line.split('\t');
    if (cols.length < 4) continue;
    const id = /event-id:([0-9a-f-]{36})/i.exec(cols[2])?.[1];
    if (!id) continue;
    seen.set(id, [...(seen.get(id) ?? []), `${cols[0].replace('Partition:', 'p')}${cols[1].replace('Offset:', '@')}`]);
  }
  const duplicates = [...seen.entries()].filter(([, where]) => where.length > 1).map(([id, where]) => ({ eventId: id, records: where }));
  return { records: [...seen.values()].reduce((a, w) => a + w.length, 0), distinctEventIds: seen.size, duplicateEventIds: duplicates.length, duplicates };
}
const pauseKafka = () => execFileSync('docker', ['pause', KAFKA_CONTAINER], { stdio: 'ignore' });
const unpauseKafka = () => execFileSync('docker', ['unpause', KAFKA_CONTAINER], { stdio: 'ignore' });
const REFUND_TOPICS = { refund: 'atlas.refund.events', refundDlq: 'atlas.refund.events.dlq', payment: 'atlas.payment.events', paymentDlq: 'atlas.payment.events.dlq' };
const REFUND_GROUPS = { refund: 'atlas-refund-payment-event-consumer', payment: 'atlas-order-refund-result-consumer' };
const idList = (recs) => recs.map((r) => `'${rid(r.orderId)}'`).join(',');
/** actuator prometheus 본문(앱 metric 은 /actuator/metrics 가 아니라 이 경로로만 노출한다). 실패하면 null. */
async function prometheusText() {
  try {
    const res = await fetch(`${BASE}/actuator/prometheus`, { signal: AbortSignal.timeout(3000) });
    return res.ok ? await res.text() : null;
  } catch { return null; }
}
/** prometheus 본문에서 이름이 같고 라벨 문자열을 포함하는 시계열 값의 합. 시계열이 없으면 null. */
async function metric(name, labelContains = '') { return parseMetric(await prometheusText(), name, labelContains); }
function parseMetric(text, name, labelContains = '') {
  if (text === null) return null;
  let sum = null;
  for (const line of text.split('\n')) {
    if (line.startsWith('#') || !(line.startsWith(`${name}{`) || line.startsWith(`${name} `))) continue;
    if (labelContains && !line.includes(labelContains)) continue;
    const value = Number(line.slice(line.lastIndexOf(' ') + 1));
    if (Number.isFinite(value)) sum = (sum ?? 0) + value;
  }
  return sum;
}

// ---------- 단계: kafka ----------
async function phaseKafka() {
  const startedAtMs = Date.now();
  const catalog = await setupCatalog();
  const buyers = await buyerAccounts(CONCURRENCY);
  const sampler = startSampler();
  const events = [];
  const event = (name, extra = {}) => { events.push({ name, atMs: Date.now(), ...extra }); log('EVENT', name, JSON.stringify(extra)); };
  const recs = Array.from({ length: KAFKA_ORDERS }, (_, i) => ({ n: i + 1 }));
  const loadStart = now();
  await runOrders(recs, catalog, buyers);
  const ordersWallSeconds = (now() - loadStart) / 1000;
  event('orders:settled');
  check('K1', `주문 ${KAFKA_ORDERS}건 전부 PAID 와 process DONE 수렴`, KAFKA_ORDERS, recs.filter((r) => r.converged).length);
  const targets = recs.filter((r) => r.converged).slice(0, KAFKA_REFUNDS);
  const controlTargets = targets.slice(0, Math.floor(targets.length / 2));
  const faultTargets = targets.slice(controlTargets.length);
  const offsetsBeforeRefunds = Object.fromEntries(Object.entries(REFUND_TOPICS).map(([k, t]) => [k, topicEndOffsets(t)]));

  // 대조 wave: 장애 없이 CONCURRENCY 건씩
  for (const rec of controlTargets) await prepareRefund(rec, catalog);
  event('control:refund-fired', { requests: controlTargets.length });
  await forEachLimited(controlTargets, CONCURRENCY, async (rec) => {
    await requestRefund(rec, catalog, `${RUN}-refund-${rec.n}`);
    await convergeRefund(rec, CONVERGE_MS, refundConvergedKafka);
  });
  event('control:settled');

  // 장애 wave: 동시에 요청하고 provider 호출 claim 이 잡힌 순간 broker 를 pause 한다(5초 안에 claim 을 못 보면 그냥 건다).
  for (const rec of faultTargets) await prepareRefund(rec, catalog);
  const faultOrders = idList(faultTargets);
  event('fault:refund-fired', { requests: faultTargets.length });
  const calls = faultTargets.map((rec) => requestRefund(rec, catalog, `${RUN}-refund-${rec.n}`).catch((error) => { rec.refundError = error.message.slice(0, 120); }));
  const claimSql = `SELECT count(*) FROM payment_refund_operation o JOIN payment_attempt a ON a.attempt_id = o.attempt_id
    JOIN purchase_order po ON po.checkout_id = a.checkout_id WHERE po.order_id IN (${faultOrders}) AND o.provider_call_claim_until > now()`;
  const t0 = Date.now();
  let trigger = 'timeout'; let claims = 0;
  while (Date.now() - t0 < 5000) {
    claims = Number(trySql(claimSql) ?? 0);
    if (claims > 0) { trigger = 'claim'; break; }
    await sleep(30);
  }
  const snapshotSql = `SELECT
    (SELECT count(*) FROM refund_payment_outbox WHERE order_id IN (${faultOrders}) AND status = 'PENDING'),
    (SELECT count(*) FROM refund_payment_outbox WHERE order_id IN (${faultOrders}) AND status = 'PUBLISHED'),
    (SELECT count(*) FROM refund_payment_outbox WHERE order_id IN (${faultOrders}) AND status = 'DONE'),
    (SELECT count(*) FROM payment_refund_result_outbox ob JOIN order_refund_request r ON r.payment_refund_operation_id = ob.refund_operation_id WHERE r.order_id IN (${faultOrders})),
    (SELECT count(*) FROM order_refund_request WHERE order_id IN (${faultOrders}) AND payment_refund_status = 'COMPLETED')`;
  const snapshot = (trySql(snapshotSql) ?? '').split('\t').map(Number);
  const [outPending, outPublished, outDone, resultRows, ordersCompleted] = snapshot;
  const pausedAtMs = Date.now();
  const stopMode = KAFKA_STOP_CONTAINERS.length > 0;
  const faultContainers = stopMode ? KAFKA_STOP_CONTAINERS : [KAFKA_CONTAINER];
  const faultKind = stopMode ? (KAFKA_NETWORK_ISOLATE ? 'isolate' : KAFKA_KILL ? 'kill' : 'stop') : 'pause';
  const isolatedNetworks = new Map();
  if (stopMode) {
    for (const c of faultContainers) {
      if (KAFKA_NETWORK_ISOLATE) {
        const networks = execFileSync('docker', ['inspect', '-f', '{{range $k,$v := .NetworkSettings.Networks}}{{$k}} {{end}}', c], { encoding: 'utf8' }).trim().split(/\s+/).filter(Boolean);
        isolatedNetworks.set(c, networks);
        for (const n of networks) execFileSync('docker', ['network', 'disconnect', n, c], { stdio: 'ignore' });
      } else {
        execFileSync('docker', [KAFKA_KILL ? 'kill' : 'stop', ...(KAFKA_KILL ? [] : ['-t', '0']), c], { stdio: 'ignore' });
      }
    }
  } else pauseKafka();
  const faultStartEvent = faultKind === 'kill' ? 'fault:broker-killed' : faultKind === 'isolate' ? 'fault:broker-isolated' : stopMode ? 'fault:broker-stopped' : 'fault:broker-paused';
  event(faultStartEvent, { trigger, claims, waitedMs: pausedAtMs - t0, stopCount: stopMode ? faultContainers.length : 0,
    controllerStopped: stopMode && KAFKA_STOP_CONTROLLER, activeControllerNode: KAFKA_ACTIVE_CONTROLLER_NODE,
    refundOutbox: { pending: outPending, published: outPublished, done: outDone }, resultOutboxRows: resultRows, refundsAlreadyCompleted: ordersCompleted });
  await sleep(KAFKA_PAUSE_SECONDS * 1000);
  if (stopMode) {
    for (const c of faultContainers) {
      if (KAFKA_NETWORK_ISOLATE) {
        for (const n of isolatedNetworks.get(c) || []) execFileSync('docker', ['network', 'connect', n, c], { stdio: 'ignore' });
      } else {
        execFileSync('docker', ['start', c], { stdio: 'ignore' });
      }
    }
  } else unpauseKafka();
  const unpausedAtMs = Date.now();
  const faultEndEvent = faultKind === 'isolate' ? 'fault:broker-reconnected' : stopMode ? 'fault:broker-started' : 'fault:broker-unpaused';
  event(faultEndEvent, { pausedForMs: unpausedAtMs - pausedAtMs, stopCount: stopMode ? faultContainers.length : 0, controllerStopped: stopMode && KAFKA_STOP_CONTROLLER });
  if (stopMode) {
    // broker 가 다시 ISR 에 합류해 under-replicated partition 이 0이 될 때까지 최대 60초 기다린다.
    const deadline = Date.now() + 60_000;
    let underReplicated = -1;
    while (Date.now() < deadline) {
      try {
        const out = kafkaTool('kafka-topics.sh', ['--describe', '--under-replicated-partitions']);
        underReplicated = out.split('\n').filter((l) => l.includes('Topic:')).length;
        if (underReplicated === 0) break;
      } catch { /* 재시작 직후 admin 응답 실패 가능 */ }
      await sleep(2000);
    }
    event('fault:broker-in-sync', { underReplicated, waitedMs: Date.now() - unpausedAtMs });
  }
  await Promise.allSettled(calls);
  await Promise.all(faultTargets.map(async (rec) => {
    const first = await waitUntil(() => refundState(rec.orderId), refundConvergedKafka, 90_000);
    rec.refundConvergedWithoutRetry = first.ok;
    if (first.ok) rec.refundConvergedAfterUnpauseMs = Date.now() - unpausedAtMs;
    // 요청 응답이 오류였고 수렴하지 않았으면 같은 Idempotency-Key 로 한 번 재시도(판매자 클라이언트의 정상 재시도)
    if (!first.ok && rec.refundStatus !== 200) {
      rec.refundRetried = true;
      const t = rec.refundT0;
      const res = await requestRefund(rec, catalog, rec.refundKey ?? `${RUN}-refund-${rec.n}`);
      rec.refundRetryStatus = res.status;
      rec.refundT0 = t;
    }
    await convergeRefund(rec, CONVERGE_MS, refundConvergedKafka);
    if (rec.refundConverged && rec.refundConvergedAfterUnpauseMs === undefined) rec.refundConvergedAfterUnpauseMs = Date.now() - unpausedAtMs;
  }));
  event('fault:settled');

  // 드레인 확인: consumer group lag 0(offset commit 은 비동기라 최대 30초 기다린다)
  let lags = null;
  const lagDeadline = Date.now() + 30_000;
  do {
    lags = Object.fromEntries(Object.entries(REFUND_GROUPS).map(([k, g]) => [k, groupLag(g)]));
    if (Object.values(lags).every((l) => l.partitions > 0 && l.lag === 0)) break;
    await sleep(1000);
  } while (Date.now() < lagDeadline);
  // shadow 대사 scanner 가 한 주기 이상 돌 시간(KAFKA=1 이면 scanner 5초 간격)
  await sleep(12_000);
  await sampler.stop();
  const finishedAtMs = Date.now();

  const offsets = Object.fromEntries(Object.entries(REFUND_TOPICS).map(([k, t]) => [k, topicEndOffsets(t)]));
  const targetOrders = idList(targets);
  const outboxStats = rows(sql(`SELECT 'refund_payment_outbox', status, count(*), max(attempts), count(*) FILTER (WHERE attempts > 1) FROM refund_payment_outbox WHERE order_id IN (${targetOrders}) GROUP BY status
    UNION ALL SELECT 'payment_refund_result_outbox', ob.status, count(*), max(ob.attempts), count(*) FILTER (WHERE ob.attempts > 1) FROM payment_refund_result_outbox ob
      JOIN order_refund_request r ON r.payment_refund_operation_id = ob.refund_operation_id WHERE r.order_id IN (${targetOrders}) GROUP BY ob.status`))
    .map(([table, status, count, maxAttempts, over1]) => ({ table, status, count: Number(count), maxAttempts: Number(maxAttempts), rowsWithAttemptsOver1: Number(over1) }));
  const inbox = rows(sql(`SELECT consumer, status, count(*), max(attempts) FROM event_inbox WHERE consumer IN (SELECT DISTINCT consumer FROM event_inbox) GROUP BY consumer, status ORDER BY consumer, status`))
    .map(([consumer, status, count, maxAttempts]) => ({ consumer, status, count: Number(count), maxAttempts: Number(maxAttempts) }));
  const findings = rows(sql(`SELECT check_name, status, count(*) FROM reconciliation_finding GROUP BY 1, 2 ORDER BY 1, 2`)).map(([check, status, count]) => ({ check, status, count: Number(count) }));
  const mismatchRows = Number(sql(`SELECT count(*) FROM payment_refund_result_outbox ob JOIN order_refund_request r ON r.payment_refund_operation_id = ob.refund_operation_id
    WHERE ob.status = 'DONE' AND (r.payment_refund_status <> ob.result_status OR r.amount_won <> ob.amount_won)`));
  const promBody = await prometheusText();
  const schedulerMetricNames = promBody === null ? null : [...new Set(promBody.split('\n').filter((l) => /^(tasks_scheduled|[a-z_]*reconcil)/i.test(l)).map((l) => l.split(/[{ ]/)[0]))];
  const scannerRuns = await metric('tasks_scheduled_execution_seconds_count', 'code_function="scan"');
  const kafkaWarnLines = appLogCount(/kafka|Producer|Consumer|Sender|NetworkClient/i);
  const topicDump = { refund: topicEventIds(REFUND_TOPICS.refund), payment: topicEventIds(REFUND_TOPICS.payment) };
  const duplicateCounters = { refundConsumer: await metric('atlas_refund_outbox_consumer_outcomes_total', 'outcome="duplicate"'), paymentConsumer: await metric('atlas_payment_outbox_consumer_outcomes_total', 'outcome="duplicate"') };
  const outboxTotals = { refundOutbox: outboxStats.filter((r) => r.table === 'refund_payment_outbox'), resultOutbox: outboxStats.filter((r) => r.table === 'payment_refund_result_outbox') };

  check('K2', `대조 wave 환불 ${controlTargets.length}건 Kafka 경로(두 outbox DONE) 수렴`, controlTargets.length, controlTargets.filter((r) => r.refundConverged).length);
  check('K3', `broker pause wave 환불 ${faultTargets.length}건 Kafka 경로 수렴`, faultTargets.length, faultTargets.filter((r) => r.refundConverged).length);
  const auditResult = await audit('K4', recs, { expectedRefunds: targets.length });
  check('K5', `환불 outbox ${targets.length}행 전부 DONE, 결과 event outbox ${targets.length}행 전부 DONE`,
    [{ rows: targets.length, done: targets.length }, { rows: targets.length, done: targets.length }],
    [{ rows: outboxTotals.refundOutbox.reduce((a, r) => a + r.count, 0), done: outboxTotals.refundOutbox.filter((r) => r.status === 'DONE').reduce((a, r) => a + r.count, 0) },
      { rows: outboxTotals.resultOutbox.reduce((a, r) => a + r.count, 0), done: outboxTotals.resultOutbox.filter((r) => r.status === 'DONE').reduce((a, r) => a + r.count, 0) }]);
  check('K6', 'DLQ topic 2개(refund, payment)의 record 0', [0, 0], [offsets.refundDlq, offsets.paymentDlq]);
  check('K7', '드레인 뒤 consumer group lag 0(두 group, partition 할당 있음)', { refund: 0, payment: 0 }, { refund: lags.refund.partitions > 0 ? lags.refund.lag : -1, payment: lags.payment.partitions > 0 ? lags.payment.lag : -1 });
  check('K8', 'shadow 대사: REFUND_RESULT_EVENT_NOT_DELIVERED, REFUND_RESULT_OUTBOX_ORDER_MISMATCH OPEN finding 0과 직접 SQL 대조 불일치 0',
    [0, 0, 0], [findings.filter((f) => f.check === 'REFUND_RESULT_EVENT_NOT_DELIVERED' && f.status === 'OPEN').reduce((a, f) => a + f.count, 0),
      findings.filter((f) => f.check === 'REFUND_RESULT_OUTBOX_ORDER_MISMATCH' && f.status === 'OPEN').reduce((a, f) => a + f.count, 0), mismatchRows]);
  check('K9', `Kafka 로 환불 command event ${targets.length}건 이상, 결과 event ${targets.length}건 이상 전달(이 단계 주문 수 기준)`, [true, true],
    [offsets.refund - offsetsBeforeRefunds.refund >= targets.length, offsets.payment - offsetsBeforeRefunds.payment >= targets.length]);
  const inboxDone = (consumer) => inbox.filter((r) => r.consumer === consumer && r.status === 'DONE').reduce((a, r) => a + r.count, 0);
  check('K10', `topic 의 distinct event-id 가 환불 ${targets.length}건, 결과 ${targets.length}건과 같고 event_inbox DONE 이 소비자별 ${targets.length}행(발행 event 와 소비 event 비교)`,
    [targets.length, targets.length, targets.length, targets.length],
    [topicDump.refund.distinctEventIds, topicDump.payment.distinctEventIds, inboxDone('refund-payment-event'), inboxDone('payment-refund-result')]);
  observe('K', 'topic 끝 offset 합(환불 시작 전 → 끝)', { before: offsetsBeforeRefunds, after: offsets });
  observe('K', 'consumer group lag', lags);
  observe('K', 'outbox 상태별 행 수와 attempts', outboxTotals);
  observe('K', 'event_inbox', inbox);
  observe('K', 'reconciliation_finding 전체(check, status, 건수)', findings);
  observe('K', 'scanner 실행 횟수(prometheus tasks_scheduled_execution_seconds_count, code_function=scan, null 은 시계열 없음)', scannerRuns);
  observe('K', 'topic 의 event-id 별 record(refund, payment). duplicateEventIds 는 같은 event-id 로 둘 이상 발행된 수', topicDump);
  observe('K', 'consumer inbox duplicate 처리 횟수(metric outcome=duplicate, null 은 시계열 없음)', duplicateCounters);
  observe('K', 'prometheus metric 이름 중 tasks_scheduled 또는 reconcil 로 시작', schedulerMetricNames);
  observe('K', '앱 로그의 Kafka 관련 WARN, ERROR 줄 수(내용 제외)', kafkaWarnLines);
  capture('kafka', startedAtMs, finishedAtMs + 2000);
  writeFileSync(`${RESULTS_DIR}/kafka-orders.json`, JSON.stringify(recs.map(publicRec), null, 1), { mode: 0o600 });
  writeFileSync(`${RESULTS_DIR}/kafka-backlog-samples.json`, JSON.stringify(sampler.samples), { mode: 0o600 });
  return {
    phase: 'kafka', params: { KAFKA_ORDERS, KAFKA_REFUNDS, KAFKA_PAUSE_SECONDS, CONCURRENCY, CONVERGE_MS, brokerFault: faultKind,
      stopCount: stopMode ? faultContainers.length : 0, controllerStopped: stopMode && KAFKA_STOP_CONTROLLER, activeControllerNode: KAFKA_ACTIVE_CONTROLLER_NODE }, events, ordersWallSeconds,
    orders: summarizeOrders(recs), control: summarizeRefunds(controlTargets), fault: summarizeRefunds(faultTargets),
    faultDetail: faultTargets.map((r) => ({ n: r.n, firstApiHttp: r.refundFirstStatus ?? 'none', firstApiMs: r.refundFirstApiMs, error: r.refundError, convergedWithoutRetry: r.refundConvergedWithoutRetry,
      retried: Boolean(r.refundRetried), retryHttp: r.refundRetryStatus, converged: r.refundConverged, convergedAfterUnpauseMs: r.refundConvergedAfterUnpauseMs, convergedFromRequestMs: r.refundConvergedMs })),
    controlDetail: controlTargets.map((r) => ({ n: r.n, apiHttp: r.refundStatus, apiMs: r.refundApiMs, convergedFromRequestMs: r.refundConvergedMs })),
    audit: auditResult, offsets, offsetsBeforeRefunds, lags, outbox: outboxTotals, inbox, findings, mismatchRows, scannerRuns, topicDump, duplicateCounters, kafkaWarnLines,
    hostLoad1: loadStats(sampler.samples), maxBacklog: Object.fromEntries(QUEUE_COLUMNS.map((c) => [c, maxOf(sampler.samples, c)])),
    window: { startedAtMs, finishedAtMs },
  };
}

// ---------- 단계: orderpay ----------
const CAMPAIGN_CONTROL_SQL = (orderId) => `SELECT o.state, COALESCE(t.status, ''), COALESCE(r.status, ''), COALESCE(a.state, ''),
    COALESCE(a.provider_order_id IS NOT NULL, false), COALESCE(a.provider_capture_id IS NOT NULL, false),
    (SELECT count(*) FROM order_payment_process op WHERE op.order_id = o.order_id),
    (SELECT count(*) FROM order_refund_request rr WHERE rr.order_id = o.order_id),
    (SELECT count(*) FROM settlement_journal sj WHERE sj.source_order_id = o.order_id)
  FROM purchase_order o
  LEFT JOIN admission_ticket t ON t.ticket_id = o.ticket_id
  LEFT JOIN payment_attempt a ON a.order_id = o.order_id
  LEFT JOIN inventory_reservation r ON r.order_id = o.order_id
  WHERE o.order_id = '${rid(orderId)}'`;
function campaignControlState(orderId) {
  const r = trySql(CAMPAIGN_CONTROL_SQL(orderId));
  if (!r) return null;
  const [order, ticket, reservation, attempt, hasProviderOrder, hasCapture, processRows, refundRows, journalRows] = r.split('\n')[0].split('\t');
  return { order, ticket, reservation, attempt, hasProviderOrder: hasProviderOrder === 't', hasCapture: hasCapture === 't',
    processRows: Number(processRows), refundRows: Number(refundRows), journalRows: Number(journalRows) };
}
async function runCampaignControl(catalog, campaign, buyer, n, kind) {
  const rec = { n, kind };
  try {
    const live = { ...buyer, accessToken: (await buyer.relogin()).accessToken };
    const started = await startCampaignOrder(catalog, campaign, live, n);
    rec.orderId = started.orderId; rec.ticketId = started.ticketId; rec.campaignOrder = true; rec.ticketStatusAtStart = started.ticketStatus;
    rec.before = campaignControlState(started.orderId);
    if (kind === 'cancel') {
      const res = await api('POST', `/api/orders/${started.orderId}/cancel`, { token: live.accessToken, headers: { 'Idempotency-Key': `${RUN}-cancel-${n}` } });
      rec.http = res.status;
    } else if (ORDERPAY_EXPIRE_NATURAL) {
      // checkout-window(PT10M)를 그대로 기다려 1초 주기 만료 sweep 이 처리하는지 관찰한다(EXP-242).
      rec.http = 'natural';
      rec.expiresAt = trySql(`SELECT checkout_expires_at FROM purchase_order WHERE order_id = '${rid(started.orderId)}'`)?.trim();
    } else {
      // 기본 checkout-window(PT10M)를 기다리지 않고 대상 주문의 만료 시각만 과거로 옮겨 1초 주기 만료 sweep 이 처리하게 한다.
      sql(`UPDATE purchase_order SET checkout_expires_at = now() - interval '1 second' WHERE order_id = '${rid(started.orderId)}'`);
      rec.http = 'time-shift';
    }
    const controlStartedAtMs = Date.now();
    const wantOrder = kind === 'cancel' ? 'CANCELLED' : 'EXPIRED';
    const wantTicket = kind === 'cancel' ? 'CHECKOUT_FAILED' : 'EXPIRED';
    const { value, ok } = await waitUntil(() => campaignControlState(started.orderId),
      (s) => s && s.order === wantOrder && s.ticket === wantTicket && s.reservation === 'RELEASED',
      kind === 'expire' && ORDERPAY_EXPIRE_NATURAL ? 13 * 60_000 : 30_000);
    rec.elapsedMs = Date.now() - controlStartedAtMs;
    rec.final = value; rec.converged = ok;
    const ticketRes = await api('GET', `/api/campaigns/${campaign.campaignId}/tickets/${started.ticketId}`, { token: live.accessToken });
    rec.ticketStatus = ticketRes.json?.status ?? `HTTP ${ticketRes.status}`;
    if (kind === 'cancel') {
      const again = await api('POST', `/api/orders/${started.orderId}/cancel`, { token: live.accessToken, headers: { 'Idempotency-Key': `${RUN}-cancel-${n}` } });
      rec.repeatHttp = again.status; rec.repeatState = again.json?.state;
    }
    if (!ok) rec.error = `control 수렴 실패 ${JSON.stringify(value)}`;
  } catch (error) {
    rec.error = error.message.slice(0, 200);
  }
  return rec;
}
const CAMPAIGN_STATE_SQL = (orderId) => `SELECT o.state, COALESCE(op.status, ''), COALESCE(op.outcome, ''), COALESCE(op.attempts, -1),
    COALESCE(op.completed_steps::text, '-') || '/' || COALESCE(op.required_steps::text, '-'), COALESCE(a.state, ''), COALESCE(a.provider_capture_id IS NOT NULL, false)
  FROM purchase_order o
  LEFT JOIN order_payment_process op ON op.order_id = o.order_id
  LEFT JOIN payment_attempt a ON a.order_id = o.order_id
  WHERE o.order_id = '${rid(orderId)}'`;
function campaignOrderState(orderId) {
  const r = trySql(CAMPAIGN_STATE_SQL(orderId));
  if (!r) return null;
  const [order, opStatus, opOutcome, opAttempts, steps, attempt, hasCapture] = r.split('\n')[0].split('\t');
  return { order, opStatus, opOutcome, opAttempts: Number(opAttempts), steps, attempt, hasCapture: hasCapture === 't' };
}
// FLAG_OFF(이전 release 의 order payment-process flag false)에서는 단일 transaction 경로라 order_payment_process 행이 없다.
const campaignConverged = (s) => s && s.order === 'PAID' && s.hasCapture && (FLAG_OFF ? s.opStatus === '' : s.opStatus === 'DONE' && s.opOutcome === 'PAID');

async function runCampaignOrder(rec, catalog, campaign, buyer, n) {
  try {
    const live = { ...buyer, accessToken: (await buyer.relogin()).accessToken };
    const t0 = now();
    const started = await startCampaignOrder(catalog, campaign, live, n);
    rec.orderId = started.orderId; rec.campaignOrder = true; rec.ticketStatus = started.ticketStatus; rec.totalWon = started.totalWon;
    rec.startMs = now() - t0;
    const t1 = now();
    const submit = await api('POST', `/api/orders/${rec.orderId}/payment`, { token: live.accessToken });
    rec.submitMs = now() - t1;
    rec.submitStatus = submit.status;
    const approvalUrl = submit.json?.paymentApprovalUrl;
    if (submit.status !== 200 || !approvalUrl) throw new Error(`주문 결제 제출 실패: HTTP ${submit.status} ${submit.json?.code ?? ''} paymentState=${submit.json?.paymentState ?? ''} state=${submit.json?.state ?? ''}`);
    const t2 = now();
    try { rec.returnPath = await approve(approvalUrl); } catch (error) { rec.approveRetried = true; rec.returnPath = await approve(approvalUrl); }
    rec.approveMs = now() - t2;
    const t3 = now();
    rec.captureStartedAtMs = Date.now();
    const ret = await api('GET', rec.returnPath, { timeoutMs: 120_000 });
    rec.captureMs = now() - t3;
    rec.captureStatus = ret.status;
    rec.captureBody = `${ret.json?.state ?? ''}/${ret.json?.paymentState ?? ''}/${ret.json?.ticketState ?? ''}`;
    const { value, ok } = await waitUntil(() => campaignOrderState(rec.orderId), campaignConverged, CONVERGE_MS);
    rec.final = value; rec.converged = ok;
    rec.convergedMs = ok ? now() - t3 : null;
    rec.applyMs = ok ? rec.convergedMs - rec.captureMs : null;
    if (!ok) rec.error = `capture: 수렴 실패 order=${value?.order} op=${value?.opStatus} http=${rec.captureStatus}`;
  } catch (error) {
    rec.error = `${rec.error ? `${rec.error}; ` : ''}${error.message.slice(0, 200)}`;
  }
  return rec;
}

async function phaseOrderpay() {
  const startedAtMs = Date.now();
  const catalog = await setupCatalog();
  const campaign = await setupCampaign(catalog);
  const buyers = await buyerAccounts(CONCURRENCY);
  const sampler = startSampler();
  const recs = Array.from({ length: ORDERPAY_ORDERS }, (_, i) => ({ n: i + 1 }));
  let next = 0;
  const wallStart = now();
  await Promise.all(buyers.map(async (buyer) => {
    while (next < recs.length) {
      const rec = recs[next]; next += 1;
      rec.buyerIdx = buyers.indexOf(buyer);
      await runCampaignOrder(rec, catalog, campaign, buyer, rec.n);
      log(`campaign order ${rec.n}/${recs.length}`, rec.error ? `ERROR ${rec.error}` : `ok capture=${Math.round(rec.captureMs)}ms apply=${Math.round(rec.applyMs)}ms`);
    }
  }));
  const wallSeconds = (now() - wallStart) / 1000;
  check('P1', `campaign 주문 ${ORDERPAY_ORDERS}건 전부 PAID, ${FLAG_OFF ? 'order_payment_process 행 없음' : 'order_payment_process DONE(outcome PAID)'}, capture id 저장`, ORDERPAY_ORDERS, recs.filter((r) => r.converged).length);
  const startedOrders = recs.filter((r) => r.orderId);
  const processStats = (startedOrders.length === 0 ? [] : rows(sql(`SELECT status, outcome, count(*), max(attempts), min(required_steps), max(required_steps), min(completed_steps), max(completed_steps) FROM order_payment_process
    WHERE order_id IN (${idList(startedOrders)}) GROUP BY 1, 2`))).map(([status, outcome, count, maxAttempts, minReq, maxReq, minDone, maxDone]) =>
    ({ status, outcome, count: Number(count), maxAttempts: Number(maxAttempts), requiredSteps: [Number(minReq), Number(maxReq)], completedSteps: [Number(minDone), Number(maxDone)] }));
  if (FLAG_OFF) check('P2', 'flag false 경로 확인: order_payment_process 행 0', 0, Number(sql('SELECT count(*) FROM order_payment_process')));
  else check('P2', 'order_payment_process 행이 주문 수와 같고 전부 DONE', [ORDERPAY_ORDERS, ORDERPAY_ORDERS], [processStats.reduce((a, r) => a + r.count, 0), processStats.filter((r) => r.status === 'DONE').reduce((a, r) => a + r.count, 0)]);
  const checkoutProcessRows = Number(sql('SELECT count(*) FROM checkout_payment_process'));
  observe('P', 'checkout_payment_process 행(이 DB 전체, campaign 단계만 돌렸으면 0)', checkoutProcessRows);
  observe('P', 'order_payment_process 행 요약', processStats);
  const ticketStates = {};
  // ticket 은 소유 구매자 token 으로만 조회된다(다른 구매자는 403).
  const ticketTokens = await Promise.all(buyers.map(async (b) => (await b.relogin()).accessToken));
  for (const rec of recs.filter((r) => r.orderId)) {
    const t = rid(sql(`SELECT ticket_id FROM purchase_order WHERE order_id = '${rid(rec.orderId)}'`));
    const res = await api('GET', `/api/campaigns/${campaign.campaignId}/tickets/${t}`, { token: ticketTokens[rec.buyerIdx] });
    const status = res.json?.status ?? `HTTP ${res.status}`;
    ticketStates[status] = (ticketStates[status] ?? 0) + 1;
  }
  observe('P', 'ticket 최종 상태 분포', ticketStates);

  // 환불: campaign 주문의 환불은 payment_refund 준비가 checkout 이 아니라 order 기준(prepareRefundOrder)이다.
  const refundTargets = recs.filter((r) => r.converged).slice(0, ORDERPAY_REFUNDS);
  for (const rec of refundTargets) await prepareRefund(rec, catalog);
  await Promise.all(refundTargets.map(async (rec) => { await requestRefund(rec, catalog, `${RUN}-refund-${rec.n}`); await convergeRefund(rec); }));
  check('P3', `campaign 주문 환불 ${refundTargets.length}건 COMPLETED 와 refund process DONE 수렴`, refundTargets.length, refundTargets.filter((r) => r.refundConverged).length);
  const controlRecs = [];
  if (ORDERPAY_CANCEL_ORDERS + ORDERPAY_EXPIRE_ORDERS > 0) {
    let ci = 0;
    for (let i = 0; i < ORDERPAY_CANCEL_ORDERS; i += 1) {
      const extraBuyer = await account('buyer', 50 + ci);
      controlRecs.push(await runCampaignControl(catalog, campaign, extraBuyer, 100 + ci, 'cancel'));
      ci += 1;
    }
    for (let i = 0; i < ORDERPAY_EXPIRE_ORDERS; i += 1) {
      const extraBuyer = await account('buyer', 50 + ci);
      controlRecs.push(await runCampaignControl(catalog, campaign, extraBuyer, 100 + ci, 'expire'));
      ci += 1;
    }
    observe('P', 'campaign 취소와 만료 주문 상태', controlRecs.map((r) => ({ n: r.n, kind: r.kind, http: r.http, repeatHttp: r.repeatHttp, repeatState: r.repeatState,
      converged: r.converged, error: r.error, ticketStatus: r.ticketStatus, elapsedMs: r.elapsedMs, expiresAt: r.expiresAt, before: r.before, final: r.final })));
    check('P5', `campaign 주문 취소 ${ORDERPAY_CANCEL_ORDERS}건과 만료 ${ORDERPAY_EXPIRE_ORDERS}건 수렴(주문 terminal, ticket 종료, 예약 RELEASED)`,
      ORDERPAY_CANCEL_ORDERS + ORDERPAY_EXPIRE_ORDERS, controlRecs.filter((r) => r.converged).length);
    check('P6', '취소와 만료 주문 capture 0, 환불 0, Sandbox 주문 생성 0, capture 분개 0, PENDING/FAILED process 0',
      { capture: 0, refund: 0, providerOrder: 0, journal: 0, pendingProcess: 0, failedProcess: 0 },
      { capture: controlRecs.filter((r) => r.final?.hasCapture).length, refund: controlRecs.reduce((a, r) => a + (r.final?.refundRows ?? 0), 0),
        providerOrder: controlRecs.filter((r) => r.final?.hasProviderOrder).length, journal: controlRecs.reduce((a, r) => a + (r.final?.journalRows ?? 0), 0),
        pendingProcess: Number(sql("SELECT count(*) FROM order_payment_process WHERE status = 'PENDING'")), failedProcess: Number(sql("SELECT count(*) FROM order_payment_process WHERE status = 'FAILED'")) });
  }
  await sleep(4000);
  await sampler.stop();
  const auditResult = await audit('P4', recs, { expectedRefunds: refundTargets.length });
  const finishedAtMs = Date.now();
  capture('orderpay', startedAtMs, finishedAtMs + 2000);
  writeFileSync(`${RESULTS_DIR}/orderpay-orders.json`, JSON.stringify(recs.map(publicRec), null, 1), { mode: 0o600 });
  writeFileSync(`${RESULTS_DIR}/orderpay-backlog-samples.json`, JSON.stringify(sampler.samples), { mode: 0o600 });
  const ok = recs.filter((r) => r.converged);
  return {
    phase: 'orderpay', params: { ORDERPAY_ORDERS, ORDERPAY_REFUNDS, ORDERPAY_CANCEL_ORDERS, ORDERPAY_EXPIRE_ORDERS, CONCURRENCY, unitPriceWon: UNIT_PRICE_WON }, wallSeconds,
    orders: { attempted: recs.length, converged: ok.length, errors: recs.filter((r) => r.error).map((r) => r.error), approveRetried: recs.filter((r) => r.approveRetried).length,
      captureHttp: Object.fromEntries([...new Set(recs.map((r) => r.captureStatus))].map((st) => [String(st), recs.filter((r) => r.captureStatus === st).length])),
      ticketStatusAtJoin: Object.fromEntries([...new Set(recs.map((r) => r.ticketStatus))].map((st) => [String(st), recs.filter((r) => r.ticketStatus === st).length])),
      ms: { start: stat(recs.map((r) => r.startMs)), submit: stat(recs.map((r) => r.submitMs)), approve: stat(recs.map((r) => r.approveMs)), capture: stat(recs.map((r) => r.captureMs)), apply: stat(ok.map((r) => r.applyMs)) } },
    refunds: summarizeRefunds(refundTargets), processStats, ticketStates, checkoutProcessRows, audit: auditResult,
    controls: controlRecs.map((r) => ({ n: r.n, kind: r.kind, http: r.http, repeatHttp: r.repeatHttp, repeatState: r.repeatState, converged: r.converged, error: r.error,
      ticketStatus: r.ticketStatus, before: r.before, final: r.final })),
    hostLoad1: loadStats(sampler.samples), maxBacklog: Object.fromEntries(QUEUE_COLUMNS.map((c) => [c, maxOf(sampler.samples, c)])),
  };
}

// ---------- 단계: saturation ----------
/** FX fixture INSERT 를 건마다 docker exec 로 띄우면 호스트 CPU 를 쓰므로 상주 psql 연결 하나로 보낸다(statement 뒤 표식 SELECT 를 기다려 커밋 순서를 지킨다). */
function createSqlPipe() {
  const child = spawn('docker', ['exec', '-i', PG_CONTAINER, 'psql', '-q', '-U', 'atlas', '-d', 'atlas', '-v', 'ON_ERROR_STOP=1', '-At'], { stdio: ['pipe', 'pipe', 'pipe'] });
  const waiting = new Map();
  let buffer = ''; let seq = 0; let stderr = '';
  child.stdout.on('data', (chunk) => {
    buffer += chunk;
    let idx;
    while ((idx = buffer.indexOf('\n')) >= 0) {
      const line = buffer.slice(0, idx).trim(); buffer = buffer.slice(idx + 1);
      const w = waiting.get(line);
      if (w) { waiting.delete(line); w.resolve(); }
    }
  });
  child.stderr.on('data', (chunk) => { stderr += chunk; });
  child.on('exit', () => { for (const w of waiting.values()) w.reject(new Error(`psql 종료: ${stderr.slice(0, 160)}`)); waiting.clear(); });
  return {
    run: (query) => new Promise((resolve, reject) => { seq += 1; const token = `pipe-${seq}`; waiting.set(token, { resolve, reject }); child.stdin.write(`${query}\nSELECT '${token}';\n`); }),
    close: () => { child.stdin.end(); },
  };
}
const statusOfError = (error) => Number(/HTTP (\d+)/.exec(error.message)?.[1] ?? 0);
const isProviderOrServerError = (status) => status === 0 || status === 429 || status >= 500;

async function satStep(workers, catalog, accounts, pipe) {
  // 로그인(PBKDF2)은 측정 구간 밖에서 끝낸다.
  const live = await Promise.all(accounts.slice(0, workers).map(async (b) => ({ ...b, accessToken: (await b.relogin()).accessToken })));
  const units = { checkout: [], submit: [] };
  const samples = [];
  let stop = false;
  const sampleLoop = (async () => {
    while (!stop) {
      const text = await prometheusText();
      samples.push({ atMs: Date.now(), cpu: parseMetric(text, 'process_cpu_usage'), hikariActive: parseMetric(text, 'hikaricp_connections_active'), hikariPending: parseMetric(text, 'hikaricp_connections_pending'),
        criticalLimit: parseMetric(text, 'atlas_http_load_shedding_limit', 'priority="critical"'), criticalInFlight: parseMetric(text, 'atlas_http_load_shedding_in_flight', 'priority="critical"'),
        load1: Math.round(loadavg()[0] * 100) / 100 });
      await sleep(2000);
    }
  })();
  const shedCounter = async (result) => (await metric('atlas_http_load_shedding_requests_total', `priority="critical",result="${result}"`)) ?? 0;
  const shedBefore = { shed: await shedCounter('shed'), wouldShed: await shedCounter('would_shed'), admitted: await shedCounter('admitted') };
  const startMs = Date.now();
  const deadlineMs = startMs + SAT_DURATION_S * 1000;
  let lastFinishMs = startMs;
  let degraded = 0;
  await Promise.all(live.map(async (buyer, w) => {
    for (let iter = 0; Date.now() < deadlineMs; iter += 1) {
      const t0 = now();
      let checkoutId;
      try {
        ({ checkoutId } = await createCheckout(catalog, buyer, `sat${workers}-${w}-${iter}`, 1, { sqlAsync: pipe.run }));
        units.checkout.push({ ms: now() - t0, status: 200 });
      } catch (error) {
        units.checkout.push({ ms: now() - t0, status: statusOfError(error), error: error.message.slice(0, 120) });
        await sleep(100);
        continue;
      }
      const t1 = now();
      const submit = await api('POST', `/api/checkouts/${checkoutId}/payment`, { token: buyer.accessToken });
      const hasUrl = Boolean(submit.json?.paymentApprovalUrl);
      units.submit.push({ ms: now() - t1, status: submit.status, noUrl: submit.status === 200 && !hasUrl, code: submit.json?.code,
        shape: submit.status === 200 && !hasUrl ? `state=${submit.json?.state ?? ''} paymentState=${submit.json?.paymentState ?? ''}` : undefined });
      if (submit.status === 200 && !hasUrl) degraded += 1;
      lastFinishMs = Math.max(lastFinishMs, Date.now());
    }
  }));
  stop = true;
  await sampleLoop;
  const elapsedS = (Math.max(lastFinishMs, Date.now()) - startMs) / 1000;
  const count = (list, predicate) => list.filter(predicate).length;
  const all = [...units.checkout, ...units.submit];
  const errors = count(all, (u) => isProviderOrServerError(u.status));
  const non2xxOther = count(all, (u) => !isProviderOrServerError(u.status) && u.status !== 200);
  const okIterations = count(units.submit, (u) => u.status === 200 && !u.noUrl);
  const statusTable = (list) => Object.fromEntries([...new Set(list.map((u) => u.status))].sort().map((st) => [String(st), count(list, (u) => u.status === st)]));
  const cpu = samples.map((x) => x.cpu).filter((v) => Number.isFinite(v) && v >= 0);
  const noUrlShapes = Object.fromEntries([...new Set(units.submit.filter((u) => u.noUrl).map((u) => u.shape))].map((shape) => [shape, count(units.submit, (u) => u.noUrl && u.shape === shape)]));
  const shedAfter = { shed: await shedCounter('shed'), wouldShed: await shedCounter('would_shed'), admitted: await shedCounter('admitted') };
  const limits = samples.map((x) => x.criticalLimit).filter(Number.isFinite);
  return {
    workers, durationS: SAT_DURATION_S, elapsedS, iterations: okIterations, degradedSubmitWithoutApprovalUrl: degraded,
    noUrlShapes, iterationsPerSecond: okIterations / elapsedS, checkoutUnitsPerSecond: count(units.checkout, (u) => u.status === 200) / elapsedS,
    ms: { checkout: stat(units.checkout.filter((u) => u.status === 200).map((u) => u.ms)), submit: stat(units.submit.filter((u) => u.status === 200 && !u.noUrl).map((u) => u.ms)) },
    http: { checkout: statusTable(units.checkout), submit: statusTable(units.submit) },
    errorUnits: errors, otherNon2xxUnits: non2xxOther, totalUnits: all.length, errorRate: all.length ? errors / all.length : 0,
    firstErrors: all.filter((u) => u.error || (u.status !== 200)).slice(0, 3).map((u) => `${u.status} ${u.code ?? u.error ?? ''}`.trim()),
    app: { cpuAvg: cpu.length ? cpu.reduce((a, b) => a + b, 0) / cpu.length : null, cpuMax: cpu.length ? Math.max(...cpu) : null,
      hikariActiveMax: Math.max(0, ...samples.map((x) => x.hikariActive ?? 0)), hikariPendingMax: Math.max(0, ...samples.map((x) => x.hikariPending ?? 0)), samples: samples.length },
    hostLoad1: { first: samples[0]?.load1 ?? null, max: Math.max(0, ...samples.map((x) => x.load1 ?? 0)) },
    // CRITICAL priority(결제 제출, 승인 return)의 adaptive limit 와 in-flight, 단계 안에서 늘어난 판정 횟수
    loadShedding: { criticalLimitFirst: limits[0] ?? null, criticalLimitMin: limits.length ? Math.min(...limits) : null, criticalLimitLast: limits.at(-1) ?? null,
      criticalInFlightMax: Math.max(0, ...samples.map((x) => x.criticalInFlight ?? 0)),
      admittedDelta: shedAfter.admitted - shedBefore.admitted, shedDelta: shedAfter.shed - shedBefore.shed, wouldShedDelta: shedAfter.wouldShed - shedBefore.wouldShed },
  };
}

async function phaseSaturation() {
  const startedAtMs = Date.now();
  const catalog = await setupCatalog();
  const maxWorkers = Math.max(...SAT_WORKERS);
  const accounts = [];
  for (let i = 0; i < maxWorkers; i += 6) {
    const batch = await Promise.all(Array.from({ length: Math.min(6, maxWorkers - i) }, (_, j) => account('buyer', i + j)));
    accounts.push(...batch);
  }
  const pipe = createSqlPipe();
  const steps = [];
  let stoppedAt = null;
  try {
    for (const workers of SAT_WORKERS) {
      if (SAT_FRESH_APP) {
        await stopApp();
        restarts += 1;
        spawnApp();
        if (!(await healthy(180_000))) throw new Error('재기동한 ATLAS 가 180초 안에 healthy 가 되지 않았다');
      }
      log('saturation 단계 시작', `workers=${workers}`);
      const step = await satStep(workers, catalog, accounts, pipe);
      steps.push(step);
      log('saturation 단계 끝', `workers=${workers}`, `iter/s=${step.iterationsPerSecond.toFixed(2)}`, `submit p95=${step.ms.submit.p95 === null ? '-' : Math.round(step.ms.submit.p95)}ms`, `errorRate=${step.errorRate.toFixed(4)}`);
      check(`S${workers}`, `workers=${workers}: 429, 5xx, 연결 오류 비율 ${SAT_STOP_ERROR_RATE} 이하, 다른 비 2xx 0, 승인 URL 없는 200 0`,
        { errorRateOk: true, otherNon2xx: 0, noUrl: 0 }, { errorRateOk: step.errorRate <= SAT_STOP_ERROR_RATE, otherNon2xx: step.otherNon2xxUnits, noUrl: step.degradedSubmitWithoutApprovalUrl });
      if (step.errorRate > SAT_STOP_ERROR_RATE) { stoppedAt = workers; break; }
      await sleep(5000);
    }
  } finally { pipe.close(); }
  await sleep(3000);
  const finishedAtMs = Date.now();
  // 이 단계는 결제 승인과 capture 를 하지 않으므로 capture 와 환불 중복은 해당 없음. 정체 행과 FAILED 행만 본다.
  check('S-end', '종료 뒤 PENDING 으로 남은 process 와 outbox 행 0, FAILED process 행 0',
    { stuck: Object.fromEntries(QUEUE_COLUMNS.map((c) => [c, 0])), failed: { checkout_payment_process: 0, order_payment_process: 0, refund_payment_process: 0 } }, { stuck: stuckRows(), failed: processFailedRows() });
  // 처리량 증가율과 knee(증가율이 직전 단계 대비 25% 미만이 되는 첫 단계의 직전 단계)
  const gains = steps.map((st, i) => (i === 0 ? null : (st.iterationsPerSecond - steps[i - 1].iterationsPerSecond) / steps[i - 1].iterationsPerSecond));
  const kneeIndex = gains.findIndex((g) => g !== null && g < 0.25);
  const knee = kneeIndex > 0 ? steps[kneeIndex - 1].workers : null;
  capture('saturation', startedAtMs, finishedAtMs + 2000);
  writeFileSync(`${RESULTS_DIR}/saturation-steps.json`, JSON.stringify(steps, null, 1), { mode: 0o600 });
  return { phase: 'saturation', params: { SAT_WORKERS, SAT_DURATION_S, SAT_STOP_ERROR_RATE, SAT_FRESH_APP, unitPriceWon: UNIT_PRICE_WON }, steps, throughputGainPerStep: gains, knee, stoppedAtWorkers: stoppedAt,
    note: '결제 제출에 실제 Sandbox 주문 생성 호출이 들어 있어 처리량 상한은 Sandbox 응답 시간과 한도에 묶인다' };
}

// ---------- 실행 ----------
const results = [];
let exitCode = 0;
try {
  for (const phase of PHASES) {
    log('단계 시작', phase);
    results.push(phase === 'load' ? await phaseLoad() : phase === 'redeploy' ? await phaseRedeploy() : phase === 'kafka' ? await phaseKafka()
      : phase === 'orderpay' ? await phaseOrderpay() : phase === 'saturation' ? await phaseSaturation() : await phaseFault(phase));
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
  if (KAFKA_CONTAINER) { try { unpauseKafka(); } catch { /* 이미 풀려 있다 */ } }
  if (TOXI_API_URL) { try { await clearDbPartition(); } catch { /* proxy 가 이미 없다 */ } }
  await closeBrowser();
  writeFileSync(`${RESULTS_DIR}/app-log-digest.txt`, appLogDigest(), { mode: 0o600 });
  const failed = checks.filter((c) => !c.pass);
  writeFileSync(`${RESULTS_DIR}/summary.json`, JSON.stringify({ run: RUN, phases: PHASES, results, observations, checks, passed: checks.length - failed.length, failed: failed.length }, null, 1), { mode: 0o600 });
  log(`검증 ${checks.length - failed.length}/${checks.length} 통과`);
  if (failed.length) exitCode = 1;
}
process.exit(exitCode);
