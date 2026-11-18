import http from 'k6/http';

export const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
export const PASSWORD = 'loadtest1234!';

export function login(email) {
  const res = http.post(`${BASE_URL}/api/user/login`, { username: email, password: PASSWORD });
  if (res.status !== 200) {
    throw new Error(`login failed for ${email}: ${res.status} ${res.body}`);
  }
  const body = res.json();
  return { token: body.accessToken, userId: String(body.userId) };
}

export function authHeaders(session, extra = {}) {
  return {
    headers: {
      Authorization: `Bearer ${session.token}`,
      userId: session.userId,
      ...extra,
    },
  };
}
