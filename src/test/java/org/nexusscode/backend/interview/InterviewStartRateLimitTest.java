package org.nexusscode.backend.interview;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.interview.client.support.GptVoice;
import org.nexusscode.backend.interview.dto.InterviewStartRequest;
import org.nexusscode.backend.interview.service.InterviewService;
import org.nexusscode.backend.support.IntegrationTestSupport;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 5번: 면접 시작은 사용자당 24시간 5회.
 * 존재하지 않는 공고로 호출해서, 한도를 통과한 요청은 자소서 조회에서 404 로 끝난다(GPT 호출 없음).
 * "통과" = 429(API_RATE_LIMIT_EXCEEDED)가 아닌 결과.
 */
class InterviewStartRateLimitTest extends IntegrationTestSupport {

    @Autowired InterviewService interviewService;

    private static final int LIMIT = 5;

    private String keyOf(TestUser user) {
        return "rate:startInterview:" + user.email();
    }

    /** true = 한도 통과 */
    private boolean tryStart(TestUser user, long applicationId) {
        loginAs(user);
        try {
            interviewService.startInterview(
                    InterviewStartRequest.builder().applicationId(applicationId).interviewType(GptVoice.ONYX).build(), user.id());
            return true;
        } catch (CustomException e) {
            return e.getStatusCode() != HttpStatus.TOO_MANY_REQUESTS;
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    @Test
    @DisplayName("동시 20건이어도 정확히 5건만 통과한다")
    void concurrentRequestsRespectLimit() throws Exception {
        TestUser user = createUser("ratelimit");
        int burst = 20;
        ExecutorService executor = Executors.newFixedThreadPool(burst);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        for (int i = 0; i < burst; i++) {
            long applicationId = 900_000L + i; // 요청마다 다른 공고 → @RedissonLock 키가 달라 직렬화되지 않는다
            results.add(executor.submit(() -> {
                start.await();
                return tryStart(user, applicationId);
            }));
        }
        start.countDown();
        int passed = 0;
        for (Future<Boolean> f : results) if (f.get(30, TimeUnit.SECONDS)) passed++;
        executor.shutdown();

        Object counter = redisTemplate.opsForValue().get(keyOf(user));
        Long ttl = redisTemplate.getExpire(keyOf(user));
        System.out.printf("RATE_LIMIT_MEASURE burst=%d passed=%d counter=%s ttl=%d%n", burst, passed, counter, ttl);

        assertThat(passed).isEqualTo(LIMIT);
        assertThat(ttl).as("TTL 이 남아 있어야 한다").isPositive();
    }

    @Test
    @DisplayName("두 번째 요청 뒤에도 TTL 이 유지되고, 6번째는 거절된다")
    void ttlKeptAndSixthRejected() {
        TestUser user = createUser("ratelimit");
        for (int i = 1; i <= LIMIT; i++) {
            assertThat(tryStart(user, 910_000L + i)).as(i + "번째").isTrue();
            assertThat(redisTemplate.getExpire(keyOf(user))).as(i + "번째 뒤 TTL").isGreaterThan(Duration.ofHours(23).toSeconds());
        }
        assertThat(tryStart(user, 910_100L)).as("6번째").isFalse();
    }

    @Test
    @DisplayName("기간이 지나면 다시 시작할 수 있다")
    void allowedAgainAfterWindow() throws Exception {
        TestUser user = createUser("ratelimit");
        for (int i = 1; i <= LIMIT; i++) tryStart(user, 920_000L + i);
        assertThat(tryStart(user, 920_100L)).isFalse();

        redisTemplate.expire(keyOf(user), Duration.ofMillis(1)); // 24시간 경과를 흉내
        Thread.sleep(50);

        assertThat(tryStart(user, 920_200L)).isTrue();
    }

    @Test
    @DisplayName("이전 버그로 TTL 이 사라진 키도 다음 요청에서 만료가 다시 걸린다")
    void legacyKeyWithoutTtlIsHealed() {
        TestUser user = createUser("ratelimit");
        redisTemplate.opsForValue().set(keyOf(user), 5L); // TTL 없음(-1) = 수정 전 코드가 남긴 상태

        assertThat(tryStart(user, 930_000L)).isFalse();
        assertThat(redisTemplate.getExpire(keyOf(user))).isPositive();
    }
}
