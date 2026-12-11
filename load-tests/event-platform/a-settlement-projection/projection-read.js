// EXP-189 H1: 투영 JVM 조회 50건/s(잔액 50% + 30일 합계 50%), 판매자 편중(상위 10명 50%).
// 투영 두 대로 번갈아 보낸다. 판정 값은 서버 쪽 http.server.requests histogram(Grafana)과 k6 요약의 p95 둘 다 남긴다.
import http from 'k6/http';
import crypto from 'k6/crypto';
import { check } from 'k6';

const RATE = Number(__ENV.READ_RATE || 50);
const DURATION = __ENV.READ_DURATION || '120s';
const TOKEN = __ENV.PROJECTION_TOKEN || 'eva-local-service-token-0123456789abcdef';
const BASES = (__ENV.PROJECTION_BASES || 'http://projection-1:8080,http://projection-2:8080').split(',');

export const options = {
  scenarios: {
    reads: { executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: DURATION,
             preAllocatedVUs: 20, maxVUs: 100 },
  },
  thresholds: {
    'http_req_duration{kind:balance}': ['p(95)<20'],
    'http_req_duration{kind:period}': ['p(95)<20'],
  },
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

function sellerId(n) {
  const h = crypto.md5('seller-' + n, 'hex');
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`;
}

function pick() {
  return Math.random() < 0.5 ? 1 + Math.floor(Math.random() * 10) : 11 + Math.floor(Math.random() * 990);
}

export default function () {
  const base = BASES[__ITER % BASES.length];
  const id = sellerId(pick());
  const headers = { headers: { 'X-Atlas-Service-Token': TOKEN } };
  if (__ITER % 2 === 0) {
    const res = http.get(`${base}/api/internal/settlement-projection/sellers/${id}/balance`, { ...headers, tags: { kind: 'balance' } });
    check(res, { 'balance 200': (r) => r.status === 200 });
  } else {
    const to = new Date();
    const from = new Date(to.getTime() - 30 * 86400000);
    const res = http.get(`${base}/api/internal/settlement-projection/sellers/${id}/period?from=${from.toISOString().slice(0, 10)}&to=${to.toISOString().slice(0, 10)}`,
      { ...headers, tags: { kind: 'period' } });
    check(res, { 'period 200': (r) => r.status === 200 });
  }
}
