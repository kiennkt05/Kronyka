import exec from 'k6/execution';
import { load } from '../lib/config.js';
import { thresholds } from '../lib/metrics.js';
import { read } from '../lib/workload.js';

export const options = { scenarios: { read_heavy: load() }, thresholds };

export default function () {
  read(exec.scenario.iterationInTest);
}
