#!/usr/bin/env bash
# 부하 테스트용 시드 데이터.
# - 사용자: 회원가입 API로 생성 (비밀번호 인코딩을 앱이 하도록)
# - 공고/자소서: 공고 생성 API는 사람인 API를 호출하므로 SQL로 직접 넣는다.
# 사용법: ./load-test/seed.sh [공고 수, 기본 200]
set -euo pipefail
umask 077

BASE_URL="${BASE_URL:-http://localhost:8080}"
APP_COUNT="${1:-200}"
PASSWORD="loadtest1234!"
MYSQL=(docker compose -f "$(dirname "$0")/docker-compose.yml" exec -T mysql mysql --default-character-set=utf8mb4 -ult -plt jobveloper_lt --silent --skip-column-names)

signup() {
  curl -s -o /dev/null -w "%{http_code}" -X POST "$BASE_URL/api/user/signup" \
    -H 'Content-Type: application/json' \
    -d "{\"email\":\"$1\",\"password\":\"$PASSWORD\",\"name\":\"$2\",\"phoneNumber\":\"01000000000\",\"devType\":\"백엔드\",\"experienceLevel\":\"신입\"}"
}

for u in "lt-a@example.com:userA" "lt-b@example.com:userB"; do
  echo "signup ${u##*:} -> $(signup "${u%%:*}" "${u##*:}") (400 = 이미 있음)"
done

USER_A_ID="$("${MYSQL[@]}" -e "SELECT id FROM user WHERE email='lt-a@example.com'" 2>/dev/null)"
[[ "$USER_A_ID" =~ ^[0-9]+$ ]] || { echo "Missing seed user" >&2; exit 1; }

# 실패를 숨기지 않는다(비밀번호 경고만 거른다). 재현 스크립트가 만든 면접 데이터가 공고를 참조하므로 먼저 지운다.
"${MYSQL[@]}" 2> >(grep -v "Using a password" >&2) <<SQL
DELETE f FROM answer_feedback f JOIN interview_answer an ON f.answer_id = an.id JOIN interview_question q ON an.question_id = q.id JOIN interview_session s ON q.session_id = s.id JOIN job_applications a ON s.application_id = a.id WHERE a.user_id = $USER_A_ID;
DELETE an FROM interview_answer an JOIN interview_question q ON an.question_id = q.id JOIN interview_session s ON q.session_id = s.id JOIN job_applications a ON s.application_id = a.id WHERE a.user_id = $USER_A_ID;
DELETE q FROM interview_question q JOIN interview_session s ON q.session_id = s.id JOIN job_applications a ON s.application_id = a.id WHERE a.user_id = $USER_A_ID;
DELETE m FROM interview_summary m JOIN interview_session s ON m.session_id = s.id JOIN job_applications a ON s.application_id = a.id WHERE a.user_id = $USER_A_ID;
DELETE s FROM interview_session s JOIN job_applications a ON s.application_id = a.id WHERE a.user_id = $USER_A_ID;
DELETE r FROM resumes r JOIN job_applications a ON r.application_id = a.id WHERE a.user_id = $USER_A_ID;
DELETE FROM job_applications WHERE user_id = $USER_A_ID;

INSERT INTO job_applications (user_id, saramin_job_id, company_name, job_title, status, experience_level, created_at, modified_at)
WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < $APP_COUNT)
SELECT $USER_A_ID, CONCAT('LT-', n), CONCAT('회사', n), CONCAT('백엔드 개발자 ', n), 'IN_PROGRESS', '신입',
       NOW() - INTERVAL n MINUTE, NOW() - INTERVAL n MINUTE
FROM seq;

INSERT INTO resumes (application_id, user_id, is_saved, feedback_status, ai_count, created_at, modified_at)
SELECT a.id, a.user_id, b'0', 'BEFORE_FEEDBACK', 0, a.created_at, a.created_at
FROM job_applications a WHERE a.user_id = $USER_A_ID;
SQL

echo "applications=$("${MYSQL[@]}" -e "SELECT COUNT(*) FROM job_applications WHERE user_id=$USER_A_ID" 2>/dev/null)" \
     "resumes=$("${MYSQL[@]}" -e "SELECT COUNT(*) FROM resumes WHERE user_id=$USER_A_ID" 2>/dev/null)"
