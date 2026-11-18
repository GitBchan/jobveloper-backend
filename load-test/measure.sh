#!/usr/bin/env bash
# 수정 전/후 같은 조건으로 측정하고 결과를 load-test/results/<label>/ 에 남긴다.
# 사전 조건: docker compose up, ./load-test/run-app.sh 실행 중, ./load-test/seed.sh 완료
# 사용법: ./load-test/measure.sh before|after
#         ONLY=list ./load-test/measure.sh <label>   # 공고 목록만
set -euo pipefail
ONLY="${ONLY:-all}"

LABEL="${1:?label (before|after) required}"
DIR="$(cd "$(dirname "$0")" && pwd)"
OUT="$DIR/results/$LABEL"
APP_LOG="$DIR/logs/app.log"
BASE_URL="${BASE_URL:-http://localhost:8080}"
mkdir -p "$OUT"

REDIS=(docker compose -f "$DIR/docker-compose.yml" exec -T redis redis-cli)
RATE_KEY="rate:startInterview:lt-b@example.com"

login() {
  curl -s -X POST "$BASE_URL/api/user/login" -d "username=$1&password=loadtest1234!" \
    | python3 -c 'import json,sys; d=json.load(sys.stdin); print(d["accessToken"], d["userId"])'
}

{
  echo "label=$LABEL"
  echo "date=$(date '+%Y-%m-%d %H:%M:%S %z')"
  echo "commit=$(git -C "$DIR/.." rev-parse --short HEAD) dirty=$(git -C "$DIR/.." status --porcelain -- src | wc -l | tr -d ' ')"
  echo "jar=$(ps -o command= -p "$(pgrep -f 'java -jar' | head -1)" 2>/dev/null | awk '{print $3}')"
  echo "k6=$(k6 version | head -1)"
  echo "machine=$(sysctl -n machdep.cpu.brand_string 2>/dev/null) / $(sysctl -n hw.ncpu) cores"
} > "$OUT/env.txt"

if [[ "$ONLY" == "all" ]]; then
############################################
# 1) 면접 시작 한도: 동시 요청
############################################
echo "== rate limit: concurrent burst"
"${REDIS[@]}" DEL "$RATE_KEY" > /dev/null
k6 run --quiet --summary-export "$OUT/rate-limit-burst.json" "$DIR/k6/rate-limit-start-interview.js" \
  > "$OUT/rate-limit-burst.txt" 2>&1 || true
{
  echo "redis GET  $RATE_KEY -> $("${REDIS[@]}" GET "$RATE_KEY")"
  echo "redis TTL  $RATE_KEY -> $("${REDIS[@]}" TTL "$RATE_KEY")"
} | tee "$OUT/rate-limit-burst-redis.txt"
grep -E "passed_limiter|rejected_429|other_status" "$OUT/rate-limit-burst.txt" || true

############################################
# 2) 면접 시작 한도: 순차 요청 후 TTL 유지 여부
############################################
echo "== rate limit: sequential TTL"
"${REDIS[@]}" DEL "$RATE_KEY" > /dev/null
read -r TOKEN_B USER_B <<< "$(login lt-b@example.com)"
: > "$OUT/rate-limit-ttl.txt"
for i in 1 2 3; do
  code=$(curl -s -o /dev/null -w "%{http_code}" -X POST "$BASE_URL/api/interview/start" \
    -H "Authorization: Bearer $TOKEN_B" -H "userId: $USER_B" -H 'Content-Type: application/json' \
    -d "{\"applicationId\": $((910000 + i)), \"interviewType\": \"ONYX\"}")
  echo "request#$i status=$code count=$("${REDIS[@]}" GET "$RATE_KEY") ttl=$("${REDIS[@]}" TTL "$RATE_KEY")" | tee -a "$OUT/rate-limit-ttl.txt"
done
"${REDIS[@]}" DEL "$RATE_KEY" > /dev/null
fi

############################################
# 3) 지원 공고 목록: 요청 1건당 SQL 수 + 부하
############################################
read -r TOKEN_A USER_A <<< "$(login lt-a@example.com)"
echo "size,sql_statements_per_request" > "$OUT/application-list-sql.csv"
for SIZE in 1 10 20; do
  sleep 1
  before=$(grep -c '^Hibernate:' "$APP_LOG" || true)
  curl -s -o /dev/null "$BASE_URL/api/application?page=1&size=$SIZE" -H "Authorization: Bearer $TOKEN_A" -H "userId: $USER_A"
  sleep 1
  after=$(grep -c '^Hibernate:' "$APP_LOG" || true)
  echo "$SIZE,$((after - before))" | tee -a "$OUT/application-list-sql.csv"
done

for SIZE in 1 10 20; do
  echo "== application list k6 size=$SIZE"
  SIZE=$SIZE k6 run --quiet --summary-export "$OUT/application-list-size$SIZE.json" "$DIR/k6/application-list.js" \
    > "$OUT/application-list-size$SIZE.txt" 2>&1 || true
  python3 - "$OUT/application-list-size$SIZE.json" "$SIZE" <<'PY'
import json, sys
m = json.load(open(sys.argv[1]))["metrics"]
d = m["http_req_duration{phase:measure}"]
r = m["http_reqs{phase:measure}"]
c = m["checks{phase:measure}"]
print(f"size={sys.argv[2]} reqs={r['count']} rps={r['rate']:.1f} "
      f"avg={d['avg']:.1f}ms p95={d['p(95)']:.1f}ms p99={d['p(99)']:.1f}ms checks={c['value']*100:.2f}%")
PY
done | tee "$OUT/application-list-summary.txt"

echo "results -> $OUT"
