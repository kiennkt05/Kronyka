export function integer(name, fallback, min, max) {
  const value = __ENV[name] === undefined ? fallback : Number(__ENV[name]);
  if (!Number.isInteger(value) || value < min || value > max) {
    throw new Error(`${name} must be an integer between ${min} and ${max}`);
  }
  return value;
}

export const base = (__ENV.BASE_URL || 'http://127.0.0.1:18080').replace(/\/$/, '');
export const size = integer('DATASET_SIZE', 1000, 1, 1000000);
export const hotPercent = integer('HOT_PERCENT', 80, 0, 100);
export const timeout = __ENV.REQUEST_TIMEOUT || '10s';
export const password = 'KronykaLocalBenchmark42';
export const vus = integer('VUS', 20, 1, 10000);

export function fixtureId(group, number) {
  return `00000000-0000-4000-8000-${group}${String(number).padStart(10, '0')}`;
}

export function single(maxDuration) {
  return { executor: 'shared-iterations', vus: 1, iterations: 1, maxDuration };
}

export function load() {
  const duration = __ENV.DURATION || '60s';
  const ramp = __ENV.RAMP || '15s';
  switch (__ENV.LOAD_MODEL || 'vus') {
    case 'vus':
      return { executor: 'constant-vus', vus, duration };
    case 'arrival':
      return {
        executor: 'constant-arrival-rate',
        rate: integer('ARRIVAL_RATE', 50, 1, 100000),
        timeUnit: '1s',
        preAllocatedVUs: vus,
        maxVUs: integer('MAX_VUS', vus, vus, 10000),
        duration,
      };
    case 'spike':
      return {
        executor: 'ramping-vus', startVUs: 1,
        stages: [{ duration: '1s', target: vus }, { duration, target: vus }, { duration: ramp, target: 0 }],
      };
    default:
      throw new Error('LOAD_MODEL must be vus, arrival or spike');
  }
}
