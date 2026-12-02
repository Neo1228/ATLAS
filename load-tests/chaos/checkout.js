import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';

// Full buyer checkout against the two-instance stack:
//   clear cart -> add SKU -> checkout -> POST /payment -> provider return -> poll PAID
//
// One buyer is bound to one VU (buyerForVu style) so two VUs never mutate the
// same cart. Requests are sent round-robin to the two application instances,
// and the payment return goes to the *other* instance from the payment POST so
// the cross-instance claim path runs on every session.
//
// Phase metrics are split by epoch windows supplied by matrix.py:
//   FAULT_START_EPOCH_MS / FAULT_END_EPOCH_MS / RECOVERY_MS
// so the report can separate warm-up, fault, recovery and steady state without
// relying on k6's tag submetrics (which are not always exported).

const BASE_URLS = (__ENV.BASE_URLS || '').split(',').map((value) => value.trim()).filter(Boolean);
const SKU_ID = __ENV.SKU_ID || '';
const SELLER_ID = __ENV.SELLER_ID || '';
const RUN_ID = __ENV.RUN_ID || '';
const BUYERS_FILE = __ENV.BUYERS_FILE || '';
const STUB_URL = (__ENV.STUB_URL || '').replace(/\/$/, '');
const DURATION = __ENV.DURATION || '60s';
const RATE = Number(__ENV.RATE || '2');
const VUS = Number(__ENV.VUS || '8');
const UNIT_PRICE_WON = Number(__ENV.UNIT_PRICE_WON || '10000');
const SUMMARY_FILE = __ENV.SUMMARY_FILE || '';
const POLL_TIMEOUT_MS = Number(__ENV.POLL_TIMEOUT_MS || '30000');
const POLL_INTERVAL_MS = Number(__ENV.POLL_INTERVAL_MS || '250');
const REQUEST_TIMEOUT = __ENV.REQUEST_TIMEOUT || '15s';
const FAULT_START_EPOCH_MS = Number(__ENV.FAULT_START_EPOCH_MS || '0');
const FAULT_END_EPOCH_MS = Number(__ENV.FAULT_END_EPOCH_MS || '0');
const RECOVERY_MS = Number(__ENV.RECOVERY_MS || '20000');

function required(value, name) {
  if (!value) throw new Error(`${name} is required`);
}

required(BASE_URLS.length, 'BASE_URLS');
required(SKU_ID, 'SKU_ID');
required(SELLER_ID, 'SELLER_ID');
required(RUN_ID, 'RUN_ID');
required(BUYERS_FILE, 'BUYERS_FILE');
if (!Number.isSafeInteger(RATE) || RATE < 1) throw new Error('RATE must be a positive integer');
if (!Number.isSafeInteger(VUS) || VUS < 1) throw new Error('VUS must be a positive integer');

const BUYERS = JSON.parse(open(BUYERS_FILE));
if (!Array.isArray(BUYERS) || BUYERS.length === 0) throw new Error('BUYERS_FILE must hold an array');
if (BUYERS.length < VUS) throw new Error(`need ${VUS} buyers, BUYERS_FILE has ${BUYERS.length}`);

const PHASES = ['warmup', 'fault', 'recovery', 'after'];
const e2e = {};
const sessions = {};
const failed = {};
const returnErrors = {};
for (const phase of PHASES) {
  e2e[phase] = new Trend(`checkout_e2e_${phase}`, true);
  sessions[phase] = new Counter(`sessions_${phase}`);
  failed[phase] = new Counter(`sessions_failed_${phase}`);
  returnErrors[phase] = new Counter(`payment_return_error_${phase}`);
}

export const options = {
  scenarios: {
    checkout: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: VUS,
      maxVUs: VUS,
      gracefulStop: '30s',
    },
  },
  tags: { workload: 'chaos-checkout', runId: RUN_ID },
};

function phaseFor(epochMs) {
  if (!FAULT_START_EPOCH_MS || epochMs < FAULT_START_EPOCH_MS) return 'warmup';
  if (epochMs < FAULT_END_EPOCH_MS) return 'fault';
  if (epochMs < FAULT_END_EPOCH_MS + RECOVERY_MS) return 'recovery';
  return 'after';
}

function authHeaders(buyer, extra = {}) {
  return { ...extra, Authorization: `Bearer ${buyer.accessToken}` };
}

// Access tokens live 10 minutes; one matrix scenario plus setup can cross that.
// Each buyer belongs to one VU, so refreshing the local copy is enough.
function ensureToken(buyer, base) {
  if (!buyer.refreshToken || !buyer.expiresAtMs) return true;
  if (buyer.expiresAtMs - Date.now() > 60000) return true;
  const response = http.post(`${base}/api/auth/refresh`,
    JSON.stringify({ refreshToken: buyer.refreshToken }),
    { headers: { 'Content-Type': 'application/json' },
      tags: { operation: 'token-refresh' }, timeout: '10s' });
  if (response.status !== 200) return false;
  const body = response.json() || {};
  const tokens = body.tokens || body;
  if (!tokens.accessToken) return false;
  buyer.accessToken = tokens.accessToken;
  buyer.refreshToken = tokens.refreshToken || buyer.refreshToken;
  buyer.expiresAtMs = Date.now() + Number(tokens.expiresInSeconds || 600) * 1000;
  return true;
}

function buyerPath(buyer) {
  return encodeURIComponent(buyer.buyerRef);
}

function tokenFromApprovalUrl(url) {
  if (!url) return '';
  const match = /[?&]token=([^&]+)/.exec(url);
  if (match) return decodeURIComponent(match[1]);
  return url.replace(/\/+$/, '').split('/').pop() || '';
}

function clearCart(base, buyer, phase) {
  http.del(`${base}/api/buyers/${buyerPath(buyer)}/cart/items`, null, {
    headers: authHeaders(buyer),
    tags: { phase, operation: 'cart-clear' }, timeout: REQUEST_TIMEOUT,
  });
}

function record(phase, started, ok) {
  sessions[phase].add(1);
  if (!ok) {
    failed[phase].add(1);
    return;
  }
  // Only completed sessions enter the latency trend; a failed session's
  // duration is the poll timeout, not a buyer-visible checkout latency.
  e2e[phase].add(Date.now() - started);
}

export default function checkoutSession() {
  const buyer = BUYERS[(exec.vu.idInTest - 1) % BUYERS.length];
  const base = BASE_URLS[(exec.vu.idInTest - 1) % BASE_URLS.length];
  const other = BASE_URLS[(BASE_URLS.indexOf(base) + 1) % BASE_URLS.length];
  const started = Date.now();
  const phase = phaseFor(started);
  if (!ensureToken(buyer, base)) {
    record(phase, started, false);
    return;
  }

  const itemPath = `${base}/api/buyers/${buyerPath(buyer)}/cart/items/`
    + `${encodeURIComponent(SELLER_ID)}/${encodeURIComponent(SKU_ID)}`;
  const cart = http.put(itemPath, JSON.stringify({ quantity: 1 }), {
    headers: authHeaders(buyer, { 'Content-Type': 'application/json' }),
    tags: { phase, operation: 'cart-add' }, timeout: REQUEST_TIMEOUT,
  });
  if (!check(cart, { 'cart add 2xx': (r) => r.status >= 200 && r.status < 300 })) {
    record(phase, started, false);
    clearCart(base, buyer, phase);
    return;
  }

  const key = `${RUN_ID}-${exec.vu.idInTest}-${exec.scenario.iterationInTest}`;
  const checkout = http.post(`${base}/api/buyers/${buyerPath(buyer)}/cart/checkout`, null, {
    headers: authHeaders(buyer, { 'Idempotency-Key': key }),
    tags: { phase, operation: 'checkout-create' }, timeout: REQUEST_TIMEOUT,
  });
  if (!check(checkout, { 'checkout create 2xx': (r) => r.status >= 200 && r.status < 300 })) {
    record(phase, started, false);
    clearCart(base, buyer, phase);
    return;
  }
  const checkoutId = checkout.json('checkoutId');
  if (!checkoutId) {
    record(phase, started, false);
    clearCart(base, buyer, phase);
    return;
  }

  const payment = http.post(`${base}/api/checkouts/${checkoutId}/payment`, null, {
    headers: authHeaders(buyer),
    tags: { phase, operation: 'payment-create' }, timeout: REQUEST_TIMEOUT,
  });
  if (!check(payment, { 'payment create 2xx': (r) => r.status >= 200 && r.status < 300 })) {
    record(phase, started, false);
    clearCart(base, buyer, phase);
    return;
  }
  // The proven flow resolves the provider order id from the stub's
  // checkoutId->order map: the app return token is not always the provider id.
  let token = '';
  if (STUB_URL) {
    const orders = http.get(`${STUB_URL}/__orders`, { tags: { phase, operation: 'stub-orders' } });
    if (orders.status === 200) token = (orders.json() || {})[checkoutId] || '';
  }
  if (!token) token = (payment.json('providerOrderId') || '');
  if (!token) token = tokenFromApprovalUrl(payment.json('paymentApprovalUrl') || '');
  if (!token) {
    record(phase, started, false);
    clearCart(base, buyer, phase);
    return;
  }

  // The return goes to the other instance: the DB claim, not a JVM lock, must
  // serialize the provider phases.
  const returned = http.get(
    `${other}/api/checkouts/${checkoutId}/payment/return?token=${encodeURIComponent(token)}`,
    { headers: authHeaders(buyer), tags: { phase, operation: 'payment-return' }, timeout: REQUEST_TIMEOUT },
  );
  if (returned.status < 200 || returned.status >= 300) {
    returnErrors[phase].add(1);
  }

  // Provider faults surface as a non-2xx return or a PAYMENT_UNKNOWN state; the
  // recovery worker is allowed to converge. Completion is PAID within the poll
  // budget, not the first return status.
  const deadline = Date.now() + POLL_TIMEOUT_MS;
  let state = '';
  while (Date.now() < deadline) {
    const current = http.get(`${base}/api/checkouts/${checkoutId}`, {
      headers: authHeaders(buyer),
      tags: { phase, operation: 'checkout-poll' }, timeout: REQUEST_TIMEOUT,
    });
    if (current.status === 200) {
      state = current.json('state') || '';
      if (state === 'PAID') break;
      if (state === 'FAILED' || state === 'CANCELLED' || state === 'CANCEL_PENDING') break;
    }
    sleepMillis(POLL_INTERVAL_MS);
  }

  const ok = state === 'PAID';
  record(phase, started, ok);
  if (!ok) clearCart(base, buyer, phase);
}

function sleepMillis(ms) {
  sleep(ms / 1000);
}

export function handleSummary(data) {
  const lines = ['', '| phase | sessions | failed | e2e p95 ms | e2e p99 ms |', '|---|---|---|---|---|'];
  for (const phase of PHASES) {
    const metric = data.metrics[`checkout_e2e_${phase}`];
    const values = metric ? metric.values : {};
    const sessionCount = (data.metrics[`sessions_${phase}`] || { values: {} }).values.count || 0;
    const failCount = (data.metrics[`sessions_failed_${phase}`] || { values: {} }).values.count || 0;
    lines.push(`| ${phase} | ${sessionCount} | ${failCount} | ${fmt(values['p95'])} | ${fmt(values['p99'])} |`);
  }
  lines.push('');
  const out = { text: lines.join('\n') };
  if (SUMMARY_FILE) out[SUMMARY_FILE] = JSON.stringify(data, null, 2);
  return out;
}

function fmt(value) {
  return Number.isFinite(value) ? value.toFixed(1) : '-';
}
