// #1335. One JSON line per started, returned request. k6 tracks dropped/unfinished separately.
import http from 'k6/http';
import exec from 'k6/execution';

const queries = JSON.parse(__ENV.QUERIES_JSON);
const vus = Number(__ENV.SEARCH_VUS);
const filter = Number(__ENV.SALE_FILTER_PCT);
const origin = __ENV.BASE_URL;
if (!/^http:\/\/127\.0\.0\.1:\d+$/.test(origin) || queries.length !== 8 || ![0, 30, 100].includes(filter)) {
  throw new Error('Expected a local #1335 stack, eight queries and one fixed filter ratio');
}

export const options = {
  scenarios: { search: {
    executor: 'constant-arrival-rate', rate: Number(__ENV.LOAD_RATE), timeUnit: '1s',
    duration: __ENV.LOAD_DURATION, preAllocatedVUs: vus, maxVUs: vus, gracefulStop: '35s',
  } },
};

export default function () {
  const seq = exec.scenario.iterationInTest;
  const q = seq % 8;
  const filtered = Math.floor(seq / 8) % 10 < filter / 10;
  const url = origin + '/api/products/search?q=' + encodeURIComponent(queries[q]) + '&limit=5'
    + (filtered ? '&maxPriceWon=10000' : '');
  const headers = __ENV.ARM === 'O' ? { 'Cache-Control': 'no-cache' } : {};
  const start = Date.now();
  const res = http.get(url, { headers, timeout: '32s', redirects: 0, tags: { name: 'sale-search' } });
  const end = Date.now();
  let items = null;
  try {
    items = res.json().items.map(x => [x.product.productId,
      x.variants.map(v => [v.skuId, v.effectivePriceWon])]);
  } catch (_) { /* Keep malformed responses in the denominator. */ }
  console.log(JSON.stringify({ run: __ENV.RUN_ID, arm: __ENV.ARM, route: __ENV.ROUTE,
    seq, queryIndex: q, min: null, max: filtered ? 10000 : null, start, end,
    duration: res.timings.duration, status: res.status, id: res.headers['X-Request-Id'] || res.headers['X-Request-ID'] || null,
    layer: res.headers['X-Cache-Status'] || 'origin', policy: res.headers['Cache-Control'] || '', items }));
}

export function handleSummary(data) {
  const count = name => data.metrics[name] ? data.metrics[name].values.count : 0;
  const result = { dropped: count('dropped_iterations'), returned: count('iterations'),
    http: count('http_reqs'), vus, rate: Number(__ENV.LOAD_RATE), filter };
  return { [__ENV.SUMMARY_PATH]: JSON.stringify(result) + '\n' };
}
