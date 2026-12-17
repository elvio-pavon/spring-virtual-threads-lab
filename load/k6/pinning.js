import http from 'k6/http';
import { check } from 'k6';
import { baseUrl, buildOptions, delayMs, noteMeasureStart } from './lib.js';

export const options = buildOptions();

const mode = __ENV.PINNING_MODE || 'synchronized';

export default function () {
  noteMeasureStart();
  const response = http.get(`${baseUrl()}/lab/pinning?delayMs=${delayMs()}&mode=${mode}`);
  check(response, { 'status is 200': (r) => r.status === 200 });
}
