package org.nexusscode.backend.security.jwt;

import io.jsonwebtoken.*;
import io.jsonwebtoken.security.Keys;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.global.exception.ErrorCode;
import org.nexusscode.backend.user.dto.UserDTO;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@Log4j2
@Component
@RequiredArgsConstructor
public class JWTProvider {

    private final JwtProperties jwtProperties;

    private SecretKey getSigningKey() {
        try {
            return Keys.hmacShaKeyFor(jwtProperties.getSecret().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid Secret Key", e);
        }
    }

    public String generateAccessToken(Map<String, Object> claims) {
        return generateToken(claims, jwtProperties.getAccessExpireMin(), "access");
    }

    public String generateRefreshToken(Map<String, Object> claims) {
        return generateToken(claims, jwtProperties.getRefreshExpireMin(), "refresh");
    }

    private String generateToken(Map<String, Object> claims, int expireMinutes, String purpose) {
        Instant now = Instant.now();
        Instant expiry = now.plus(Duration.ofMinutes(expireMinutes));

        // jti: 같은 사용자·같은 초에 발급해도 토큰이 서로 달라야 갱신 토큰 교체(이전 토큰 거부)가 성립한다.
        Map<String, Object> body = new HashMap<>(claims);
        body.put("token_use", purpose);
        body.put("jti", UUID.randomUUID().toString());

        return Jwts.builder()
                .setHeader(Map.of("typ", "JWT"))
                .setClaims(body)
                .setIssuedAt(Date.from(now))
                .setExpiration(Date.from(expiry))
                .signWith(getSigningKey(), SignatureAlgorithm.HS256)
                .compact();
    }

    public Map<String, Object> validateAccessToken(String token) {
        return parse(token, "access", false);
    }

    public Map<String, Object> validateRefreshToken(String token) {
        return parse(token, "refresh", false);
    }

    // 갱신 시에만 서명이 검증된 만료 액세스 토큰의 계정과 용도를 확인한다.
    public boolean needsRefresh(String accessToken, Long refreshUserId) {
        Map<String, Object> claims = parse(accessToken, "access", true);
        if (!refreshUserId.equals(UserDTO.userIdOf(claims))) {
            throw new CustomException(ErrorCode.TOKEN_INVALID);
        }
        return ((Number) claims.get("exp")).longValue() <= Instant.now().getEpochSecond();
    }

    private Map<String, Object> parse(String token, String purpose, boolean allowExpired) {
        Claims claims;
        try {
            claims = Jwts.parserBuilder()
                    .setSigningKey(getSigningKey())
                    .build()
                    .parseClaimsJws(token)
                    .getBody();

        } catch (MalformedJwtException e) {
            log.warn("Malformed JWT token: {}", e.getClass().getSimpleName());
            throw new CustomException(ErrorCode.MALFORMED_JWT);

        } catch (ExpiredJwtException e) {
            if (!allowExpired) {
                throw new CustomException(ErrorCode.EXPIRED_JWT);
            }
            claims = e.getClaims();

        } catch (InvalidClaimException e) {
            log.warn("Invalid JWT claims: {}", e.getClass().getSimpleName());
            throw new CustomException(ErrorCode.INVALID_CLAIM);

        } catch (JwtException | IllegalArgumentException e) {
            log.warn("JWT validation error: {}", e.getClass().getSimpleName());
            throw new CustomException(ErrorCode.JWT_VALIDATION_ERROR);
        }
        if (!purpose.equals(claims.get("token_use")) || !(claims.get("userId") instanceof Number)
                || !(claims.get("exp") instanceof Number)) {
            throw new CustomException(ErrorCode.TOKEN_INVALID);
        }
        return claims;
    }
}
