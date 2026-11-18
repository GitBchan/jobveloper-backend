package org.nexusscode.backend.interview;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexusscode.backend.interview.service.InterviewAsyncService;
import org.nexusscode.backend.support.IntegrationTestSupport;
import org.springframework.beans.factory.annotation.Autowired;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;

/**
 * 3번: 음성 평가(STT → GPT 피드백)가 실패해도 답변이 PENDING 에 머물지 않아야 한다.
 * 10번: STT 를 기다리는 동안 DB 커넥션을 잡고 있지 않아야 한다.
 */
class AdviceGenerationTest extends IntegrationTestSupport {

    private static final Map<String, String> ADVICE = Map.of(
            "feedback", "구체적인 사례가 좋았습니다", "blindKeywords", "",
            "isCompleteAnswer", "true", "isQuestionFulfilled", "true");

    @Autowired InterviewAsyncService interviewAsyncService;
    @Autowired DataSource dataSource;
    @Autowired MeterRegistry meterRegistry;

    private Long pendingQuestion() {
        TestUser user = createUser("advice");
        Long applicationId = createApplicationWithResume(user, "회사");
        // 질문 수를 넉넉히 둬서 추가 질문·요약 후처리 분기를 타지 않게 한다.
        Long sessionId = createSession(user, applicationId, 10, false, "NOW()");
        Long questionId = questionIdsOf(sessionId).get(0);
        createPendingAnswer(questionId);
        return questionId;
    }

    private String statusOf(Long questionId) {
        return jdbc.queryForObject("SELECT answer_status FROM interview_answer WHERE question_id = ?", String.class, questionId);
    }

    @Test
    @DisplayName("STT 성공 → 답변 DONE + 피드백 1건 저장")
    void sttSuccess() {
        Long questionId = pendingQuestion();
        given(awsService.convertAudioText(anyString())).willReturn(Map.of("transcript", "제 경험은...", "duration", 42));
        given(generatorService.generateAdviceFromInterviewQAndA(any())).willReturn(ADVICE);

        interviewAsyncService.generateAdviceAsync(questionId, "voice.webm");

        assertThat(statusOf(questionId)).isEqualTo("DONE");
        assertThat(jdbc.queryForObject("SELECT transcript FROM interview_answer WHERE question_id = ?", String.class, questionId))
                .isEqualTo("제 경험은...");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM answer_feedback f JOIN interview_answer a ON f.answer_id = a.id WHERE a.question_id = ?",
                Integer.class, questionId)).isEqualTo(1);
    }

    @Test
    @DisplayName("STT 실패 → 답변 FAILED (PENDING 에 머물지 않음)")
    void sttFailure() {
        Long questionId = pendingQuestion();
        given(awsService.convertAudioText(anyString())).willThrow(new RuntimeException("Transcribe job FAILED"));

        interviewAsyncService.generateAdviceAsync(questionId, "voice.webm");

        assertThat(statusOf(questionId)).isEqualTo("FAILED");
    }

    @Test
    @DisplayName("STT 시간 초과 → 답변 FAILED")
    void sttTimeout() {
        Long questionId = pendingQuestion();
        // AwsClient 가 폴링 40회 뒤 던지는 예외와 같은 형태
        given(awsService.convertAudioText(anyString())).willThrow(new RuntimeException("STT 타임아웃"));

        interviewAsyncService.generateAdviceAsync(questionId, "voice.webm");

        assertThat(statusOf(questionId)).isEqualTo("FAILED");
    }

    @Test
    @DisplayName("GPT 피드백 실패 → 답변 FAILED, 피드백 없음")
    void adviceFailure() {
        Long questionId = pendingQuestion();
        given(awsService.convertAudioText(anyString())).willReturn(Map.of("transcript", "제 경험은...", "duration", 42));
        given(generatorService.generateAdviceFromInterviewQAndA(any())).willThrow(new RuntimeException("GPT 503"));

        interviewAsyncService.generateAdviceAsync(questionId, "voice.webm");

        assertThat(statusOf(questionId)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM answer_feedback f JOIN interview_answer a ON f.answer_id = a.id WHERE a.question_id = ?",
                Integer.class, questionId)).isZero();
    }

    @Test
    @DisplayName("저장 트랜잭션이 롤백돼도 FAILED 기록과 transcript 는 남는다")
    void failureRecordSurvivesRollback() {
        Long questionId = pendingQuestion();
        given(awsService.convertAudioText(anyString())).willReturn(Map.of("transcript", "제 경험은...", "duration", 42));
        // 피드백 본문이 비면 createFeedback 이 저장 트랜잭션 안에서 예외를 던져 롤백된다
        given(generatorService.generateAdviceFromInterviewQAndA(any())).willReturn(Map.of("feedback", "", "blindKeywords", ""));

        interviewAsyncService.generateAdviceAsync(questionId, "voice.webm");

        assertThat(statusOf(questionId)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT transcript FROM interview_answer WHERE question_id = ?", String.class, questionId))
                .isEqualTo("제 경험은...");
    }

    @Test
    @DisplayName("같은 평가 이벤트를 다시 받아도 피드백은 1건만 저장된다")
    void duplicateEventSavesOnce() {
        Long questionId = pendingQuestion();
        given(awsService.convertAudioText(anyString())).willReturn(Map.of("transcript", "제 경험은...", "duration", 42));
        given(generatorService.generateAdviceFromInterviewQAndA(any())).willReturn(ADVICE);

        interviewAsyncService.generateAdviceAsync(questionId, "voice.webm");
        interviewAsyncService.generateAdviceAsync(questionId, "voice.webm");

        assertThat(statusOf(questionId)).isEqualTo("DONE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM answer_feedback f JOIN interview_answer a ON f.answer_id = a.id WHERE a.question_id = ?",
                Integer.class, questionId)).isEqualTo(1);
    }

    /**
     * STT 가 STT_DELAY_MS 걸리는 상황에서 평가 CONCURRENCY 건을 동시에 돌리고 다음을 잰다.
     * - 커넥션 점유 시간: Hikari 의 hikaricp.connections.usage(커넥션을 빌려서 돌려줄 때까지) 합계·평균
     * - 무관한 요청 대기: 평가와 별개로 20ms 마다 SELECT 1 을 날려 커넥션을 얻기까지 걸린 최대 시간
     * - 전체 소요 시간: 풀(기본 10)이 막히면 평가가 10건씩 줄을 서서 STT 지연의 2배 이상 걸린다
     * 수정 전에는 STT 를 기다리는 동안 커넥션을 잡고 있었다.
     */
    @Test
    @DisplayName("STT 대기 중에는 DB 커넥션을 잡지 않는다 (Hikari 점유 시간·대기 관찰)")
    void sttDoesNotHoldConnection() throws Exception {
        final int CONCURRENCY = 20;
        final long STT_DELAY_MS = 500;

        List<Long> questionIds = new ArrayList<>();
        for (int i = 0; i < CONCURRENCY; i++) questionIds.add(pendingQuestion());

        given(awsService.convertAudioText(anyString())).willAnswer(inv -> {
            Thread.sleep(STT_DELAY_MS);
            return Map.of("transcript", "답변", "duration", 10);
        });
        given(generatorService.generateAdviceFromInterviewQAndA(any())).willReturn(ADVICE);

        Timer usage = meterRegistry.find("hikaricp.connections.usage").timer();
        long usageCountBefore = usage != null ? usage.count() : 0;
        double usageTotalMsBefore = usage != null ? usage.totalTime(TimeUnit.MILLISECONDS) : 0;

        HikariPoolMXBean pool = ((HikariDataSource) dataSource).getHikariPoolMXBean();
        int poolSize = ((HikariDataSource) dataSource).getMaximumPoolSize();
        AtomicInteger maxActive = new AtomicInteger();
        AtomicInteger maxWaiting = new AtomicInteger();
        AtomicBoolean running = new AtomicBoolean(true);
        Thread sampler = new Thread(() -> {
            while (running.get()) {
                maxActive.accumulateAndGet(pool.getActiveConnections(), Math::max);
                maxWaiting.accumulateAndGet(pool.getThreadsAwaitingConnection(), Math::max);
                try { Thread.sleep(10); } catch (InterruptedException e) { return; }
            }
        });

        // 평가와 별개로 "다른 사용자의 일반 요청"이 커넥션을 얻기까지 걸리는 시간
        AtomicInteger maxProbeMs = new AtomicInteger();
        Thread prober = new Thread(() -> {
            while (running.get()) {
                long t0 = System.nanoTime();
                jdbc.queryForObject("SELECT 1", Integer.class);
                maxProbeMs.accumulateAndGet((int) ((System.nanoTime() - t0) / 1_000_000), Math::max);
                try { Thread.sleep(20); } catch (InterruptedException e) { return; }
            }
        });

        ExecutorService executor = Executors.newFixedThreadPool(CONCURRENCY);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        sampler.start();
        prober.start();
        long t0 = System.nanoTime();
        for (Long questionId : questionIds) {
            futures.add(executor.submit(() -> {
                start.await();
                interviewAsyncService.generateAdviceAsync(questionId, "voice.webm");
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) f.get(60, TimeUnit.SECONDS);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        running.set(false);
        sampler.join();
        prober.join();
        executor.shutdown();

        long done = questionIds.stream().filter(q -> "DONE".equals(statusOf(q))).count();
        long usageCount = usage != null ? usage.count() - usageCountBefore : -1;
        double usageTotalMs = usage != null ? usage.totalTime(TimeUnit.MILLISECONDS) - usageTotalMsBefore : -1;
        System.out.printf("HIKARI_MEASURE concurrency=%d sttDelayMs=%d poolSize=%d usageTotalMs=%.0f usageCount=%d usageAvgMs=%.1f maxActive=%d maxWaiting=%d maxProbeMs=%d elapsedMs=%d done=%d%n",
                CONCURRENCY, STT_DELAY_MS, poolSize, usageTotalMs, usageCount, usageCount > 0 ? usageTotalMs / usageCount : -1,
                maxActive.get(), maxWaiting.get(), maxProbeMs.get(), elapsedMs, done);

        assertThat(done).isEqualTo(CONCURRENCY);
        assertThat(usage).as("Hikari 메트릭").isNotNull();
        assertThat(usageTotalMs / usageCount).as("커넥션 1회 평균 점유 시간(ms)").isLessThan(STT_DELAY_MS / 5.0);
        assertThat(maxProbeMs.get()).as("무관한 요청이 커넥션을 얻기까지 최대(ms)").isLessThan((int) (STT_DELAY_MS / 5));
        assertThat(elapsedMs).as("평가 20건이 줄 서지 않고 병렬로 끝남").isLessThan((long) (STT_DELAY_MS * 1.6));
    }
}
