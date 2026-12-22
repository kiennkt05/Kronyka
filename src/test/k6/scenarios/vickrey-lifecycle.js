import { distinct } from '../lib/clients.js';
import { actors } from '../lib/auth.js';
import { integer, single } from '../lib/config.js';
import { commitMs, lifecycle, revealMs, settleMs } from '../lib/lifecycle.js';
import { thresholds } from '../lib/metrics.js';

const backlog = integer('BACKLOG', 1, 1, 5000);
export const options = {
  scenarios: { vickrey_lifecycle: single(`${commitMs + revealMs + settleMs + 30000}ms`) },
  thresholds,
};

export function setup() {
  return distinct ? {} : actors();
}

export default function (data) {
  lifecycle(data, backlog);
}
