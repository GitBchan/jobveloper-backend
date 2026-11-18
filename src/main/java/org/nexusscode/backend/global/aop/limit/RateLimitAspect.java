package org.nexusscode.backend.global.aop.limit;

import lombok.RequiredArgsConstructor;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.global.exception.ErrorCode;
import org.nexusscode.backend.user.dto.UserDTO;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

@Aspect
@Component
@RequiredArgsConstructor
public class RateLimitAspect {

    /**
     * 확인·증가·최초 만료를 Redis 안에서 한 번에 처리한다(동시 요청이 같은 값을 읽고 덮어쓰지 않도록).
     * - 한도에 이미 도달했으면 증가하지 않고 -1 을 돌려준다.
     * - 만료가 없는 키(-1)에는 만료를 다시 건다. 수정 전 코드가 SET 으로 TTL 을 지워 영구 잠금된 키를 복구한다.
     * KEYS[1]=카운터 키, ARGV[1]=한도, ARGV[2]=기간(ms)
     */
    private static final RedisScript<Long> CHECK_AND_INCREMENT = new DefaultRedisScript<>("""
            if redis.call('PTTL', KEYS[1]) == -1 then
              redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            local current = tonumber(redis.call('GET', KEYS[1]) or '0')
            if current >= tonumber(ARGV[1]) then
              return -1
            end
            current = redis.call('INCR', KEYS[1])
            if current == 1 then
              redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            return current
            """, Long.class);

    private final RedisTemplate<String, Object> redisTemplate;

    @Around("@annotation(rateLimit)")
    public Object checkRateLimit(ProceedingJoinPoint joinPoint, RateLimit rateLimit) throws Throwable {

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof UserDTO user)) {
            throw new CustomException(ErrorCode.UNAUTHORIZED);
        }

        String key = "rate:" + joinPoint.getSignature().getName() + ":" + user.getEmail();
        long windowMillis = Duration.of(rateLimit.duration(), rateLimit.timeUnit()).toMillis();

        Long result = redisTemplate.execute(CHECK_AND_INCREMENT, List.of(key), rateLimit.limit(), windowMillis);
        if (result == null || result < 0) {
            throw new CustomException(ErrorCode.API_RATE_LIMIT_EXCEEDED);
        }

        return joinPoint.proceed();
    }
}
