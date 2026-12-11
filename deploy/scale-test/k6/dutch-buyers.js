// B05: BUYERS buyers send a purchase for the same Dutch auction at once, through the gateway.
// Repeated TRIALS times, each on a new auction. One JSON line per trial on the console (--log-format raw);
// dutch-buyers.sh compares it with the stored auction.
import http from 'k6/http';
import { API, auth, body, createDutch, int, login, percentile, upstream } from './common.js';

const BUYERS = int('BUYERS', 100);
const TRIALS = int('TRIALS', 3);

export const options = {
  setupTimeout: '15m',
  batch: BUYERS,
  batchPerHost: BUYERS,
  scenarios: { race: { executor: 'shared-iterations', vus: 1, iterations: 1, maxDuration: '15m' } },
};

export function setup() {
  const [seller, ...buyers] = login(0, BUYERS);
  return { seller, buyers };
}

export default function ({ seller, buyers }) {
  for (let trial = 1; trial <= TRIALS; trial++) {
    const created = createDutch(seller, `B05 Dutch ${BUYERS} buyers trial ${trial}`);
    const auction = body(created)?.auction_id;
    if (created.status !== 201 || !auction) throw new Error(`auction creation returned ${created.status}`);

    const started = Date.now();
    const responses = http.batch(buyers.map(buyer => ({
      method: 'POST', url: `${API}/auctions/${auction}/buy-dutch`, body: null,
      params: { headers: auth(buyer), timeout: '60s', tags: { name: 'dutch_buy' } },
    })));
    const wallMs = Date.now() - started;

    const statuses = {};
    const upstreams = {};
    const winners = [];
    const durations = [];
    responses.forEach((response, index) => {
      statuses[response.status] = (statuses[response.status] || 0) + 1;
      const instance = upstream(response) || 'none';
      upstreams[instance] = (upstreams[instance] || 0) + 1;
      durations.push(response.timings.duration);
      if (response.status === 200) {
        const result = body(response) || {};
        winners.push({ buyer: buyers[index].id, winner_id: result.winner_id, final_price: result.final_price, status: result.status });
      }
    });
    durations.sort((a, b) => a - b);
    console.log(JSON.stringify({
      trial, auction, buyers: BUYERS, wall_ms: wallMs, statuses, upstreams, winners,
      p50_ms: Math.round(percentile(durations, 50)), p95_ms: Math.round(percentile(durations, 95)),
      p99_ms: Math.round(percentile(durations, 99)), max_ms: Math.round(durations[durations.length - 1]),
    }));
  }
}
