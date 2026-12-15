import http from 'k6/http';
import { check } from 'k6';

const BASE_URL = (__ENV.BASE_URL || '').replace(/\/$/, '');
const SITE_ID = __ENV.AD_SITE_ID || 'search';
const RATE = Number(__ENV.RATE || '100');
const DURATION = __ENV.DURATION || '30s';
const TMAX = Number(__ENV.AD_TMAX || '50');
const USER_ID = __ENV.AD_USER_ID || '';
const USER_POOL = Number(__ENV.AD_USER_POOL || '0');

if (!BASE_URL) throw new Error('BASE_URL is required');
if (!Number.isInteger(RATE) || RATE < 1) throw new Error('RATE must be a positive integer');

export const options = {
  // 고부하에서 Tomcat keep-alive 경계와 겹치는 클라이언트 재사용 오류를 분리한다.
  noConnectionReuse: (__ENV.NO_CONNECTION_REUSE || 'false') === 'true',
  scenarios: {
    ad_bid: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 20,
      maxVUs: 100,
    },
  },
  thresholds: {
    http_req_failed: ['rate==0'],
    http_req_duration: ['p(95)<300'],
  },
};

export default function () {
  const userId = USER_ID
    || (USER_POOL > 0 ? `k6-user-${(__VU * 1000003 + __ITER) % USER_POOL}` : '');
  const payload = {
    id: `k6-${__VU}-${__ITER}-${Date.now()}`,
    site: { id: SITE_ID, domain: 'shop.example' },
    imp: [{ id: 'imp-1', banner: { w: 300, h: 250 }, bidfloor: 1, bidfloorcur: 'KRW' }],
    tmax: TMAX,
    cur: ['KRW'],
  };
  if (userId) payload.user = { id: userId };
  const body = JSON.stringify(payload);
  const response = http.post(`${BASE_URL}/api/ad/openrtb2/bid`, body, {
    headers: { 'Content-Type': 'application/json' },
    tags: { endpoint: 'ad_bid' },
  });
  check(response, { 'bid 200 or 204': (result) => result.status === 200 || result.status === 204 });
}
