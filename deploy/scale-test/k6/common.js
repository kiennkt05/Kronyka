// Shared helpers for the B05 k6 scripts (deploy/scale-test). Accounts come from sql/b05-users.sql.
import http from 'k6/http';

export const API = `${(__ENV.BASE_URL || 'http://nginx').replace(/\/$/, '')}/api`;
export const PASSWORD = 'KronykaLocalBenchmark42';
export const TIMEOUT = __ENV.REQUEST_TIMEOUT || '10s';

export function int(name, fallback) {
  const value = __ENV[name] === undefined ? fallback : Number(__ENV[name]);
  if (!Number.isInteger(value) || value < 1) throw new Error(`${name} must be a positive integer`);
  return value;
}

// The API wraps every payload as {"code": ..., "result": {...}}; returns the result.
export function body(response) {
  try {
    const json = response.json();
    return json && json.result !== undefined ? json.result : null;
  } catch (e) {
    return null;
  }
}

export function upstream(response) {
  const value = response.headers['X-Kronyka-Upstream'] || '';
  return value.split(',').pop().trim();
}

export function auth(actor) {
  return { 'Content-Type': 'application/json', Authorization: `Bearer ${actor.token}` };
}

// Logs in b05_user_<from> .. b05_user_<to>, 50 at a time (bcrypt makes logins slow).
export function login(from, to) {
  const actors = [];
  for (let start = from; start <= to; start += 50) {
    const names = [];
    for (let i = start; i <= Math.min(to, start + 49); i++) names.push(`b05_user_${i}`);
    const responses = http.batch(names.map(username => ({
      method: 'POST', url: `${API}/auth/login`, body: JSON.stringify({ username, password: PASSWORD }),
      params: { headers: { 'Content-Type': 'application/json' }, timeout: '60s', tags: { name: 'login' } },
    })));
    responses.forEach((response, index) => {
      const result = body(response);
      if (response.status !== 200 || !result || !result.access_token) {
        throw new Error(`login ${names[index]} returned ${response.status}`);
      }
      actors.push({ id: result.user.user_id, token: result.access_token });
    });
  }
  return actors;
}

export function createDutch(seller, title) {
  const now = Date.now();
  const response = http.post(`${API}/auctions/dutch`, JSON.stringify({
    title, start_price: 2000, floor_price: 1000, step_decrement: 100, step_interval_seconds: 3600,
    start_time: new Date(now - 2000).toISOString(), end_time: new Date(now + 3600000).toISOString(),
  }), { headers: auth(seller), timeout: TIMEOUT, tags: { name: 'dutch_create' } });
  return response;
}

export function percentile(sorted, p) {
  if (sorted.length === 0) return null;
  return sorted[Math.min(sorted.length - 1, Math.ceil((p / 100) * sorted.length) - 1)];
}
