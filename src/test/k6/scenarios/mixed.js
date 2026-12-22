import { distinct, pace, startIteration } from '../lib/clients.js';
import exec from 'k6/execution';
import { actors } from '../lib/auth.js';
import { load } from '../lib/config.js';
import { thresholds } from '../lib/metrics.js';
import { read, write } from '../lib/workload.js';

export const options = { scenarios: { mixed: load() }, thresholds };

export function setup() {
  return distinct ? {} : actors();
}

export default function (data) {
  const started = startIteration();
  const iteration = exec.scenario.iterationInTest;
  const slot = iteration % 10;
  const cycle = Math.floor(iteration / 10);
  if (slot < 7) {
    read(cycle * 7 + slot);
  } else {
    write(cycle * 3 + slot - 7, data);
  }
  pace(started);
}
