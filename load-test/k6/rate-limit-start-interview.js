// 면접 시작 한도(하루 5회) 동시성 검증.
// 같은 사용자가 BURST건을 동시에 보냈을 때 한도를 통과한 요청 수(=429가 아닌 응답)를 센다.
//
// - applicationId는 요청마다 다르게 준다. 같은 값이면 @RedissonLock 키가 같아져 요청이 직렬화되고,
//   한도 로직의 경합 여부와 무관하게 결과가 정해지기 때문이다.
// - 존재하지 않는 applicationId라서 한도를 통과한 요청은 자소서 조회에서 404로 끝난다.
//   GPT·TTS·S3까지 가지 않으므로 외부 API 호출이 없다.
import http from 'k6/http';
export { handleSummary } from './lib/summary.js';
import { Counter } from 'k6/metrics';
import { login, authHeaders, BASE_URL } from './lib/auth.js';

const BURST = Number(__ENV.BURST || 20);
const LIMIT = 5;

const passedLimiter = new Counter('passed_limiter');
const rejected429 = new Counter('rejected_429');
const otherStatus = new Counter('other_status');

export const options = {
  scenarios: {
    burst: {
      executor: 'per-vu-iterations',
      vus: BURST,
      iterations: 1,
      maxDuration: '30s',
    },
  },
  thresholds: {
    // 한도를 넘겨 통과한 요청이 있으면 실패로 표시한다.
    passed_limiter: [`count<=${LIMIT}`],
  },
};

export function setup() {
  return login(__ENV.EMAIL || 'lt-b@example.com');
}

export default function (session) {
  const applicationId = 900000 + __VU;
  const res = http.post(
    `${BASE_URL}/api/interview/start`,
    JSON.stringify({ applicationId, interviewType: 'ONYX' }),
    authHeaders(session, { 'Content-Type': 'application/json' }),
  );

  if (res.status === 429) {
    rejected429.add(1);
  } else {
    passedLimiter.add(1);
    if (res.status !== 404) otherStatus.add(1, { status: String(res.status) });
  }
}
