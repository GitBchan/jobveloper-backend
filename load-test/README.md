# 성능 측정 재현 방법

[README](../README.md)의 수치는 로컬 MySQL과 Redis에서 측정했다. 1번으로 현재 코드를 확인하고, 필요에 따라 2번의 전후 비교나 3번의 HTTP 부하 테스트를 실행한다. 끝나면 4번에서 컨테이너를 종료한다. 모든 명령은 저장소 최상위 폴더에서 실행한다.

## 1. 현재 코드 테스트

JDK 17과 Docker Compose v2가 필요하다. MySQL 8은 `127.0.0.1:13306`, Redis 7은 `127.0.0.1:16379`에서 실행한다. 테스트가 데이터를 지우므로 반드시 [테스트용 Compose 파일](docker-compose.yml)을 사용한다. 앱과 다른 테스트는 미리 종료한다.

```bash
docker compose -f load-test/docker-compose.yml up -d --wait
./gradlew clean test bootJar
grep -hE '(QUERY_COUNT|HIKARI|RATE_LIMIT)_MEASURE' build/test-results/test/TEST-*.xml
```

[통합 테스트 설정](../src/test/resources/application-test.yml)은 MySQL `jobveloper_test`와 Redis DB 1을 사용한다. 테스트별 결과는 `build/reports/tests/test/index.html`에서 볼 수 있다.

| 테스트 | 측정 방법 | 확인할 값 |
|---|---|---|
| [공고 목록과 검색](../src/test/java/org/nexusscode/backend/application/ApplicationListQueryCountTest.java) | 본인 공고 25건과 다른 사용자 공고 5건을 준비하고 첫 페이지를 1·10·20건씩 조회한다. Hibernate의 `prepareStatementCount` 증가량을 센다. | 각 요청의 `statements`가 3 이하이고 본인 공고와 연결된 자기소개서 ID가 맞아야 한다. |
| [음성 답변 평가](../src/test/java/org/nexusscode/backend/interview/AdviceGenerationTest.java) | `sttDoesNotHoldConnection`에서 커넥션 10개로 답변 20건을 동시에 평가한다. 음성 인식은 500ms 뒤에 끝나고 GPT는 정해 둔 답을 반환한다. | `done=20`, `usageAvgMs`와 `maxProbeMs` 각각 100ms 미만, `elapsedMs` 800ms 미만 |
| [면접 시작 횟수](../src/test/java/org/nexusscode/backend/interview/InterviewStartRateLimitTest.java) | 한 사용자가 서로 다른 공고 ID로 동시에 20번 요청한다. 별도 테스트에서 키 만료와 만료 후 재시도도 확인한다. | `passed=5`, `counter=5`, `ttl`은 약 86,400초 |

실제 GPT 호출 경로의 트랜잭션 범위는 [GptTransactionTest](../src/test/java/org/nexusscode/backend/interview/GptTransactionTest.java)에서 따로 확인한다. 이 테스트는 `GeneratorService`와 `GPTClient`를 거쳐 `ChatClient.call`을 호출하는 순간에 활성 트랜잭션과 스레드에 연결된 JDBC 리소스가 모두 없는지 검사한다. OpenAI에는 요청을 보내지 않는다.

## 2. 변경 전후 비교하기

현재 소스와 테스트를 임시 폴더 두 곳에 복사한다. `before`에서만 팀 프로젝트 종료 시점(`c6480dc`)의 공고 조회, 면접 시작 한도, 답변 평가 코드를 사용한다. 현재 면접 서비스가 호출하는 소유권 확인 메서드는 두 버전에 모두 둔다. 따라서 이 비교는 세 기능에 한정된다.

아래 두 블록은 같은 셸에서 실행한다. `git cat-file`이 실패하면 해당 커밋이 로컬에 있는지 먼저 확인한다.

```bash
git cat-file -e 'c6480dc^{commit}'
work=$(mktemp -d)
for variant in before after; do
  mkdir "$work/$variant"
  cp -R build.gradle settings.gradle gradle gradlew src "$work/$variant/"
done
base=src/main/java/org/nexusscode/backend
for file in application/dto/ApplicationSimpleDto.java \
            application/repository/JobApplicationRepository.java \
            application/service/ApplicationService.java \
            global/aop/limit/RateLimitAspect.java \
            interview/service/InterviewAsyncService.java; do
  git show "c6480dc:$base/$file" > "$work/before/$base/$file"
done
repo=application/repository/JobApplicationRepository.java
sed '/void deleteAllByUser/i\
    boolean existsByIdAndUser_Id(Long id, Long userId);
' "$work/before/$base/$repo" > "$work/repo.java"
mv "$work/repo.java" "$work/before/$base/$repo"
```

```bash
for variant in before after; do
  (
    cd "$work/$variant" || exit 1
    ./gradlew --no-daemon test --rerun-tasks \
      --tests '*ApplicationListQueryCountTest' \
      --tests '*AdviceGenerationTest.sttDoesNotHoldConnection' \
      --tests '*InterviewStartRateLimitTest.concurrentRequestsRespectLimit'
  ) || echo "$variant 테스트 결과와 실패 원인을 확인하세요."
  grep -hE '(QUERY_COUNT|HIKARI|RATE_LIMIT)_MEASURE' "$work/$variant"/build/test-results/test/TEST-*.xml
done
```

두 버전에 같은 통과 기준을 적용한다. `before`에서 `BUILD FAILED`가 나오면 각 테스트의 실패 사유를 확인한다. 이번 비교에서는 SQL 횟수 6건, 평균 커넥션 사용 시간 1건, 한도 통과 건수 1건이 기준을 벗어났다. 컴파일 오류나 DB 연결 실패는 측정 결과에서 제외한다. `after`에서는 8건 모두 통과했다.

### 2026년 12월 22일 비교 결과

| 항목 | 이전 구현 | 현재 구현 |
|---|---:|---:|
| 목록 SQL 횟수 (1·10·20건) | 5·23·43 | 3·3·3 |
| 검색 SQL 횟수 (1·10·20건) | 5·23·43 | 3·3·3 |
| 평가 완료 건수 | 20 | 20 |
| 커넥션 사용 시간 합계 (`usageTotalMs`) | 10,835ms | 963ms |
| 커넥션 대여 횟수 (`usageCount`) | 42 | 104 |
| 한 번 빌릴 때 평균 사용 시간 (`usageAvgMs`) | 258.0ms | 9.3ms |
| `SELECT 1` 최대 소요 시간 (`maxProbeMs`) | 565ms | 36ms |
| 평가 20건 처리 시간 (`elapsedMs`) | 1,086ms | 610ms |
| 면접 시작 한도를 통과한 요청 | 20건 | 5건 |
| Redis에 기록된 횟수 | 1회 | 5회 |

`usageTotalMs`는 측정 구간에 HikariCP의 `hikaricp.connections.usage` 누적 시간이 얼마나 늘었는지 나타낸다. 여러 커넥션을 동시에 쓰면 합계가 실제 경과 시간보다 길어진다. 평가 도중 약 20ms 간격으로 실행한 `SELECT 1`과 완료 상태 조회도 포함한다. `maxProbeMs`에는 커넥션을 기다리는 시간과 쿼리 실행 시간이 모두 들어간다.

위 수치는 두 버전을 한 번씩 실행한 결과다. 같은 날 전체 테스트를 실행했을 때는 현재 구현의 커넥션 사용 시간 합계가 615ms, 처리 시간이 564ms였다. 실행 환경과 동시 요청 순서에 따라 값이 달라지므로 여러 번 실행할 때는 각 실행의 합계와 처리 시간을 함께 비교한다.

## 3. 앱을 띄워 HTTP와 k6로 확인하기

Bash, curl, Python 3, k6가 필요하다. 1번에서 빌드한 JAR을 사용한다. [실행 스크립트](run-app.sh)는 일회용 JWT 키를 만들고 외부 서비스에는 테스트용 설정을 사용한다. 운영 키와 운영 데이터는 사용하지 않는다.

첫 번째 터미널에서 앱을 시작하고 `Application ready`가 나올 때까지 기다린다.

```bash
./load-test/run-app.sh --server.address=127.0.0.1 --server.port=18081
```

두 번째 터미널에서 테스트 계정 A와 B를 만들고 A에게 공고와 자기소개서 200쌍을 추가한다. [seed.sh](seed.sh)를 다시 실행하면 테스트 계정의 기존 데이터가 초기화된다.

```bash
export BASE_URL=http://127.0.0.1:18081
./load-test/seed.sh 200
label="local-$(date +%Y%m%d-%H%M%S)"
./load-test/repro-before.sh "$label"
./load-test/measure.sh "$label"
```

[measure.sh](measure.sh)는 목록 크기별로 가상 사용자 10명이 10초간 예열한 뒤 30초간 요청을 보낸다. 동작만 빠르게 확인하려면 마지막 명령에 `VUS=1 WARMUP=1s DURATION=2s`를 앞에 붙인다. 목록만 측정하려면 `ONLY=list`를 붙인다.

결과는 `load-test/local-results/<label>/`에 저장한다. 이름은 영문자나 숫자로 시작하고 영문자, 숫자, 점, 밑줄, 하이픈만 쓸 수 있다. 같은 이름을 쓰면 이전 파일을 덮어쓴다.

| 파일 | 읽는 방법 |
|---|---|
| `repro.txt` | A가 상세 조회로 캐시를 채운 뒤 B가 같은 면접을 조회하거나 삭제하면 모두 404다. A의 조회·삭제와 토큰 갱신은 200이다. |
| `rate-limit-burst.json`, `rate-limit-burst-redis.txt` | 20건 중 15건이 429로 차단된다. 나머지 5건은 존재하지 않는 공고를 요청해 404가 된다. 실제 면접 생성 건수와 구분한다. |
| `rate-limit-ttl.txt` | 세 번 연속 요청해도 남은 만료 시간이 양수여야 한다. Redis에서 -1은 만료 시간 없이 키가 남았다는 뜻이다. |
| `application-list-sql.csv` | 요청 전후 `logs/sql-count.log`의 SQL 표시 줄 수 차이다. 다른 요청이 섞이면 다시 측정한다. 표시가 없으면 스크립트가 중단된다. |
| `application-list-summary.txt` | 예열을 제외한 요청 수, 초당 요청 수, 평균·p95·p99 응답 시간과 검사 통과율을 확인한다. |

k6의 `handleSummary`는 집계값만 남긴다. 세션 정보가 포함될 수 있는 `--summary-export`는 사용하지 않는다. HTTP 기록에는 본문과 쿠키를 남기지 않는다. 새 결과 폴더는 Git에서 제외한다. 공유할 때는 필요한 수치만 옮긴다.

## 4. 종료하기

앱을 실행했다면 첫 번째 터미널에서 Ctrl+C로 종료한다. 아래 명령을 실행하면 일회용 MySQL과 Redis 데이터가 사라진다. 2번에서 만든 임시 폴더는 `echo "$work"`로 경로를 확인한 뒤 삭제한다.

```bash
docker compose -f load-test/docker-compose.yml down
```

## 2026년 11월 측정 기록

당시 [변경 전](results/before/tests.txt)과 [변경 후](results/after/tests.txt)의 `HIKARI_MEASURE` 중 `usageTotalMs`가 있는 행을 비교했다. 커넥션 사용 시간 합계는 10,385ms에서 521ms로, 평가 20건 처리 시간은 1,038ms에서 550ms로 줄었다.

| 폴더 | 기록 |
|---|---|
| [before](results/before/), [before-rerun](results/before-rerun/), [before-noshowsql](results/before-noshowsql/) | 변경 전 HTTP·k6 결과와 [목록 SQL 횟수](results/before/application-list-sql.csv) |
| [after](results/after/), [after-noshowsql](results/after-noshowsql/) | 첫 수정 후 측정 |
| [before-remaining](results/before-remaining/), [after-remaining](results/after-remaining/), [after-remaining-k6](results/after-remaining-k6/) | 후처리와 로그인 수정 전후 테스트, [목록 SQL 재측정](results/after-remaining-k6/application-list-sql.csv), [미처리 답변 복구 시도](results/after-remaining-k6/advice-recovery-e2e.txt) |
| [before-review](results/before-review/), [after-review](results/after-review/), [after-review-k6](results/after-review-k6/) | 코드 리뷰 전후 테스트, [면접 시작 한도](results/after-review-k6/rate-limit-burst.txt), 복구 쿼리 실행 계획 |
| [invalid](results/invalid/) | 자기소개서가 한 건도 없어 비교에서 제외한 결과 |
