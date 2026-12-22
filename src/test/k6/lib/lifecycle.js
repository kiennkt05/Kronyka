import { distinct, principal } from './clients.js';
import { sleep } from 'k6';
import { integer } from './config.js';
import { commit, createVickrey, reveal, settle, waitUntil } from './auctions.js';
import { attempt, requires } from './metrics.js';

export const commitMs = integer('COMMIT_WINDOW_MS', 10000, 2000, 3600000);
export const revealMs = integer('REVEAL_WINDOW_MS', 10000, 2000, 3600000);
export const settleMs = integer('SETTLEMENT_WAIT_MS', 45000, 1000, 3600000);

export function lifecycle({ seller, buyers }, count) {
  const commitEnd = Date.now() + commitMs;
  const revealEnd = commitEnd + revealMs;
  const auctions = Array.from({ length: count }, (_, index) => {
    if (distinct && index) sleep(0.125);
    const owner = distinct ? principal(3 * index) : seller;
    const bidders = distinct ? [principal(3 * index + 1), principal(3 * index + 2)] : buyers;
    const bids = [
      { actor: bidders[0], amount: 2400, salt: 'first-benchmark-bid' },
      { actor: bidders[1], amount: 1700, salt: 'second-benchmark-bid' },
    ];
    const auction = createVickrey(owner, `Benchmark lifecycle ${index}`, commitEnd, revealEnd);
    const commitments = bids.map(bid => requires('commit_bid', auction) &&
      commit(auction.auction_id, bid.actor, bid.amount, bid.salt));
    return { auction, commitments, bids };
  });

  waitUntil(commitEnd + 100);
  for (const entry of auctions) {
    if (distinct) sleep(0.125);
    entry.reveals = entry.commitments.map((commitment, index) => {
      const { actor, amount, salt } = entry.bids[index];
      return requires('reveal_bid', commitment) &&
        reveal(entry.auction.auction_id, actor, amount, salt, commitment.bid_id);
    });
  }
  waitUntil(revealEnd + 100);
  for (const { auction, reveals, bids } of auctions) {
    attempt('vickrey_lifecycle', () => requires('settle_auction', reveals.every(Boolean)) &&
      settle(auction.auction_id, revealEnd, bids[0].actor, bids[1].actor, bids[1].amount, settleMs));
  }
}
