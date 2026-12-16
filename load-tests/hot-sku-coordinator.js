// Hot-SKU flash-sale flood against the PostgreSQL-only order coordinator.
//
// Every iteration submits ONE order for ONE unit of ONE shared SKU through
// POST /api/internal/order-inventory/reservations. The SKU is seeded with STOCK units, so once the
// stock is gone every further order is a legitimate rejection (HTTP 409, workflow FAILED).
// The scenario records the outcome mix, the submit latency per outcome, and checks the stock invariants after
// the run. It is deliberately a sibling of distributed-coordinator.js, which spreads each order over 3 SKUs.
import http from 'k6/http';
import exec from 'k6/execution';
import { check, fail, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const AUDIT = __ENV.TRANSPORT_AUDIT === '1';
const STAGE = __ENV.TRANSPORT_STAGE;
const MEASURE = AUDIT && (STAGE === 'measure' || STAGE === 'control');
const TRACE = MEASURE && STAGE === 'measure';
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
// STOCK=0이면 처음부터 품절인 SKU를 만든다. 순수 reject 경로 측정용(EXP-180 B 팔).
const STOCK = Number(__ENV.STOCK || '100');
// SKUS>1이면 같은 run의 독립 SKU 여러 개에 주문을 고르게 분산한다. STOCK은 SKU 하나당 수량이다.
const SKUS = Number(__ENV.SKUS || '1');
const RATE = Number(__ENV.RATE || '100');
const DURATION = __ENV.DURATION || '20s';
// EXECUTOR=ramp이면 0에서 RATE까지 RAMP_SECONDS 동안 선형으로 올린 뒤 나머지 시간 동안 RATE를 유지한다.
const EXECUTOR = __ENV.EXECUTOR || 'constant';
const RAMP_SECONDS = Number(__ENV.RAMP_SECONDS || '10');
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
if (!Number.isSafeInteger(STOCK) || STOCK < 0) throw new Error('STOCK must be a non-negative integer');
if (!Number.isSafeInteger(SKUS) || SKUS < 1 || SKUS > 1000) throw new Error('SKUS must be an integer 1..1000');
if (!Number.isSafeInteger(RATE) || RATE < 1) throw new Error('RATE must be a positive integer');
if (!Number.isSafeInteger(MAX_VUS) || MAX_VUS < 1) throw new Error('MAX_VUS must be a positive integer');
if (!/^\d+(s|m)$/.test(DURATION)) throw new Error('DURATION must look like 20s or 1m');
if (EXECUTOR !== 'constant' && EXECUTOR !== 'ramp') throw new Error('EXECUTOR must be constant or ramp');
const DURATION_SECONDS = DURATION.endsWith('m') ? Number(DURATION.slice(0, -1)) * 60 : Number(DURATION.slice(0, -1));
if (EXECUTOR === 'ramp' && (!Number.isSafeInteger(RAMP_SECONDS) || RAMP_SECONDS < 1 || RAMP_SECONDS >= DURATION_SECONDS)) {
  throw new Error('RAMP_SECONDS must be an integer in 1..DURATION-1');
}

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
// 응답 클래스: admitted = 200/201/202(gate와 재고를 통과), rejected = 409. 5xx와 연결 오류는 other다.
const admittedLatency = new Trend('coordinator_submit_latency_admitted', true);
// 200/201/202/409 밖의 응답(load shedding 503, 연결 오류). 기존 other 지표는 POLL=0의 202를 함께 담아 따로 둔다.
const errorLatency = new Trend('coordinator_submit_latency_error', true);
// 클래스별로 이 값(ms)보다 오래 걸린 요청 수. 혼합 p99의 꼬리가 어느 클래스에서 왔는지 센다.
// generator가 측정 대상을 바꾸지 않도록 sample은 느린 요청에서만 늘린다. 초 단위 시계열은 k6 안에서 만들지 않는다:
// 지표를 초마다 만들면 k6 CPU가 40% 늘고 dropped와 503이 달라졌다(EXP-180 하네스 점검). 도착과 dropped 시계열은
// k6가 1초마다 stdout에 쓰는 진행 줄(활성 VU, 누적 완료 수)에서 리포트가 복원한다.
const SLOW_THRESHOLDS_MS = [100, 300, 1000];
const slowCounters = Object.fromEntries(['admitted', 'rejected', 'other'].map((cls) => [
  cls,
  SLOW_THRESHOLDS_MS.map((ms) => new Counter(`coordinator_slow_${cls}_gt${ms}`)),
]));

function scenarioOptions() {
  const common = { timeUnit: '1s', preAllocatedVUs: PRE_VUS, maxVUs: MAX_VUS, tags: { workload: 'hot-sku-coordinator' } };
  if (EXECUTOR === 'ramp') {
    return {
      ...common,
      executor: 'ramping-arrival-rate',
      startRate: 0,
      stages: [
        { target: RATE, duration: `${RAMP_SECONDS}s` },
        { target: RATE, duration: `${DURATION_SECONDS - RAMP_SECONDS}s` },
      ],
    };
  }
  return { ...common, executor: 'constant-arrival-rate', rate: RATE, duration: DURATION };
}

// 201/200 = RESERVED, 409 = FAILED/NEEDS_REVIEW (rejection), 202 = still pending: all are "expected" outcomes.
http.setResponseCallback(http.expectedStatuses(200, 201, 202, 409));

export const options = {
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
  scenarios: { hot_sku_coordinator: scenarioOptions() },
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

// A round trip bounds the k6/JVM offset without treating the host clock as the workload clock.
function auditClocks(when) {
  for (const role of ['app', 'location']) {
    for (let i = 0; i < 8; i++) {
      const before = Date.now();
      const stamp = http.get(`http://${role}:18191/time`, { timeout: '2s', tags: { phase: 'audit-clock' } });
      const after = Date.now();
      if (stamp.status !== 200 || !/^\d+$/.test(stamp.body)) fail('clock probe unavailable');
      console.log(`ATLAS_CLOCK,${when},${role},${before},${stamp.body},${after}`);
    }
  }
}

export function setup() {
  if (AUDIT && (COORDINATOR_TARGETS.length !== 1 || GENERATOR_ID || SKUS !== 1 || POLL || CALLBACK_URL ||
      !['measure', 'control', 'warm', 'reject'].includes(STAGE))) fail('invalid transport experiment');
  if (MEASURE) auditClocks('before');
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
  if (AUDIT) return `${prefix}-0000-4000-8000-${String(exec.scenario.iterationInTest).padStart(12, '0')}`;
  const suffix = `${String(GENERATOR_ID).padStart(2, '0')}${String(__VU).padStart(5, '0')}${String(__ITER).padStart(5, '0')}`.slice(-12);
  return `${prefix}-0000-4000-8000-${suffix}`;
}

function countSlow(counters, latency) {
  if (latency <= SLOW_THRESHOLDS_MS[0]) return;
  for (let index = 0; index < SLOW_THRESHOLDS_MS.length; index += 1) {
    if (latency > SLOW_THRESHOLDS_MS[index]) counters[index].add(1);
  }
}

// admitted = 200/201/202, rejected = 409, 나머지(503 load shedding, 연결 오류)는 error다.
function recordClass(status, latency) {
  if (status === 200 || status === 201 || status === 202) {
    admittedLatency.add(latency);
    countSlow(slowCounters.admitted, latency);
  } else if (status === 409) {
    countSlow(slowCounters.rejected, latency);
  } else {
    errorLatency.add(latency);
    countSlow(slowCounters.other, latency);
  }
}

export default function (seed) {
  const skuIndex = (__VU + __ITER * 31 + GENERATOR_ID) % SKUS;
  const orderId = orderIdForIteration();
  const body = JSON.stringify({
    orderId,
    allocations: [{
      fulfillmentLocationId: LOCATION_ID,
      items: [{ sellerId: SELLER_ID, skuId: seed.skus[skuIndex], quantity: 1 }],
    }],
  });
  const target = COORDINATOR_TARGETS[(__VU + __ITER) % COORDINATOR_TARGETS.length];
  const attempt = AUDIT ? exec.scenario.iterationInTest : null;
  const key = AUDIT ? `${RUN_ID}-i${attempt}` : `${RUN_ID}-g${GENERATOR_ID}-${__VU}-${__ITER}`;
  if (MEASURE && attempt === 0) console.log(`ATLAS_START,${exec.scenario.startTime}`);
  const started = TRACE ? Date.now() : 0;
  if (TRACE) console.log(`ATLAS_BEGIN,${orderId},${key},1,${started}`);
  const response = http.post(target, body, {
    headers: { ...coordinatorHeaders, ...callbackHeaders, 'Idempotency-Key': key },
    tags: { phase: 'measure', operation: 'coordinator-submit' },
  });
  if (TRACE) {
    const ended = Date.now();
    let workflow = '';
    let outcome = !response.status ? 'transport' : response.status >= 400 ? 'http' : 'ok';
    try {
      const id = response.json('workflowId');
      if (typeof id === 'string' && UUID_PATTERN.test(id)) workflow = id;
    } catch (_) {
      // Do not copy response text, error messages or credentials into traces.
    }
    if (!workflow && outcome === 'ok') outcome = 'missing-workflow';
    console.log(`ATLAS_END,${orderId},1,${ended},${response.status || 0},${workflow},${outcome}`);
  }
  (statusCounters.get(response.status) || otherStatus).add(1);
  const latency = response.timings.duration;
  allLatency.add(latency);
  recordClass(response.status, latency);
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
  if (MEASURE) auditClocks('after');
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
  const slowCounts = {};
  for (const cls of ['admitted', 'rejected', 'other']) {
    slowCounts[cls] = {};
    SLOW_THRESHOLDS_MS.forEach((ms) => { slowCounts[cls][`gt${ms}`] = metricValue(data, `coordinator_slow_${cls}_gt${ms}`, 'count') || 0; });
  }
  const seconds = data.state && data.state.testRunDurationMs ? data.state.testRunDurationMs / 1000 : null;
  const summary = {
    runId: RUN_ID,
    offeredRate: RATE,
    duration: DURATION,
    executor: EXECUTOR,
    rampSeconds: EXECUTOR === 'ramp' ? RAMP_SECONDS : 0,
    preAllocatedVUs: PRE_VUS,
    maxVUsConfigured: MAX_VUS,
    stock: STOCK,
    skus: SKUS,
    iterations,
    droppedIterations: metricValue(data, 'dropped_iterations', 'count') || 0,
    completedPerSecond: metricValue(data, 'iterations', 'rate'),
    testRunSeconds: seconds,
    vusMax: metricValue(data, 'vus_max', 'max'),
    statusCounts,
    summaryEpochMs: Date.now(),
    testRunDurationMs: data.state ? data.state.testRunDurationMs : null,
    slowCounts,
    latencyMs: {
      all: trendSummary(data, 'coordinator_submit_latency_all'),
      admitted: trendSummary(data, 'coordinator_submit_latency_admitted'),
      reserved: trendSummary(data, 'coordinator_submit_latency_reserved'),
      rejected: trendSummary(data, 'coordinator_submit_latency_rejected'),
      other: trendSummary(data, 'coordinator_submit_latency_other'),
      error: trendSummary(data, 'coordinator_submit_latency_error'),
    },
  };
  const outputs = { stdout: '' };
  if (SUMMARY_FILE) outputs[SUMMARY_FILE] = JSON.stringify(summary, null, 2);
  return outputs;
}
