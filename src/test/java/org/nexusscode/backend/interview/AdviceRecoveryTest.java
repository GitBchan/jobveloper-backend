package org.nexusscode.backend.interview;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexusscode.backend.interview.service.AdviceRecoveryService;
import org.nexusscode.backend.interview.service.InterviewAsyncService;
import org.nexusscode.backend.support.IntegrationTestSupport;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 3번(재시작 복구): 답변 커밋 직후 서버가 멈춰 평가 이벤트가 사라져도, PENDING 으로 남은 답변의 평가를 다시 시작한다.
 * 이미 끝난 평가는 다시 만들지 않고, 평가 중인 답변은 STT·GPT 를 다시 호출하지 않는다.
 */
class AdviceRecoveryTest extends IntegrationTestSupport {

    private static final Map<String, String> ADVICE = Map.of(
            "feedback", "좋습니다", "blindKeywords", "", "isCompleteAnswer", "true", "isQuestionFulfilled", "true");

    @Autowired AdviceRecoveryService adviceRecoveryService;
    @Autowired InterviewAsyncService interviewAsyncService;

    @BeforeEach
    void stubEvaluation() {
        given(awsService.convertAudioText(anyString())).willReturn(Map.of("transcript", "답변", "duration", 10));
        given(generatorService.generateAdviceFromInterviewQAndA(any())).willReturn(ADVICE);
    }

    record Pending(Long questionId, String audioUrl) {}

    /**
     * 이벤트 없이 DB 에만 남은 PENDING 답변 = 커밋 직후 서버가 멈춘 상황.
     * created_at 은 운영과 같이 애플리케이션 시계로 넣는다(JPA Auditing). DB 의 NOW() 는 시간대가 달라(UTC) 쓰지 않는다.
     */
    private Pending pendingAnswer(Duration age) {
        TestUser user = createUser("recover");
        Long sessionId = createSession(user, createApplicationWithResume(user, "회사"), 10, false, "NOW()");
        Long questionId = questionIdsOf(sessionId).get(0);
        String audioUrl = "https://bucket.s3.ap-northeast-2.amazonaws.com/user-voice/" + UUID.randomUUID() + ".webm";
        Timestamp createdAt = Timestamp.valueOf(LocalDateTime.now().minus(age));
        insert("INSERT INTO interview_answer (created_at, modified_at, answer_status, audio_length, cheated, audio_url, question_id) " +
                "VALUES (?, ?, 'PENDING', 0, b'0', ?, ?)", createdAt, createdAt, audioUrl, questionId);
        return new Pending(questionId, audioUrl);
    }

    private String statusOf(Long questionId) {
        return jdbc.queryForObject("SELECT answer_status FROM interview_answer WHERE question_id = ?", String.class, questionId);
    }

    private int feedbackCount(Long questionId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM answer_feedback f JOIN interview_answer a ON f.answer_id = a.id WHERE a.question_id = ?",
                Integer.class, questionId);
    }

    @Test
    @DisplayName("접수 직후 멈춰 PENDING 으로 남은 답변을 다시 평가하고, 다시 돌려도 평가는 1건")
    void resumesLostEvaluationOnce() throws Exception {
        Pending p = pendingAnswer(Duration.ofMinutes(5));

        adviceRecoveryService.republishStalePendingAnswers();

        assertThat(awaitUntil(() -> "DONE".equals(statusOf(p.questionId())), Duration.ofSeconds(5))).as("DONE 으로 끝남").isTrue();
        assertThat(feedbackCount(p.questionId())).isEqualTo(1);

        // 복구가 한 번 더 돌아도(다음 주기, 다른 서버) 끝난 평가는 다시 만들지 않는다
        adviceRecoveryService.republishStalePendingAnswers();
        Thread.sleep(500);
        assertThat(feedbackCount(p.questionId())).isEqualTo(1);
        verify(awsService, times(1)).convertAudioText(eq(p.audioUrl()));
    }

    @Test
    @DisplayName("방금 접수된 답변(정상 처리 중일 수 있음)은 복구 대상이 아니다")
    void recentPendingIsLeftAlone() throws Exception {
        Pending p = pendingAnswer(Duration.ZERO);

        adviceRecoveryService.republishStalePendingAnswers();
        Thread.sleep(500);

        verify(awsService, never()).convertAudioText(eq(p.audioUrl()));
        assertThat(statusOf(p.questionId())).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("하루보다 오래된 PENDING 은 다시 돌리지 않는다(배포 직후 과거 데이터 일괄 평가 방지)")
    void tooOldPendingIsLeftAlone() throws Exception {
        Pending p = pendingAnswer(Duration.ofDays(2));

        adviceRecoveryService.republishStalePendingAnswers();
        Thread.sleep(500);

        verify(awsService, never()).convertAudioText(eq(p.audioUrl()));
    }

    @Test
    @DisplayName("평가 중인 답변에 같은 이벤트가 또 와도 STT·GPT 는 한 번만 호출된다")
    void concurrentEventsEvaluateOnce() throws Exception {
        Pending p = pendingAnswer(Duration.ofMinutes(5));
        given(awsService.convertAudioText(anyString())).willAnswer(inv -> {
            Thread.sleep(500);
            return Map.of("transcript", "답변", "duration", 10);
        });

        ExecutorService executor = Executors.newFixedThreadPool(3);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            futures.add(executor.submit(() -> {
                start.await();
                interviewAsyncService.generateAdviceAsync(p.questionId(), p.audioUrl());
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) f.get(10, TimeUnit.SECONDS);
        executor.shutdown();

        verify(awsService, times(1)).convertAudioText(eq(p.audioUrl()));
        verify(generatorService, times(1)).generateAdviceFromInterviewQAndA(any());
        assertThat(statusOf(p.questionId())).isEqualTo("DONE");
        assertThat(feedbackCount(p.questionId())).isEqualTo(1);
    }

    /**
     * 코드 리뷰 지적: 처리 표시는 작업 스레드가 시작할 때 남기므로, 비동기 대기열에서 2분 넘게 기다리는 답변을
     * 복구가 매 분 다시 넣었다. 제출(또는 복구)이 이벤트를 낼 때 "보냄" 표시를 남기고, 표시가 있으면 다시 보내지 않는다.
     */
    @Test
    @DisplayName("이미 보낸(대기열에 있는) 평가는 다시 보내지 않는다")
    void dispatchedEvaluationIsNotRepublished() throws Exception {
        Pending p = pendingAnswer(Duration.ofMinutes(5));
        redisTemplate.opsForValue().set("advice:dispatched:" + p.questionId(), "1", Duration.ofMinutes(10));

        adviceRecoveryService.republishStalePendingAnswers();
        Thread.sleep(500);

        verify(awsService, never()).convertAudioText(eq(p.audioUrl()));
    }

    /** 코드 리뷰 지적: 처리가 TTL 보다 오래 걸려 표시가 만료되고 다른 작업이 표시를 잡았으면, 먼저 끝난 쪽이 그 표시를 지우면 안 된다. */
    @Test
    @DisplayName("평가가 끝날 때 자기 처리 표시만 지운다(다른 작업의 표시는 남긴다)")
    void releaseOnlyOwnClaim() {
        Pending p = pendingAnswer(Duration.ofMinutes(5));
        String claimKey = "advice:processing:" + p.questionId();
        given(awsService.convertAudioText(anyString())).willAnswer(inv -> {
            // 이 작업의 표시가 TTL 로 만료되고, 다른 작업이 같은 답변의 표시를 잡은 상황
            redisTemplate.opsForValue().set(claimKey, "other-worker", Duration.ofMinutes(15));
            return Map.of("transcript", "답변", "duration", 10);
        });

        interviewAsyncService.generateAdviceAsync(p.questionId(), p.audioUrl());

        assertThat(redisTemplate.opsForValue().get(claimKey)).isEqualTo("other-worker");
    }

    /** 코드 리뷰 지적: 1분마다 도는 복구 조회(answer_status, created_at)에 인덱스가 없어 매번 전체 스캔. */
    @Test
    @DisplayName("복구 조회용 인덱스(answer_status, created_at)가 있다")
    void recoveryQueryIsIndexed() {
        List<String> columns = jdbc.queryForList("""
                SELECT column_name FROM information_schema.statistics
                WHERE table_schema = DATABASE() AND table_name = 'interview_answer' AND index_name = 'idx_interview_answer_status_created'
                ORDER BY seq_in_index""", String.class);
        assertThat(columns).containsExactly("answer_status", "created_at");
    }
}
