#!/usr/bin/env bash
# 부하·회귀 테스트용으로 앱을 로컬에서 실행한다.
# - DB/Redis는 load-test/docker-compose.yml 의 일회용 컨테이너만 사용한다.
# - 외부 유료 API(OpenAI, AWS, 사람인, CoolSMS, Kakao)는 전부 더미 키 + 127.0.0.1:9(닫힌 포트)로 돌려
#   실수로 호출돼도 외부로 요청이 나가지 않게 한다.
set -euo pipefail
umask 077

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
LOG_DIR="$ROOT/load-test/logs"
mkdir -p "$LOG_DIR"

# JAR=<경로> 로 특정 jar(예: 수정 전 jar)를 실행할 수 있다.
JAR="${JAR:-$(ls "$ROOT"/build/libs/*-SNAPSHOT.jar 2>/dev/null | grep -v plain | head -1 || true)}"
if [[ -z "$JAR" || "${REBUILD:-0}" == "1" ]]; then
  (cd "$ROOT" && ./gradlew bootJar -x test -q)
  JAR="$(ls "$ROOT"/build/libs/*-SNAPSHOT.jar | grep -v plain | head -1)"
fi

BLACKHOLE="http://127.0.0.1:9"

export AWS_ACCESS_KEY_ID=dummy
export AWS_SECRET_ACCESS_KEY=dummy
export AWS_REGION=ap-northeast-2
export AWS_ENDPOINT_URL="$BLACKHOLE"
unset AWS_PROFILE AWS_SESSION_TOKEN || true

JWT_SECRET="$(python3 -c 'import secrets; print(secrets.token_hex(32))')"
export JWT_SECRET
exec java -jar "$JAR" \
  --mysql.host=127.0.0.1:13306 \
  "--mysql.database=jobveloper_lt?allowPublicKeyRetrieval=true&useSSL=false" \
  --mysql.user=lt \
  --mysql.password=lt \
  --redis.host=127.0.0.1 \
  --spring.data.redis.port=16379 \
  --openai.apikey=dummy-openai-key \
  --spring.ai.openai.base-url="$BLACKHOLE" \
  --org.nexusscode.openAITTS.tts-endpoint="$BLACKHOLE/tts" \
  --org.nexusscode.openAIWhisper.whisper-endpoint="$BLACKHOLE/whisper" \
  --saramin.access-key=dummy-saramin-key \
  --saramin.endpoint="$BLACKHOLE/job-search" \
  --coolsms.sender-phone=01000000000 \
  --coolsms.api-key=dummy \
  --coolsms.api-secret=dummy \
  --kakao.rest-api-key=dummy \
  "$@" 2>&1 | awk '
    /^Hibernate:/ { print "Hibernate:"; fflush(); next }
    /Started BackendApplication/ { print "Application ready" > "/dev/stderr" }
    /APPLICATION FAILED TO START/ { print "Application failed to start" > "/dev/stderr" }
  ' > "$LOG_DIR/sql-count.log"
