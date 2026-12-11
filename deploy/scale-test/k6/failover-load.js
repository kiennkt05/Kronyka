// B05: constant request rate through the gateway while failover-load.sh stops or kills one instance.
// Mix: 70 % auction detail, 20 % Dutch price, WRITE_PERCENT (default 10) % Dutch auction creation (POST).
// One JSON line per request on the console (--log-format raw): time, kind, status, instance, duration.
import http from 'k6/http';
import { API, TIMEOUT, auth, body, createDutch, int, login, upstream } from './common.js';

const RATE = int('RATE', 100);
const WRITE_PERCENT = int('WRITE_PERCENT', 10);

export const options = {
  setupTimeout: '5m',
  scenarios: {
    load: {
      executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s', duration: __ENV.DURATION || '60s',
      preAllocatedVUs: Math.max(20, RATE), maxVUs: Math.max(200, RATE * 4),
    },
  },
};

export function setup() {
  const [seller] = login(0, 0);
  const auctions = [];
  for (let i = 0; i < 20; i++) {
    const response = createDutch(seller, `B05 failover read target ${i}`);
    const id = body(response)?.auction_id;
    if (response.status !== 201 || !id) throw new Error(`auction creation returned ${response.status}`);
    auctions.push(id);
  }
  return { seller, auctions };
}

export default function ({ seller, auctions }) {
  const pick = Math.random() * 100;
  const id = auctions[Math.floor(Math.random() * auctions.length)];
  let kind;
  let response;
  if (pick < WRITE_PERCENT) {
    kind = 'write';
    response = createDutch(seller, 'B05 failover write');
  } else if (pick < WRITE_PERCENT + 20) {
    kind = 'price';
    response = http.get(`${API}/auctions/${id}/price`, { timeout: TIMEOUT, tags: { name: 'dutch_price' } });
  } else {
    kind = 'detail';
    response = http.get(`${API}/auctions/${id}`, { headers: auth(seller), timeout: TIMEOUT, tags: { name: 'auction_detail' } });
  }
  console.log(JSON.stringify({
    t: Date.now(), k: kind, s: response.status, u: upstream(response), d: Math.round(response.timings.duration),
  }));
}
