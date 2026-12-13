// 상품 변경 쓰기 부하(EXP-190, 시나리오 B). 판매자 API로 상품 상태·채널 노출을 바꾼다(JPA 경로라 outbox 이벤트가 생긴다).
//
// MODE=seed   판매자 계정과 상품 HOT_PRODUCTS개를 만들고 한 줄 `HOTSET {...}`로 출력한다(한 번만 실행).
// MODE=run    HOTSET_JSON의 상품을 RATE건/s로 DURATION 동안 바꾼다. 반복 n번째는 상품 n % M에 대해
//             (n / M) % 4 단계의 변경을 한다: INACTIVE, ACTIVE, 채널 false, 채널 true. 4단계가 끝나면 원래 상태다.
//             BURST_AT_S/BURST_FOR_S/BURST_X를 주면 그 구간만 RATE x BURST_X로 올린다(burst 3배 60초 등).
// 필수 env: BASE_URL, RUN_ID, K6_TEST_ACCOUNT_PASSWORD, K6_MAIL_API_URL(seed만 메일 확인에 쓴다)
//
// 결과는 handleSummary 가 한 줄 `RESULT {...}` 로만 출력한다.
import http from 'k6/http';
import { check } from 'k6';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';
import { authHeaders, createSellerProfile, loginBuyer, registerBuyer } from '../../../lib/auth.js';

const BASE_URL = (__ENV.BASE_URL || 'http://application:8080').replace(/\/$/, '');
const RUN_ID = __ENV.RUN_ID || '';
const MODE = __ENV.MODE || 'run';
const RATE = Number(__ENV.RATE || 5);
const DURATION = __ENV.DURATION || '60s';
const HOT_PRODUCTS = Number(__ENV.HOT_PRODUCTS || 1000);
const BURST_AT_S = Number(__ENV.BURST_AT_S || 0);
const BURST_FOR_S = Number(__ENV.BURST_FOR_S || 0);
const BURST_X = Number(__ENV.BURST_X || 1);
const WRITE_VUS = Number(__ENV.WRITE_VUS || 20);

if (!/^[A-Za-z0-9_-]{1,32}$/.test(RUN_ID)) throw new Error('RUN_ID must match [A-Za-z0-9_-]{1,32}');

const writeLatency = new Trend('write_latency', true);
const writeReq = new Counter('write_req');
const writeErr = new Counter('write_err');

function seconds(d) {
  const m = /^(\d+)(s|m)$/.exec(String(d).trim());
  if (!m) throw new Error('DURATION must look like 60s or 5m');
  return Number(m[1]) * (m[2] === 'm' ? 60 : 1);
}
const TOTAL_S = seconds(DURATION);

const scenarios = MODE === 'seed' || MODE === 'token'
  ? { seed: { executor: 'shared-iterations', vus: 1, iterations: 1, maxDuration: '600s' } }
  : BURST_FOR_S > 0
    ? { write: {
        executor: 'ramping-arrival-rate', startRate: RATE, timeUnit: '1s',
        preAllocatedVUs: WRITE_VUS, maxVUs: WRITE_VUS * 4,
        stages: [
          { target: RATE, duration: `${BURST_AT_S}s` },
          { target: RATE * BURST_X, duration: '1s' },
          { target: RATE * BURST_X, duration: `${BURST_FOR_S}s` },
          { target: RATE, duration: '1s' },
          { target: RATE, duration: `${Math.max(1, TOTAL_S - BURST_AT_S - BURST_FOR_S - 2)}s` },
        ] } }
    : { write: {
        executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: DURATION,
        preAllocatedVUs: WRITE_VUS, maxVUs: WRITE_VUS * 4 } };

export const options = {
  setupTimeout: '900s',
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
  scenarios,
};

const VOCAB = ['운동화', '러닝화', '백팩', '텀블러', '이어폰', '프라이팬', '선크림', '패딩', '충전기', '의자'];

export function setup() {
  // MODE=token: 로그인만 하고 `TOKEN <jwt>` 한 줄을 낸다. 검색이 앱을 포화시킨 run 에서 쓰기 k6 의 setup 로그인이 실패해 쓰기가
  // 0건이 된 사례(EXP-190 #1259 창 B-3a 1차)를 막으려고, run 직전에 받은 토큰을 PREAUTH_TOKEN 으로 넘긴다.
  if (MODE === 'token') {
    console.log(`TOKEN ${loginBuyer(BASE_URL, RUN_ID, 'seller', 0).accessToken}`);
    return null;
  }
  if (MODE === 'seed') {
    const account = registerBuyer(BASE_URL, RUN_ID, 'seller', 0);
    const sellerId = createSellerProfile(BASE_URL, account);
    const productIds = [];
    for (let i = 0; i < HOT_PRODUCTS; i += 1) {
      const res = http.post(`${BASE_URL}/api/sellers/${sellerId}/products`, JSON.stringify({
        name: `${VOCAB[i % VOCAB.length]} 핫셋 ${i}`,
        description: `부하 시험 상품 ${i}. 쿠션 좋은 가벼운 데일리 상품`,
      }), { headers: authHeaders(account.accessToken, { 'Content-Type': 'application/json' }),
            tags: { phase: 'setup' } });
      if (res.status !== 201) throw new Error(`seed product failed: HTTP ${res.status}`);
      productIds.push(res.json().productId);
    }
    console.log(`HOTSET ${JSON.stringify({ sellerId, productIds })}`);
    return null;
  }
  const hot = JSON.parse(__ENV.HOTSET_JSON || '{}');
  if (!hot.sellerId || !Array.isArray(hot.productIds) || hot.productIds.length === 0) {
    throw new Error('HOTSET_JSON is required for MODE=run');
  }
  if (__ENV.PREAUTH_TOKEN) return { hot, token: __ENV.PREAUTH_TOKEN };
  const account = loginBuyer(BASE_URL, RUN_ID, 'seller', 0);
  return { hot, token: account.accessToken };
}

export default function (data) {
  if (MODE === 'seed' || MODE === 'token') return;
  const hot = data.hot;
  const m = hot.productIds.length;
  const n = exec.scenario.iterationInTest;
  const productId = hot.productIds[n % m];
  const step = Math.floor(n / m) % 4;
  const base = `${BASE_URL}/api/sellers/${hot.sellerId}/products/${productId}`;
  const headers = authHeaders(data.token, { 'Content-Type': 'application/json' });
  let res;
  if (step === 0 || step === 1) {
    res = http.put(`${base}/status`, JSON.stringify({ status: step === 0 ? 'INACTIVE' : 'ACTIVE' }),
      { headers, tags: { name: 'write-status' } });
  } else {
    res = http.put(`${base}/channel-availability`,
      JSON.stringify({ channel: 'ONLINE_STORE', available: step === 3 }), { headers, tags: { name: 'write-channel' } });
  }
  writeReq.add(1);
  writeLatency.add(res.timings.duration);
  if (res.status !== 200) writeErr.add(1);
  check(res, { 'write 200': (r) => r.status === 200 });
}

function val(values, key) {
  const v = values && values[key];
  return typeof v === 'number' && Number.isFinite(v) ? Math.round(v * 10) / 10 : null;
}

export function handleSummary(data) {
  const m = data.metrics || {};
  const v = (name) => (m[name] && m[name].values) || {};
  const w = v('write_latency');
  const n = v('write_req').count || 0;
  return { stdout: `\nRESULT ${JSON.stringify({ mode: MODE, rate: RATE, duration_s: TOTAL_S, write: {
    n, p50: val(w, 'med'), p95: val(w, 'p(95)'), p99: val(w, 'p(99)'), max: val(w, 'max'),
    err: v('write_err').count || 0 }, dropped: v('dropped_iterations').count || 0 })}\n` };
}
