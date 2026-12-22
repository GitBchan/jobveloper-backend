#!/usr/bin/env bash
# 부하 테스트가 아닌 항목(1·4·8)을 HTTP로 재현해 기록한다.
# 사용법: ./load-test/repro-before.sh before|after   (seed.sh 이후 실행)
set -euo pipefail
umask 077

LABEL="${1:?label (before|after) required}"
DIR="$(cd "$(dirname "$0")" && pwd)"
[[ "$LABEL" =~ ^[a-zA-Z0-9][a-zA-Z0-9._-]*$ ]] || { echo "Invalid label" >&2; exit 2; }
OUT="$DIR/local-results/$LABEL/repro.txt"
BASE_URL="${BASE_URL:-http://localhost:8080}"
MYSQL=(docker compose -f "$DIR/docker-compose.yml" exec -T mysql mysql --default-character-set=utf8mb4 -ult -plt jobveloper_lt --silent --skip-column-names)
mkdir -p "$(dirname "$OUT")"
: > "$OUT"
log() { echo "$*" | tee -a "$OUT"; }

source "$DIR/session.sh"
session=$(login lt-a@example.com)
read -r TOKEN_A USER_A REFRESH_A <<< "$session"
[[ -n "$REFRESH_A" ]] || { echo "Missing refresh cookie" >&2; exit 1; }
session=$(login lt-b@example.com)
read -r TOKEN_B USER_B _ <<< "$session"
unset session

# A 소유의 면접 세션 2개(질문·요약 포함)를 만든다.
APP_A="$("${MYSQL[@]}" -e "SELECT MIN(id) FROM job_applications WHERE user_id=$USER_A" 2>/dev/null)"
"${MYSQL[@]}" 2>/dev/null <<SQL
DELETE f FROM answer_feedback f JOIN interview_answer a ON f.answer_id=a.id JOIN interview_question q ON a.question_id=q.id JOIN interview_session s ON q.session_id=s.id WHERE s.user_id=$USER_A;
DELETE a FROM interview_answer a JOIN interview_question q ON a.question_id=q.id JOIN interview_session s ON q.session_id=s.id WHERE s.user_id=$USER_A;
DELETE q FROM interview_question q JOIN interview_session s ON q.session_id=s.id WHERE s.user_id=$USER_A;
DELETE m FROM interview_summary m JOIN interview_session s ON m.session_id=s.id WHERE s.user_id=$USER_A;
DELETE FROM interview_session WHERE user_id=$USER_A;
INSERT INTO interview_session (created_at, modified_at, additional_question, question_count, saved, title, voice, application_id, user_id)
VALUES (NOW() - INTERVAL 1 DAY, NOW() - INTERVAL 1 DAY, b'0', 1, b'0', 'A의 첫 면접', 'ONYX', $APP_A, $USER_A),
       (NOW(), NOW(), b'0', 1, b'0', 'A의 두 번째 면접', 'ONYX', $APP_A, $USER_A);
INSERT INTO interview_question (created_at, modified_at, question_text, intent_text, interview_type, seq, session_id)
SELECT NOW(), NOW(), 'A만 봐야 하는 질문', '의도', 'TECHNICAL', 0, id FROM interview_session WHERE user_id=$USER_A;
INSERT INTO interview_summary (created_at, modified_at, overall_assessment, session_id)
SELECT NOW(), NOW(), 'A의 면접 총평(비공개)', id FROM interview_session WHERE user_id=$USER_A;
INSERT INTO interview_answer (created_at, modified_at, answer_status, audio_length, cheated, transcript, question_id)
SELECT NOW(), NOW(), 'DONE', 30, b'0', 'A의 답변 내용(비공개)', q.id
FROM interview_question q JOIN interview_session s ON q.session_id=s.id WHERE s.user_id=$USER_A;
INSERT INTO answer_feedback (created_at, modified_at, feedback_text, complete_answer, question_fulfilled, answer_id)
SELECT NOW(), NOW(), 'A의 답변 피드백(비공개)', b'1', b'1', a.id
FROM interview_answer a JOIN interview_question q ON a.question_id=q.id JOIN interview_session s ON q.session_id=s.id WHERE s.user_id=$USER_A;
SQL
SESSION_A="$("${MYSQL[@]}" -e "SELECT MIN(id) FROM interview_session WHERE user_id=$USER_A" 2>/dev/null)"
req() {
  authenticated_request "$3" "$4" "" -w '%{http_code}' -X "$1" "$2"
}

log ""
log "## 1. 남의 면접 조회·삭제"
log "A 상세 조회(캐시 채움): $(req GET "$BASE_URL/api/interview/$SESSION_A/detail" "$TOKEN_A" "$USER_A")"
log "B가 A 세션 상세 조회:  $(req GET "$BASE_URL/api/interview/$SESSION_A/detail" "$TOKEN_B" "$USER_B")"
log "B가 A 세션 삭제:       $(req DELETE "$BASE_URL/api/interview/$SESSION_A/delete?userId=$USER_B" "$TOKEN_B" "$USER_B")"
log "B 삭제 요청 뒤 A 세션 DB 존재: $("${MYSQL[@]}" -e "SELECT COUNT(*) FROM interview_session WHERE id=$SESSION_A" 2>/dev/null)"
log "A가 자기 세션 삭제:    $(req DELETE "$BASE_URL/api/interview/$SESSION_A/delete?userId=$USER_A" "$TOKEN_A" "$USER_A")"
log "A 삭제 요청 뒤 A 세션 DB 존재: $("${MYSQL[@]}" -e "SELECT COUNT(*) FROM interview_session WHERE id=$SESSION_A" 2>/dev/null)"

log ""
log "## 8. 이어하기·최근 면접 (A는 세션 $("${MYSQL[@]}" -e "SELECT COUNT(*) FROM interview_session WHERE user_id=$USER_A" 2>/dev/null)개)"
log "이어하기 GET /api/interview/{id}/connection: $(req GET "$BASE_URL/api/interview/$APP_A/connection" "$TOKEN_A" "$USER_A")"
log "최근 면접 GET /api/interview/recent:          $(req GET "$BASE_URL/api/interview/recent" "$TOKEN_A" "$USER_A")"

log ""
log "## 4. 토큰 갱신"
code=$(authenticated_request "$TOKEN_A" "$USER_A" "$REFRESH_A" -w '%{http_code}' -X POST "$BASE_URL/api/member/refresh")
log "갱신 요청 HTTP $code"
