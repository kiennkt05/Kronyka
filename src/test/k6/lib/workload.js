import { distinct, principal, freshSlot } from './clients.js';
import { buy, cancel, commit, createDutch, createVickrey, detail, list, price, reveal } from './auctions.js';
import { fixtureId, hotPercent, size } from './config.js';
import { attempt, requires } from './metrics.js';

export function read(iteration) {
  const actor = principal();
  const slot = Math.floor(iteration / 10) % 100;
  const span = Math.min(size, 20);
  const key = slot < hotPercent ? 1 + (iteration % span) : 1 + ((iteration * 104729) % size);
  const id = fixtureId('02', key);
  switch (iteration % 10) {
    case 0:
      return attempt('list_first', () => list(0, '', '', actor));
    case 1:
      return attempt('list_deep_filtered', () => list(Math.floor((size - 1) / 20), 'DUTCH', 'ACTIVE', actor));
    case 2:
      return attempt('list_deep', () => list(Math.floor((size - 1) / 20), '', '', actor));
    case 3:
    case 4:
    case 5:
      return attempt('detail', () => detail(id, item => item.type === 'DUTCH' && item.status === 'ACTIVE', 'work', actor));
    default:
      return attempt('price', () => price(id, actor));
  }
}

export function write(iteration, data) {
  const seller = distinct ? principal() : data.seller;
  const bidder = distinct ? principal() : data.buyers[0];
  const now = Date.now();
  switch (iteration % 5) {
    case 0:
      return attempt('create_vickrey', () => createVickrey(seller, 'Load Vickrey', now + 7200000, now + 14400000));
    case 1:
      return attempt('cancel', () => {
        const auction = createDutch(seller, 'Load cancellable Dutch', 'prerequisite');
        return requires('cancel', auction) && cancel(auction.auction_id, seller);
      });
    case 2:
      return attempt('commit', () => {
        const slot = freshSlot('commit');
        return commit(fixtureId('03', slot), bidder, 1700, `benchmark-commit-${slot}`);
      });
    case 3:
      return attempt('reveal', () => {
        const slot = freshSlot('reveal');
        return reveal(fixtureId('04', slot), distinct ? bidder : data.buyers[1], 1700,
          `benchmark-reveal-${slot}`, fixtureId('05', slot));
      });
    default:
      return attempt('purchase', () => {
        const auction = createDutch(seller, 'Load purchasable Dutch', 'prerequisite');
        return requires('purchase', auction) && buy(auction.auction_id, distinct ? principal(1) : bidder);
      });
  }
}
