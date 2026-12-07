import { actors, login, me, register } from '../lib/auth.js';
import { buy, cancel, createDutch, createVickrey, detail, list, price } from '../lib/auctions.js';
import { single } from '../lib/config.js';
import { commitMs, lifecycle, revealMs, settleMs } from '../lib/lifecycle.js';
import { attempt, requires, thresholds } from '../lib/metrics.js';

export const options = {
  scenarios: { smoke: single(`${commitMs + revealMs + settleMs + 30000}ms`) },
  thresholds,
};

export function setup() {
  return actors();
}

export default function (data) {
  const { buyers } = data;
  const username = 'bench_smoke_user';
  const created = register(username);
  const seller = requires('login', created) && login(username, created.user_id);
  attempt('authentication', () => requires('me', seller) && me(seller));
  attempt('list', () => list());

  const dutch = requires('create_dutch', seller) && createDutch(seller, 'Smoke Dutch');
  attempt('price', () => requires('price', dutch) && price(dutch.auction_id));
  attempt('purchase', () => requires('purchase', dutch) && buy(dutch.auction_id, buyers[0]));

  const now = Date.now();
  const vickrey = requires('create_cancellable_auction', seller) &&
    createVickrey(seller, 'Smoke cancellation', now + 60000, now + 120000);
  attempt('cancel', () => requires('cancel', vickrey) && cancel(vickrey.auction_id, seller));
  if (requires('lifecycle', seller)) lifecycle({ ...data, seller }, 1);
  if (requires('detail', dutch)) detail(dutch.auction_id, item => item.status === 'SOLD');
}
