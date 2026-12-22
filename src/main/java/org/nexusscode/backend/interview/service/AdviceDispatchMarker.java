package org.nexusscode.backend.interview.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * "이 답변의 평가 이벤트를 대기열에 넣었다" 표시.
 *
 * 처리 표시(InterviewAsyncService 의 claim)는 작업 스레드가 시작할 때 남는다. 그래서 비동기 대기열에서 오래 기다리는
 * 답변은 재시작 복구가 PENDING 으로 보고 매 분 다시 넣을 수 있었다(대기열이 차면 정상 제출까지 거절된다).
 * 제출과 복구가 이벤트를 넣을 때 이 표시를 남기고, 복구는 표시가 없을 때만 넣는다.
 * 서버가 죽어 대기열이 사라지면 표시는 TTL 뒤 없어지고, 그때 복구가 다시 넣는다(재시작 후 최대 TTL 만큼 늦게 재개).
 */
@Component
@RequiredArgsConstructor
@Log4j2
public class AdviceDispatchMarker {

    static final Duration DISPATCH_TTL = Duration.ofMinutes(10);

    private final RedisTemplate<String, Object> redisTemplate;

    static String keyOf(Long questionId) {
        return "advice:dispatched:" + questionId;
    }

    /** 제출: 이벤트를 넣기 직전에 표시한다. 실패해도 제출은 막지 않는다(최악은 복구가 한 번 더 넣는 것). */
    public void markDispatched(Long questionId) {
        try {
            redisTemplate.opsForValue().set(keyOf(questionId), "1", DISPATCH_TTL);
        } catch (Exception e) {
            log.warn("평가 대기열 표시 실패 - questionId: {} - error={}", questionId, e.getClass().getSimpleName());
        }
    }

    /** 복구: 표시가 없을 때만 표시하고 true. Redis 오류면 true(복구를 멈추지 않는다, 중복 처리는 claim 과 DB 제약이 막는다). */
    public boolean tryMarkDispatched(Long questionId) {
        try {
            return Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(keyOf(questionId), "1", DISPATCH_TTL));
        } catch (Exception e) {
            log.warn("평가 대기열 표시 확인 실패 - questionId: {} - error={}", questionId, e.getClass().getSimpleName());
            return true;
        }
    }
}
