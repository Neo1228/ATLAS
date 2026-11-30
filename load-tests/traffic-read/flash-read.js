import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';

// Flash-sale catalog read burst (EXP-139).
//
// One iteration = one public catalog GET. The route mix is pre-registered in the
// EXP: 60% product detail on the flash-sale items, 30% keyword search, 10% first
// listing page. Every request is anonymous: no Authorization, no Cookie.
//
// Required env:
//   BASE_URL   API root, e.g. http://application:8080 or http://edge:8080
//   RATE       offered HTTP requests per second (constant arrival rate)
//   DURATION   e.g. 60s
//   VUS        preallocated VUs (>= RATE * expected seconds per request)
// Optional:
//   PRODUCT_COUNT  number of flash-sale detail ids taken from the first listing page (20)
//   TAG_PREFIX     label prefix for the per-route trends (default flash)
//
// The script is read-only. The product ids come from the seed, never from writes.

const BASE_URL = (__ENV.BASE_URL || '').replace(/\/$/, '');
const RATE = Number(__ENV.RATE || '');
const DURATION = __ENV.DURATION || '60s';
const VUS = Number(__ENV.VUS || '');
const PRODUCT_COUNT = Number(__ENV.PRODUCT_COUNT || '20');
const PREFIX = __ENV.TAG_PREFIX || 'flash';

if (!BASE_URL) throw new Error('BASE_URL is required');
if (!Number.isSafeInteger(RATE) || RATE < 1) throw new Error('RATE must be a positive integer');
if (!Number.isSafeInteger(VUS) || VUS < 1) throw new Error('VUS must be a positive integer');

// Flash-sale search terms. The seeded catalog names every product
// "atlas broad catalog item <seller>-<n>", so these queries exercise the production
// trigram path with a heavy head (broad) and a selective tail (a seller number).
// 20 seller-number terms from the seeded names, each matching about 200 of
// 100,000 products. That is the selectivity of a flash-sale category term, not
// the all-products worst case and not a single-row needle.
const SEARCH_QUERIES = Array.from({ length: 20 }, (_, i) => String(100 + i));

const ROUTE_NAMES = ['detail', 'search', 'listing'];
const LATENCY = Object.fromEntries(ROUTE_NAMES.map((r) => [r, new Trend(`${PREFIX}_${r}_latency`, true)]));
// One counter per (status, route) instead of one tagged counter: k6's JSON
// summary only carries tagged submetrics for thresholded metrics, and the raw
// HIT/MISS split per route is the structural evidence for this experiment.
const CACHE = {};
for (const route of ROUTE_NAMES) {
  for (const status of ['hit', 'miss', 'bypass', 'expired', 'stale', 'updating', 'revalidated', 'absent']) {
    CACHE[`${route}_${status}`] = new Counter(`${PREFIX}_cache_${status}_${route}`);
  }
}
const FAILED_ROUTE = new Counter(`${PREFIX}_route_failed`);

export const options = {
  scenarios: {
    flash_read: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: VUS,
      maxVUs: VUS * 2,
      tags: { workload: 'flash-read' },
    },
  },
};

export function setup() {
  const res = http.get(`${BASE_URL}/api/products?limit=${PRODUCT_COUNT}`, {
    tags: { route: 'setup' },
  });
  if (res.status !== 200) throw new Error(`listing setup failed: HTTP ${res.status}`);
  const ids = (res.json('items') || []).map((item) => item.product.productId).filter(Boolean);
  if (ids.length === 0) throw new Error('setup listing returned no product ids');
  return { productIds: ids };
}

export default function (data) {
  const roll = Math.random();
  let route;
  let url;
  if (roll < 0.6) {
    route = 'detail';
    const id = data.productIds[Math.floor(Math.random() * data.productIds.length)];
    url = `${BASE_URL}/api/products/${id}`;
  } else if (roll < 0.9) {
    route = 'search';
    const q = SEARCH_QUERIES[Math.floor(Math.random() * SEARCH_QUERIES.length)];
    url = `${BASE_URL}/api/products/search?q=${encodeURIComponent(q)}&limit=5`;
  } else {
    route = 'listing';
    url = `${BASE_URL}/api/products?limit=20`;
  }

  const res = http.get(url, { tags: { route } });
  LATENCY[route].add(res.timings.duration);
  recordCache(res, route);
  if (res.status !== 200) FAILED_ROUTE.add(1, { route });
  check(res, { 'status is 200': (r) => r.status === 200 }, { route });
}

// Emit the whole metric tree as one JSON line instead of the text summary, so the
// run log is the raw record without a writable results mount.
export function handleSummary(data) {
  return { stdout: `${JSON.stringify({ metrics: data.metrics })}\n` };
}

function recordCache(res, route) {
  const raw = res.headers['X-Cache-Status'] || res.headers['x-cache-status'];
  const key = `${route}_${raw ? raw.toLowerCase() : 'absent'}`;
  if (CACHE[key]) CACHE[key].add(1);
}
