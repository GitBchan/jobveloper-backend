#!/usr/bin/env bash
# 수정 전/후 같은 조건으로 측정하고 결과를 load-test/local-results/<label>/ 에 남긴다.
# 사전 조건: docker compose up, ./load-test/run-app.sh 실행 중, ./load-test/seed.sh 완료
# 사용법: ./load-test/measure.sh before|after
#         ONLY=list ./load-test/measure.sh <label>   # 공고 목록만
set -euo pipefail
umask 077
ONLY="${ONLY:-all}"

LABEL="${1:?label (before|after) required}"
DIR="$(cd "$(dirname "$0")" && pwd)"
[[ "$LABEL" =~ ^[a-zA-Z0-9][a-zA-Z0-9._-]*$ ]] || { echo "Invalid label" >&2; exit 2; }
OUT="$DIR/local-results/$LABEL"
APP_LOG="$DIR/logs/sql-count.log"
BASE_URL="${BASE_URL:-http://localhost:8080}"
mkdir -p "$OUT"
[[ -r "$APP_LOG" ]] || { echo "Start run-app.sh first" >&2; exit 1; }

run_k6() {
  local name="$1" script="$2" status=0
  # k6의 handleSummary만 stdout에 출력한다. 원시 응답과 진단 로그는 보관하지 않는다.
  k6 run --quiet --log-output=none "$DIR/k6/$script.js" > "$OUT/$name.json" || status=$?
  if (( status != 0 )); then
    echo "k6 $name failed (exit $status)" >&2
    return "$status"
  fi
}

REDIS=(docker compose -f "$DIR/docker-compose.yml" exec -T redis redis-cli)
RATE_KEY="rate:startInterview:lt-b@example.com"

source "$DIR/session.sh"

{
  echo "label=$LABEL"
  echo "date=$(date '+%Y-%m-%d %H:%M:%S %z')"
  echo "commit=$(git -C "$DIR/.." rev-parse --short HEAD) dirty=$(git -C "$DIR/.." status --porcelain -- src | wc -l | tr -d ' ')"
  echo "k6=$(k6 version | head -1)"
  echo "machine=$(sysctl -n machdep.cpu.brand_string 2>/dev/null) / $(sysctl -n hw.ncpu) cores"
} > "$OUT/env.txt"

if [[ "$ONLY" == "all" ]]; then
############################################
# 1) 면접 시작 한도: 동시 요청
############################################
echo "== rate limit: concurrent burst"
"${REDIS[@]}" DEL "$RATE_KEY" > /dev/null
run_k6 rate-limit-burst rate-limit-start-interview
{
  echo "count=$("${REDIS[@]}" GET "$RATE_KEY")"
  echo "ttl=$("${REDIS[@]}" TTL "$RATE_KEY")"
} | tee "$OUT/rate-limit-burst-redis.txt"
cat "$OUT/rate-limit-burst.json"

############################################
# 2) 면접 시작 한도: 순차 요청 후 TTL 유지 여부
############################################
echo "== rate limit: sequential TTL"
"${REDIS[@]}" DEL "$RATE_KEY" > /dev/null
session=$(login lt-b@example.com)
read -r TOKEN_B USER_B _ <<< "$session"
unset session
: > "$OUT/rate-limit-ttl.txt"
for i in 1 2 3; do
  code=$(authenticated_request "$TOKEN_B" "$USER_B" "" -w "%{http_code}" -X POST "$BASE_URL/api/interview/start" \
    -H 'Content-Type: application/json' \
    -d "{\"applicationId\": $((910000 + i)), \"interviewType\": \"ONYX\"}")
  echo "request#$i status=$code count=$("${REDIS[@]}" GET "$RATE_KEY") ttl=$("${REDIS[@]}" TTL "$RATE_KEY")" | tee -a "$OUT/rate-limit-ttl.txt"
done
"${REDIS[@]}" DEL "$RATE_KEY" > /dev/null
fi

############################################
# 3) 지원 공고 목록: 요청 1건당 SQL 수 + 부하
############################################
session=$(login lt-a@example.com)
read -r TOKEN_A USER_A _ <<< "$session"
unset session
echo "size,sql_statements_per_request" > "$OUT/application-list-sql.csv"
for SIZE in 1 10 20; do
  sleep 1
  before=$(grep -c '^Hibernate:' "$APP_LOG" || true)
  authenticated_request "$TOKEN_A" "$USER_A" "" -f "$BASE_URL/api/application?page=1&size=$SIZE"
  sleep 1
  after=$(grep -c '^Hibernate:' "$APP_LOG" || true)
  (( after > before )) || { echo "No SQL markers for size=$SIZE" >&2; exit 1; }
  echo "$SIZE,$((after - before))" | tee -a "$OUT/application-list-sql.csv"
done

for SIZE in 1 10 20; do
  echo "== application list k6 size=$SIZE"
  SIZE=$SIZE run_k6 "application-list-size$SIZE" application-list
  python3 - "$OUT/application-list-size$SIZE.json" "$SIZE" <<'PY'
import json, sys
m = json.load(open(sys.argv[1]))["metrics"]
d = m["http_req_duration{phase:measure}"]
r = m["http_reqs{phase:measure}"]
c = m["checks{phase:measure}"]
print(f"size={sys.argv[2]} reqs={r['count']} rps={r['rate']:.1f} "
      f"avg={d['avg']:.1f}ms p95={d['p(95)']:.1f}ms p99={d['p(99)']:.1f}ms checks={c['rate']*100:.2f}%")
PY
done | tee "$OUT/application-list-summary.txt"

echo "results -> $OUT"
