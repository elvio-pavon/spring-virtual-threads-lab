import http from 'k6/http';

http.setResponseCallback(http.expectedStatuses(200));

export function buildOptions() {
  return {
    vus: Number(__ENV.VUS || 20),
    duration: __ENV.DURATION || '30s',
    summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(50)', 'p(95)', 'p(99)'],
    tags: {
      mode: __ENV.MODE || 'unspecified',
      scenario: __ENV.SCENARIO || 'unspecified',
    },
  };
}

export function baseUrl() {
  const url = __ENV.BASE_URL;
  if (!url) {
    throw new Error('BASE_URL is required');
  }
  return url.replace(/\/$/, '');
}

export function delayMs() {
  return __ENV.DELAY_MS || '200';
}
