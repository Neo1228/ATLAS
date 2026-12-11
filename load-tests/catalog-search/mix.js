// 상품 검색 부하 하네스 (EXP-135, 재사용).
//
// 재는 것: GET /api/products/search?q= 의 p50/p95/p99 (64개 라벨 질의 mix, limit 5).
// 쓰기는 같은 시드의 별도 psql 세션이 상품 상태·SKU 가격을 바꾸며 동시에 낸다(arm B).
// 목적: EXP-126(#792)의 searchPublic SQL 이득이 앱·HTTP·동시 상품 변경에서 남는지.
// 설계·판정 기준: docs/03-experiments/EXP-135-product-search-http-mixed-load.md.
//
// 실행:
//   load-tests/evidence/stack.sh k6 <tag> catalog-search/mix.js \
//     -e QUERIES_JSON='["운동화","러닝화"]' -e ARM=search -e RATE=25 -e DURATION=30s -e LIMIT=5
// 필수 env: QUERIES_JSON(JSON 문자열 배열), ARM, RATE, DURATION
//
// 결과는 handleSummary 가 한 줄 `RESULT {...}` 로만 출력한다.

import http from 'k6/http';
import { check } from 'k6';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = (__ENV.BASE_URL || 'http://application:8080').replace(/\/$/, '');
// 읽기 모델 JVM(ADR-0168)은 같은 앱 이미지의 /api/read-model/products/search 를 쓴다. 응답 필드는 같다.
const SEARCH_PATH = __ENV.SEARCH_PATH || '/api/products/search';
const ARM = __ENV.ARM || 'arm';
const RATE = Number(__ENV.RATE || 25);
const DURATION = __ENV.DURATION || '30s';
const LIMIT = Number(__ENV.LIMIT || 5);
const SEARCH_VUS = Number(__ENV.SEARCH_VUS || 8);

const QUERIES = JSON.parse(__ENV.QUERIES_JSON || '[]');

if (!Array.isArray(QUERIES) || QUERIES.length === 0) {
  throw new Error('QUERIES_JSON must be a non-empty JSON array of query strings');
}
if (!(RATE > 0)) throw new Error('RATE must be > 0');

function durationSeconds(d) {
  const m = /^(\d+(?:\.\d+)?)(s|m)$/.exec(String(d).trim());
  if (!m) throw new Error('DURATION must look like 30s or 1m');
  return Number(m[1]) * (m[2] === 'm' ? 60 : 1);
}
const DURATION_S = durationSeconds(DURATION);

const searchLatency = new Trend('search_latency', true);
const searchReq = new Counter('search_req');
const searchErr = new Counter('search_err');
const searchEmpty = new Counter('search_empty');

export const options = {
  // p99 까지 요약에 남긴다(기본은 p95 까지).
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
  // 임계값 없음: 이 하네스는 측정만 하고 실패로 종료하지 않는다(판정은 run.sh 표와 사람이 한다).
  scenarios: {
    search: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: SEARCH_VUS,
      maxVUs: SEARCH_VUS * 3,
      gracefulStop: '2s',
      tags: { workload: 'search' },
    },
  },
};

// exec.scenario.iterationInTest 는 시나리오 전역 0-based 순번이다(모든 VU 합산).
// 낮은 k6 버전에서 없으면 VU 별 근사값으로 떨어진다(질의 분산만 되면 된다).
function iterationIndex() {
  const it = exec.scenario && exec.scenario.iterationInTest;
  if (Number.isFinite(it)) return it;
  return __VU * 100000 + __ITER;
}

export default function () {
  const i = iterationIndex();
  const q = QUERIES[i % QUERIES.length];
  const url = `${BASE_URL}${SEARCH_PATH}?q=${encodeURIComponent(q)}&limit=${LIMIT}`;
  const res = http.get(url, {
    headers: { Accept: 'application/json' },
    tags: { name: 'search' },
  });
  searchReq.add(1);
  searchLatency.add(res.timings.duration);

  let items = -1;
  try {
    const body = res.json();
    if (body && Array.isArray(body.items)) items = body.items.length;
  } catch (_) {
    items = -1;
  }
  if (res.status !== 200 || items < 0) searchErr.add(1);
  if (items === 0) searchEmpty.add(1);

  check(res, {
    'search 200': (r) => r.status === 200,
    'search items[]': () => items >= 0,
  });
}

function val(values, key) {
  const v = values && values[key];
  return typeof v === 'number' && Number.isFinite(v) ? Math.round(v * 10) / 10 : null;
}

export function handleSummary(data) {
  const m = data.metrics || {};
  const v = (name) => (m[name] && m[name].values) || {};
  const search = v('search_latency');
  const n = v('search_req').count || 0;
  const errs = v('search_err').count || 0;

  const result = {
    arm: ARM,
    rate: RATE,
    duration_s: DURATION_S,
    queries: QUERIES.length,
    search: {
      n,
      rps: DURATION_S > 0 ? Math.round((n / DURATION_S) * 10) / 10 : null,
      p50: val(search, 'med'),
      p95: val(search, 'p(95)'),
      p99: val(search, 'p(99)'),
      avg: val(search, 'avg'),
      max: val(search, 'max'),
      err_rate: n > 0 ? Math.round((errs / n) * 10000) / 10000 : null,
      empty: v('search_empty').count || 0,
    },
    dropped: v('dropped_iterations').count || 0,
    http_reqs: v('http_reqs').count || 0,
  };

  return { stdout: `\nRESULT ${JSON.stringify(result)}\n` };
}
