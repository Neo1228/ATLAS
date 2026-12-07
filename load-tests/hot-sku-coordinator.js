// Hot-SKU flash-sale flood against the PostgreSQL-only order coordinator.
//
// Every iteration submits ONE order for ONE unit of ONE shared SKU through
// POST /api/internal/order-inventory/reservations. The SKU is seeded with STOCK units, so once the
// stock is gone every further order is a legitimate rejection (HTTP 409, workflow FAILED).
// The scenario records the outcome mix, the submit latency per outcome, and checks the stock invariants after
// the run. It is deliberately a sibling of distributed-coordinator.js, which spreads each order over 3 SKUs.
import http from 'k6/http';
import { check, fail, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const COORDINATOR_URL = __ENV.COORDINATOR_URL;
const COORDINATOR_URLS = __ENV.COORDINATOR_URLS;
// 분산 generator마다 고유 주문·Idempotency-Key를 만들기 위한 식별자. 단일 실행은 0.
const GENERATOR_ID = Number(__ENV.GENERATOR_ID || '0');
const COORDINATOR_TOKEN = __ENV.ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN;
const CALLBACK_URL = __ENV.CALLBACK_URL;
const INVENTORY_BASE_URL = __ENV.INVENTORY_LOCATION_BASE_URL;
const INVENTORY_TOKEN = __ENV.INVENTORY_LOCATION_SERVICE_TOKEN;
const LOCATION_ID = __ENV.FULFILLMENT_LOCATION_ID;
const SELLER_ID = '00000000-0000-0000-0000-000000000011';
const RUN_ID = __ENV.RUN_ID;
const STOCK = Number(__ENV.STOCK || '100');
// SKUS>1이면 같은 run의 독립 SKU 여러 개에 주문을 고르게 분산한다. STOCK은 SKU 하나당 수량이다.
const SKUS = Number(__ENV.SKUS || '1');
const RATE = Number(__ENV.RATE || '100');
const DURATION = __ENV.DURATION || '20s';
const PRE_VUS = Number(__ENV.PRE_VUS || '300');
const MAX_VUS = Number(__ENV.MAX_VUS || '3000');
const SUMMARY_FILE = __ENV.SUMMARY_FILE;
// 1이면 202 응답 뒤 workflow가 terminal이 될 때까지 polling한다. 기본은 submit 처리량 측정.
const POLL = __ENV.POLL === '1';
const POLL_INTERVAL_MS = Number(__ENV.POLL_INTERVAL_MS || '1000');
const POLL_TIMEOUT_MS = Number(__ENV.POLL_TIMEOUT_MS || '30000');

const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
for (const [name, value] of Object.entries({
  ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN: COORDINATOR_TOKEN, INVENTORY_LOCATION_BASE_URL: INVENTORY_BASE_URL,
  INVENTORY_LOCATION_SERVICE_TOKEN: INVENTORY_TOKEN, FULFILLMENT_LOCATION_ID: LOCATION_ID, RUN_ID,
})) {
  if (!value) throw new Error(`${name} is required`);
}

// COORDINATOR_URLS(쉼표 구분)가 있으면 APP_REPLICAS 인스턴스로 분산하고, 없으면 COORDINATOR_URL 단일값을 쓴다.
function parseCoordinatorUrls(single, list) {
  if (!list || !list.trim()) {
    if (!single) throw new Error('COORDINATOR_URL or COORDINATOR_URLS is required');
    return [single];
  }
  const urls = list.split(',').map((url) => url.trim()).filter((url) => url.length > 0);
  if (urls.length === 0) throw new Error(`COORDINATOR_URLS has no URL: ${JSON.stringify(list)}`);
  for (const url of urls) {
    if (!/^https?:\/\/[^/\s]+/.test(url)) throw new Error(`COORDINATOR_URLS entry is not an http(s) URL: ${JSON.stringify(url)}`);
  }
  return urls;
}

const COORDINATOR_TARGETS = parseCoordinatorUrls(COORDINATOR_URL, COORDINATOR_URLS);
for (const [name, value] of Object.entries({ FULFILLMENT_LOCATION_ID: LOCATION_ID, SELLER_ID, RUN_ID })) {
  if (!UUID_PATTERN.test(value)) throw new Error(`${name} must be a UUID`);
}
if (!Number.isSafeInteger(GENERATOR_ID) || GENERATOR_ID < 0 || GENERATOR_ID > 99) throw new Error('GENERATOR_ID must be an integer 0..99');
if (!Number.isSafeInteger(STOCK) || STOCK < 1) throw new Error('STOCK must be a positive integer');
if (!Number.isSafeInteger(SKUS) || SKUS < 1 || SKUS > 1000) throw new Error('SKUS must be an integer 1..1000');
if (!Number.isSafeInteger(RATE) || RATE < 1) throw new Error('RATE must be a positive integer');
if (!Number.isSafeInteger(MAX_VUS) || MAX_VUS < 1) throw new Error('MAX_VUS must be a positive integer');
if (!/^\d+(s|m)$/.test(DURATION)) throw new Error('DURATION must look like 20s or 1m');

const coordinatorHeaders = { 'X-Atlas-Service-Token': COORDINATOR_TOKEN, 'Content-Type': 'application/json' };
const callbackHeaders = CALLBACK_URL ? { 'X-Reservation-Callback-Url': CALLBACK_URL } : {};
const inventoryHeaders = { 'X-Atlas-Service-Token': INVENTORY_TOKEN, 'Content-Type': 'application/json' };

const STATUS_CODES = [0, 200, 201, 202, 400, 401, 403, 404, 408, 409, 422, 429, 500, 502, 503, 504];
const statusCounters = new Map(STATUS_CODES.map((s) => [s, new Counter(`coordinator_http_status_${s}`)]));
const otherStatus = new Counter('coordinator_http_status_other');
const reservedLatency = new Trend('coordinator_submit_latency_reserved', true);
const rejectedLatency = new Trend('coordinator_submit_latency_rejected', true);
const otherLatency = new Trend('coordinator_submit_latency_other', true);
const pollReserved = new Counter('coordinator_poll_reserved');
const pollRejected = new Counter('coordinator_poll_rejected');
const pollPending = new Counter('coordinator_poll_pending');
const allLatency = new Trend('coordinator_submit_latency_all', true);

// 201/200 = RESERVED, 409 = FAILED/NEEDS_REVIEW (rejection), 202 = still pending: all are "expected" outcomes.
http.setResponseCallback(http.expectedStatuses(200, 201, 202, 409));

export const options = {
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
  scenarios: {
    hot_sku_coordinator: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: PRE_VUS,
      maxVUs: MAX_VUS,
      tags: { workload: 'hot-sku-coordinator' },
    },
  },
};

function stockUrl(skuId) {
  return `${INVENTORY_BASE_URL}/internal/v1/fulfillment-locations/${LOCATION_ID}/stock/${SELLER_ID}/${skuId}`;
}

function skuIdFor(index) {
  const base = `hot-coordinator-${RUN_ID}`;
  return SKUS === 1 ? base : `${base}-${index}`;
}

function skuIds() {
  return Array.from({ length: SKUS }, (_, index) => skuIdFor(index));
}

function pollWorkflow(baseUrl, workflowId) {
  const deadline = Date.now() + POLL_TIMEOUT_MS;
  while (Date.now() < deadline) {
    sleep(POLL_INTERVAL_MS / 1000);
    const response = http.get(`${baseUrl}/${workflowId}/status`, {
      headers: coordinatorHeaders,
      tags: { phase: 'measure', operation: 'coordinator-poll' },
    });
    if (response.status !== 200) continue;
    try {
      const body = response.json();
      if (body.status === 'RESERVED' || body.status === 'FAILED' || body.status === 'NEEDS_REVIEW') return body;
    } catch (_) {
      // retry until timeout
    }
  }
  return null;
}

function readStock(skuId) {
  const response = http.get(stockUrl(skuId), { headers: inventoryHeaders, tags: { phase: 'teardown', operation: 'stock-read' } });
  if (response.status !== 200) return null;
  return response.json();
}

export function setup() {
  const skus = skuIds();
  if (GENERATOR_ID === 0) {
    for (const skuId of skus) {
      const response = http.put(
        stockUrl(skuId),
        JSON.stringify({ sellerId: SELLER_ID, initialCapacity: STOCK }),
        { headers: inventoryHeaders, tags: { phase: 'setup', operation: 'stock-seed' } },
      );
      if (response.status !== 200) fail(`stock setup failed for ${skuId}: HTTP ${response.status}`);
    }
  } else {
    // generator 0만 seed한다. 나머지는 모든 seed가 보일 때까지 기다려 stock을 되돌리지 않는다.
    for (const skuId of skus) {
      let ready = null;
      for (let attempt = 0; attempt < 100; attempt++) {
        ready = readStock(skuId);
        if (ready !== null) break;
        sleep(0.1);
      }
      if (ready === null) fail(`stock seed not visible for ${skuId}`);
    }
  }
  return { skus };
}

function orderIdForIteration() {
  const prefix = RUN_ID.replace(/[^0-9a-f]/gi, '').slice(0, 8).padStart(8, '0');
  const suffix = `${String(GENERATOR_ID).padStart(2, '0')}${String(__VU).padStart(5, '0')}${String(__ITER).padStart(5, '0')}`.slice(-12);
  return `${prefix}-0000-4000-8000-${suffix}`;
}

export default function (seed) {
  const skuIndex = (__VU + __ITER * 31 + GENERATOR_ID) % SKUS;
  const body = JSON.stringify({
    orderId: orderIdForIteration(),
    allocations: [{
      fulfillmentLocationId: LOCATION_ID,
      items: [{ sellerId: SELLER_ID, skuId: seed.skus[skuIndex], quantity: 1 }],
    }],
  });
  const target = COORDINATOR_TARGETS[(__VU + __ITER) % COORDINATOR_TARGETS.length];
  const response = http.post(target, body, {
    headers: { ...coordinatorHeaders, ...callbackHeaders, 'Idempotency-Key': `${RUN_ID}-g${GENERATOR_ID}-${__VU}-${__ITER}` },
    tags: { phase: 'measure', operation: 'coordinator-submit' },
  });
  (statusCounters.get(response.status) || otherStatus).add(1);
  const latency = response.timings.duration;
  allLatency.add(latency);
  if (response.status === 202 && POLL) {
    let terminal = null;
    try {
      terminal = pollWorkflow(target, response.json().workflowId);
    } catch (_) {
      terminal = null;
    }
    if (terminal && terminal.status === 'RESERVED') {
      reservedLatency.add(latency);
      pollReserved.add(1);
    } else if (terminal && (terminal.status === 'FAILED' || terminal.status === 'NEEDS_REVIEW')) {
      rejectedLatency.add(latency);
      pollRejected.add(1);
    } else {
      otherLatency.add(latency);
      pollPending.add(1);
    }
  } else if (response.status === 200 || response.status === 201) {
    reservedLatency.add(latency);
  } else if (response.status === 409) {
    rejectedLatency.add(latency);
  } else {
    otherLatency.add(latency);
  }
}

export function teardown(seed) {
  // 여러 generator가 동시에 끝나므로 invariant는 runner가 정착 뒤 DB에서 판정한다.
  if (GENERATOR_ID !== 0) return;
  const totals = { initialCapacity: 0, available: 0, reserved: 0, claimed: 0 };
  let readable = true;
  for (const skuId of seed.skus) {
    const stock = readStock(skuId);
    if (stock === null) {
      readable = false;
      break;
    }
    totals.initialCapacity += stock.initialCapacity;
    totals.available += stock.available;
    totals.reserved += stock.reserved;
    totals.claimed += stock.claimed;
  }
  if (!readable) {
    console.log('INVARIANT ' + JSON.stringify({ readable: false }));
    return;
  }
  const conserved = totals.available + totals.reserved + totals.claimed === totals.initialCapacity;
  const notOversold = totals.reserved + totals.claimed <= totals.initialCapacity && totals.available >= 0;
  console.log('INVARIANT ' + JSON.stringify({
    readable: true,
    skuCount: seed.skus.length,
    ...totals,
    capacityConserved: conserved,
    notOversold,
  }));
  check(totals, { 'capacity conserved': () => conserved, 'not oversold': () => notOversold });
}

function metricValue(data, name, key) {
  const metric = data.metrics[name];
  return metric && metric.values && metric.values[key] !== undefined ? metric.values[key] : null;
}

function trendSummary(data, name) {
  const keys = ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'];
  const out = { count: metricValue(data, name, 'count') };
  for (const key of keys) out[key] = metricValue(data, name, key);
  return out;
}

export function handleSummary(data) {
  const statusCounts = {};
  for (const name of Object.keys(data.metrics)) {
    if (name.startsWith('coordinator_http_status_')) {
      const count = metricValue(data, name, 'count');
      if (count) statusCounts[name.replace('coordinator_http_status_', '')] = count;
    }
  }
  const iterations = metricValue(data, 'iterations', 'count') || 0;
  const seconds = data.state && data.state.testRunDurationMs ? data.state.testRunDurationMs / 1000 : null;
  const summary = {
    runId: RUN_ID,
    offeredRate: RATE,
    duration: DURATION,
    stock: STOCK,
    skus: SKUS,
    iterations,
    droppedIterations: metricValue(data, 'dropped_iterations', 'count') || 0,
    completedPerSecond: metricValue(data, 'iterations', 'rate'),
    testRunSeconds: seconds,
    vusMax: metricValue(data, 'vus_max', 'max'),
    statusCounts,
    latencyMs: {
      all: trendSummary(data, 'coordinator_submit_latency_all'),
      reserved: trendSummary(data, 'coordinator_submit_latency_reserved'),
      rejected: trendSummary(data, 'coordinator_submit_latency_rejected'),
      other: trendSummary(data, 'coordinator_submit_latency_other'),
    },
  };
  const outputs = { stdout: '' };
  if (SUMMARY_FILE) outputs[SUMMARY_FILE] = JSON.stringify(summary, null, 2);
  return outputs;
}
