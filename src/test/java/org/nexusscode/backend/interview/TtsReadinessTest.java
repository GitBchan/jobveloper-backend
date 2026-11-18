package org.nexusscode.backend.interview;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.global.exception.ErrorCode;
import org.nexusscode.backend.interview.domain.InterviewQuestion;
import org.nexusscode.backend.interview.domain.InterviewType;
import org.nexusscode.backend.interview.service.AwsService;
import org.nexusscode.backend.support.IntegrationTestSupport;
import org.springframework.http.MediaType;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 7번: 음성(TTS)이 S3 에 실제로 올라간 뒤에만 재생 가능으로 보인다.
 * - 업로드가 늦으면 끝날 때까지 기다리고, 실패하면 파일명을 돌려주지 않는다.
 * - 음성이 없는 문항은 ttsUrl 을 주지 않는다(수정 전에는 ".../null" presigned URL 을 줬다).
 * - 음성 준비 전에 캐시에 들어간 문항도 준비가 끝나면 완성된 파일을 돌려준다.
 */
class TtsReadinessTest extends IntegrationTestSupport {

    @BeforeEach
    void stubPresign() {
        given(awsClient.generateAIVoicePresignedUrl(any(), any())).willAnswer(inv -> "https://s3.test/ai-voice/" + inv.getArgument(0));
        given(awsClient.generateAIVideoPresignedUrl(any(), any())).willAnswer(inv -> "https://s3.test/ai-video/" + inv.getArgument(0));
    }

    /*
     * 수정 전 API 는 AwsClient.uploadTtsAudio 가 CompletableFuture 를 돌려주는 비동기 업로드였고, 같은 조건(업로드 300ms 지연,
     * 업로드 실패)으로 이 두 테스트가 실패했다(파일명을 바로 돌려줌, 실패해도 예외 없음 — load-test/results/before-remaining).
     * 지금은 업로드를 호출한 스레드에서 끝까지 수행하는 putTtsAudio 로 바꿨으므로 그 메서드를 지연·실패시킨다.
     */
    @Test
    @DisplayName("S3 업로드가 늦으면 끝날 때까지 기다린 뒤 파일명을 돌려준다")
    void uploadWaitsForS3() {
        AwsService realAwsService = new AwsService(awsClient);
        AtomicBoolean uploaded = new AtomicBoolean(false);
        willAnswer(inv -> {
            Thread.sleep(300);
            uploaded.set(true);
            return null;
        }).given(awsClient).putTtsAudio(any(), anyString());

        long t0 = System.nanoTime();
        String fileName = realAwsService.uploadTtsAudio(new byte[]{1, 2, 3});
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;

        assertThat(uploaded).as("파일명을 돌려줄 때 업로드가 끝나 있어야 한다").isTrue();
        assertThat(elapsedMs).isGreaterThanOrEqualTo(250);
        assertThat(fileName).endsWith(".mp3");
    }

    @Test
    @DisplayName("S3 업로드가 실패하면 파일명을 돌려주지 않고 예외를 던진다")
    void uploadFailureIsReported() {
        AwsService realAwsService = new AwsService(awsClient);
        willThrow(new CustomException(ErrorCode.S3_UPLOAD_FAILED)).given(awsClient).putTtsAudio(any(), anyString());

        assertThatThrownBy(() -> realAwsService.uploadTtsAudio(new byte[]{1, 2, 3}))
                .isInstanceOf(CustomException.class);
    }

    private String getQuestion(TestUser user, Long sessionId, int seq) throws Exception {
        return mockMvc.perform(get("/api/interview/" + sessionId + "/question")
                        .param("seq", String.valueOf(seq))
                        .header("Authorization", "Bearer " + accessTokenFor(user))
                        .header("userId", user.id()))
                .andReturn().getResponse().getContentAsString();
    }

    @Test
    @DisplayName("음성이 아직 없는 문항은 재생 가능으로 보이지 않는다")
    void questionWithoutTtsIsNotPlayable() throws Exception {
        TestUser user = createUser("tts");
        Long sessionId = createSession(user, createApplicationWithResume(user, "회사"), 3, false, "NOW()");

        String body = getQuestion(user, sessionId, 0);

        Map<String, Object> result = JsonPath.read(body, "$.result");
        assertThat(result.get("ttsUrl")).as("ttsUrl").isNull();
        assertThat(result.get("ttsReady")).as("ttsReady").isEqualTo(false);
    }

    @Test
    @DisplayName("음성 준비 전에 캐시에 들어간 문항도 준비가 끝나면 완성된 파일을 돌려준다")
    void cachedQuestionPicksUpTtsOnceReady() throws Exception {
        TestUser user = createUser("tts");
        Long sessionId = createSession(user, createApplicationWithResume(user, "회사"), 3, false, "NOW()");
        Long questionId = questionIdsOf(sessionId).get(1);

        // 면접 시작 직후(커밋 후) 캐시에 들어가는 모습: 두 번째 문항의 TTS 는 아직 만들어지는 중이다.
        InterviewQuestion cachedBeforeTts = InterviewQuestion.builder()
                .id(questionId).seq(1).questionText("질문 1").intentText("의도").interviewType(InterviewType.TECHNICAL).build();
        redisTemplate.opsForHash().put("interview:session:" + sessionId + ":questions", "1", cachedBeforeTts);

        // TTS 리스너가 업로드를 마치고 DB 에 파일명을 저장한 상태
        jdbc.update("UPDATE interview_question SET tts_file_name = 'q1.mp3' WHERE id = ?", questionId);

        String body = getQuestion(user, sessionId, 1);

        assertThat((String) JsonPath.read(body, "$.result.ttsUrl")).isEqualTo("https://s3.test/ai-voice/q1.mp3");
    }

    /** 코드 리뷰 지적: 업로드를 동기로 바꾸면서 첫 문항 S3 실패가 면접 시작 전체를 500 으로 만들었다(한도 1회는 이미 차감). */
    @Test
    @DisplayName("첫 문항 음성 업로드가 실패해도 면접은 시작되고, 그 문항은 ttsReady=false")
    void startSurvivesFirstTtsUploadFailure() throws Exception {
        TestUser user = createUser("tts");
        Long applicationId = createApplicationWithResume(user, "회사");
        given(generatorService.generateQuestionsFromResume(any(), anyInt())).willAnswer(inv -> java.util.stream.IntStream.range(0, 3)
                .mapToObj(i -> InterviewQuestion.builder().questionText("질문 " + i).intentText("의도").interviewType(InterviewType.TECHNICAL).seq(i).build())
                .collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new)));
        given(generatorService.generateQuestionVoiceSync(any(), any())).willReturn(new byte[]{1});
        given(awsService.uploadTtsAudio(any())).willThrow(new CustomException(ErrorCode.S3_UPLOAD_FAILED));

        String body = mockMvc.perform(post("/api/interview/start")
                        .header("Authorization", "Bearer " + accessTokenFor(user)).header("userId", user.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"applicationId\":" + applicationId + ",\"interviewType\":\"ONYX\"}"))
                .andReturn().getResponse().getContentAsString();

        Number sessionId = JsonPath.read(body, "$.result");
        Map<String, Object> first = JsonPath.read(getQuestion(user, sessionId.longValue(), 0), "$.result");
        assertThat(first.get("ttsReady")).isEqualTo(false);
    }

    /** 코드 리뷰 지적: 캐시가 비어 있을 때 요청 트랜잭션의 세션을 @Async 로 넘겨, 다른 스레드에서 지연 로딩이 실패하고 캐시가 채워지지 않았다. */
    @Test
    @DisplayName("캐시가 비어 있으면 질문 조회 뒤 그 세션의 문항이 캐시에 채워진다")
    void coldCacheIsFilled() throws Exception {
        TestUser user = createUser("tts");
        Long sessionId = createSession(user, createApplicationWithResume(user, "회사"), 3, false, "NOW()");
        String key = "interview:session:" + sessionId + ":questions";

        getQuestion(user, sessionId, 0);

        assertThat(awaitUntil(() -> redisTemplate.opsForHash().size(key) == 3, java.time.Duration.ofSeconds(3)))
                .as("세션 문항 3개가 캐시에 들어간다").isTrue();
    }
}
