import http from 'k6/http';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';

const seconds = Number(__ENV.DURATION);
const warm = Number(__ENV.WARMUP);
const rate = Number(__ENV.LOGIN_RATE);
if (!Number.isInteger(rate) || rate < 1 || rate > 100) throw new Error('Set k6 LOGIN_RATE between 1 and 100');
const ids = __ENV.IDS.split(',');
const root = 'http://nginx/api';
const times = new Trend('auction_ms', true);
const loginElapsed = new Trend('login_elapsed_ms', true);
const totals = {};
const thresholds = { dropped_iterations: ['count==0'] };
for (const key of ['auction_ok', 'login_ok', 'limited', 'busy', 'unexpected', 'timeouts', 'unexpected_4xx',
  'unexpected_5xx', 'warm_login_ok', 'recovered', 'node_a', 'node_b']) {
  totals[key] = new Counter(key);
  thresholds[key] = [['unexpected', 'timeouts'].includes(key) ? 'count==0' :
    ['auction_ok', 'login_ok', 'recovered'].includes(key) ? 'count>0' : 'count>=0'];
}
function stream(fn, rps, start, duration, vus) {
  return { executor: 'constant-arrival-rate', exec: fn, rate: rps, timeUnit: '1s',
    startTime: start + 's', duration: duration + 's', preAllocatedVUs: vus, gracefulStop: '6s' };
}
export const options = {
  scenarios: {
    warmReads: stream('read', 10, 0, warm, 8),
    warmLogin: stream('login', 2, 0, warm, 4),
    reads: stream('read', 10, warm, seconds, 24),
    logins: stream('login', rate, warm, seconds, 60),
    recovery: stream('login', 2, warm + seconds + 2, 8, 6),
  },
  thresholds, summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
};
function body(res) {
  try { return res.json() || {}; } catch (_) { return {}; }
}
function replica(res) {
  // Retry chains contain multiple peers. Only the last one produced the response.
  const peer = (res.headers['X-Kronyka-Upstream'] || '').split(',').pop().trim();
  if (peer === __ENV.NODE_A + ':8080') return 'node_a';
  if (peer === __ENV.NODE_B + ':8080') return 'node_b';
  return 'unknown';
}
function bad(res, endpoint, code) {
  const tags = { scenario: exec.scenario.name, endpoint, replica: replica(res),
    status: String(res.status), code: Number.isInteger(code) ? String(code) : 'unknown' };
  totals.unexpected.add(1, tags);
  // Persist only fixed route names and classifications. Never log the body or credentials.
  console.error('V3_UNEXPECTED ' + JSON.stringify(tags));
  if (res.status >= 500) totals.unexpected_5xx.add(1);
  else if (res.status >= 400) totals.unexpected_4xx.add(1);
  if (res.error_code === 1050) totals.timeouts.add(1);
}
export function read() {
  const i = exec.scenario.iterationInTest % 10;
  const id = ids[i < 7 ? 0 : i % ids.length];
  const path = i === 9 ? '?size=10' : '/' + id + (i === 8 ? '' : '/price');
  const res = http.get(root + '/auctions' + path, { timeout: '5s' });
  const data = body(res);
  const valid = i === 9 ? data.result?.total >= ids.length :
    data.result?.auction_id === id && (i === 8 ? data.result.status === 'ACTIVE' : data.result.current_price === 100000);
  if (res.status !== 200 || data.code !== 1000 || !valid) {
    return bad(res, i === 9 ? 'list' : i === 8 ? 'detail' : 'price', data.code);
  }
  if (exec.scenario.name === 'reads') {
    totals.auction_ok.add(1);
    times.add(res.timings.duration);
    const peer = replica(res);
    if (peer !== 'unknown') totals[peer].add(1);
  }
}
export function login() {
  const res = http.post(root + '/auth/login', JSON.stringify({
    username: 'c05_user_' + (exec.scenario.iterationInTest % 4), password: __ENV.FIXTURE_PASSWORD,
  }), { headers: { 'Content-Type': 'application/json' }, timeout: '5s' });
  if (exec.scenario.name === 'logins') loginElapsed.add(Date.now() - exec.scenario.startTime);
  const data = body(res);
  if (res.status === 200 && data.code === 1000 && data.result?.access_token) {
    if (exec.scenario.name === 'warmLogin') totals.warm_login_ok.add(1);
    if (exec.scenario.name === 'logins') totals.login_ok.add(1);
    if (exec.scenario.name === 'recovery') totals.recovered.add(1);
  } else if (exec.scenario.name === 'logins' && res.status === 429 && data.code === 1010 &&
             Number(res.headers['Retry-After']) > 0) totals.limited.add(1);
  else if (exec.scenario.name === 'logins' && res.status === 503 && data.code === 1009) totals.busy.add(1);
  else bad(res, 'login', data.code);
}
export function handleSummary(data) {
  const summary = { seconds, rate, latency: data.metrics.auction_ms?.values,
    login_elapsed_ms: data.metrics.login_elapsed_ms?.values.max };
  for (const name of [...Object.keys(totals), 'dropped_iterations']) {
    summary[name] = data.metrics[name]?.values.count || 0;
  }
  summary.goodput = summary.auction_ok / seconds;
  return { ['/output/' + __ENV.CASE + '.json']: JSON.stringify(summary, null, 2) };
}
