package org.nexusscode.backend.interview;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexusscode.backend.interview.service.InterviewService;
import org.nexusscode.backend.support.IntegrationTestSupport;
import org.springframework.aop.Advisor;
import org.springframework.aop.aspectj.AspectJPrecedenceInformation;
import org.springframework.aop.framework.Advised;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 9번: 질문 하나의 최종 답변은 한 번만 확정된다.
 * - 같은 제출의 재전송은 기존 결과(답변 ID)를 돌려준다. 평가도 한 번만 시작한다.
 * - 제출과 패스가 겹치거나 다른 내용으로 다시 보내면 409 로 거절하고 기존 기록을 지킨다.
 */
class DuplicateAnswerTest extends IntegrationTestSupport {

    private static final String AUDIO = "answer-1.webm";
    private static final String OTHER_AUDIO = "answer-2.webm";

    record Fixture(TestUser user, String token, Long questionId) {}

    @BeforeEach
    void stubEvaluation() {
        given(awsService.convertAudioText(anyString())).willReturn(Map.of("transcript", "답변", "duration", 10));
        given(generatorService.generateAdviceFromInterviewQAndA(any())).willReturn(Map.of(
                "feedback", "좋습니다", "blindKeywords", "", "isCompleteAnswer", "true", "isQuestionFulfilled", "true"));
    }

    private Fixture fixture() {
        TestUser user = createUser("dup");
        Long applicationId = createApplicationWithResume(user, "회사");
        // 질문 수를 넉넉히 둬서 첫 질문 평가가 추가 질문·요약 후처리를 타지 않게 한다.
        Long sessionId = createSession(user, applicationId, 10, false, "NOW()");
        return new Fixture(user, accessTokenFor(user), questionIdsOf(sessionId).get(0));
    }

    @Test
    void onlyOwnedRecordingCanBeSubmitted() throws Exception {
        Fixture f = fixture();
        String prefix = "https://test-bucket.s3.ap-northeast-2.amazonaws.com/user-voice/users/";
        assertThat(submit(f, prefix + (f.user().id() + 1) + "/" + AUDIO).getResponse().getStatus()).isEqualTo(400);
        assertThat(submit(f, "https://example.invalid/" + AUDIO).getResponse().getStatus()).isEqualTo(400);
        assertThat(answerCount(f)).isZero();
        assertThat(submit(f, prefix + f.user().id() + "/" + AUDIO).getResponse().getStatus()).isEqualTo(200);
        assertThat(submit(f, AUDIO).getResponse().getStatus()).isEqualTo(200);
        assertThat(answerCount(f)).isOne();
    }

    private MvcResult submit(Fixture f, String audioUrl) throws Exception {
        return mockMvc.perform(post("/api/interview/interview-answer")
                        .header("Authorization", "Bearer " + f.token())
                        .header("userId", f.user().id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"questionId\":" + f.questionId() + ",\"audioUrl\":\"" + audioUrl + "\",\"isCheated\":false}"))
                .andReturn();
    }

    private MvcResult pass(Fixture f) throws Exception {
        return mockMvc.perform(post("/api/interview/interview-answer-pass")
                        .header("Authorization", "Bearer " + f.token())
                        .header("userId", f.user().id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"questionId\":" + f.questionId() + "}"))
                .andReturn();
    }

    private static Long answerIdOf(MvcResult result) throws Exception {
        return ((Number) JsonPath.read(result.getResponse().getContentAsString(), "$.result")).longValue();
    }

    private int answerCount(Fixture f) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM interview_answer WHERE question_id = ?", Integer.class, f.questionId());
    }

    private Map<String, Object> answerRow(Fixture f) {
        return jdbc.queryForMap("SELECT id, answer_status, audio_url FROM interview_answer WHERE question_id = ?", f.questionId());
    }

    @Autowired InterviewService interviewService;

    /**
     * 락이 트랜잭션 안쪽에 걸리면 커밋 전에 락이 풀려, 기다리던 요청이 아직 커밋되지 않은 상태(답변 없음)를 읽는다.
     * 그 틈은 수 ms 라 동시 요청 테스트로는 잘 잡히지 않아서, 프록시의 어드바이스 순서를 직접 확인한다(앞쪽이 바깥).
     * 수정 전에는 순서를 정하지 않아 트랜잭션이 바깥이었다(락을 잡는 시점에 이미 트랜잭션이 열려 있었다).
     */
    @Test
    @DisplayName("답변 락은 트랜잭션 바깥에 걸린다(커밋이 끝난 뒤 락이 풀린다)")
    void lockWrapsTransaction() {
        List<Advisor> advisors = List.of(((Advised) interviewService).getAdvisors());
        int lockIndex = IntStream.range(0, advisors.size())
                .filter(i -> advisors.get(i) instanceof AspectJPrecedenceInformation info && "redissonLockAspect".equals(info.getAspectName()))
                .findFirst().orElse(-1);
        int txIndex = IntStream.range(0, advisors.size())
                .filter(i -> advisors.get(i).getAdvice() instanceof TransactionInterceptor)
                .findFirst().orElse(-1);

        assertThat(lockIndex).as("락 어드바이스").isNotNegative();
        assertThat(txIndex).as("트랜잭션 어드바이스").isNotNegative();
        assertThat(lockIndex).as("락이 트랜잭션보다 바깥(앞)").isLessThan(txIndex);
    }

    @Test
    @DisplayName("같은 제출을 다시 보내면 같은 답변 ID 를 돌려주고, 평가는 한 번만 시작한다")
    void resubmitReturnsSameAnswer() throws Exception {
        Fixture f = fixture();

        MvcResult first = submit(f, AUDIO);
        MvcResult second = submit(f, AUDIO);

        assertThat(first.getResponse().getStatus()).isEqualTo(200);
        assertThat(second.getResponse().getStatus()).as("재전송 응답").isEqualTo(200);
        assertThat(answerIdOf(second)).isEqualTo(answerIdOf(first));
        assertThat(answerCount(f)).isEqualTo(1);

        verify(awsService, timeout(3000).times(1)).convertAudioText(anyString());
        Thread.sleep(300);
        verify(awsService, times(1)).convertAudioText(anyString());
    }

    @Test
    @DisplayName("제출한 뒤 패스하면 409, 제출 기록은 그대로")
    void passAfterSubmitIsRejected() throws Exception {
        Fixture f = fixture();

        assertThat(submit(f, AUDIO).getResponse().getStatus()).isEqualTo(200);
        MvcResult pass = pass(f);

        assertThat(pass.getResponse().getStatus()).isEqualTo(409);
        assertThat(answerCount(f)).isEqualTo(1);
        assertThat(answerRow(f).get("answer_status")).isNotEqualTo("PASS");
        assertThat(answerRow(f).get("audio_url")).isEqualTo("s3://test-bucket/user-voice/users/" + f.user().id() + "/" + AUDIO);
    }

    @Test
    @DisplayName("패스를 다시 보내면 같은 ID, 패스 뒤 제출은 409")
    void passIsIdempotentAndBlocksSubmit() throws Exception {
        Fixture f = fixture();

        MvcResult first = pass(f);
        MvcResult again = pass(f);
        MvcResult submit = submit(f, AUDIO);

        assertThat(first.getResponse().getStatus()).isEqualTo(200);
        assertThat(again.getResponse().getStatus()).isEqualTo(200);
        assertThat(answerIdOf(again)).isEqualTo(answerIdOf(first));
        assertThat(submit.getResponse().getStatus()).isEqualTo(409);
        assertThat(answerCount(f)).isEqualTo(1);
        assertThat(answerRow(f).get("answer_status")).isEqualTo("PASS");
    }

    @Test
    @DisplayName("이미 제출한 질문에 다른 음성을 보내면 409, 처음 음성이 남는다")
    void differentAudioIsRejected() throws Exception {
        Fixture f = fixture();

        assertThat(submit(f, AUDIO).getResponse().getStatus()).isEqualTo(200);
        MvcResult other = submit(f, OTHER_AUDIO);

        assertThat(other.getResponse().getStatus()).isEqualTo(409);
        assertThat(answerRow(f).get("audio_url")).isEqualTo("s3://test-bucket/user-voice/users/" + f.user().id() + "/" + AUDIO);
    }

    @Test
    @DisplayName("같은 제출이 동시에 여러 번 와도 모두 같은 답변 ID 로 200 (락이 커밋까지 잡혀 있어야 한다)")
    void concurrentIdenticalSubmits() throws Exception {
        Fixture f = fixture();
        final int REQUESTS = 6;

        ExecutorService executor = Executors.newFixedThreadPool(REQUESTS);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<MvcResult>> futures = new ArrayList<>();
        for (int i = 0; i < REQUESTS; i++) {
            futures.add(executor.submit(() -> {
                start.await();
                return submit(f, AUDIO);
            }));
        }
        start.countDown();

        List<Integer> statuses = new ArrayList<>();
        List<Long> ids = new ArrayList<>();
        for (Future<MvcResult> future : futures) {
            MvcResult result = future.get(30, TimeUnit.SECONDS);
            statuses.add(result.getResponse().getStatus());
            if (result.getResponse().getStatus() == 200) ids.add(answerIdOf(result));
        }
        executor.shutdown();
        System.out.println("DUPLICATE_MEASURE identical statuses=" + statuses + " answers=" + answerCount(f));

        assertThat(statuses).allMatch(s -> s == 200);
        assertThat(ids).hasSize(REQUESTS).containsOnly(ids.get(0));
        assertThat(answerCount(f)).isEqualTo(1);
        verify(awsService, timeout(3000).times(1)).convertAudioText(anyString());
    }

    @Test
    @DisplayName("제출·패스·재전송이 동시에 와도 기록은 1건, 응답은 200(같은 ID) 또는 409 뿐")
    void concurrentSubmitAndPass() throws Exception {
        Fixture f = fixture();
        final int REQUESTS = 12;

        ExecutorService executor = Executors.newFixedThreadPool(REQUESTS);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<MvcResult>> futures = new ArrayList<>();
        for (int i = 0; i < REQUESTS; i++) {
            boolean isPass = i % 3 == 0;
            futures.add(executor.submit(() -> {
                start.await();
                return isPass ? pass(f) : submit(f, AUDIO);
            }));
        }
        start.countDown();

        List<Integer> statuses = new ArrayList<>();
        List<Long> okIds = new ArrayList<>();
        for (Future<MvcResult> future : futures) {
            MvcResult result = future.get(30, TimeUnit.SECONDS);
            int status = result.getResponse().getStatus();
            statuses.add(status);
            if (status == 200) okIds.add(answerIdOf(result));
        }
        executor.shutdown();
        System.out.println("DUPLICATE_MEASURE statuses=" + statuses + " answers=" + answerCount(f));

        assertThat(answerCount(f)).isEqualTo(1);
        assertThat(statuses).as("응답 코드").allMatch(s -> s == 200 || s == 409);
        Long finalId = ((Number) answerRow(f).get("id")).longValue();
        assertThat(okIds).isNotEmpty().allMatch(finalId::equals);
    }
}
