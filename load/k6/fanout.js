import http from 'k6/http';
import { check } from 'k6';
import { baseUrl, buildOptions, delayMs } from './lib.js';

export const options = buildOptions();

const strategy = __ENV.STRATEGY || 'executor';
const calls = __ENV.FANOUT_N || '8';

export default function () {
  const response = http.get(
    `${baseUrl()}/lab/fanout?n=${calls}&delayMs=${delayMs()}&strategy=${strategy}`,
  );
  check(response, { 'status is 200': (r) => r.status === 200 });
}
