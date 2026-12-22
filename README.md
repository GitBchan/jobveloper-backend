# Jobveloper 백엔드

채용 공고와 자기소개서를 바탕으로 AI 모의면접을 진행하는 취업 준비 서비스입니다. 음성으로 답하면 질문별 피드백과 면접 요약을 받을 수 있습니다.

**경기대학교 캡스톤 디자인 · 2025년 3월~6월 · 6명 (백엔드 3명)**

[팀 저장소](https://github.com/nexusscode/backend) · [최종 제출 PR](https://github.com/nexusscode/backend/pull/110)

## 주요 기능

- 채용 공고를 등록하고 지원 현황과 회고를 관리합니다.
- 자기소개서를 작성하고 AI로 문장을 다듬고 내용에 대한 피드백을 받습니다.
- 지원 직무에 맞는 질문과 꼬리 질문에 음성으로 답합니다.
- 보관함에서 자기소개서와 지난 면접의 답변 및 평가를 다시 볼 수 있습니다.

## 팀 프로젝트 담당 업무

백엔드 리드로 모의면접과 면접 보관함을 개발했습니다.

| 영역 | 구현 내용 |
|---|---|
| 모의면접 | 면접 세션 관리, GPT 기반 질문 생성, 질문 음성 재생을 위한 TTS 연동 |
| 답변 평가 | 답변 저장 후 비동기 평가 이벤트 발행, Amazon Transcribe로 음성 인식, GPT로 답변 평가 |
| 동시 요청 처리 | 면접 시작과 답변 제출에 Redisson 분산 락 적용 |
| 인증 및 보관함 | JWT 인증 필터, 면접 기록 목록 및 상세 조회 API 구현 |

[모의면접 PR](https://github.com/nexusscode/backend/pull/3) · [음성 인식 PR](https://github.com/nexusscode/backend/pull/4) · [면접 보관함 PR](https://github.com/nexusscode/backend/pull/66) · [병합된 PR 목록](https://github.com/nexusscode/backend/pulls?q=is%3Apr+is%3Amerged+author%3AGitBchan)

## 기술 스택

- **백엔드** — Java 17, Spring Boot 3.4.4, Spring Data JPA
- **데이터베이스 및 캐시** — MySQL, Redis
- **AI 및 음성 처리** — OpenAI GPT, Amazon Transcribe
- **배포** — GitHub Actions, AWS CodeDeploy

![팀 프로젝트 시스템 구성도](images/arch.png)

[데이터베이스 설계도](images/db.png)

## 프로젝트 종료 후 개인 개선

| 개선 내용 | 변경 전 | 변경 후 |
|---|---:|---:|
| [공고 20건 조회 시 SQL 실행 횟수](docs/query-optimization.md) | 43회 | 3회 |
| [답변 20건 동시 평가 시 DB 커넥션 사용 시간 합계](docs/transaction.md) | 10,835ms | 963ms |
| [면접 시작 한도 통과 건수 (동시 요청 20건, 한도 5회)](docs/concurrency.md) | 20건 | 5건 |

로컬 MySQL과 Redis에서 측정했습니다. 음성 인식은 500ms 후에 끝나도록 설정했고 GPT는 미리 정한 답을 반환했습니다. [측정 결과와 재현 방법](load-test/README.md)

## 로컬 테스트

JDK 17과 Docker Compose가 필요합니다. 테스트 중 OpenAI와 AWS에 실제 요청을 보내지 않습니다.

```bash
docker compose -f load-test/docker-compose.yml up -d --wait
./gradlew clean test bootJar
docker compose -f load-test/docker-compose.yml down
```

---

원본 팀 프로젝트의 라이선스 표기 · Apache License 2.0
