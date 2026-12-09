import { integer } from './config.js';
import { commit, createVickrey, reveal, settle, waitUntil } from './auctions.js';
import { attempt, requires } from './metrics.js';

export const commitMs = integer('COMMIT_WINDOW_MS', 10000, 2000, 3600000);
export const revealMs = integer('REVEAL_WINDOW_MS', 10000, 2000, 3600000);
export const settleMs = integer('SETTLEMENT_WAIT_MS', 45000, 1000, 3600000);

export function lifecycle({ seller, buyers }, count) {
  const commitEnd = Date.now() + commitMs;
  const revealEnd = commitEnd + revealMs;
  const bids = [
    { actor: buyers[0], amount: 2400, salt: 'first-benchmark-bid' },
    { actor: buyers[1], amount: 1700, salt: 'second-benchmark-bid' },
  ];
  const auctions = Array.from({ length: count }, (_, index) => {
    const auction = createVickrey(seller, `Benchmark lifecycle ${index}`, commitEnd, revealEnd);
    const commitments = bids.map(bid => requires('commit_bid', auction) &&
      commit(auction.auction_id, bid.actor, bid.amount, bid.salt));
    return { auction, commitments };
  });

  waitUntil(commitEnd + 100);
  for (const entry of auctions) {
    entry.reveals = entry.commitments.map((commitment, index) => {
      const { actor, amount, salt } = bids[index];
      return requires('reveal_bid', commitment) &&
        reveal(entry.auction.auction_id, actor, amount, salt, commitment.bid_id);
    });
  }
  waitUntil(revealEnd + 100);
  for (const { auction, reveals } of auctions) {
    attempt('vickrey_lifecycle', () => requires('settle_auction', reveals.every(Boolean)) &&
      settle(auction.auction_id, revealEnd, buyers[0], buyers[1], bids[1].amount, settleMs));
  }
}
