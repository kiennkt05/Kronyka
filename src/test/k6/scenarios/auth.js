import exec from 'k6/execution';
import { login, register } from '../lib/auth.js';
import { fixtureId, load } from '../lib/config.js';
import { attempt, thresholds } from '../lib/metrics.js';

export const options = { scenarios: { authentication: load() }, thresholds };

export default function () {
  const iteration = exec.scenario.iterationInTest;
  if (iteration % 2 === 0) {
    attempt('register', () => register(`bench_load_${iteration}`));
  } else {
    const number = Math.floor(iteration / 2) % 50 + 1;
    attempt('login', () => login(`bench_buyer_${number}`, fixtureId('01', number)));
  }
}
