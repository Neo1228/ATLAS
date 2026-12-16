import http from 'k6/http';
import exec from 'k6/execution';
import { Counter } from 'k6/metrics';
import { sleep } from 'k6';

const base = __ENV.DRAIN_ROUTER;
if (!/^http:\/\/127\.0\.0\.1:[0-9]+$/.test(base)) throw Error('loopback router required');
const finished = new Counter('reserved');
const sessions = new Counter('offered');
export const options = {
  scenarios: {
    reservations: {
      executor: 'constant-arrival-rate', rate: Number(__ENV.DRAIN_RATE), timeUnit: '1s',
      duration: __ENV.DRAIN_SECONDS + 's', preAllocatedVUs: 8, maxVUs: 8, gracefulStop: '60s',
    },
  },
  maxRedirects: 0,
  noConnectionReuse: false,
  systemTags: ['status', 'method', 'name', 'scenario'],
};

export default function () {
  const n = exec.scenario.iterationInTest;
  const id = __ENV.DRAIN_PREFIX + n;
  const call = (stage) => http.get(base + '/' + id + '/' + stage, {
    headers: { 'X-Drain-Key': __ENV.DRAIN_KEY, Connection: n % 2 === 0 ? 'close' : 'keep-alive' },
    tags: { name: stage.startsWith('get') ? 'read' : stage }, timeout: '58s',
  });
  sessions.add(1);
  if (call('cart').status !== 200 || call('checkout').status !== 200) return;
  for (let i = 0; i < 10; ++i) {
    const result = call('get' + i);
    if (result.status !== 200) return;
    if (result.json('state') === 'RESERVED') {
      finished.add(1);
      return;
    }
    if (result.json('state') !== 'RESERVATION_PENDING') return;
    sleep(0.1);
  }
}
