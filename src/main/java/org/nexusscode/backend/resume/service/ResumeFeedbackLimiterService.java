package org.nexusscode.backend.resume.service;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.global.exception.ErrorCode;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

/**
 * 자소서 AI 첨삭 하루 한도. 문항 1개 = 1회로 센다(단건·다건·PDF 공통).
 * AI 를 부르기 전에 필요한 횟수를 한 번에 예약하고, 모자라면 아무것도 차감하지 않고 거절한다.
 */
@Service
@RequiredArgsConstructor
public class ResumeFeedbackLimiterService {

    public static final int DAILY_LIMIT = 20;
    private static final Duration WINDOW = Duration.ofDays(1);

    /**
     * KEYS[1]=카운터 키, ARGV[1]=차감할 횟수, ARGV[2]=한도, ARGV[3]=만료(ms)
     * 반환: 차감 뒤 누적 횟수, 한도를 넘으면 -1(차감 안 함)
     */
    private static final RedisScript<Long> RESERVE = new DefaultRedisScript<>("""
            local current = tonumber(redis.call('GET', KEYS[1]) or '0')
            local amount = tonumber(ARGV[1])
            if current + amount > tonumber(ARGV[2]) then
              return -1
            end
            current = redis.call('INCRBY', KEYS[1], amount)
            if redis.call('PTTL', KEYS[1]) < 0 then
              redis.call('PEXPIRE', KEYS[1], ARGV[3])
            end
            return current
            """, Long.class);

    private final RedisTemplate<String, Object> redisTemplate;

    public static String keyOf(Long userId) {
        return "resume_ai_feedback:" + userId + ":" + LocalDate.now();
    }

    /** 문항 1개 분량을 차감한다. */
    public void checkLimit(Long userId) {
        reserve(userId, 1);
    }

    /** 문항 amount 개 분량을 한 번에 차감한다. 남은 횟수가 모자라면 차감 없이 429. */
    public void reserve(Long userId, int amount) {
        if (amount <= 0) {
            return;
        }
        Long result = redisTemplate.execute(RESERVE, List.of(keyOf(userId)), amount, DAILY_LIMIT, WINDOW.toMillis());
        if (result == null || result < 0) {
            throw new CustomException(ErrorCode.API_RATE_LIMIT_EXCEEDED);
        }
    }
}
