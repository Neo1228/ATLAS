// EXP-051 로그인 폭주 시나리오 재작성본.
//
// 이 파일은 EXP-051이 문서에 적은 조건으로 다시 만든 것이며, 이 PR에서는 실행하지 않았다.
// 수치(성공 수, p50/p95, 이중 안정 붕괴)는 EXP-051의 표가 정본이고, 이 스크립트는 그 측정을
// 다시 시도할 수 있게 하는 재료다. 실행 결과가 과거 표와 같다는 보장은 없다.
//
// ASSUMPTIONS (EXP-051 본문에 없어서 명시적으로 정한 값):
// 1. 400명의 구매자 계정은 이미 존재하고 이메일 인증을 마쳤으며, 모두 같은 비밀번호를 쓴다.
//    EXP-051은 계정을 어떻게 만들었는지 적지 않는다. 계정 이메일은 LOGIN_ACCOUNTS(쉼표 구분)
//    또는 LOGIN_ACCOUNTS_FILE(한 줄에 하나)로 받는다. 이 스크립트는 계정을 생성하지 않는다.
// 2. 단계는 EXP-051 표의 25, 40, 50, 100, 200 req/s이고 각 20초다. 단계 사이 간격은
//    EXP-051에 없어 0초로 둔다(STAGE_GAP으로 바꿀 수 있다).
// 3. 로그인 경로는 이 저장소의 기존 k6 하네스와 같은 POST /api/auth/login,
//    본문 {"email","password"}다. EXP-051은 경로를 적지 않았다.
// 4. 요청마다 다른 X-Forwarded-For를 보내 출처 한도를 피한다. EXP-051은 값의 범위를 적지
//    않았으므로 198.18.0.0/15 문서용 주소를 결정적으로 만든다.
// 5. 별도 상품 조회는 EXP-051과 같이 GET /api/products?limit=20, 초당 5건이다.
//    같은 X-Forwarded-For 회전을 써서 출처 한도가 조회를 가리지 않게 한다.
// 6. 측정 전 로그인을 하지 않는다. 사전 로그인이 인증 시도 한도 상태를 바꿔 측정을
//    오염시킬 수 있기 때문이다.
// 7. k6 기본 요청 시간 제한을 그대로 쓴다. EXP-051은 시간 제한 값을 적지 않았다.
//
// 실행 예:
//   BASE_URL=http://localhost:8080 \
//   LOGIN_ACCOUNTS_FILE=login-accounts.txt \
//   K6_TEST_ACCOUNT_PASSWORD='...' \
//   k6 run load-tests/login-herd.js
//
// 주요 환경 변수:
//   BASE_URL                 필수. 앱 주소.
//   LOGIN_ACCOUNTS           쉼표로 구분한 구매자 이메일. LOGIN_ACCOUNTS_FILE보다 우선.
//   LOGIN_ACCOUNTS_FILE      한 줄에 이메일 하나인 파일.
//   K6_TEST_ACCOUNT_PASSWORD 필수. 12~128자.
//   RATES                    기본 "25,40,50,100,200".
//   STAGE_DURATION           기본 "20s".
//   STAGE_GAP                기본 "0s".
//   PROBE_RATE               기본 5(초당 상품 조회 수). 0이면 조회 시나리오를 끈다.
//   PRE_ALLOCATED_VUS        기본 100.
//   MAX_VUS                  기본 3000.

import http from 'k6/http';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = (__ENV.BASE_URL || '').replace(/\/$/, '');
const PASSWORD = __ENV.K6_TEST_ACCOUNT_PASSWORD || '';
const RATES = (__ENV.RATES || '25,40,50,100,200')
  .split(',')
  .map((value) => Number(value.trim()))
  .filter((value) => Number.isFinite(value) && value > 0);
const STAGE_DURATION = __ENV.STAGE_DURATION || '20s';
const STAGE_GAP = __ENV.STAGE_GAP || '0s';
const PROBE_RATE = Number(__ENV.PROBE_RATE || '5');
const PRE_ALLOCATED_VUS = Number(__ENV.PRE_ALLOCATED_VUS || '100');
const MAX_VUS = Number(__ENV.MAX_VUS || '3000');

if (!BASE_URL) throw new Error('BASE_URL is required');
if (PASSWORD.length < 12 || PASSWORD.length > 128) {
  throw new Error('K6_TEST_ACCOUNT_PASSWORD must be 12 to 128 characters');
}
if (RATES.length === 0) throw new Error('RATES must contain at least one positive rate');
if (!Number.isSafeInteger(PRE_ALLOCATED_VUS) || PRE_ALLOCATED_VUS < 1) {
  throw new Error('PRE_ALLOCATED_VUS must be a positive integer');
}
if (!Number.isSafeInteger(MAX_VUS) || MAX_VUS < PRE_ALLOCATED_VUS) {
  throw new Error('MAX_VUS must be an integer greater than or equal to PRE_ALLOCATED_VUS');
}

function parseSeconds(value, name) {
  const match = /^(\d+(?:\.\d+)?)(ms|s|m|h)$/.exec(value);
  if (!match) throw new Error(`${name} must be a duration such as 20s`);
  const amount = Number(match[1]);
  const multiplier = { ms: 0.001, s: 1, m: 60, h: 3600 }[match[2]];
  return amount * multiplier;
}

function loadAccounts() {
  const inline = (__ENV.LOGIN_ACCOUNTS || '')
    .split(',')
    .map((value) => value.trim())
    .filter(Boolean);
  if (inline.length > 0) return inline;
  const file = __ENV.LOGIN_ACCOUNTS_FILE;
  if (!file) {
    throw new Error('LOGIN_ACCOUNTS or LOGIN_ACCOUNTS_FILE is required (verified buyer emails)');
  }
  return open(file)
    .split(/\r?\n/)
    .map((value) => value.trim())
    .filter(Boolean);
}

const ACCOUNTS = loadAccounts();
if (ACCOUNTS.length === 0) throw new Error('account list is empty');

const stageSeconds = parseSeconds(STAGE_DURATION, 'STAGE_DURATION');
const gapSeconds = parseSeconds(STAGE_GAP, 'STAGE_GAP');
const totalSeconds = RATES.length * stageSeconds + Math.max(0, RATES.length - 1) * gapSeconds;

const loginAttempts = new Counter('login_attempts');
const loginSuccess = new Counter('login_success');
const loginServerErrors = new Counter('login_server_errors');
const loginTransportErrors = new Counter('login_transport_errors');
const loginOther = new Counter('login_other');
const loginDuration = new Trend('login_duration', true);
const probeAttempts = new Counter('catalog_probe_attempts');
const probeSuccess = new Counter('catalog_probe_success');
const probeDuration = new Trend('catalog_probe_duration', true);

const scenarios = {};
RATES.forEach((rate, index) => {
  scenarios[`login_${rate}rps`] = {
    executor: 'constant-arrival-rate',
    rate,
    timeUnit: '1s',
    duration: STAGE_DURATION,
    startTime: `${index * (stageSeconds + gapSeconds)}s`,
    preAllocatedVUs: PRE_ALLOCATED_VUS,
    maxVUs: MAX_VUS,
    exec: 'loginOnce',
    tags: { workload: 'login-herd', stage: `${rate}rps` },
  };
});
if (PROBE_RATE > 0) {
  scenarios.catalog_probe = {
    executor: 'constant-arrival-rate',
    rate: PROBE_RATE,
    timeUnit: '1s',
    duration: `${totalSeconds}s`,
    preAllocatedVUs: 5,
    maxVUs: 10,
    exec: 'catalogProbe',
    tags: { workload: 'login-herd', stage: 'probe' },
  };
}

export const options = {
  discardResponseBodies: true,
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)'],
  scenarios,
};

function forwardedFor(iteration) {
  const host = 1 + (Math.floor(iteration / 254) % 254);
  const node = 1 + (iteration % 254);
  return `198.18.${host}.${node}`;
}

function loginBody(email) {
  return JSON.stringify({ email, password: PASSWORD });
}

export function loginOnce() {
  const iteration = exec.scenario.iterationInTest;
  const email = ACCOUNTS[iteration % ACCOUNTS.length];
  const response = http.post(`${BASE_URL}/api/auth/login`, loginBody(email), {
    headers: {
      'Content-Type': 'application/json',
      'X-Forwarded-For': forwardedFor(iteration),
    },
    tags: { operation: 'login' },
  });
  loginAttempts.add(1);
  loginDuration.add(response.timings.duration);
  if (response.status === 200) {
    loginSuccess.add(1);
  } else if (response.status === 500) {
    loginServerErrors.add(1);
  } else if (response.status === 0) {
    loginTransportErrors.add(1);
  } else {
    loginOther.add(1);
  }
}

export function catalogProbe() {
  const iteration = exec.scenario.iterationInTest;
  const response = http.get(`${BASE_URL}/api/products?limit=20`, {
    headers: { 'X-Forwarded-For': forwardedFor(iteration) },
    tags: { operation: 'catalog-probe' },
  });
  probeAttempts.add(1);
  probeDuration.add(response.timings.duration);
  if (response.status === 200) probeSuccess.add(1);
}
