package org.nexusscode.backend.resume.service;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Function;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.global.exception.ErrorCode;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 자소서 AI 첨삭 하루 한도. 문항 1개 = 1회로 센다(단건·다건·PDF 공통).
 * AI 를 부르기 전에 필요한 횟수를 한 번에 예약하고, 모자라면 아무것도 차감하지 않고 거절한다.
 * 예약한 트랜잭션이 롤백되면(첨삭 도중 실패 → 아무것도 저장되지 않음) **AI 호출이 끝나지 않은 만큼만** 돌려준다.
 * 이미 끝난 AI 호출까지 돌려주면, 마지막 단계에서 일부러 실패를 일으켜 비용을 쓰고도 횟수를 돌려받을 수 있다.
 */
@Service
@Log4j2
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

    /** KEYS[1]=카운터 키, ARGV[1]=돌려줄 횟수. 0 아래로는 내리지 않는다. */
    private static final RedisScript<Long> RELEASE = new DefaultRedisScript<>("""
            local current = tonumber(redis.call('GET', KEYS[1]) or '0')
            if current <= 0 then
              return 0
            end
            local amount = math.min(tonumber(ARGV[1]), current)
            return redis.call('DECRBY', KEYS[1], amount)
            """, Long.class);

    private final RedisTemplate<String, Object> redisTemplate;

    public static String keyOf(Long userId) {
        return "resume_ai_feedback:" + userId + ":" + LocalDate.now();
    }

    /**
     * 예약 1건. AI 호출이 끝날 때마다 {@link #markUsed()} 를 부른다.
     * 트랜잭션이 롤백되면 예약 - 사용 만큼만 돌려준다.
     */
    public static final class Reservation {
        private final String key;
        private final int amount;
        private final AtomicInteger used = new AtomicInteger();

        private Reservation(String key, int amount) {
            this.key = key;
            this.amount = amount;
        }

        public void markUsed() {
            used.updateAndGet(u -> Math.min(amount, u + 1));
        }
    }

    /** 문항 1개 분량을 차감한다. */
    public Reservation checkLimit(Long userId) {
        return reserve(userId, 1);
    }

    /** 문항 amount 개 분량을 한 번에 차감한다. 남은 횟수가 모자라면 차감 없이 429. */
    public Reservation reserve(Long userId, int amount) {
        Reservation reservation = new Reservation(keyOf(userId), Math.max(amount, 0));
        if (amount <= 0) {
            return reservation;
        }
        String key = reservation.key; // 자정을 넘겨 롤백돼도 예약한 날의 키에서 돌려주도록 지금 정한다
        Long result = redisTemplate.execute(RESERVE, List.of(key), amount, DAILY_LIMIT, WINDOW.toMillis());
        if (result == null || result < 0) {
            throw new CustomException(ErrorCode.API_RATE_LIMIT_EXCEEDED);
        }
        refundUnusedOnRollback(reservation);
        return reservation;
    }

    // DB 트랜잭션 없이 호출하는 첨삭도 중간 실패 시 미사용분만 반환한다.
    public <T> T withReservation(Long userId, int amount, Function<Reservation, T> work) {
        Reservation reservation = reserve(userId, amount);
        try {
            return work.apply(reservation);
        } finally {
            refundUnused(reservation);
        }
    }

    private void refundUnusedOnRollback(Reservation reservation) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status == STATUS_ROLLED_BACK) {
                        refundUnused(reservation);
                    }
                }
            });
        }
    }

    private void refundUnused(Reservation reservation) {
        int unused = reservation.amount - reservation.used.getAndSet(reservation.amount);
        if (unused <= 0) return;
        try {
            redisTemplate.execute(RELEASE, List.of(reservation.key), unused);
        } catch (Exception e) {
            log.warn("첨삭 한도 환불 실패 - amount: {} - error={}", unused, e.getClass().getSimpleName());
        }
    }
}
