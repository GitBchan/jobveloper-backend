package org.nexusscode.backend.interview;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.interview.client.OpenAITTSClient;
import org.nexusscode.backend.resume.service.ResumeFeedbackLimiterService;
import org.nexusscode.backend.interview.service.InterviewAsyncService;
import org.nexusscode.backend.resume.dto.ResumeItemRequestDto;
import org.nexusscode.backend.resume.service.ResumeItemFeedbackService;
import org.nexusscode.backend.resume.service.ResumeItemService;
import org.nexusscode.backend.support.DatabaseTestSupport;
import org.nexusscode.backend.survey.service.SurveyResultService;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class GptTransactionTest extends DatabaseTestSupport {
    @MockitoBean ChatClient chatClient;
    @MockitoBean OpenAITTSClient tts;
    @MockitoBean SurveyResultService survey;
    @Autowired InterviewAsyncService evaluation;
    @Autowired ResumeItemService items;
    @Autowired ResumeItemFeedbackService feedback;
    @Autowired DataSource dataSource;
    @Autowired ObjectMapper mapper;

    private final List<String> calls = new ArrayList<>();

    private void observe(String operation) {
        calls.add(operation + ":tx=" + TransactionSynchronizationManager.isActualTransactionActive()
                + ",jdbc=" + TransactionSynchronizationManager.hasResource(dataSource));
    }

    private void stubChat(String result) {
        ChatClient.ChatClientRequestSpec request = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.CallResponseSpec response = mock(ChatClient.CallResponseSpec.class);
        given(chatClient.prompt()).willReturn(request);
        given(request.user(anyString())).willReturn(request);
        given(request.call()).willAnswer(invocation -> {
            observe("GPT");
            return response;
        });
        given(response.content()).willReturn(result);
    }

    @Test
    void evaluationUsesRealGeneratorAndGptClient() {
        TestUser user = createUser("evaluation");
        Long session = createSession(user, createApplicationWithResume(user, "회사"), 3, false, "NOW()");
        Long question = questionIdsOf(session).get(0);
        Long answer = createPendingAnswer(question);
        given(awsService.convertAudioText(anyString())).willReturn(Map.of("transcript", "답변", "duration", 5));
        stubChat("피드백:\n- 답변 내용");
        evaluation.generateAdviceAsync(question, "test.webm").join();
        assertThat(calls).containsExactly("GPT:tx=false,jdbc=false");
        assertThat(jdbc.queryForObject("SELECT answer_status FROM interview_answer WHERE id=?", String.class, answer))
                .isEqualTo("DONE");
    }

    @Test
    void startDoesNotHoldTransactionDuringGenerationOrUpload() throws Exception {
        TestUser user = createUser("start");
        Long application = createApplicationWithResume(user, "회사");
        stubChat("질문: 소개해주세요\n의도: 소개");
        given(tts.textToSpeechSync(anyString(), any())).willAnswer(inv -> {
            observe("TTS");
            return new byte[]{1};
        });
        given(awsService.uploadTtsAudio(any())).willAnswer(inv -> {
            observe("S3");
            return "test.mp3";
        });
        mockMvc.perform(post("/api/interview/start").header("Authorization", "Bearer " + accessTokenFor(user))
                        .header("userId", user.id()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"applicationId\":" + application + ",\"interviewType\":\"ONYX\"}"))
                .andExpect(status().isOk());
        assertThat(calls).containsExactly("GPT:tx=false,jdbc=false", "TTS:tx=false,jdbc=false", "S3:tx=false,jdbc=false");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM interview_session WHERE application_id=?", Integer.class, application)).isOne();
    }

    @Test
    void memoAnalysisRequiresOwnershipBeforeGpt() throws Exception {
        TestUser owner = createUser("memo");
        TestUser other = createUser("other");
        Long id = insert("INSERT INTO application_report_memo (user_id,company_name,position,interview_date,company_atmosphere,interviewers,start_time,finished_time,is_saved,created_at,modified_at) VALUES (?, '회사','개발',CURDATE(),'좋음',2,'12:00','13:00',0,NOW(),NOW())", owner.id());
        insert("INSERT INTO report_memo_input_set (application_report_memo_id,user_id,question,answer,created_at,modified_at) VALUES (?,?,'질문','답변',NOW(),NOW())", id,owner.id());
        stubChat("강약 요약: 요약\nAI 평가 요약: 결과");
        mockMvc.perform(put("/api/ApplicationReportMemo/analysis/{id}", id)
                .header("Authorization", "Bearer " + accessTokenFor(other)).header("userId", other.id()))
                .andExpect(status().isNotFound());
        assertThat(calls).isEmpty();
        mockMvc.perform(put("/api/ApplicationReportMemo/analysis/{id}", id)
                .header("Authorization", "Bearer " + accessTokenFor(owner)).header("userId", owner.id()))
                .andExpect(status().isOk());
        assertThat(calls).containsExactly("GPT:tx=false,jdbc=false");
        assertThat(jdbc.queryForObject("SELECT analysis_result FROM application_report_memo WHERE id=?", String.class, id)).isEqualTo("결과");
    }

    @Test
    void foreignResumeIsRejectedBeforeReservationAndChat() {
        TestUser owner = createUser("owner");
        TestUser other = createUser("other");
        Long resume = resumeIdOf(createApplicationWithResume(owner, "회사"));
        Long item = insert("INSERT INTO resume_items (resume_id, question, answer, ai_count) VALUES (?, '질문', '답변', 1)", resume);
        var request = mapper.convertValue(Map.of("question", "질문", "answer", "답변"), ResumeItemRequestDto.class);

        assertThatThrownBy(() -> items.createResumeItem(other.id(), resume, request))
                .isInstanceOf(CustomException.class).extracting("statusCode").isEqualTo(org.springframework.http.HttpStatus.NOT_FOUND);
        assertThatThrownBy(() -> feedback.updateResumeItemFeedback(other.id(), item, request))
                .isInstanceOf(CustomException.class).extracting("statusCode").isEqualTo(org.springframework.http.HttpStatus.NOT_FOUND);
        assertThat(redisTemplate.hasKey(ResumeFeedbackLimiterService.keyOf(other.id()))).isFalse();
        verifyNoInteractions(chatClient);
    }

    @Test
    void resumeCreationAndUpdateReleaseConnectionBeforeChat() {
        TestUser user = createUser("resume");
        Long application = createApplicationWithResume(user, "회사");
        Long resume = resumeIdOf(application);
        jdbc.update("UPDATE job_applications SET job_code='dev' WHERE id=?", application);
        var result = mock(org.nexusscode.backend.survey.domain.SurveyResult.class, RETURNS_DEEP_STUBS);
        given(result.getDeveloperType().getName()).willReturn("개발");
        given(result.getDiscType().getName()).willReturn("유형");
        given(survey.findByUser(any())).willReturn(result);
        stubChat("첨삭");
        var input = mapper.convertValue(Map.of("question","질문","answer","답변"), ResumeItemRequestDto.class);
        Long item = items.createResumeItem(user.id(), resume, input).getResumeItemId();
        feedback.updateResumeItemFeedback(user.id(), item, input);
        assertThat(calls).containsExactly("GPT:tx=false,jdbc=false", "GPT:tx=false,jdbc=false");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM resume_item_feedbacks WHERE resume_item_id=?", Integer.class, item)).isEqualTo(2);
    }
}
