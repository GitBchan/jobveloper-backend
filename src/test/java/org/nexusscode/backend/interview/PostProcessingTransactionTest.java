package org.nexusscode.backend.interview;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexusscode.backend.interview.domain.InterviewQuestion;
import org.nexusscode.backend.interview.domain.InterviewType;
import org.nexusscode.backend.interview.dto.InterviewSummaryDTO;
import org.nexusscode.backend.interview.service.InterviewAsyncService;
import org.nexusscode.backend.interview.service.support.InterviewServiceUtil;
import org.nexusscode.backend.support.IntegrationTestSupport;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

/**
 * 평가 뒤 세션 후처리(추가 질문 생성·요약 생성)도 GPT·TTS 를 트랜잭션 밖에서 기다린다.
 * 외부 호출 대역 안에서 "지금 트랜잭션이 열려 있는가"를 기록해서 확인한다.
 */
class PostProcessingTransactionTest extends IntegrationTestSupport {

    @Autowired InterviewAsyncService interviewAsyncService;

    private final List<String> calledInsideTransaction = new CopyOnWriteArrayList<>();

    private void recordIfInsideTransaction(String call) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            calledInsideTransaction.add(call);
        }
    }

    @BeforeEach
    void stubEvaluation() {
        calledInsideTransaction.clear();
        given(awsService.convertAudioText(anyString())).willAnswer(inv -> {
            recordIfInsideTransaction("STT");
            return Map.of("transcript", "답변", "duration", 10);
        });
        given(generatorService.generateAdviceFromInterviewQAndA(any())).willAnswer(inv -> {
            recordIfInsideTransaction("GPT 피드백");
            return Map.of("feedback", "좋습니다", "blindKeywords", "", "isCompleteAnswer", "true", "isQuestionFulfilled", "true");
        });
    }

    @Test
    @DisplayName("추가 질문 생성: GPT·TTS 를 트랜잭션 밖에서 호출하고, 결과는 세션에 저장된다")
    void additionalQuestionsOutsideTransaction() {
        TestUser user = createUser("post");
        Long sessionId = createSession(user, createApplicationWithResume(user, "회사"), 3, false, "NOW()");
        List<Long> questionIds = questionIdsOf(sessionId);
        createDoneAnswer(questionIds.get(0), "첫 답변");
        createPendingAnswer(questionIds.get(1)); // seq 1 == 질문 수 - 2 → 추가 질문 분기

        given(generatorService.generateQuestionsFromInterviewResponses(any(), anyInt(), anyInt())).willAnswer(inv -> {
            recordIfInsideTransaction("GPT 추가 질문");
            return List.of(InterviewQuestion.builder()
                    .questionText("추가 질문").intentText("의도").interviewType(InterviewType.TECHNICAL).seq(3).build());
        });
        given(generatorService.generateQuestionVoiceAsync(any(), any())).willAnswer(inv -> {
            recordIfInsideTransaction("TTS 생성");
            return CompletableFuture.completedFuture(new byte[]{1});
        });
        given(awsService.uploadTtsAudio(any())).willReturn("extra.mp3");

        interviewAsyncService.generateAdviceAsync(questionIds.get(1), "voice.webm");

        assertThat(calledInsideTransaction).as("트랜잭션 안에서 호출된 외부 호출").isEmpty();
        Map<String, Object> session = jdbc.queryForMap("SELECT question_count, additional_question FROM interview_session WHERE id = ?", sessionId);
        assertThat(((Number) session.get("question_count")).intValue()).isEqualTo(4);
        assertThat(session.get("additional_question")).isEqualTo(true);
        assertThat(jdbc.queryForObject("SELECT tts_file_name FROM interview_question WHERE session_id = ? AND seq = 3", String.class, sessionId))
                .isEqualTo("extra.mp3");
    }

    @Test
    @DisplayName("요약 생성: GPT 를 트랜잭션 밖에서 호출하고, 이전 면접(중간에 그만둔 면접 포함)과 비교해 요약을 저장한다")
    void summaryOutsideTransaction() {
        TestUser user = createUser("post");
        Long applicationId = createApplicationWithResume(user, "회사");

        // 이전 면접: 첫 문항만 답하고 그만둔 면접
        Long previousSessionId = createSession(user, applicationId, 3, false, "NOW() - INTERVAL 1 DAY");
        createDoneAnswer(questionIdsOf(previousSessionId).get(0), "이전 답변");

        Long sessionId = createSession(user, applicationId, 3, false, "NOW()");
        List<Long> questionIds = questionIdsOf(sessionId);
        createDoneAnswer(questionIds.get(0), "첫 답변");
        createDoneAnswer(questionIds.get(1), "둘째 답변");
        createPendingAnswer(questionIds.get(2)); // 마지막 문항 → 요약 분기

        List<String> previousText = new CopyOnWriteArrayList<>();
        given(generatorService.generateSummaryFromInterviewAdvice(any(), any())).willAnswer(inv -> {
            recordIfInsideTransaction("GPT 요약");
            List<InterviewQuestion> previousQuestions = inv.getArgument(1);
            // 실제 GeneratorService 와 같은 방식으로 이전 면접을 프롬프트 문자열로 만든다(트랜잭션 밖에서도 읽혀야 한다).
            for (InterviewQuestion q : previousQuestions) {
                previousText.add(InterviewServiceUtil.makeTextFromInterviewQAndA(q));
            }
            return InterviewSummaryDTO.builder().overallAssessment("총평").strengths("강점").weaknesses("약점").build();
        });

        interviewAsyncService.generateAdviceAsync(questionIds.get(2), "voice.webm");

        assertThat(calledInsideTransaction).as("트랜잭션 안에서 호출된 외부 호출").isEmpty();
        assertThat(previousText).hasSize(3);
        assertThat(previousText.get(0)).contains("이전 답변");
        assertThat(jdbc.queryForObject("SELECT overall_assessment FROM interview_summary WHERE session_id = ?", String.class, sessionId))
                .isEqualTo("총평");
    }
}
