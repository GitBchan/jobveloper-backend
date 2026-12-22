# 공고 목록과 검색의 N+1 문제

[Jobveloper](../README.md) · 프로젝트 종료 후 개인 개선 · [측정 조건과 재현 방법](../load-test/README.md)

공고 목록에는 자기소개서 ID와 첨삭 상태만 필요했습니다. 기존 코드는 공고를 읽을 때 연결된 자기소개서를 불러온 뒤, 응답을 만들면서 공고마다 같은 자기소개서를 다시 조회했습니다.

공고와 자기소개서를 `LEFT JOIN`하고 필요한 값만 DTO로 조회했습니다. 자기소개서를 아직 쓰지 않은 공고도 목록에 남습니다. 한 페이지에 1건, 10건, 20건을 표시할 때 각각 5번, 23번, 43번 실행되던 SQL이 세 경우 모두 3번으로 줄었습니다. 사용자 확인, 목록 조회, 전체 건수 조회에 한 번씩입니다.

[조회 쿼리](../src/main/java/org/nexusscode/backend/application/repository/JobApplicationRepository.java) · [목록·검색 테스트](../src/test/java/org/nexusscode/backend/application/ApplicationListQueryCountTest.java)

| 한 페이지의 공고 수 | 변경 전 SQL | 변경 후 SQL |
|---|---:|---:|
| 1건 | 5회 | 3회 |
| 10건 | 23회 | 3회 |
| 20건 | 43회 | 3회 |

목록과 검색 모두 같은 결과가 나왔습니다. 테스트에서는 본인 공고 25건과 다른 사용자의 공고 5건을 준비하고, 첫 페이지를 조회할 때 실행한 SQL 수와 응답에 담긴 공고 및 자기소개서 ID를 확인했습니다.
