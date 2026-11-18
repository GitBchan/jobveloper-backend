package org.nexusscode.backend.security.repository;

import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

@Repository
@RequiredArgsConstructor
@Log4j2
public class RedisRefreshTokenRepository {

    private final RedisTemplate<String, Object> redisTemplate;

    /** KEYS[1]=키, ARGV[1]=지금 쿠키의 토큰, ARGV[2]=새 토큰, ARGV[3]=TTL(ms). 저장값이 지금 토큰과 같을 때만 바꾼다. */
    private static final RedisScript<Long> ROTATE = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])
              return 1
            end
            return 0
            """, Long.class);

    private String getRefreshKey(String userId) {
        return "refresh:" + userId;
    }

    public void saveRefreshToken(String userId, String refreshToken, Duration ttl) {
        try {
            redisTemplate.opsForValue().set(getRefreshKey(userId), refreshToken, ttl);
            log.info("Saved refresh token for {} with TTL {}", userId, ttl);
        } catch (Exception e) {
            log.error("Failed to save refresh token for userId: {}", userId, e);
        }
    }

    /**
     * 갱신 토큰 교체. 같은 토큰으로 동시에 갱신해도 한 요청만 바꾼다(나머지는 false).
     * 수정 전에는 동시 요청이 각자 새 토큰을 써서, 브라우저에 남는 쿠키와 Redis 값이 어긋날 수 있었다.
     */
    public boolean rotateRefreshToken(String userId, String currentToken, String newToken, Duration ttl) {
        Long result = redisTemplate.execute(ROTATE, List.of(getRefreshKey(userId)), currentToken, newToken, ttl.toMillis());
        return result != null && result == 1L;
    }

    public Optional<String> getRefreshToken(String userId) {
        try {
            Object value = redisTemplate.opsForValue().get(getRefreshKey(userId));
            if (value instanceof String token) {
                return Optional.of(token);
            }
            log.warn("Refresh token is not a string for userId: {}", userId);
        } catch (Exception e) {
            log.error("Failed to get refresh token for userId: {}", userId, e);
        }
        return Optional.empty();
    }

    public void deleteRefreshToken(String userId) {
        try {
            redisTemplate.delete(getRefreshKey(userId));
            log.info("Deleted refresh token for userId: {}", userId);
        } catch (Exception e) {
            log.error("Failed to delete refresh token for userId: {}", userId, e);
        }
    }
}
