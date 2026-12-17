import http from 'k6/http';
import exec from 'k6/execution';

http.setResponseCallback(http.expectedStatuses(200));

const warmup = __ENV.WARMUP || '5s';
const duration = __ENV.DURATION || '30s';
const vus = Number(__ENV.VUS || 20);
const expectErrors = __ENV.EXPECT_HTTP_ERRORS === '1';

export function buildOptions() {
  const thresholds = {};
  if (!expectErrors) {
    thresholds['http_req_failed{scenario:measure}'] = ['rate==0'];
  }
  return {
    scenarios: {
      warmup: {
        executor: 'constant-vus',
        vus: vus,
        duration: warmup,
        gracefulStop: '0s',
        tags: { phase: 'warmup' },
      },
      measure: {
        executor: 'constant-vus',
        vus: vus,
        duration: duration,
        startTime: warmup,
        gracefulStop: '30s',
        tags: { phase: 'measure' },
      },
    },
    thresholds: thresholds,
    summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(50)', 'p(95)', 'p(99)'],
    tags: {
      mode: __ENV.MODE || 'unspecified',
      scenario: __ENV.SCENARIO || 'unspecified',
    },
  };
}

export function noteMeasureStart() {
  if (exec.scenario.name === 'measure' && exec.vu.iterationInScenario === 0) {
    console.log(`MEASURE_START ${Date.now()}`);
  }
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
