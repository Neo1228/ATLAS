import http from 'k6/http';
import exec from 'k6/execution';
import { SharedArray } from 'k6/data';

const buyers = new SharedArray('buyers', () => JSON.parse(open('/private/buyers.json')));
const warm = __ENV.PB_STAGE === 'warm';
const rate = Number(__ENV.PB_RATE);
const seed = Number(__ENV.PB_SEED);
const seconds = warm ? 60 : Number(__ENV.PB_SECONDS);
const base = 'http://edge/api';
const reservation = base + '/internal/order-inventory/reservations';
const location = '00000000-0000-0000-0000-000000000001';
const internal = { 'X-Atlas-Service-Token': __ENV.PB_SERVICE };
const pad = value => String(value).padStart(12, '0');

export const options = {
  scenarios: {
    arrivals: {
      executor: 'constant-arrival-rate', rate, timeUnit: '1s', duration: seconds + 's',
      preAllocatedVUs: 48, maxVUs: 80, gracefulStop: '15s',
    },
  },
  discardResponseBodies: true,
  systemTags: ['name', 'status', 'method', 'scenario'],
};

export function setup() {
  if (!warm && buyers.length !== rate * seconds / 5) throw new Error('buyer cohort mismatch');
  const start = Date.now();
  console.log('PB_BEGIN ' + start);
  return start;
}

function direct(i) {
  const skuId = warm ? 'sku-1-1000-2' : 'sku-1-' + (1 + (i + seed) % 998) + '-2';
  return JSON.stringify({
    orderId: (warm ? '00000002-' : '00000003-') + '0000-4000-8000-' + pad(i),
    allocations: [{
      fulfillmentLocationId: location,
      items: [{ sellerId: __ENV.PB_SELLER, skuId, quantity: 1 }],
    }],
  });
}

export default function () {
  const i = exec.scenario.iterationInTest;
  const slot = i % 10;
  const seq = Math.floor(i / 10);
  const at = Date.now();
  let operation, method, url, body = null, headers = {};
  if (slot < 4 || (warm && (slot === 7 || slot === 8))) {
    operation = 'search';
    method = 'GET';
    url = base + '/products/search?q=atlas&limit=5';
  } else if (slot < 7) {
    operation = 'status';
    method = 'GET';
    url = reservation + '/00000000-0000-0000-0001-' + pad(1 + (i + seed) % 256) + '/status';
    headers = internal;
  } else if (slot < 9) {
    operation = 'checkout';
    const id = seq * 2 + (slot - 7);
    const buyer = buyers[id];
    method = 'POST';
    url = base + '/buyers/' + encodeURIComponent(buyer.buyer) + '/cart/checkout';
    headers = { 'Idempotency-Key': 'pb-co-' + id, Authorization: 'Bearer ' + buyer.token };
  } else {
    operation = 'reservation';
    method = 'POST';
    url = reservation;
    body = direct(seq);
    headers = { ...internal, 'Content-Type': 'application/json', 'Idempotency-Key': (warm ? 'pb-warm-' : 'pb-direct-') + seq };
  }
  const args = { headers, timeout: '5s', redirects: 0, tags: { name: operation }, responseType: warm ? 'text' : 'none' };
  function send(retry) {
    const response = http.request(method, url, body, args);
    console.log('PB_SAMPLE ' + JSON.stringify({
      seq: i, operation, retry, at: retry ? Date.now() : at,
      status: response.status, ms: response.timings.duration, node: response.headers['X-Budget-Node'] || '',
      retryAfter: Boolean(response.headers['Retry-After']),
    }));
    return response;
  }
  const response = send(false);
  // 동일 키 재전송은 독립 표본이 아니다. 응답을 잃었거나 503이면 한 번만 더 시도한다.
  if (!warm && method === 'POST' && (response.status === 0 || response.status === 503)) send(true);
  if (warm && operation === 'reservation' && [200, 201, 202].includes(response.status)) {
    const id = response.json('workflowId');
    const cancelled = http.post(reservation + '/' + id + '/cancel', null,
      { headers: internal, timeout: '5s', tags: { name: 'warm-cancel' } });
    if (![200, 202].includes(cancelled.status)) throw new Error('warm cancel failed');
  }
}

export function handleSummary(data) {
  return { stdout: 'PB_END ' + JSON.stringify({
    iterations: data.metrics.iterations?.values?.count ?? 0,
    dropped: data.metrics.dropped_iterations?.values?.count ?? 0,
  }) + '\n' };
}
