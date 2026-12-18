// 검색 read model과 정산 조회 투영의 별도 runtime 실행 증거(EXP-235).
//
// 별도 runtime = 같은 Atlas-application jar 를 역할 설정(atlas.catalog.search-read-model.enabled 또는 atlas.settlement.projection.enabled)으로
// 띄운 별도 JVM 과 그 역할 전용 PostgreSQL. 원본 앱은 두 relay(상품 변경 이벤트, 정산 항목 이벤트)만 켜고 Kafka 로 내보낸다.
//
// PHASES(쉼표 구분, 기본 catalog,settlement):
//   catalog     원본 앱에 상품 쓰기 흐름(생성과 상태 전환)을 STREAM_RATE 건/s 로 넣는 도중 read model JVM 을 kill -9 하고 전용 DB 를 정지,
//               DOWN_S 초 뒤 DB, JVM 순서로 시작. 정지 동안 원본 앱의 상품 쓰기와 실제 PayPal Sandbox checkout 이 계속 되는지 본다.
//               수렴 뒤 원본 product 와 read model product_search 를 (product_id, version, status, name) 로 대조하고(유실, 초과 행, 버전 불일치,
//               중복), DB 를 비운 뒤 재색인으로 복구한다.
//   settlement  원장 항목 쓰기 흐름(SQL 합성 분개 SETTLE_RATE 건/s + 실제 PayPal capture)을 넣는 도중 정산 투영 JVM 과 전용 DB 를 같은 방식으로
//               정지하고 시작한다. 수렴 뒤 판매자별 합계, 항목 수, 중복, drift 를 대조한다.
//   rollback 검색 read model rollback: 별도 role JVM 과 검색 DB 를 정지하고 원본 앱을 같은 jar 와
//               ATLAS_CATALOG_SEARCH_READ_MODEL_ENABLED=false 로 재기동한 뒤 원본 경로 GET /api/products/search 와 DB 행·트리거 상태를 확인한다.
// 합성 분개는 판매자 ID 를 md5 로 만든 가상 판매자 20명에게 귀속되는 SQL 픽스처이고 PayPal 을 거치지 않는다(결과 표에 따로 센다).
// 시계: 모든 시각은 이 프로세스의 Date.now()(호스트). 비밀·승인 URL·PayPal 식별자는 출력하거나 결과 파일에 남기지 않는다.
import { execFile, execFileSync, spawn } from 'node:child_process';
import { promisify } from 'node:util';
import { loadavg } from 'node:os';
import { openSync, writeFileSync, mkdirSync, readFileSync, readdirSync } from 'node:fs';
import { createSandboxSession, now, sleep, uuidOnly } from '../paypal-real-fault/sandbox-session.mjs';

const ROOT = new URL('../../', import.meta.url).pathname;
const HARNESS = `${ROOT}load-tests/readmodel-separation`;
const env = process.env;
for (const name of ['BASE_URL', 'MAIL_API_URL', 'PRIVATE_DIR', 'RESULTS_DIR', 'PG_CONTAINER', 'SEARCH_PG_CONTAINER', 'PROJECTION_PG_CONTAINER',
  'KAFKA_CONTAINER', 'KAFKA_PORT', 'ROLE_PORT_CATALOG', 'ROLE_PORT_SETTLEMENT', 'ATLAS_APP_JAR']) {
  if (!env[name]) throw new Error(`${name} 가 필요하다`);
}
if (env.REAL_SANDBOX_OPT_IN !== 'YES') throw new Error('REAL_SANDBOX_OPT_IN=YES 가 필요하다');
const { BASE_URL: BASE, MAIL_API_URL: MAIL, PRIVATE_DIR: PRIVATE, RESULTS_DIR, PG_CONTAINER, SEARCH_PG_CONTAINER, PROJECTION_PG_CONTAINER, KAFKA_CONTAINER } = env;
const PHASES = (env.PHASES || 'catalog,settlement').split(',').map((s) => s.trim()).filter(Boolean);
for (const phase of PHASES) if (!['catalog', 'settlement', 'rollback'].includes(phase)) throw new Error(`알 수 없는 단계: ${phase}`);
const PRE_PRODUCTS = Number(env.PRE_PRODUCTS || 40);
const STREAM_RATE = Number(env.STREAM_RATE || 8);
const SETTLE_RATE = Number(env.SETTLE_RATE || 20);
const PRE_S = Number(env.PRE_S || 10);
const DOWN_S = Number(env.DOWN_S || 60);
const POST_S = Number(env.POST_S || 15);
const CONVERGE_MS = Number(env.CONVERGE_MS || 240_000);
const CATCHUP_LAG = Number(env.CATCHUP_LAG || 30);
const ROLES = {
  catalog: { name: 'catalog-search', port: Number(env.ROLE_PORT_CATALOG), container: SEARCH_PG_CONTAINER, dbUser: 'atlas_search', db: 'atlas_search', group: 'catalog-search' },
  settlement: { name: 'settlement-projection', port: Number(env.ROLE_PORT_SETTLEMENT), container: PROJECTION_PG_CONTAINER, dbUser: 'atlas_projection', db: 'atlas_settlement_projection', group: 'Atlas-settlement-projection' },
};
const RUN = `rms-${Date.now().toString(36)}`;
const UNIT_PRICE_WON = 1_000;
mkdirSync(RESULTS_DIR, { recursive: true });
const token = readFileSync(`${PRIVATE}/role-token`, 'utf8').trim();

const log = (...xs) => console.error(new Date().toISOString().slice(11, 19), ...xs);

// ---------- DB ----------
function psql(container, user, db, query, timeout = 30_000) {
  return execFileSync('docker', ['exec', '-i', container, 'psql', '-q', '-U', user, '-d', db, '-v', 'ON_ERROR_STOP=1', '-At', '-F', '\t'],
    { input: query, encoding: 'utf8', timeout, stdio: ['pipe', 'pipe', 'pipe'] }).replace(/\r?\n$/, '');
}
const sql = (q) => psql(PG_CONTAINER, 'atlas', 'atlas', q);
const roleSql = (role, q) => psql(role.container, role.dbUser, role.db, q);
const trySql = (fn) => { try { return fn(); } catch { return null; } };
const rows = (text) => (text ? text.split('\n').map((r) => r.split('\t')) : []);
const docker = (...args) => execFileSync('docker', args, { stdio: 'ignore' });
const execFileAsync = promisify(execFile);
// 쓰기 흐름이 같은 이벤트 루프에서 돌므로 정지 구간의 docker 호출은 동기로 부르지 않는다(루프가 막히면 밀린 요청이 한꺼번에 나간다).
const dockerAsync = (...args) => execFileAsync('docker', args, { timeout: 60_000 });

// ---------- 검증 기록 ----------
const checks = [];
const observations = [];
const observe = (step, what, value) => { observations.push({ step, what, value }); log('OBSERVE', step, what, JSON.stringify(value)); };
function check(step, claim, expected, actual) {
  const pass = JSON.stringify(expected) === JSON.stringify(actual);
  checks.push({ step, claim, expected, actual, pass });
  log(pass ? 'PASS' : 'FAIL', step, claim, pass ? '' : `expected=${JSON.stringify(expected)} actual=${JSON.stringify(actual)}`);
  return pass;
}
const checkTrue = (step, claim, condition) => check(step, claim, true, Boolean(condition));
const pct = (values, p) => {
  const v = values.filter((x) => Number.isFinite(x)).sort((a, b) => a - b);
  if (!v.length) return null;
  return v[Math.min(v.length - 1, Math.ceil((p / 100) * v.length) - 1)];
};
const stat = (values) => ({ n: values.filter(Number.isFinite).length, p50: pct(values, 50) && Math.round(pct(values, 50)), p95: pct(values, 95) && Math.round(pct(values, 95)), max: pct(values, 100) && Math.round(pct(values, 100)) });
const timeline = {};
const stamp = (name) => { timeline[name] = Date.now(); };
const load1 = () => Math.round(loadavg()[0] * 100) / 100;

// ---------- 세션(실제 Sandbox) ----------
const session = createSandboxSession({ root: ROOT, base: BASE, mail: MAIL, privateDir: PRIVATE, sql, run: RUN, unitPriceWon: UNIT_PRICE_WON,
  initialStock: 500, productName: 'readmodel separation', productDescription: 'EXP-235 별도 runtime 검증' });
const { api, expect, account, setupCatalog, createCheckout, approve, paypalTruth, closeBrowser } = session;

// ---------- Grafana 패널 캡처(EVIDENCE=1) ----------
function capture(label, from, to, panels) {
  if (env.EVIDENCE !== '1') return;
  mkdirSync(`${RESULTS_DIR}/evidence`, { recursive: true });
  for (const [panel, name] of panels) {
    try {
      execFileSync('bash', [`${ROOT}load-tests/evidence/render-panel.sh`, 'readmodel-separation', String(panel), String(from), String(to),
        `${RESULTS_DIR}/evidence/${label}-${name}.png`], { env: { ...env, RENDER_WIDTH: '1600', RENDER_HEIGHT: '420' }, stdio: ['ignore', 'ignore', 'inherit'] });
    } catch (error) { log('캡처 실패', label, name, error.message.slice(0, 120)); }
  }
}
const ALL_PANELS = [[1, 'product-rows'], [2, 'ledger-rows'], [3, 'catalog-jvm-db-up'], [4, 'index-lag'], [5, 'app-writes'], [6, 'paid-and-outbox'], [7, 'projection-jvm-db-up']];

// ---------- 역할 JVM과 전용 DB ----------
let roleStarts = 0;
function startRoleJvm(role) {
  roleStarts += 1;
  const out = openSync(`${PRIVATE}/${role.name}-${roleStarts}.log`, 'a', 0o600);
  const child = spawn('bash', [`${HARNESS}/start-role.sh`, role.name], { env: { ...env, ROLE_PORT: String(role.port) }, stdio: ['ignore', out, out], detached: true });
  child.unref();
  writeFileSync(`${PRIVATE}/${role.name}.pid`, String(child.pid), { mode: 0o600 });
}
async function healthy(port, timeoutMs) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try { if ((await fetch(`http://127.0.0.1:${port}/actuator/health`, { signal: AbortSignal.timeout(2000) })).ok) return true; } catch { /* 기동 중 */ }
    await sleep(500);
  }
  return false;
}
async function bootRole(role) {
  const already = listenerPid(role.port);
  if (already) return { bootMs: null, reused: true };
  startRoleJvm(role);
  const startedAt = Date.now();
  if (!(await healthy(role.port, 180_000))) throw new Error(`${role.name} JVM 이 180초 안에 healthy 가 되지 않았다`);
  return { bootMs: Date.now() - startedAt, reused: false };
}
async function stopMainApp() {
  const pid = listenerPid(Number(env.APP_PORT));
  if (!pid) return { pid: null, graceful: true, ms: 0 };
  const t0 = Date.now();
  process.kill(pid, 'SIGTERM');
  for (let i = 0; i < 120 && alive(pid); i += 1) await sleep(250);
  const graceful = !alive(pid);
  if (!graceful) process.kill(pid, 'SIGKILL');
  return { pid, graceful, ms: Date.now() - t0 };
}
function spawnMainApp(extraEnvLine) {
  const out = openSync(`${PRIVATE}/application-rollback.log`, 'a', 0o600);
  const extra = `${env.APP_EXTRA_ENV ?? ''} ${extraEnvLine}`.trim();
  const child = spawn('bash', [`${ROOT}load-tests/paypal-real-fault/start-app.sh`], { env: { ...env, APP_EXTRA_ENV: extra }, stdio: ['ignore', out, out], detached: true });
  child.unref();
  writeFileSync(`${PRIVATE}/main-app-rollback.pid`, String(child.pid), { mode: 0o600 });
  return child.pid;
}
const listenerPid = (port) => { try { return Number(execFileSync('lsof', ['-ti', `tcp:${port}`, '-sTCP:LISTEN'], { encoding: 'utf8' }).trim().split('\n')[0]); } catch { return null; } };
const alive = (pid) => { try { process.kill(pid, 0); return true; } catch { return false; } };
async function killRoleJvm(role) {
  const pid = listenerPid(role.port);
  if (!pid) throw new Error(`${role.name} JVM 이 떠 있지 않다`);
  process.kill(pid, 'SIGKILL');
  for (let i = 0; i < 40 && alive(pid); i += 1) await sleep(250);
}
const stopRoleDb = (role) => dockerAsync('stop', '-t', '0', role.container);
async function startRoleDb(role) {
  await dockerAsync('start', role.container);
  for (let i = 0; i < 120; i += 1) {
    try { await dockerAsync('exec', role.container, 'pg_isready', '-U', role.dbUser, '-d', role.db); return; } catch { await sleep(500); }
  }
  throw new Error(`${role.name} DB 가 준비되지 않았다`);
}

// ---------- 지표와 Kafka lag ----------
async function scrape(port) {
  try {
    const text = await (await fetch(`http://127.0.0.1:${port}/actuator/prometheus`, { signal: AbortSignal.timeout(4000) })).text();
    const out = {};
    for (const line of text.split('\n')) {
      if (!line || line.startsWith('#')) continue;
      const m = line.match(/^([a-zA-Z_:][a-zA-Z0-9_:]*)(\{[^}]*\})?\s+(\S+)/);
      if (m) out[m[1]] = (out[m[1]] ?? 0) + Number(m[3]);
    }
    return out;
  } catch { return null; }
}
const pick = (m, names) => (m ? Object.fromEntries(names.map((n) => [n, m[n] ?? null])) : null);
async function groupLag(group) {
  try {
    const { stdout: out } = await execFileAsync('docker', ['exec', KAFKA_CONTAINER, '/opt/kafka/bin/kafka-consumer-groups.sh', '--bootstrap-server', `localhost:${env.KAFKA_PORT}`, '--describe', '--group', group],
      { encoding: 'utf8', timeout: 30_000 });
    let lag = 0; let partitions = 0;
    for (const line of out.split('\n')) {
      const cols = line.trim().split(/\s+/);
      if (cols.length >= 6 && /^\d+$/.test(cols[2]) && /^\d+$/.test(cols[5])) { lag += Number(cols[5]); partitions += 1; }
    }
    return partitions ? lag : null;
  } catch { return null; }
}

// ---------- 앱 DB transaction 나이 표집(원격 호출이 transaction 을 붙잡는지, 보조 관측) ----------
const txSamples = { count: 0, maxAgeMs: 0, over1500ms: 0 };
const sampler = spawn('docker', ['exec', '-i', PG_CONTAINER, 'psql', '-q', '-U', 'atlas', '-d', 'atlas', '-At', '-F', '|'], { stdio: ['pipe', 'pipe', 'ignore'] });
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
    if (ms >= 1500) txSamples.over1500ms += 1;
  }
});
sampler.stdin.write(`SELECT coalesce(max(extract(epoch FROM now() - xact_start)), 0)::numeric(10,3)
  FROM pg_stat_activity WHERE datname = 'atlas' AND backend_type = 'client backend' AND pid <> pg_backend_pid()
  AND xact_start IS NOT NULL AND application_name <> 'psql';
\\watch 0.5
`);

// ---------- 실제 PayPal checkout 한 건 ----------
let checkoutSeq = 0;
async function realCheckout(tag) {
  const n = ++checkoutSeq;
  const rec = { tag, startedAtMs: Date.now() };
  const t0 = now();
  const catalog = await setupCatalog(`${RUN}-${tag}-seller@example.test`, `${RUN}-${tag}-sku`);
  const buyer = await account('buyer', n, `${RUN}-${tag}-buyer@example.test`);
  const item = await createCheckout(catalog, buyer, n, 1);
  rec.checkoutId = uuidOnly(item.checkoutId);
  const submit = await api('POST', `/api/checkouts/${rec.checkoutId}/payment`, { token: buyer.accessToken });
  const approvalUrl = submit.json?.paymentApprovalUrl;
  if (submit.status !== 200 || !approvalUrl) throw new Error(`결제 제출 실패: HTTP ${submit.status}`);
  let returnPath;
  try { returnPath = await approve(approvalUrl); } catch { returnPath = await approve(approvalUrl); }
  rec.captureCallAtMs = Date.now();
  const ret = await api('GET', returnPath, { timeoutMs: 120_000 });
  rec.returnStatus = ret.status;
  const deadline = Date.now() + 120_000;
  let state;
  do {
    state = sql(`SELECT c.state, COALESCE(a.state, ''), COALESCE(a.provider_order_id, '') FROM buyer_checkout c LEFT JOIN payment_attempt a ON a.checkout_id = c.checkout_id WHERE c.checkout_id = '${rec.checkoutId}'`).split('\t');
    if (state[0] === 'PAID') break;
    await sleep(500);
  } while (Date.now() < deadline);
  rec.checkoutState = state[0];
  rec.attemptState = state[1];
  rec.paidAtMs = Date.now();
  rec.totalMs = Math.round(now() - t0);
  const truth = await paypalTruth(state[2]);
  rec.providerCompletedCaptures = truth.completedCaptures;
  rec.sellerId = catalog.sellerId;
  return rec;
}

// ---------- 쓰기 흐름(상품) ----------
async function productWriter(seller, sellerId, { ratePerSec, durationMs, phaseOf, created }) {
  const results = [];
  const pending = new Set();
  const flipState = new Map();
  const periodMs = 1000 / ratePerSec;
  const startAt = Date.now();
  let tick = 0;
  let next = startAt;
  while (Date.now() - startAt < durationMs) {
    const waitMs = next - Date.now();
    if (waitMs > 0) await sleep(waitMs);
    // 밀린 tick 을 한꺼번에 보내지 않는다(호스트 정체 뒤의 폭주가 앱 load shedding 을 건드리지 않게 정상 속도로 이어 간다).
    next = Math.max(next + periodMs, Date.now());
    tick += 1;
    const kind = created.length > 5 && tick % 10 >= 7 ? 'flip' : 'create';
    const task = (async () => {
      const at = Date.now();
      let res;
      if (kind === 'create') {
        const n = created.length + 1;
        res = await api('POST', `/api/sellers/${sellerId}/products`, { token: seller.token, body: { name: `rms ${RUN} 상품 ${n}`, description: `스트림 상품 ${n} ${RUN}` }, timeoutMs: 30_000 });
        if (res.status === 201 && res.json?.productId) { created.push(res.json.productId); flipState.set(res.json.productId, 'ACTIVE'); }
      } else {
        const id = created[Math.floor(Math.random() * created.length)];
        const next = flipState.get(id) === 'ACTIVE' ? 'INACTIVE' : 'ACTIVE';
        res = await api('PUT', `/api/sellers/${sellerId}/products/${id}/status`, { token: seller.token, body: { status: next }, timeoutMs: 30_000 });
        if (res.status === 200) flipState.set(id, next);
      }
      results.push({ kind, atMs: at, phase: phaseOf(at), status: res.status, code: res.json?.code ?? res.error ?? null, ms: Math.round(res.ms) });
    })();
    pending.add(task);
    task.finally(() => pending.delete(task));
  }
  await Promise.all(pending);
  return results;
}
function writeStats(results) {
  const out = {};
  for (const phase of ['pre', 'down', 'post']) {
    const r = results.filter((x) => x.phase === phase);
    const failed = r.filter((x) => !(x.status === 200 || x.status === 201));
    out[phase] = { n: r.length, ok: r.length - failed.length, failed: failed.map((x) => `${x.status}:${x.code}`), ms: stat(r.map((x) => x.ms)) };
  }
  return out;
}

// ---------- 합성 분개 흐름(정산) ----------
function startLedgerWriter(ratePerSec) {
  const proc = spawn('docker', ['exec', '-i', PG_CONTAINER, 'psql', '-q', '-U', 'atlas', '-d', 'atlas', '-v', 'ON_ERROR_STOP=0', '-At'], { stdio: ['pipe', 'ignore', 'pipe'] });
  let errors = 0;
  proc.stderr.on('data', (d) => { errors += String(d).split('\n').filter((l) => /ERROR/.test(l)).length; });
  const tickMs = 250;
  const perTick = Math.max(1, Math.round(ratePerSec * tickMs / 1000));
  let stopped = false; let journals = 0;
  const statement = `WITH g AS (SELECT gen_random_uuid() AS oid, gen_random_uuid() AS aid, md5('rms-seller-' || (1 + floor(random() * 20)::int))::uuid AS sid,
      (10000 + floor(random() * 190000))::bigint AS gross FROM generate_series(1, ${perTick})),
    c AS (SELECT *, gross * 3 / 100 AS fee, gross * 5 / 100 AS reserve FROM g),
    j AS (INSERT INTO settlement_journal (source_order_id, source_attempt_id, seller_id, gross_amount_won, fee_amount_won, reserve_amount_won, recorded_at)
          SELECT oid, aid, sid, gross, fee, reserve, now() FROM c RETURNING journal_id, source_order_id)
  INSERT INTO settlement_entry (journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
  SELECT j.journal_id, c.sid, v.account_code, v.entry_side, v.amount, now() FROM j JOIN c ON c.oid = j.source_order_id
  CROSS JOIN LATERAL (VALUES ('PSP_CLEARING', 'DEBIT', c.gross), ('SELLER_PAYABLE', 'CREDIT', c.gross - c.fee - c.reserve),
                      ('PLATFORM_FEE', 'CREDIT', c.fee), ('SELLER_RESERVE', 'CREDIT', c.reserve)) AS v(account_code, entry_side, amount);\n`;
  const loop = (async () => {
    let next = Date.now();
    while (!stopped) {
      const waitMs = next - Date.now();
      if (waitMs > 0) await sleep(waitMs);
      next = Math.max(next + tickMs, Date.now());
      proc.stdin.write(statement);
      journals += perTick;
    }
    proc.stdin.end();
    await new Promise((resolve) => proc.on('close', resolve));
  })();
  return { stop: async () => { stopped = true; await loop; }, stats: () => ({ journalsIssued: journals, sqlErrors: errors }) };
}

// ---------- 대조 ----------
const PRODUCT_SOURCE = 'SELECT product_id, version, status, name FROM product ORDER BY product_id';
const PRODUCT_MODEL = 'SELECT product_id, version, status, name FROM product_search ORDER BY product_id';
function compareProducts() {
  const src = new Map(rows(sql(PRODUCT_SOURCE)).map((r) => [r[0], r]));
  const mod = rows(roleSql(ROLES.catalog, PRODUCT_MODEL));
  const modMap = new Map(mod.map((r) => [r[0], r]));
  const missing = []; const stale = []; const different = [];
  for (const [id, r] of src) {
    const m = modMap.get(id);
    if (!m) missing.push(id);
    else if (Number(m[1]) < Number(r[1])) stale.push(id);
    else if (m[1] !== r[1] || m[2] !== r[2] || m[3] !== r[3]) different.push(id);
  }
  const extra = [...modMap.keys()].filter((id) => !src.has(id));
  return { source: src.size, model: mod.length, distinctModel: modMap.size, missing: missing.length, stale: stale.length, different: different.length, extra: extra.length };
}
const productsEqual = (c) => c.missing === 0 && c.stale === 0 && c.different === 0 && c.extra === 0 && c.source === c.model && c.model === c.distinctModel;

const LEDGER_SOURCE = `SELECT seller_id,
  sum(CASE WHEN account_code = 'SELLER_PAYABLE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END),
  sum(CASE WHEN account_code = 'SELLER_RESERVE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END),
  sum(CASE WHEN account_code = 'PLATFORM_FEE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END),
  count(*) FROM settlement_entry WHERE seller_id IS NOT NULL GROUP BY seller_id ORDER BY seller_id`;
const LEDGER_MODEL = `SELECT s.seller_id, s.payable_won, s.reserve_won, s.fee_won, e.cnt FROM settlement_projection_seller s
  JOIN (SELECT seller_id, count(*) AS cnt FROM settlement_projection_entry GROUP BY seller_id) e USING (seller_id) ORDER BY s.seller_id`;
function compareLedger() {
  const src = rows(sql(LEDGER_SOURCE));
  const mod = rows(roleSql(ROLES.settlement, LEDGER_MODEL));
  const modMap = new Map(mod.map((r) => [r[0], r.join('|')]));
  const differing = src.filter((r) => modMap.get(r[0]) !== r.join('|')).length + [...modMap.keys()].filter((id) => !src.some((r) => r[0] === id)).length;
  const sourceEntries = Number(sql('SELECT count(*) FROM settlement_entry WHERE seller_id IS NOT NULL'));
  const modelEntries = Number(roleSql(ROLES.settlement, 'SELECT count(*) FROM settlement_projection_entry'));
  const distinctModelEntries = Number(roleSql(ROLES.settlement, 'SELECT count(DISTINCT ledger_entry_id) FROM settlement_projection_entry'));
  const drift = Number(roleSql(ROLES.settlement, 'SELECT count(*) FROM settlement_projection_drift'));
  return { sellersSource: src.length, sellersModel: mod.length, differingSellers: differing, sourceEntries, modelEntries, distinctModelEntries, drift };
}
const ledgerEqual = (c) => c.differingSellers === 0 && c.sourceEntries === c.modelEntries && c.modelEntries === c.distinctModelEntries && c.sellersSource === c.sellersModel;

async function waitConverged(label, compare, equal, timeoutMs = CONVERGE_MS) {
  const deadline = Date.now() + timeoutMs;
  let last;
  do {
    last = trySql(compare) ?? null;
    if (last && equal(last)) return { ok: true, at: Date.now(), last };
    await sleep(750);
  } while (Date.now() < deadline);
  return { ok: false, at: Date.now(), last };
}
const trySqlFn = (fn) => () => { try { return fn(); } catch { return null; } };

// ---------- 정지와 시작 한 회차(공통) ----------
async function stopStartScenario(tag, role, { writer, onDown, compare, equal, metricNames }) {
  const t = { role: role.name };
  const phaseBounds = {};
  const phaseOf = (at) => (at < phaseBounds.stopAt ? 'pre' : at < phaseBounds.startAt ? 'down' : 'post');
  phaseBounds.stopAt = Infinity; phaseBounds.startAt = Infinity;
  const total = (PRE_S + DOWN_S + POST_S) * 1000;
  const writerPromise = writer(phaseOf, total);
  await sleep(PRE_S * 1000);
  t.metricsBeforeStop = pick(await scrape(role.port), metricNames);
  t.groupLagBeforeStop = await groupLag(role.group);
  // 정지: JVM 을 kill -9 하고 전용 DB 를 즉시 정지(SIGKILL 이 연결 거절로 즉시 응답, 정상 종료 절차 없음).
  phaseBounds.stopAt = Date.now(); t.stopAt = phaseBounds.stopAt;
  await killRoleJvm(role);
  await stopRoleDb(role);
  stamp(`${tag}-stop`);
  log(tag, `${role.name} JVM kill -9 + DB 정지`);
  const downSamples = [];
  const downTask = onDown ? onDown(t) : Promise.resolve();
  const downDeadline = t.stopAt + DOWN_S * 1000;
  while (Date.now() < downDeadline) {
    const health = await fetch(`${BASE}/actuator/health`, { signal: AbortSignal.timeout(3000) }).then((r) => r.status).catch(() => 0);
    // 원본 앱의 공개 검색(read model 을 쓰지 않는 기존 경로)이 정지 동안에도 응답하는지.
    const mainSearch = await fetch(`${BASE}/api/products/search?q=${encodeURIComponent('rms')}&limit=5`, { signal: AbortSignal.timeout(5000) }).then((r) => r.status).catch(() => 0);
    downSamples.push({ s: Math.round((Date.now() - t.stopAt) / 1000), appHealth: health, mainSearch, groupLag: await groupLag(role.group), roleJvmUp: Boolean(listenerPid(role.port)) });
    await sleep(3000);
  }
  t.downSamples = downSamples;
  await startRoleDb(role);
  stamp(`${tag}-db-start`); t.dbStartAt = Date.now();
  t.jvmBootMs = await bootRole(role);
  phaseBounds.startAt = Date.now(); t.startAt = phaseBounds.startAt;
  stamp(`${tag}-jvm-ready`);
  // 따라잡기: JVM 준비 뒤 consumer group lag 가 CATCHUP_LAG 이하가 되는 시각(쓰기가 이어지므로 0 이 아니라 정상 수준으로 본다).
  const lagAtReady = await groupLag(role.group);
  t.lagAtJvmReady = lagAtReady;
  const catchupDeadline = Date.now() + 180_000;
  t.catchUpSeconds = null;
  for (let lag = lagAtReady; Date.now() < catchupDeadline; lag = await groupLag(role.group)) {
    if (lag !== null && lag <= CATCHUP_LAG) { t.catchUpSeconds = (Date.now() - t.startAt) / 1000; break; }
    await sleep(500);
  }
  const written = await writerPromise;
  await downTask;
  t.writesEndAt = Date.now();
  const converged = await waitConverged(tag, trySqlFn(compare), equal);
  stamp(`${tag}-converged`);
  t.convergedAt = converged.at;
  t.converged = converged.ok;
  t.finalCompare = converged.last;
  t.stopToConvergedS = (t.convergedAt - t.stopAt) / 1000;
  t.jvmReadyToConvergedS = (t.convergedAt - t.startAt) / 1000;
  t.lastWriteToConvergedS = (t.convergedAt - t.writesEndAt) / 1000;
  t.writes = written;
  t.metricsAfter = pick(await scrape(role.port), metricNames);
  t.groupLagAfter = await groupLag(role.group);
  return t;
}

// ---------- 단계 1: 검색 read model ----------
async function phaseCatalog() {
  const role = ROLES.catalog;
  const metricNames = ['catalog_search_index_lag_seconds_count', 'catalog_search_index_lag_seconds_sum', 'catalog_search_index_lag_seconds_max',
    'catalog_search_index_received_total', 'catalog_search_index_applied_total', 'catalog_search_index_ignored_total', 'catalog_search_index_failed_total'];
  stamp('catalog-start');
  const bootMs = await bootRole(role);
  observe('C0', 'read model JVM 기동(ms)', bootMs);
  const sellerAcc = await account('seller', 'stream', `${RUN}-stream-seller@example.test`);
  const sellerId = expect(await api('POST', '/api/sellers', { token: sellerAcc.accessToken }), 201, 'seller').sellerId;
  const seller = { token: (await sellerAcc.relogin()).accessToken };
  const created = [];

  // C0: 기준선(정지 전) — PRE_PRODUCTS 건 생성 뒤 따라잡는 시간.
  const base = [];
  for (let i = 0; i < PRE_PRODUCTS; i += 1) {
    const res = await api('POST', `/api/sellers/${sellerId}/products`, { token: seller.token, body: { name: `rms ${RUN} 기준 ${i + 1}`, description: `기준선 상품 ${i + 1} ${RUN}` } });
    if (res.status === 201) created.push(res.json.productId);
    base.push({ status: res.status, ms: Math.round(res.ms) });
  }
  const baseLastWrite = Date.now();
  check('C0', `기준선 상품 ${PRE_PRODUCTS}건 생성 성공`, PRE_PRODUCTS, base.filter((b) => b.status === 201).length);
  const baseConv = await waitConverged('C0', trySqlFn(compareProducts), productsEqual, 120_000);
  check('C0', '기준선: read model 이 원본과 같아짐(Kafka 경로)', true, baseConv.ok);
  observe('C0', '기준선 마지막 쓰기부터 수렴까지(s)', (baseConv.at - baseLastWrite) / 1000);
  observe('C0', '기준선 쓰기 지연(ms)', stat(base.map((b) => b.ms)));
  const searchRes = await fetch(`http://127.0.0.1:${role.port}/api/read-model/products/search?q=${encodeURIComponent(`기준선 상품 ${PRE_PRODUCTS} ${RUN}`)}&limit=5`).then((r) => r.json()).catch(() => null);
  checkTrue('C0', 'read model 검색 API 가 방금 만든 상품을 반환', (searchRes?.items ?? []).length > 0);
  const baseMetrics = pick(await scrape(role.port), metricNames);
  observe('C0', '기준선 색인 지표(JVM)', baseMetrics);
  const catalogStart = Date.now();

  // C1: 정지와 시작
  let checkout;
  const scenario = await stopStartScenario('C1', role, {
    metricNames,
    writer: (phaseOf, total) => productWriter(seller, sellerId, { ratePerSec: STREAM_RATE, durationMs: total, phaseOf, created }),
    onDown: async (t) => {
      await sleep(3000);
      try { checkout = await realCheckout('catalog-down'); t.checkoutDuringDown = checkout; } catch (error) { t.checkoutError = error.message.slice(0, 200); }
    },
    compare: compareProducts,
    equal: productsEqual,
  });
  const stats = writeStats(scenario.writes);
  const cmp = scenario.finalCompare;
  const allFailures = scenario.writes.filter((x) => !(x.status === 200 || x.status === 201));
  checkTrue('C1', '정지 구간 쓰기 실패는 앱 자체 load shedding(503 LOAD_SHED) 외 0건', stats.down.n > 0 && scenario.writes.filter((x) => x.phase === 'down').every((x) => x.status === 200 || x.status === 201 || (x.status === 503 && x.code === 'LOAD_SHED')));
  checkTrue('C1', '정지 구간 쓰기 성공 건수가 0보다 크다(정지 동안 원본 쓰기 계속)', stats.down.ok > 0);
  observe('C1', '전 구간 실패 요청', allFailures.map((x) => ({ phase: x.phase, kind: x.kind, status: x.status, code: x.code, ms: x.ms, sAfterStop: Math.round((x.atMs - scenario.stopAt) / 1000) })));
  checkTrue('C1', '정지 동안 원본 앱 health 가 항상 200', scenario.downSamples.every((s) => s.appHealth === 200));
  checkTrue('C1', '정지 동안 원본 앱의 기존 공개 검색(GET /api/products/search)이 항상 200', scenario.downSamples.every((s) => s.mainSearch === 200));
  checkTrue('C1', '정지 동안 consumer group lag 이 쌓인다(이벤트가 Kafka 에 보관됨)', scenario.downSamples.some((s) => (s.groupLag ?? 0) > 0));
  check('C1', '정지 동안 실제 PayPal checkout 이 PAID', ['PAID', 'CAPTURED'], [checkout?.checkoutState, checkout?.attemptState]);
  check('C1', '그 checkout 의 PayPal COMPLETED capture 는 1건', 1, checkout?.providerCompletedCaptures);
  check('C1', '재시작 뒤 read model 이 원본과 같아짐', true, scenario.converged);
  check('C1', '유실 0(원본에 있고 read model 에 없는 상품)', 0, cmp?.missing);
  check('C1', '낡은 version 0, 값 불일치 0, 초과 행 0', [0, 0, 0], [cmp?.stale, cmp?.different, cmp?.extra]);
  check('C1', '중복 행 0(행 수 = 고유 product_id 수)', true, cmp?.model === cmp?.distinctModel);
  check('C1', '수렴 뒤 consumer group lag 0', 0, scenario.groupLagAfter);
  observe('C1', '쓰기 통계(구간별)', stats);
  observe('C1', '정지 시작부터 수렴까지(s)', scenario.stopToConvergedS);
  observe('C1', 'JVM 준비 완료부터 수렴까지(s)', scenario.jvmReadyToConvergedS);
  observe('C1', '마지막 쓰기부터 수렴까지(s)', scenario.lastWriteToConvergedS);
  observe('C1', 'DB 시작부터 JVM 준비까지(ms)', scenario.jvmBootMs);
  observe('C1', '정지 직전과 수렴 뒤 JVM 지표', { before: scenario.metricsBeforeStop, after: scenario.metricsAfter });
  observe('C1', '정지 동안 표집', scenario.downSamples);
  observe('C1', '정지 중 checkout', checkout && { totalMs: checkout.totalMs, state: checkout.checkoutState });
  const catalogEnd = Date.now();
  capture('catalog-stop-start', catalogStart - 15_000, catalogEnd + 3000, ALL_PANELS);

  // C1c: 대조군 — 같은 쓰기 흐름과 같은 실제 checkout 을 read model 을 멈추지 않은 채 같은 구간 길이로 돌린다(앞의 실패가 정지 때문인지 가른다).
  const controlDownMs = scenario.startAt - scenario.stopAt;
  const controlStart = Date.now();
  const controlPhaseOf = (at) => (at - controlStart < PRE_S * 1000 ? 'pre' : at - controlStart < PRE_S * 1000 + controlDownMs ? 'down' : 'post');
  const controlWriter = productWriter(seller, sellerId, { ratePerSec: STREAM_RATE, durationMs: PRE_S * 1000 + controlDownMs + POST_S * 1000, phaseOf: controlPhaseOf, created });
  await sleep(PRE_S * 1000 + 3000);
  let controlCheckout = null;
  try { controlCheckout = await realCheckout('catalog-control'); } catch (error) { controlCheckout = { error: error.message.slice(0, 200) }; }
  const controlWrites = await controlWriter;
  const controlStats = writeStats(controlWrites);
  check('C1c', '대조군 실제 PayPal checkout 이 PAID, capture 1건', [['PAID', 'CAPTURED'], 1], [[controlCheckout?.checkoutState, controlCheckout?.attemptState], controlCheckout?.providerCompletedCaptures]);
  const controlConv = await waitConverged('C1c', trySqlFn(compareProducts), productsEqual, 60_000);
  check('C1c', '대조군도 read model 이 원본과 같음(정지 없이 계속 반영)', true, controlConv.ok);
  observe('C1c', '대조군 쓰기 통계(같은 구간 길이)', controlStats);
  observe('C1c', '대조군 실패 요청', controlWrites.filter((x) => !(x.status === 200 || x.status === 201)).map((x) => ({ phase: x.phase, kind: x.kind, status: x.status, code: x.code, ms: x.ms })));
  observe('C1c', '대조군 checkout 시간(ms)', controlCheckout?.totalMs ?? null);

  // C2: 전용 DB 를 비우고(유실 시뮬레이션) 재색인으로 복구. 서비스 토큰으로만 열린다.
  stamp('C2-truncate');
  roleSql(role, 'TRUNCATE product_search');
  const emptied = Number(roleSql(role, 'SELECT count(*) FROM product_search'));
  check('C2', 'read model 테이블을 비웠다', 0, emptied);
  const reindex1 = await fetch(`http://127.0.0.1:${role.port}/api/internal/read-model/products/reindex`, { method: 'POST', headers: { 'X-Atlas-Service-Token': token }, signal: AbortSignal.timeout(120_000) });
  const r1 = await reindex1.json().catch(() => null);
  check('C2', '재색인 트리거 HTTP 200', 200, reindex1.status);
  const sourceCount = Number(sql('SELECT count(*) FROM product'));
  check('C2', '재색인 scanned = 원본 product 수, applied = scanned', [sourceCount, sourceCount], [r1?.scanned, r1?.applied]);
  const afterReindex = compareProducts();
  checkTrue('C2', '재색인 뒤 read model 이 원본과 같음', productsEqual(afterReindex));
  const reindex2 = await fetch(`http://127.0.0.1:${role.port}/api/internal/read-model/products/reindex`, { method: 'POST', headers: { 'X-Atlas-Service-Token': token }, signal: AbortSignal.timeout(120_000) });
  const r2 = await reindex2.json().catch(() => null);
  check('C2', '재색인 재실행은 applied 0(멱등)', 0, r2?.applied);
  observe('C2', '재색인 결과', { first: r1, second: r2 });
  return { bootMs, base: { writes: stat(base.map((b) => b.ms)), converge: (baseConv.at - baseLastWrite) / 1000, metrics: baseMetrics }, scenario: { ...scenario, writes: undefined, stats }, control: { stats: controlStats, checkoutMs: controlCheckout?.totalMs ?? null }, checkout, reindex: { first: r1, second: r2 } };
}

// ---------- 단계 3: 검색 read model rollback ----------
async function phaseRollback() {
  const role = ROLES.catalog;
  const products = Number(env.ROLLBACK_PRODUCTS || 12);
  const startedAt = Date.now();
  const boot = await bootRole(role);
  observe('RB0', '검색 read model JVM 기동(재사용이면 null)', boot);
  const sellerAcc = await account('seller', 'rollback', `${RUN}-rb-seller@example.test`);
  const sellerId = expect(await api('POST', '/api/sellers', { token: sellerAcc.accessToken }), 201, 'seller').sellerId;
  const seller = { token: (await sellerAcc.relogin()).accessToken };
  const token = `rb${RUN.replace(/[^a-zA-Z0-9]/g, '')}`;
  const query = token;
  const created = [];
  for (let i = 0; i < products; i += 1) {
    const res = await api('POST', `/api/sellers/${sellerId}/products`, { token: seller.token, body: { name: `rollback ${token} ${i + 1}`, description: `rollback 상품 ${i + 1} ${RUN}` } });
    if (res.status === 201) created.push(res.json.productId);
  }
  check('RB0', `rollback 기준 상품 ${products}건 생성 성공`, products, created.length);
  const conv = await waitConverged('RB0', trySqlFn(compareProducts), productsEqual, 120_000);
  check('RB0', '기준선: read model 이 원본과 같아짐(Kafka 경로)', true, conv.ok);
  const roleSearch = await fetch(`http://127.0.0.1:${role.port}/api/read-model/products/search?q=${encodeURIComponent(query)}&limit=20`).then(async (r) => ({ status: r.status, json: await r.json().catch(() => null) })).catch(() => ({ status: 0, json: null }));
  check('RB0', '별도 read model 검색 API 가 만든 상품을 전부 반환', [200, products], [roleSearch.status, (roleSearch.json?.items ?? []).length]);

  const dbState = () => ({
    appProducts: Number(sql('SELECT count(*) FROM product')),
    productSearchRows: trySql(() => Number(roleSql(role, 'SELECT count(*) FROM product_search'))),
    outboxTotalUnpublished: sql(`SELECT count(*) || '/' || count(*) FILTER (WHERE published_at IS NULL) FROM product_change_event`),
    settlementTrigger: sql(`SELECT coalesce(string_agg(tgname || ':' || tgenabled::text, ',' ORDER BY tgname), 'none') FROM pg_trigger WHERE NOT tgisinternal AND tgname = 'settlement_entry_event_capture'`),
  });
  const before = dbState();
  observe('RB1', 'rollback 전 DB 행과 트리거 상태(원본 상품 수, read model 행 수, outbox 전체/미발행, 트리거)', before);
  check('RB1', 'read model DB 에 상품 행이 있고 트리거 상태를 기록했다', true, before.productSearchRows > 0 && before.settlementTrigger.length > 0);

  // rollback 절차: role JVM 과 검색 DB 정지 뒤 원본 앱을 같은 jar 와 flag false 로 재기동한다.
  await killRoleJvm(role);
  await stopRoleDb(role);
  const roleDown = { jvm: !listenerPid(role.port), dbStopped: true };
  check('RB2', '검색 read model JVM 과 검색 DB 정지', [true, true], [roleDown.jvm, roleDown.dbStopped]);
  const stopped = await stopMainApp();
  observe('RB2', '원본 앱 SIGTERM 종료(정상 여부, 소요 ms)', { graceful: stopped.graceful, ms: stopped.ms });
  const respawnAt = Date.now();
  spawnMainApp('ATLAS_CATALOG_SEARCH_READ_MODEL_ENABLED=false');
  const appUp = await healthy(Number(env.APP_PORT), 180_000);
  check('RB2', '원본 앱이 같은 jar 와 flag false 로 180초 안에 healthy', true, appUp);
  observe('RB2', '원본 앱 재기동 소요(ms)', Date.now() - respawnAt);

  const mainSearch = await fetch(`${BASE}/api/products/search?q=${encodeURIComponent(query)}&limit=20`, { signal: AbortSignal.timeout(10_000) })
    .then(async (r) => ({ status: r.status, json: await r.json().catch(() => null) })).catch((error) => ({ status: 0, error: error.message.slice(0, 120) }));
  const foundIds = (mainSearch.json?.items ?? []).map((it) => it.product?.productId).filter(Boolean);
  const expectedIds = new Set(created);
  const missing = [...expectedIds].filter((id) => !foundIds.includes(id));
  check('RB3', 'flag false 원본 경로 GET /api/products/search 가 HTTP 200', 200, mainSearch.status);
  check('RB3', '원본 경로 검색 결과에 만든 상품이 전부 있다(누락 0)', [true, []], [foundIds.length === expectedIds.size && missing.length === 0, missing]);
  const roleSearchOnMain = await fetch(`${BASE}/api/read-model/products/search?q=${encodeURIComponent(query)}&limit=5`, { signal: AbortSignal.timeout(5000) }).then((r) => r.status).catch(() => 0);
  check('RB3', 'flag false 원본 앱에는 read model 검색 경로가 없다(404)', 404, roleSearchOnMain);
  const afterCreate = await api('POST', `/api/sellers/${sellerId}/products`, { token: seller.token, body: { name: `rollback ${token} after`, description: `rollback 뒤 쓰기 ${RUN}` } });
  const afterSearch = await fetch(`${BASE}/api/products/search?q=${encodeURIComponent(query)}&limit=20`, { signal: AbortSignal.timeout(10_000) }).then(async (r) => ({ status: r.status, json: await r.json().catch(() => null) })).catch(() => ({ status: 0, json: null }));
  const afterIds = (afterSearch.json?.items ?? []).map((it) => it.product?.productId).filter(Boolean);
  check('RB3', 'rollback 뒤 상품 쓰기와 원본 경로 검색에 새 상품이 보인다', [201, 200, true], [afterCreate.status, afterSearch.status, afterIds.includes(afterCreate.json?.productId)]);
  const appErrors = trySql(() => readFileSync(`${PRIVATE}/application-rollback.log`, 'utf8').split('\n').filter((l) => /\bERROR\b/.test(l)).length);
  observe('RB3', 'rollback 앱 로그 ERROR 줄 수', appErrors);
  check('RB3', 'rollback 앱 로그 ERROR 0', 0, appErrors);
  for (let i = 0; i < 30; i += 1) {
    if (sql(`SELECT count(*) FROM product_change_event WHERE published_at IS NULL`) === '0') break;
    await sleep(500);
  }
  const after = dbState();
  observe('RB4', 'rollback 뒤 DB 행과 트리거 상태(원본 상품 수, read model 행 수 조회 불가, outbox 전체/미발행, 트리거)', after);
  check('RB4', '원본 상품 수가 기준선보다 1 늘고 트리거 상태는 그대로', [Number(before.appProducts) + 1, before.settlementTrigger], [after.appProducts, after.settlementTrigger]);
  const searchDbDown = trySql(() => roleSql(role, 'SELECT 1')) === null;
  check('RB4', '검색 DB 가 정지 상태이고 원본 경로는 계속 동작한다', true, searchDbDown && afterSearch.status === 200);
  observe('RB4', 'read model 행 수(정지 전 기록)', before.productSearchRows);
  capture('rollback-flagoff', startedAt - 15_000, Date.now() + 2000, ALL_PANELS);
  return { boot, before, after, roleDown, appUp, respawnMs: Date.now() - respawnAt, mainSearch: { status: mainSearch.status, items: foundIds.length, expected: expectedIds.size }, afterCreateStatus: afterCreate.status, appErrors, query };
}

// ---------- 단계 2: 정산 조회 투영 ----------
async function phaseSettlement() {
  const role = ROLES.settlement;
  const metricNames = ['atlas_settlement_projection_lag_seconds_count', 'atlas_settlement_projection_lag_seconds_sum', 'atlas_settlement_projection_lag_seconds_max',
    'atlas_settlement_projection_entries_duplicate_total', 'atlas_settlement_projection_entries_applied_total', 'atlas_settlement_projection_checksum_drift_total'];
  stamp('settlement-start');
  // 켜는 순서(operations-guide): 투영 JVM·DB 기동 → relay(원본 앱 기동 시 켬) → 트리거 ENABLE(이 흐름은 시작 시점에 켰다).
  const bootMs = await bootRole(role);
  observe('S0', '정산 투영 JVM 기동(ms)', bootMs);
  const settlementStart = Date.now();

  // S0: 기준선 — 합성 분개 짧은 흐름과 실제 checkout 1건이 투영에 도달.
  const warm = startLedgerWriter(SETTLE_RATE);
  const warmCheckout = await realCheckout('settlement-base');
  await sleep(3000);
  await warm.stop();
  check('S0', '기준선 실제 checkout PAID, capture 1건', [['PAID', 'CAPTURED'], 1], [[warmCheckout.checkoutState, warmCheckout.attemptState], warmCheckout.providerCompletedCaptures]);
  const baseLastWrite = Date.now();
  const baseConv = await waitConverged('S0', trySqlFn(compareLedger), ledgerEqual, 120_000);
  check('S0', '기준선: 투영이 원장과 같아짐(Kafka 경로)', true, baseConv.ok);
  observe('S0', '기준선 마지막 쓰기부터 수렴까지(s)', (baseConv.at - baseLastWrite) / 1000);
  observe('S0', '기준선 합성 분개', warm.stats());
  const realEntries = Number(sql(`SELECT count(*) FROM settlement_entry WHERE seller_id = '${uuidOnly(warmCheckout.sellerId)}'`));
  const realInProjection = Number(roleSql(role, `SELECT count(*) FROM settlement_projection_entry WHERE seller_id = '${uuidOnly(warmCheckout.sellerId)}'`));
  check('S0', '실제 capture 가 만든 원장 항목이 투영에 같은 수로 도달', [true, realEntries], [realEntries > 0, realInProjection]);

  // S1: 정지와 시작
  let downCheckout; let writer;
  const scenario = await stopStartScenario('S1', role, {
    metricNames,
    writer: async (phaseOf, total) => { writer = startLedgerWriter(SETTLE_RATE); await sleep(total); await writer.stop(); return [{ phase: 'all', status: 200, ms: 0 }]; },
    onDown: async (t) => {
      await sleep(3000);
      try { downCheckout = await realCheckout('settlement-down'); t.checkoutDuringDown = downCheckout; } catch (error) { t.checkoutError = error.message.slice(0, 200); }
    },
    compare: compareLedger,
    equal: ledgerEqual,
  });
  const cmp = scenario.finalCompare;
  const writerStats = writer.stats();
  check('S1', '합성 분개 쓰기 SQL 오류 0', 0, writerStats.sqlErrors);
  checkTrue('S1', '정지 동안 원본 앱 health 가 항상 200', scenario.downSamples.every((s) => s.appHealth === 200));
  checkTrue('S1', '정지 동안 consumer group lag 이 쌓인다', scenario.downSamples.some((s) => (s.groupLag ?? 0) > 0));
  check('S1', '정지 동안 실제 PayPal checkout 이 PAID', ['PAID', 'CAPTURED'], [downCheckout?.checkoutState, downCheckout?.attemptState]);
  check('S1', '그 checkout 의 PayPal COMPLETED capture 는 1건', 1, downCheckout?.providerCompletedCaptures);
  check('S1', '재시작 뒤 투영이 원장과 같아짐', true, scenario.converged);
  check('S1', '판매자별 합계 불일치 0', 0, cmp?.differingSellers);
  check('S1', '항목 수 일치(유실 0)', cmp?.sourceEntries, cmp?.modelEntries);
  check('S1', '중복 항목 0(행 수 = 고유 ledger_entry_id 수)', cmp?.modelEntries, cmp?.distinctModelEntries);
  check('S1', 'settlement_projection_drift 0', 0, cmp?.drift);
  check('S1', '수렴 뒤 consumer group lag 0', 0, scenario.groupLagAfter);
  const unevented = Number(sql(`SELECT count(*) FROM settlement_entry n WHERE n.seller_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM settlement_entry_event e WHERE e.ledger_entry_id = n.entry_id)`));
  check('S1', '이벤트 없이 들어간 원장 항목 0', 0, unevented);
  observe('S1', '합성 분개 발행', writerStats);
  observe('S1', '정지 시작부터 수렴까지(s)', scenario.stopToConvergedS);
  observe('S1', 'JVM 준비 완료부터 수렴까지(s)', scenario.jvmReadyToConvergedS);
  observe('S1', '마지막 쓰기부터 수렴까지(s)', scenario.lastWriteToConvergedS);
  observe('S1', 'DB 시작부터 JVM 준비까지(ms)', scenario.jvmBootMs);
  observe('S1', '정지 직전과 수렴 뒤 JVM 지표', { before: scenario.metricsBeforeStop, after: scenario.metricsAfter });
  observe('S1', '정지 동안 표집', scenario.downSamples);
  observe('S1', '대조 결과', cmp);
  capture('settlement-stop-start', settlementStart - 15_000, Date.now() + 3000, ALL_PANELS);

  // S2: 끄는 순서의 첫 단계(트리거 DISABLE). 이후 원장 항목은 이벤트가 되지 않고 투영은 그대로이며 원장은 계속 쓰인다.
  const eventsBefore = Number(sql('SELECT count(*) FROM settlement_entry_event'));
  const projectionBefore = Number(roleSql(role, 'SELECT count(*) FROM settlement_projection_entry'));
  sql('ALTER TABLE settlement_entry DISABLE TRIGGER settlement_entry_event_capture');
  const off = startLedgerWriter(SETTLE_RATE);
  await sleep(3000);
  await off.stop();
  await sleep(3000);
  const eventsAfter = Number(sql('SELECT count(*) FROM settlement_entry_event'));
  const projectionAfter = Number(roleSql(role, 'SELECT count(*) FROM settlement_projection_entry'));
  const unevented2 = Number(sql(`SELECT count(*) FROM settlement_entry n WHERE n.seller_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM settlement_entry_event e WHERE e.ledger_entry_id = n.entry_id)`));
  check('S2', '트리거 DISABLE 뒤 원장 쓰기는 계속되고 이벤트 행은 늘지 않는다', [true, eventsBefore], [off.stats().journalsIssued > 0 && unevented2 > 0, eventsAfter]);
  check('S2', '투영 항목 수는 그대로(원장만 앞섬)', projectionBefore, projectionAfter);
  observe('S2', '트리거 DISABLE 뒤', { journalsIssued: off.stats().journalsIssued, sqlErrors: off.stats().sqlErrors, eventsBefore, eventsAfter, projectionBefore, projectionAfter, uneventedEntries: unevented2 });
  return { bootMs, scenario: { ...scenario, writes: undefined }, writerStats, downCheckout, warmCheckout };
}

// ---------- 실행 ----------
let exitCode = 0;
const out = { phases: {} };
try {
  stamp('start');
  if (PHASES.includes('settlement')) {
    // 켜는 순서(operations-guide): 트리거를 켠 뒤의 항목만 이벤트가 된다. 이후 모든 실제 checkout 의 원장 항목이 topic 에 쌓이고,
    // 투영 JVM 은 settlement 단계에서 뜨면서 topic 의 처음부터 읽는다(앞 단계 checkout 의 항목도 투영된다).
    sql('ALTER TABLE settlement_entry ENABLE TRIGGER settlement_entry_event_capture');
    check('S0', '원장 항목 이벤트 트리거를 켬(실험 시작 시점)', 'O', sql(`SELECT tgenabled FROM pg_trigger WHERE tgname = 'settlement_entry_event_capture'`));
  }
  out.startLoad1 = Number(env.START_LOAD1 ?? load1());
  const loadSamples = [];
  const loadTimer = setInterval(() => loadSamples.push([Date.now(), load1()]), 2000);
  try {
    if (PHASES.includes('catalog')) out.phases.catalog = await phaseCatalog();
    if (PHASES.includes('settlement')) out.phases.settlement = await phaseSettlement();
    if (PHASES.includes('rollback')) out.phases.rollback = await phaseRollback();
  } finally { clearInterval(loadTimer); }
  out.load1 = { start: out.startLoad1, max: Math.max(0, ...loadSamples.map((x) => x[1])), samples: loadSamples };
} catch (error) {
  exitCode = 1;
  console.error('FAIL', error.stack?.split('\n').slice(0, 3).join(' | ') ?? error.message);
} finally {
  sampler.kill('SIGTERM');
  await closeBrowser?.();
  checkTrue('X1', '앱 DB transaction 나이 최댓값이 1500ms 미만(표집, 정지 구간 포함)', txSamples.count > 0 && txSamples.over1500ms === 0);
  observe('X1', 'transaction 나이 표집', txSamples);
  writeFileSync(`${RESULTS_DIR}/summary.json`, JSON.stringify({ params: { PRE_PRODUCTS, STREAM_RATE, SETTLE_RATE, PRE_S, DOWN_S, POST_S }, timeline, out, observations, checks }, null, 1));
  const failed = checks.filter((c) => !c.pass).length;
  console.error(`${checks.length - failed}/${checks.length} checks passed; load1 start=${out.startLoad1} max=${out.load1?.max}`);
  if (failed) exitCode = 1;
  process.exit(exitCode);
}
