import { distinct, pace, startIteration } from '../lib/clients.js';
import exec from 'k6/execution';
import { actors } from '../lib/auth.js';
import { load } from '../lib/config.js';
import { thresholds } from '../lib/metrics.js';
import { write } from '../lib/workload.js';

export const options = { scenarios: { write_heavy: load() }, thresholds };

export function setup() {
  return distinct ? {} : actors();
}

export default function (data) {
  const started = startIteration();
  write(exec.scenario.iterationInTest, data);
  pace(started);
}
