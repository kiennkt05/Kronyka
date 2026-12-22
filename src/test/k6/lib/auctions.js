import { sleep } from 'k6';
import crypto from 'k6/crypto';
import { requestSpec, requires, send, settlementLag, verify } from './metrics.js';

function call(method, path, endpoint, options, status, check) {
  const spec = requestSpec(method, path, endpoint, options);
  const outcome = verify(spec, send(spec), status, check);
  return outcome.success ? outcome.result : null;
}

export function list(page = 0, type = '', state = '', actor) {
  const path = `/auctions?page=${page}&size=20${type ? `&type=${type}` : ''}${state ? `&status=${state}` : ''}`;
  return call('GET', path, 'auction_list', { actor }, 200, result => {
    if (!Number.isInteger(result?.total) || result.total < 0 || !Array.isArray(result.items)) return false;
    if (result.items.length !== Math.max(0, Math.min(20, result.total - page * 20))) return false;
    return result.items.every((item, index, items) =>
      typeof item.auction_id === 'string' && (!type || item.type === type) && (!state || item.status === state) &&
      (index === 0 || Date.parse(items[index - 1].created_at) >= Date.parse(item.created_at)));
  });
}

export function detail(id, check = () => true, phase = 'work', actor) {
  const reader = phase === 'verify' && __ENV.C06 !== '1' ? undefined : actor;
  return call('GET', `/auctions/${id}`, 'auction_detail', { phase, actor: reader }, 200,
    result => result?.auction_id === id && check(result));
}

export function createVickrey(actor, title, commitEnd, revealEnd, phase = 'work') {
  const payload = {
    title, reserve_price: 1000, start_time: new Date().toISOString(),
    commit_end_time: new Date(commitEnd).toISOString(), reveal_end_time: new Date(revealEnd).toISOString(),
  };
  return call('POST', '/auctions', 'vickrey_create', { actor, payload, phase }, 201, result =>
    typeof result?.auction_id === 'string' && result.type === 'VICKREY' && result.status === 'COMMIT' &&
    result.seller_id === actor.id && Date.parse(result.reveal_end_time) === revealEnd);
}

export function createDutch(actor, title, phase = 'work') {
  const now = Date.now();
  const payload = {
    title, start_price: 2000, floor_price: 1000, step_decrement: 100,
    step_interval_seconds: 3600, start_time: new Date(now - 2000).toISOString(),
    end_time: new Date(now + 600000).toISOString(),
  };
  return call('POST', '/auctions/dutch', 'dutch_create', { actor, payload, phase }, 201, result =>
    typeof result?.auction_id === 'string' && result.type === 'DUTCH' && result.status === 'ACTIVE' &&
    result.seller_id === actor.id);
}

export function price(id, actor) {
  return call('GET', `/auctions/${id}/price`, 'dutch_price', { actor }, 200,
    result => result?.auction_id === id && result.current_price === 2000);
}

export function cancel(id, actor) {
  const result = call('DELETE', `/auctions/${id}`, 'auction_cancel', { actor }, 200,
    body => body?.auction_id === id);
  if (!result) return false;
  const verified = detail(id, body => body.status === 'CANCELLED', 'verify', actor);
  return __ENV.C06 === '1' || verified;
}

export function buySpec(id, actor, race = false) {
  return requestSpec('POST', `/auctions/${id}/buy-dutch`, 'dutch_buy', {
    actor, allowed: race ? [409] : [],
  });
}

export function verifyBuy(spec, response, actor, id, race = false) {
  return verify(spec, response, 200, body =>
    body?.auction_id === id && body.winner_id === actor.id && body.final_price === 2000 && body.status === 'SOLD',
  race ? { 409: 2012 } : {});
}

export function bought(id, actor) {
  return detail(id, body =>
    body.status === 'SOLD' && body.winner_id === actor.id && body.final_price === 2000 && body.version === 1,
  'verify', actor);
}

export function buy(id, actor) {
  const spec = buySpec(id, actor);
  if (!verifyBuy(spec, send(spec), actor, id).success) return false;
  const verified = bought(id, actor);
  return __ENV.C06 === '1' || verified;
}

export function commit(id, actor, amount, salt) {
  const payload = { blind_hash: crypto.sha256(`${amount}_${salt}`, 'hex'), lockup_deposit: amount };
  return call('POST', `/auctions/${id}/commit`, 'vickrey_commit', { actor, payload }, 201, result =>
    result?.auction_id === id && typeof result.bid_id === 'string' &&
    result.locked_deposit === amount && result.is_revealed === false && result.status === 'COMMITTED');
}

export function reveal(id, actor, amount, salt, bidId) {
  const payload = { actual_bid: amount, secret_salt: salt };
  return call('POST', `/auctions/${id}/reveal`, 'vickrey_reveal', { actor, payload }, 200, result =>
    result?.bid_id === bidId && result.actual_bid === amount &&
    result.is_revealed === true && result.status === 'REVEALED_VALID');
}

export function waitUntil(time) {
  const remaining = time - Date.now();
  if (remaining > 0) sleep(remaining / 1000);
}

export function settle(id, revealEnd, winner, runnerUp, finalPrice, waitMs) {
  while (Date.now() < revealEnd + waitMs) {
    const result = detail(id, () => true, 'verify', winner);
    if (!result) return false;
    if (result.status === 'SETTLED') {
      const correct = result.winner_id === winner.id && result.second_bidder_id === runnerUp.id &&
        result.final_price === finalPrice && result.total_commitments === 2;
      if (!requires('correct_second_price_settlement', correct)) return false;
      settlementLag.add(Math.max(0, Date.now() - revealEnd));
      return true;
    }
    sleep(0.5);
  }
  return requires('settled_before_timeout', false);
}
