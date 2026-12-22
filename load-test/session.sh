#!/usr/bin/env bash
# measure.sh와 repro-before.sh에서 함께 사용한다.
# 쿠키와 응답 본문은 메모리에서만 처리한다.
login() {
  printf %s "username=$1&password=loadtest1234!" |
    curl -qfs -i "$BASE_URL/api/user/login" --data-binary @- |
    python3 -c 'import json,sys,http.cookies
sys.tracebacklimit = 0
headers,body=sys.stdin.buffer.read().split(b"\r\n\r\n",1)
cookies=http.cookies.SimpleCookie()
for line in headers.splitlines():
    if line.lower().startswith(b"set-cookie:"):
        cookies.load(line.split(b":",1)[1].strip().decode())
data=json.loads(body)
token=data["accessToken"]
cookie=cookies["refreshToken"].coded_value if "refreshToken" in cookies else ""
if not token or any(c.isspace() for c in token+cookie):
    sys.exit("Invalid login response")
print(token, int(data["userId"]), cookie)'
}

# 인증 헤더는 curl 명령행에 노출하지 않고 표준 입력으로 전달한다.
authenticated_request() {
  local token="$1" user="$2" cookie="$3"
  shift 3
  {
    printf 'Authorization: Bearer %s\nuserId: %s\n' "$token" "$user"
    if [[ -n "$cookie" ]]; then
      printf 'Cookie: refreshToken=%s\n' "$cookie"
    fi
  } | curl -qs -o /dev/null -H @- "$@"
}
