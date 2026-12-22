import http from 'k6/http';
import { check, fail } from 'k6';
import { Counter } from 'k6/metrics';

const mode = __ENV.CASE;
const base = __ENV.BASE_URL;
const ids = (__ENV.FIXTURE_IDS || '').split(',');
const username = (__ENV.FIXTURE_USERS || '').split(',')[0];
const limited = new Counter('limited');
const allowed = new Counter('allowed');
const mixed = mode === 'mixed';
const thresholds = { checks: ['rate==1'] };
if (mode === 'limit') {
  thresholds.limited = ['count>0'];
  thresholds.allowed = ['count>0'];
}
if (mixed) thresholds.dropped_iterations = ['count==0'];
export const options = {
  scenarios: mixed ? {
    auction: { executor: 'constant-arrival-rate', exec: 'read', duration: '10s', rate: 5, timeUnit: '1s', preAllocatedVUs: 4 },
    auth: { executor: 'constant-arrival-rate', exec: 'login', duration: '10s', rate: 2, timeUnit: '1s', preAllocatedVUs: 4 },
  } : { probe: { executor: 'shared-iterations', vus: 1, iterations: 1 } },
  thresholds, summaryTrendStats: ['p(95)', 'p(99)'],
};

function body(res) {
  try { return res.json() || {}; } catch (_) { return {}; }
}
function price(id, headers = {}) {
  return http.get(base + '/auctions/' + id + '/price', {
    timeout: '4s', headers, tags: { name: 'price' },
    responseCallback: http.expectedStatuses(200, 429, 503),
  });
}
function valid(res, id) {
  const data = body(res);
  return res.status === 200 && data.code === 1000 && data.result?.auction_id === id &&
    data.result?.current_price === 100000;
}
export function read() {
  const id = ids[__ITER % ids.length];
  check(price(id), { 'valid Dutch price': res => valid(res, id) });
}
export function login() {
  const res = http.post(base + '/auth/login', JSON.stringify({ username, password: __ENV.FIXTURE_PASSWORD }),
    { headers: { 'Content-Type': 'application/json' }, timeout: '4s' });
  check(res, { 'valid login': r => r.status === 200 && body(r).code === 1000 && !!body(r).result?.access_token });
}
export default function () {
  if (!ids[0]) fail('Missing fixture');
  if (mode === 'limit') {
    for (let i = 0; i < 60; i++) {
      const res = price(ids[0], { 'X-Forwarded-For': '192.0.2.' + (i + 1) });
      const ok = valid(res, ids[0]);
      const rejected = res.status === 429 && body(res).code === 1010 && Number(res.headers['Retry-After']) >= 1;
      allowed.add(ok ? 1 : 0);
      limited.add(rejected ? 1 : 0);
      check(res, { 'price or documented 429': () => ok || rejected });
    }
  } else if (mode === 'quota-down') {
    check(price(ids[0]), { 'quota outage': r => r.status === 503 && body(r).code === 1011 && !r.headers['Retry-After'] });
    check(http.get(base.replace(/\/api$/, '') + '/actuator/health'), { 'probe survives outage': r => r.status === 200 });
  } else if (['cold', 'hot', 'timeout', 'disconnect', 'recovered', 'quota-recovered'].includes(mode)) {
    for (const id of ids) {
      const res = price(id);
      if (!check(res, { 'price preserved': r => valid(r, id) })) {
        console.error(mode, res.status, body(res).code);
      }
    }
  } else fail('Unknown CASE');
}
export function handleSummary(data) {
  const metrics = {};
  for (const key of ['checks', 'http_reqs', 'http_req_duration', 'allowed', 'limited', 'dropped_iterations']) {
    if (data.metrics[key]) metrics[key] = data.metrics[key].values;
  }
  return { [__ENV.RESULT_PATH]: JSON.stringify({ mode, metrics }, null, 2) };
}
