// 지원 공고 목록 API 부하 테스트.
// 페이지 크기(SIZE)를 바꿔 가며 같은 조건에서 응답시간을 비교한다.
// 앞의 warmup 구간(JIT 워밍업)은 집계에서 빼고 measure 구간만 본다.
import http from 'k6/http';
export { handleSummary } from './lib/summary.js';
import { check } from 'k6';
import { login, authHeaders, BASE_URL } from './lib/auth.js';

const SIZE = Number(__ENV.SIZE || 10);
const VUS = Number(__ENV.VUS || 10);
const DURATION = __ENV.DURATION || '30s';
const WARMUP = __ENV.WARMUP || '10s';

export const options = {
  scenarios: {
    warmup: { executor: 'constant-vus', vus: VUS, duration: WARMUP, tags: { phase: 'warmup' } },
    measure: { executor: 'constant-vus', vus: VUS, duration: DURATION, startTime: WARMUP, tags: { phase: 'measure' } },
  },
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    // 측정 구간만 요약에 따로 나오게 하려고 거는 임계값(항상 통과).
    'http_req_duration{phase:measure}': ['p(99)<60000'],
    'http_reqs{phase:measure}': ['count>0'],
    'checks{phase:measure}': ['rate>0.99'],
  },
};

export function setup() {
  return login(__ENV.EMAIL || 'lt-a@example.com');
}

export default function (session) {
  const res = http.get(`${BASE_URL}/api/application?page=1&size=${SIZE}`, authHeaders(session));
  check(res, {
    'status 200': (r) => r.status === 200,
    [`page has ${SIZE} items`]: (r) => r.status === 200 && r.json('result.content').length === SIZE,
    // 자소서가 실제로 붙어 나오는지(시드 오류로 자소서가 비면 측정이 무의미해진다)
    'every item has resumeId': (r) => r.status === 200 && r.json('result.content').every((it) => it.resumeId != null),
  });
}
