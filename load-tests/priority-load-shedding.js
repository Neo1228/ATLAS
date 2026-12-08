import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://127.0.0.1:18080';
const DURATION = __ENV.DURATION || '20s';
const CRITICAL_VUS = Number(__ENV.CRITICAL_VUS || 4);
const LOW_VUS = Number(__ENV.LOW_VUS || 20);
const EXPECT_SHED = __ENV.EXPECT_SHED !== 'false';
const EXPECT_CRITICAL_SHED = __ENV.EXPECT_CRITICAL_SHED === 'true';
const WEBHOOK_BODY = JSON.stringify({ id: 'evt-load-shedding', event_type: 'PAYMENT.CAPTURE.COMPLETED' });

const criticalRequests = new Counter('priority_critical_requests');
const criticalShed = new Counter('priority_critical_shed');
const criticalOk = new Counter('priority_critical_ok');
const lowRequests = new Counter('priority_low_requests');
const lowShed = new Counter('priority_low_shed');
const lowOk = new Counter('priority_low_ok');
const criticalDuration = new Trend('priority_critical_duration');
const lowDuration = new Trend('priority_low_duration');

export const options = {
  scenarios: {
    critical_webhook: {
      executor: 'constant-vus',
      exec: 'criticalWebhook',
      vus: CRITICAL_VUS,
      duration: DURATION,
    },
    low_product_read: {
      executor: 'constant-vus',
      exec: 'lowProductRead',
      vus: LOW_VUS,
      duration: DURATION,
    },
  },
  thresholds: {
    priority_critical_requests: ['count>0'],
    priority_low_requests: ['count>0'],
    priority_critical_shed: EXPECT_CRITICAL_SHED ? ['count>0'] : ['count==0'],
    priority_low_shed: EXPECT_SHED ? ['count>0'] : ['count==0'],
  },
};

export function criticalWebhook() {
  const response = http.post(`${BASE_URL}/api/webhooks/paypal`, WEBHOOK_BODY, {
    headers: { 'Content-Type': 'application/json' },
    tags: { priority: 'critical' },
  });
  criticalRequests.add(1);
  criticalDuration.add(response.timings.duration);
  if (isShed(response)) {
    criticalShed.add(1);
  } else {
    criticalOk.add(1);
  }
  check(response, {
    'critical not shed': (res) => !isShed(res),
  });
  sleep(0.01);
}

export function lowProductRead() {
  const response = http.get(`${BASE_URL}/api/products?limit=1`, {
    tags: { priority: 'low' },
  });
  lowRequests.add(1);
  lowDuration.add(response.timings.duration);
  if (isShed(response)) {
    lowShed.add(1);
  } else {
    lowOk.add(1);
  }
  check(response, {
    'low response is 200 or LOAD_SHED': (res) => res.status === 200 || isShed(res),
  });
  sleep(0.01);
}

function isShed(response) {
  return response.status === 503 && String(response.body).includes('LOAD_SHED');
}
