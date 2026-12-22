// setup_data에는 로그인 세션이 들어 있으므로 필요한 수치만 새 객체로 만든다.
const fields = {
  'http_req_duration{phase:measure}': ['avg', 'p(95)', 'p(99)'],
  'http_reqs{phase:measure}': ['count', 'rate'],
  'checks{phase:measure}': ['rate'],
  passed_limiter: ['count'],
  rejected_429: ['count'],
  other_status: ['count'],
};

export function handleSummary(data) {
  const metrics = {};
  for (const [name, keys] of Object.entries(fields)) {
    const metric = data.metrics[name];
    if (!metric) continue;
    metrics[name] = {};
    for (const key of keys) {
      const value = metric.values[key];
      if (Number.isFinite(value)) metrics[name][key] = value;
    }
  }
  return { stdout: JSON.stringify({ metrics }, null, 2) + '\n' };
}
