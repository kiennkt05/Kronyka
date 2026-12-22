import exec from 'k6/execution';
import { price } from '../lib/auctions.js';
import { load, fixtureId, size } from '../lib/config.js';
import { attempt, thresholds } from '../lib/metrics.js';

// The hot run primes exactly the same ordered stream before timing.
const span = __ENV.CALIBRATION && __ENV.CACHE_STATE === 'same' ? 1 : size;
export const options = { scenarios: { prices: load() }, thresholds };
export default function () {
  const id = fixtureId('02', 1 + exec.scenario.iterationInTest % span);
  attempt('price', () => price(id));
}
