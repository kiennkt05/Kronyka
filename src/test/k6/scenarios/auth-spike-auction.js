import http from 'k6/http';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';

const base = __ENV.BASE_URL || 'http://localhost:8080/api';
const smoke = (__ENV.PROFILE || 'smoke') === 'smoke';
const phases = ['warmup', 'baseline', 'spike', 'recovery'];
const seconds = smoke ? [5, 10, 10, 10] : [30, 60, 60, 60];
function positive(name, fallback) {
  const value = Number(__ENV[name] || fallback);
  if (!Number.isSafeInteger(value) || value < 1) throw new Error('Invalid ' + name);
  return value;
}
const readRate = positive('READ_RPS', smoke ? 2 : 10);
const loginRate = positive('LOGIN_RPS', smoke ? 1 : 2);
const spikeRate = positive('SPIKE_RPS', smoke ? 5 : 20);
const counts = {};
for (const name of ['auction_ok', 'login_ok', 'auth_busy', 'unexpected', 'timeouts']) {
  counts[name] = new Counter(name);
}
const auctionMs = new Trend('auction_ok_ms', true);
const loginMs = new Trend('login_ok_ms', true);
const scenarios = {};
const thresholds = {};
let offset = 0;
for (const [i, phase] of phases.entries()) {
  for (const flow of ['auction', 'login']) {
    const name = flow + '_' + phase;
    const rate = flow === 'auction' ? readRate : phase === 'spike' ? spikeRate : loginRate;
    scenarios[name] = {
      executor: 'constant-arrival-rate', exec: flow, rate, timeUnit: '1s',
      duration: seconds[i] + 's', startTime: offset + 's', gracefulStop: '6s',
      preAllocatedVUs: positive('PRE_VUS', smoke ? 4 : 12),
      maxVUs: positive('MAX_VUS', smoke ? 12 : 64), env: { PHASE: phase },
    };
    thresholds['dropped_iterations{scenario:' + name + '}'] = ['count==0'];
  }
  for (const name of Object.keys(counts)) {
    const ok = name === 'auction_ok' || name === 'login_ok';
    thresholds[name + '{phase:' + phase + '}'] = [ok ? 'count>0' : name === 'auth_busy' ? 'count>=0' : 'count==0'];
  }
  for (const name of ['auction_ok_ms', 'login_ok_ms']) thresholds[name + '{phase:' + phase + '}'] = ['p(95)>=0'];
  offset += seconds[i];
}
export const options = { scenarios, thresholds, summaryTrendStats: ['p(95)', 'p(99)'],
  systemTags: ['scenario', 'name', 'method', 'status', 'expected_response'] };

function body(res) {
  try { return res.json() || {}; } catch (_) { return {}; }
}
function authenticate(user) {
  return http.post(base + '/auth/login', JSON.stringify({ username: user, password: __ENV.FIXTURE_PASSWORD }),
    { headers: { 'Content-Type': 'application/json' }, timeout: '5s', tags: { name: 'POST login' } });
}
function getPrice(id) {
  return http.get(base + '/auctions/' + id + '/price', { timeout: '5s', tags: { name: 'GET Dutch price' } });
}
function loginOk(res, data) {
  return res.status === 200 && data.code === 1000 && typeof data.result?.access_token === 'string' && data.result.access_token.length > 0;
}
function priceOk(res, id) {
  const data = body(res);
  return res.status === 200 && data.code === 1000 && data.result?.auction_id === id && data.result?.current_price === 100000;
}
export function setup() {
  const users = (__ENV.FIXTURE_USERS || '').split(',');
  const ids = (__ENV.FIXTURE_IDS || '').split(',');
  if (!__ENV.FIXTURE_PASSWORD || users.length !== 4 || ids.length !== 4) throw new Error('Four seeded users and auctions required');
  for (const user of users) {
    const res = authenticate(user);
    if (!loginOk(res, body(res))) throw new Error('Fixture login failed: HTTP ' + res.status);
  }
  for (const id of ids) if (!priceOk(getPrice(id), id)) throw new Error('Fixture price check failed');
  return { users, ids };
}
function record(name, res, trend) {
  const tags = { phase: __ENV.PHASE };
  counts[name].add(1, tags);
  if (trend) trend.add(res.timings.duration, tags);
  if (res.error_code === 1050) counts.timeouts.add(1, tags);
}
export function auction({ ids }) {
  const id = ids[exec.scenario.iterationInTest % ids.length];
  const res = getPrice(id);
  if (priceOk(res, id)) record('auction_ok', res, auctionMs);
  else record('unexpected', res);
}
export function login({ users }) {
  const res = authenticate(users[exec.scenario.iterationInTest % users.length]);
  const data = body(res);
  if (loginOk(res, data)) record('login_ok', res, loginMs);
  else if (res.status === 503 && data.code === 1009) record('auth_busy', res);
  else record('unexpected', res);
}
export function handleSummary(data) {
  function get(name, tag, stat) { return data.metrics[name + '{' + tag + '}']?.values?.[stat]; }
  const rows = phases.map((phase, i) => {
    const tag = 'phase:' + phase;
    const count = name => get(name, tag, 'count') || 0;
    return { phase, seconds: seconds[i], auctionOk: count('auction_ok'), goodput: count('auction_ok') / seconds[i],
      auctionP95: get('auction_ok_ms', tag, 'p(95)'), auctionP99: get('auction_ok_ms', tag, 'p(99)'),
      loginOk: count('login_ok'), loginP95: get('login_ok_ms', tag, 'p(95)'), loginP99: get('login_ok_ms', tag, 'p(99)'),
      authBusy: count('auth_busy'), unexpected: count('unexpected'), timeouts: count('timeouts'),
      auctionDropped: get('dropped_iterations', 'scenario:auction_' + phase, 'count') || 0,
      loginDropped: get('dropped_iterations', 'scenario:login_' + phase, 'count') || 0 };
  });
  const summary = JSON.stringify({ profile: smoke ? 'smoke' : 'full', readRate, loginRate, spikeRate, rows }, null, 2);
  return { stdout: summary + '\n', [__ENV.RESULT_PATH || 'auth-spike-summary.json']: summary };
}
