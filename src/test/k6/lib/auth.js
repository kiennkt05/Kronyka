import { fixtureId, password } from './config.js';
import { requestSpec, send, verify } from './metrics.js';

export function register(username, phase = 'work') {
  const spec = requestSpec('POST', '/auth/register', 'auth_register', {
    payload: { username, password, full_name: 'Kronyka Benchmark' }, phase,
  });
  const outcome = verify(spec, send(spec), 201, result =>
    result?.username === username && result?.full_name === 'Kronyka Benchmark' && typeof result.user_id === 'string');
  return outcome.success ? outcome.result : null;
}

export function login(username, expectedId, phase = 'work') {
  const spec = requestSpec('POST', '/auth/login', 'auth_login', { payload: { username, password }, phase });
  const outcome = verify(spec, send(spec), 200, result =>
    result?.token_type === 'Bearer' && typeof result.access_token === 'string' && result.access_token.length > 0 &&
    result.user?.user_id === expectedId && result.user?.username === username);
  return outcome.success ? { id: expectedId, token: outcome.result.access_token, username } : null;
}

export function me(actor) {
  const spec = requestSpec('GET', '/auth/me', 'auth_me', { actor });
  return verify(spec, send(spec), 200, result =>
    result?.user_id === actor.id && result?.username === actor.username).success;
}

export function actors(buyers = 2) {
  const seller = login('bench_seller', fixtureId('01', 0), 'setup');
  const accounts = Array.from({ length: buyers }, (_, index) =>
    login(`bench_buyer_${index + 1}`, fixtureId('01', index + 1), 'setup'));
  if (!seller || accounts.some(account => !account)) {
    throw new Error('Could not authenticate all seeded benchmark actors');
  }
  return { seller, buyers: accounts };
}
