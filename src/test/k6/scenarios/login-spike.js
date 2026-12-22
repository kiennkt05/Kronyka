import exec from 'k6/execution';
import { price } from '../lib/auctions.js';
import { fixtureId, password, integer } from '../lib/config.js';
import { Counter } from 'k6/metrics';
import { attempt, requestSpec, send, verify, thresholds } from '../lib/metrics.js';

const reads = new Counter('auction_ok');
const logins = new Counter('login_ok');
const recovered = new Counter('recovery_ok');
const duration = __ENV.DURATION || '60s';
const warm = __ENV.SPIKE_WARMUP === '1';
const seconds = Number(duration.replace(/s$/, ''));
const schedule = (fn, rate, vus, length, start = 0) => ({
  executor: 'constant-arrival-rate', exec: fn, rate, timeUnit: '1s',
  preAllocatedVUs: vus, duration: length + 's', startTime: start + 's', gracefulStop: '11s',
});
const scenarios = {
  prices: schedule('read', 10, 20, seconds),
  logins: schedule('authenticate', warm ? 2 : integer('LOGIN_RATE', 20, 1, 100), integer('LOGIN_VUS', 80, 1, 1000), seconds),
};
if (!warm && !__ENV.CALIBRATION) scenarios.recovery = schedule('authenticate', 2, 6, 10, seconds + 12);
const recoveryChecks = { recovery_ok: ['count>=20'], 'checks{phase:recovery}': ['rate==1'] };
export const options = __ENV.CALIBRATION === 'recovery' ? {
  scenarios: { recovery: schedule('authenticate', 2, 6, 10) },
  thresholds: { ...recoveryChecks, dropped_iterations: ['count==0'] },
} : {
  scenarios,
  thresholds: warm ? thresholds : {
    ...thresholds, auction_ok: ['count>0'], login_ok: ['count>0'],
    ...(__ENV.CALIBRATION ? {} : recoveryChecks),
  },
};
export function read() {
  const id = fixtureId('02', 1 + exec.scenario.iterationInTest % 4);
  reads.add(Number(attempt('price', () => price(id))));
}
export function authenticate() {
  const buyer = 1 + exec.scenario.iterationInTest % (__ENV.CALIBRATION ? 50 : 4);
  const recovery = exec.scenario.name === 'recovery';
  const spec = requestSpec('POST', '/auth/login', 'auth_login', {
    phase: recovery ? 'recovery' : 'work', payload: { username: 'bench_buyer_' + buyer, password },
    allowed: [429, 503],
  });
  const sendLogin = () => {
    const res = send(spec);
    const permitted = {};
    if (!recovery && __ENV.BULKHEAD === 'true') permitted[503] = 1009;
    if (!recovery && __ENV.LIMITER === 'true' && /^[1-9]\d*$/.test(res.headers['Retry-After'])) permitted[429] = 1010;
    return verify(spec, res, 200, body => body?.user?.user_id === fixtureId('01', buyer) &&
      Boolean(body?.access_token), permitted).success;
  };
  if (recovery) recovered.add(Number(sendLogin()));
  else logins.add(Number(attempt('login', sendLogin)));
}
