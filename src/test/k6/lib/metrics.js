import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';
import { base, timeout } from './config.js';

export const endpoints = [
  'auth_register', 'auth_login', 'auth_me', 'auction_list', 'vickrey_create', 'auction_detail',
  'vickrey_commit', 'vickrey_reveal', 'auction_cancel', 'dutch_create', 'dutch_price', 'dutch_buy',
];
const verification = new Counter('verification_failed');
const controlled = new Counter('controlled_refusal');
const latency = new Trend('endpoint_latency', true);
const accepted = __ENV.C06 === '1' ? new Trend('accepted_latency', true) : null;
const rejected = __ENV.C06 === '1' ? new Counter('rejection_codes') : null;
const requests = new Counter('api_requests');
const expected4xx = new Counter('expected_4xx');
const clientErrors = new Counter('unexpected_4xx');
const serverErrors = new Counter('server_errors');
const rateLimited = new Counter('rate_limited');
const timeouts = new Counter('request_timeouts');
const failures = new Rate('unexpected_failures');
const started = new Counter('business_started');
const completed = new Counter('business_completed');
const missing = new Counter('missing_prerequisites');

export const settlementLag = new Trend('settlement_lag', true);
export const thresholds = {
  checks: ['rate==1'],
  unexpected_failures: ['rate==0'],
  missing_prerequisites: ['count==0'],
  dropped_iterations: ['count==0'],
  business_completed: ['count>0'],
};

export function requestSpec(method, path, endpoint, { payload, actor, phase = 'work', allowed = [] } = {}) {
  const headers = { 'Content-Type': 'application/json' };
  if (actor) headers.Authorization = `Bearer ${actor.token}`;
  return {
    method, url: `${base}/api${path}`,
    body: payload === undefined ? null : JSON.stringify(payload),
    params: {
      headers, timeout, tags: { name: endpoint, endpoint, phase },
      responseCallback: http.expectedStatuses({ min: 200, max: 299 }, ...allowed),
    },
  };
}

export function send(spec) {
  return http.request(spec.method, spec.url, spec.body, spec.params);
}

export function verify(spec, response, status, resultCheck, expected = {}) {
  const tags = spec.params.tags;
  const code = bodyValue(response);
  const success = response.status === status && code?.code === 1000 && Boolean(resultCheck(code.result));
  const rejection = response.status >= 400 && response.status < 500 &&
    Object.prototype.hasOwnProperty.call(expected, response.status) && code?.code === expected[response.status];
  const busy = response.status === 503 && code?.code === 1009 && expected[503] === 1009;
  const limited = response.status === 429 && code?.code === 1010 &&
    /^\d+$/.test(response.headers['Retry-After']) && Number(response.headers['Retry-After']) >= 1;
  const failed = !success && !rejection && !busy;
  if (tags.phase === 'verify') verification.add(Number(!success), tags);
  if (busy || (limited && __ENV.LIMITER === 'true')) controlled.add(1, tags);
  requests.add(1, tags);
  latency.add(response.timings.duration, tags);
  if (success && accepted) accepted.add(response.timings.duration, tags);
  if (!success && rejected) {
    rejected.add(1, { ...tags, status: String(response.status), code: String(code?.code || 'unknown') });
  }
  expected4xx.add(Number(rejection), tags);
  clientErrors.add(Number(failed && response.status >= 400 && response.status < 500), tags);
  serverErrors.add(Number(response.status >= 500), tags);
  rateLimited.add(Number(response.status === 429), tags);
  timeouts.add(Number(response.error_code === 1050), tags);
  failures.add(failed, tags);
  check(response, { [`${tags.endpoint} has the expected status, code and result`]: () => !failed }, tags);
  // Model a cooperative client without retrying a write or hiding its result.
  if (limited && __ENV.CLIENT_MODE === 'distinct' && __ENV.LOAD_MODEL !== 'arrival') sleep(Number(response.headers['Retry-After']));
  return { success, rejection, result: code?.result };
}

function bodyValue(response) {
  try {
    return response.json();
  } catch (_) {
    return null;
  }
}

export function attempt(operation, run) {
  const tags = { operation };
  started.add(1, tags);
  const success = Boolean(run());
  completed.add(Number(success), tags);
  return success;
}

export function requires(operation, value) {
  const present = Boolean(value);
  missing.add(Number(!present), { operation });
  check(value, { [`${operation} has its prerequisite`]: () => present });
  return present;
}
