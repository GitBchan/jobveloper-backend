package org.nexusscode.backend.interview;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexusscode.backend.interview.domain.InterviewQuestion;
import org.nexusscode.backend.interview.domain.InterviewType;
import org.nexusscode.backend.support.IntegrationTestSupport;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 1번: 면접 자료는 소유자만 읽고 바꿀 수 있다. 캐시 명중 경로 포함.
 * (추가) 삭제는 실제로 지워져야 한다 — 수정 전에는 readOnly 트랜잭션이라 200 만 돌려주고 아무것도 지우지 않았다.
 */
class InterviewOwnershipTest extends IntegrationTestSupport {

    private TestUser a;
    private TestUser b;
    private Long applicationA;
    private Long sessionA;
    private Long questionA;

    @BeforeEach
    void seed() {
        a = createUser("ownerA");
        b = createUser("otherB");
        applicationA = createApplicationWithResume(a, "A회사");
        sessionA = createSession(a, applicationA, 2, true, "NOW()");
        questionA = questionIdsOf(sessionA).get(0);
    }

    private ResultActions as(TestUser user, MockHttpServletRequestBuilder request) throws Exception {
        return mockMvc.perform(request.header("Authorization", "Bearer " + accessTokenFor(user)).header("userId", user.id()));
    }

    @Test
    void recordingPathsAreIsolatedAndQuestionVoiceRequiresOwnership() throws Exception {
        String key = "users/" + a.id() + "/voice.webm";
        given(awsClient.generateUserVoicePutPresignURL(key, java.time.Duration.ofSeconds(600))).willReturn("upload");
        given(awsClient.generateUserVoicePresignedUrl(key, java.time.Duration.ofSeconds(600))).willReturn("download");
        as(a, get("/api/interview/voice-putpresign").param("fileName", "voice.webm")).andExpect(status().isOk());
        as(a, get("/api/interview/voice-presign").param("fileName", "voice.webm")).andExpect(status().isOk());
        as(b, get("/api/interview/voice-presign").param("fileName", key)).andExpect(status().isBadRequest());
        jdbc.update("UPDATE interview_question SET tts_file_name=? WHERE id=?", "question.mp3", questionA);
        given(awsClient.generateAIVoicePresignedUrl("question.mp3", java.time.Duration.ofSeconds(600))).willReturn("tts");
        as(a, get("/api/interview/tts-presign").param("fileName", "question.mp3")).andExpect(status().isOk());
        as(b, get("/api/interview/tts-presign").param("fileName", "question.mp3")).andExpect(status().isNotFound());
        as(b, get("/api/interview/ai-presign").param("fileName", "other.mp4")).andExpect(status().isNotFound());
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class, sessionA);
    }

    @Test
    void principalMustMatchHeaderAndDeleteParameter() throws Exception {
        as(a, get("/api/interview/{id}/detail", sessionA)).andExpect(status().isOk());
        mockMvc.perform(get("/api/interview/{id}/detail", sessionA)
                        .header("Authorization", "Bearer " + accessTokenFor(b)).header("userId", a.id()))
                .andExpect(status().isForbidden());
        as(b, delete("/api/interview/{id}/delete", sessionA).param("userId", a.id().toString()))
                .andExpect(status().isForbidden());
        assertThat(count("SELECT COUNT(*) FROM interview_session WHERE id = ?")).isOne();
    }

    @Test
    @DisplayName("A 가 상세를 조회해 캐시를 채운 뒤에도 B 에게는 내용이 나가지 않는다")
    void detailIsNotServedToOthersEvenAfterCached() throws Exception {
        String bodyA = as(a, get("/api/interview/{id}/detail", sessionA)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(bodyA).contains("ownerA의 비공개 답변");

        String bodyB = as(b, get("/api/interview/{id}/detail", sessionA)).andExpect(status().isNotFound())
                .andReturn().getResponse().getContentAsString();
        assertThat(bodyB).doesNotContain("비공개");

        // A 는 캐시된 결과를 계속 정상 조회
        as(a, get("/api/interview/{id}/detail", sessionA)).andExpect(status().isOk());
    }

    @Test
    @DisplayName("B 의 삭제 요청은 거절되고 A 의 면접은 남는다. A 는 자기 면접을 실제로 지울 수 있다")
    void onlyOwnerCanDeleteAndDeleteActuallyDeletes() throws Exception {
        as(b, delete("/api/interview/{id}/delete", sessionA).param("userId", b.id().toString()))
                .andExpect(status().isNotFound());
        assertThat(count("SELECT COUNT(*) FROM interview_session WHERE id = ?")).isEqualTo(1);

        as(a, get("/api/interview/{id}/detail", sessionA)).andExpect(status().isOk()); // 캐시를 채워 둔다
        as(a, delete("/api/interview/{id}/delete", sessionA).param("userId", a.id().toString()))
                .andExpect(status().isOk());

        assertThat(count("SELECT COUNT(*) FROM interview_session WHERE id = ?")).isZero();
        assertThat(count("SELECT COUNT(*) FROM interview_question WHERE session_id = ?")).isZero();
        assertThat(count("SELECT COUNT(*) FROM interview_summary WHERE session_id = ?")).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM interview_answer WHERE question_id = ?", Integer.class, questionA)).isZero();
        // 지운 세션이 캐시에서 다시 나오지 않는다
        as(a, get("/api/interview/{id}/detail", sessionA)).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("질문 조회·목록·답변 제출·패스·이어하기·구독·보관함 저장 모두 남의 면접이면 404")
    void otherEndpointsRejectNonOwner() throws Exception {
        as(b, get("/api/interview/{id}/question", sessionA).param("seq", "0")).andExpect(status().isNotFound());
        as(b, get("/api/interview/list").param("applicationId", applicationA.toString())).andExpect(status().isNotFound());
        as(b, post("/api/interview/interview-answer").contentType(MediaType.APPLICATION_JSON)
                .content("{\"questionId\":" + questionA + ",\"audioUrl\":\"x.webm\"}")).andExpect(status().isNotFound());
        as(b, post("/api/interview/interview-answer-pass").contentType(MediaType.APPLICATION_JSON)
                .content("{\"questionId\":" + questionA + "}")).andExpect(status().isNotFound());
        as(b, get("/api/interview/{id}/connection", applicationA)).andExpect(status().isNotFound());
        as(b, get("/api/interview/subscribe/{id}", sessionA)).andExpect(status().isNotFound());
        as(b, post("/api/storage/interview/save/{id}", sessionA)).andExpect(status().isNotFound());

        // 소유자는 정상 동작
        as(a, get("/api/interview/{id}/question", sessionA).param("seq", "0")).andExpect(status().isOk());
        as(a, get("/api/interview/list").param("applicationId", applicationA.toString())).andExpect(status().isOk());
        as(a, post("/api/storage/interview/save/{id}", sessionA)).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM interview_summary_storage_box WHERE user_id = ?", Integer.class, b.id())).isZero();
    }

    /** 코드 리뷰 지적: 면접 시작은 공고 소유자를 확인하지 않아, 남의 공고(자소서)로 면접을 만들 수 있었다. */
    @Test
    @DisplayName("남의 공고로 면접을 시작하면 404, B 의 계정에 세션이 생기지 않는다")
    void startWithOthersApplicationIsRejected() throws Exception {
        Long applicationB = createApplicationWithResume(b, "B회사");
        given(generatorService.generateQuestionsFromResume(any(), anyInt())).willAnswer(inv -> java.util.stream.IntStream.range(0, 3)
                .mapToObj(i -> InterviewQuestion.builder().questionText("질문 " + i).intentText("의도").interviewType(InterviewType.TECHNICAL).seq(i).build())
                .collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new)));
        given(generatorService.generateQuestionVoiceSync(any(), any())).willReturn(new byte[]{1});
        given(awsService.uploadTtsAudio(any())).willReturn("q0.mp3");

        as(a, post("/api/interview/start").contentType(MediaType.APPLICATION_JSON)
                .content("{\"applicationId\":" + applicationB + ",\"interviewType\":\"ONYX\"}"))
                .andExpect(status().isNotFound());

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM interview_session WHERE application_id = ?", Integer.class, applicationB)).isZero();
    }
}
