// EXP-183 간섭 측정의 보호 대상 흐름: 장바구니 담기 2회, checkout, 취소(slot 반환)까지의 buyer 세션.
// buyer-checkout.js(checkout-only)는 buyer당 미결제 checkout을 하나만 허용하는 현재 규칙 때문에 같은 buyer의
// 두 번째 세션부터 409가 나서 반복 측정에 쓸 수 없다. 이 스크립트는 세션 끝에 취소로 slot을 돌려준다.
// 재고 예약과 보상(취소)이 같은 세션 안에서 실행되므로 saga의 정상·보상 경로를 함께 지난다.
//
// 필수 env: BASE_URL, RUN_ID, UNIT_PRICE_WON, DURATION, FIXED_VUS, SESSION_RATE_NUMERATOR, SESSION_RATE_TIME_UNIT,
//           K6_TEST_ACCOUNT_PASSWORD, K6_MAIL_API_URL, SUMMARY_FILE(선택)
import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';
import { authHeaders, buyerForVu, createSellerProfile, registerBuyer } from '../lib/auth.js';

const BASE_URL = (__ENV.BASE_URL || '').replace(/\/$/, '');
const RUN_ID = __ENV.RUN_ID || '';
const UNIT_PRICE_WON = Number(__ENV.UNIT_PRICE_WON || '1000');
const DURATION = __ENV.DURATION || '60s';
const FIXED_VUS = Number(__ENV.FIXED_VUS || '6');
const RATE_N = Number(__ENV.SESSION_RATE_NUMERATOR || '278');
const RATE_UNIT = Number((__ENV.SESSION_RATE_TIME_UNIT || '100s').replace('s', ''));
const SUMMARY_FILE = __ENV.SUMMARY_FILE || '';
const DURATION_S = Number(DURATION.replace('s', ''));
if (!BASE_URL || !RUN_ID) throw new Error('BASE_URL and RUN_ID are required');

const planned = Math.ceil((RATE_N / RATE_UNIT) * DURATION_S);
const initialStock = planned + FIXED_VUS + 2;
const sessionMs = new Trend('session_ms', true);
const checkoutMs = new Trend('checkout_ms', true);
const cancelMs = new Trend('cancel_ms', true);
const sessions = new Counter('sessions_ok');
const attempts = new Counter('sessions_attempted');
const errors = new Counter('session_errors');

export const options = {
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
  scenarios: {
    checkout_sessions: {
      executor: 'constant-arrival-rate', rate: RATE_N, timeUnit: `${RATE_UNIT}s`, duration: DURATION,
      preAllocatedVUs: FIXED_VUS, maxVUs: FIXED_VUS, exec: 'session',
    },
  },
};

function postCreated(path, body, op, token) {
  const r = http.post(`${BASE_URL}${path}`, JSON.stringify(body), {
    headers: authHeaders(token, { 'Content-Type': 'application/json' }), tags: { phase: 'setup', operation: op },
  });
  if (r.status !== 201) throw new Error(`setup ${op} failed: HTTP ${r.status}`);
  return r.json();
}

export function setup() {
  const seller = registerBuyer(BASE_URL, RUN_ID, 'seller', 0);
  const sellerId = createSellerProfile(BASE_URL, seller);
  const product = postCreated(`/api/sellers/${sellerId}/products`, { name: `exp183-${RUN_ID}`, description: `Synthetic EXP-183 ${RUN_ID}` },
    'seed-product', seller.accessToken);
  const skus = ['a', 'b'].map((role) => {
    const skuId = `exp183-${RUN_ID}-${role}`;
    postCreated(`/api/sellers/${sellerId}/products/${product.productId}/skus`, { skuId, priceWon: UNIT_PRICE_WON, initialStock },
      'seed-sku', seller.accessToken);
    return skuId;
  });
  const buyers = Array.from({ length: FIXED_VUS }, (_, i) => registerBuyer(BASE_URL, RUN_ID, 'buyer', i));
  return { sellerId, skus, buyers };
}

export function session(seed) {
  attempts.add(1);
  const started = Date.now();
  const iteration = exec.scenario.iterationInTest;
  const account = buyerForVu(BASE_URL, seed.buyers, __VU);
  const buyer = encodeURIComponent(account.buyerRef);
  const headers = authHeaders(account.accessToken, { 'Content-Type': 'application/json' });
  for (const sku of seed.skus) {
    const r = http.put(`${BASE_URL}/api/buyers/${buyer}/cart/items/${seed.sellerId}/${encodeURIComponent(sku)}`,
      JSON.stringify({ quantity: 1 }), { headers, tags: { operation: 'cart-item' } });
    if (!check(r, { 'cart 2xx': (x) => x.status >= 200 && x.status < 300 })) { errors.add(1, { stage: 'cart' }); return; }
  }
  const c0 = Date.now();
  const checkout = http.post(`${BASE_URL}/api/buyers/${buyer}/cart/checkout`, null,
    { headers: authHeaders(account.accessToken, { 'Idempotency-Key': `${RUN_ID}-co-${iteration}` }), tags: { operation: 'checkout' } });
  checkoutMs.add(Date.now() - c0);
  if (!check(checkout, { 'checkout 2xx': (x) => x.status >= 200 && x.status < 300 })) { errors.add(1, { stage: 'checkout' }); return; }
  const id = checkout.json().checkoutId;
  const k0 = Date.now();
  const cancel = http.post(`${BASE_URL}/api/checkouts/${id}/cancel`, null,
    { headers: authHeaders(account.accessToken, { 'Idempotency-Key': `${RUN_ID}-ca-${iteration}` }), tags: { operation: 'cancel' } });
  cancelMs.add(Date.now() - k0);
  if (!check(cancel, { 'cancel 2xx': (x) => x.status >= 200 && x.status < 300 })) { errors.add(1, { stage: 'cancel' }); return; }
  sessions.add(1);
  sessionMs.add(Date.now() - started);
}

export function handleSummary(data) {
  const m = data.metrics;
  const t = (name) => (m[name] ? { p50: m[name].values.med, p95: m[name].values['p(95)'], p99: m[name].values['p(99)'] } : null);
  const report = {
    runId: RUN_ID, duration: DURATION, plannedSessions: planned, fixedVUs: FIXED_VUS,
    completedCheckoutSessions: m.sessions_ok ? m.sessions_ok.values.count : 0,
    attemptedSessionSamples: m.sessions_attempted ? m.sessions_attempted.values.count : 0,
    checkoutSessionErrors: m.session_errors ? m.session_errors.values.count : 0,
    droppedIterations: m.dropped_iterations ? m.dropped_iterations.values.count : 0,
    checkoutSessionLatencyMs: t('session_ms'), checkoutPostMs: t('checkout_ms'), cancelPostMs: t('cancel_ms'),
  };
  const out = `${JSON.stringify(report)}\n`;
  const dest = { stdout: out };
  if (SUMMARY_FILE) dest[SUMMARY_FILE] = out;
  return dest;
}
