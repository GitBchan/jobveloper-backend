# 음성 답변 평가와 트랜잭션

[Jobveloper](../README.md) · 프로젝트 종료 후 개인 개선 · [측정 조건과 재현 방법](../load-test/README.md)

## 팀 프로젝트에서 구현한 비동기 평가

답변을 저장한 뒤 커밋에 성공하면 평가 이벤트를 발행합니다. 사용자는 평가가 끝날 때까지 기다리지 않고 답변 ID를 받습니다.

## 프로젝트 종료 후 변경한 트랜잭션 범위

기존 평가 작업은 답변을 읽고 음성을 텍스트로 바꾼 뒤 GPT 평가 결과를 저장할 때까지 하나의 트랜잭션을 유지했습니다. 음성 인식에 500ms 지연을 주고 GPT는 고정된 응답을 반환하도록 설정했습니다. DB 커넥션 10개로 답변 20건을 동시에 평가하자, 별도로 실행한 `SELECT 1`도 최대 565ms가 걸렸습니다.

지금은 답변을 읽은 직후 트랜잭션을 끝냅니다. 음성 인식과 GPT 평가를 마치면 새 트랜잭션에서 텍스트와 피드백을 함께 저장합니다. 같은 조건에서 `SELECT 1`은 최대 36ms가 걸렸습니다.

커넥션 10개를 동시에 쓸 수 있어 사용 시간의 합계(963ms)가 실제 처리 시간(610ms)보다 깁니다. 별도 테스트에서는 GPT 호출 시점에 활성 트랜잭션과 스레드에 연결된 JDBC 리소스가 없음을 확인했습니다.

[평가 처리](../src/main/java/org/nexusscode/backend/interview/service/InterviewAsyncService.java) · [점유 시간 테스트](../src/test/java/org/nexusscode/backend/interview/AdviceGenerationTest.java) · [GPT 호출 시점 테스트](../src/test/java/org/nexusscode/backend/interview/GptTransactionTest.java)

## 현재 처리 순서

```mermaid
sequenceDiagram
    participant U as 사용자
    participant API as 면접 API
    participant DB as MySQL
    participant W as 비동기 평가
    U->>API: 답변 제출
    API->>DB: 답변 저장 후 커밋
    API--)W: 평가 이벤트 발행
    API-->>U: 답변 ID 반환
    W->>DB: 평가할 답변 조회
    W->>W: Amazon Transcribe로 음성 인식
    W->>W: GPT로 답변 평가
    W->>DB: 변환한 텍스트와 피드백 저장
```

## 평가 요청 복구

답변을 저장한 직후 서버가 멈추면 평가 이벤트가 사라질 수 있습니다. 저장 후 2분이 지나도 `PENDING` 상태인 답변을 매분 찾아 평가를 다시 요청합니다. 최근 24시간 동안 저장된 답변만 확인합니다. [복구 처리](../src/main/java/org/nexusscode/backend/interview/service/AdviceRecoveryService.java) · [복구 테스트](../src/test/java/org/nexusscode/backend/interview/AdviceRecoveryTest.java)
