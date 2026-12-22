# 면접 시작 횟수 제한과 답변 중복 제출

[Jobveloper](../README.md) · 프로젝트 종료 후 개인 개선 · [측정 조건과 재현 방법](../load-test/README.md)

## 면접 시작 횟수 제한

사용자당 24시간에 5회로 제한했지만, 동시에 보낸 20건이 모두 통과했습니다. Redis에서 사용 횟수를 읽고 저장하는 사이에 여러 요청이 같은 값을 읽어, 최종 횟수는 1회로 기록됐습니다.

Lua 스크립트에서 한도 확인과 횟수 증가, 만료 설정을 한 번에 처리했습니다. 수정 후에는 5건만 통과했고 나머지 15건은 HTTP 429로 차단됐습니다. 테스트에는 존재하지 않는 공고 ID를 써서 통과한 5건도 면접을 생성하기 전에 404로 끝났습니다.

[한도 검사](../src/main/java/org/nexusscode/backend/global/aop/limit/RateLimitAspect.java) · [동시 요청·만료 테스트](../src/test/java/org/nexusscode/backend/interview/InterviewStartRateLimitTest.java) · [k6 결과](../load-test/results/after-review-k6/rate-limit-burst.txt)

동일한 공고에 요청을 보내면 팀 프로젝트 때 적용한 Redisson 락 때문에 요청이 순서대로 처리될 수 있습니다. 사용자별 한도를 검증하기 위해 요청마다 다른 공고 ID를 사용했습니다.

## 답변 재전송과 건너뛰기

제출과 건너뛰기에 같은 락을 걸고 커밋이 끝난 뒤 해제합니다. 같은 녹음 파일 경로로 다시 요청하면 기존 답변 ID를 돌려줍니다. 다른 음성을 제출하거나 제출 후 건너뛰면 409를 반환합니다. [제출 처리](../src/main/java/org/nexusscode/backend/interview/service/InterviewServiceImpl.java) · [동시성 테스트](../src/test/java/org/nexusscode/backend/interview/DuplicateAnswerTest.java)

## 인증과 접근 권한

JWT의 `token_use` 값으로 액세스 토큰과 리프레시 토큰을 구분합니다. 면접 상세 정보는 사용자별로 캐시를 분리했습니다.

회고를 분석하기 전과 결과를 저장하기 전에 소유자를 확인합니다. 녹음 파일은 사용자별 경로로 구분하고, 질문 음성은 해당 면접의 소유자에게만 다운로드 주소를 발급합니다. [회고 분석](../src/main/java/org/nexusscode/backend/applicationReportMemo/service/ApplicationReportMemoService.java) · [소유권 테스트](../src/test/java/org/nexusscode/backend/interview/InterviewOwnershipTest.java)
