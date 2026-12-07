import http from 'k6/http';
import { actors } from '../lib/auth.js';
import { bought, buySpec, createDutch, verifyBuy } from '../lib/auctions.js';
import { integer, single } from '../lib/config.js';
import { attempt, requires, thresholds } from '../lib/metrics.js';

const count = integer('RACE_BUYERS', 8, 2, 50);
export const options = {
  batch: count,
  batchPerHost: count,
  scenarios: { dutch_race: single('1m') },
  thresholds,
};

export function setup() {
  return actors(count);
}

export default function ({ seller, buyers }) {
  attempt('dutch_race', () => {
    const auction = createDutch(seller, 'Shared Dutch race', 'setup');
    if (!requires('dutch_race', auction)) return false;
    const id = auction.auction_id;
    const specs = buyers.map(buyer => buySpec(id, buyer, true));
    const outcomes = http.batch(specs).map((response, index) =>
      verifyBuy(specs[index], response, buyers[index], id, true));
    const winners = buyers.filter((_, index) => outcomes[index].success);
    const losers = outcomes.filter(outcome => outcome.rejection);
    if (!requires('exactly_one_race_winner', winners.length === 1 && losers.length === count - 1)) return false;
    return bought(id, winners[0]);
  });
}
