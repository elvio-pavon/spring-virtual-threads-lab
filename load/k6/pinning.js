import http from 'k6/http';
import { check } from 'k6';
import { baseUrl, buildOptions, delayMs } from './lib.js';

export const options = buildOptions();

export default function () {
  const response = http.get(`${baseUrl()}/lab/pinning?delayMs=${delayMs()}`);
  check(response, { 'status is 200': (r) => r.status === 200 });
}
