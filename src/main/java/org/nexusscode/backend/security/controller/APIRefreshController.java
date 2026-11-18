package org.nexusscode.backend.security.controller;

import io.swagger.v3.oas.annotations.Operation;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.nexusscode.backend.global.common.CommonResponse;
import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.global.exception.ErrorCode;
import org.nexusscode.backend.security.dto.TokenResponseDTO;
import org.nexusscode.backend.security.filter.RefreshTokenFilter;
import org.nexusscode.backend.security.jwt.JWTProvider;
import org.nexusscode.backend.security.repository.RedisRefreshTokenRepository;
import org.nexusscode.backend.user.dto.UserDTO;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * 갱신 토큰 자체의 검증(서명·만료·Redis 저장값 일치)은 {@link RefreshTokenFilter} 가 먼저 한다.
 */
@Log4j2
@RestController
@RequiredArgsConstructor
public class APIRefreshController {

    private static final Duration REFRESH_TTL = Duration.ofDays(1);
    private static final long ROTATE_WHEN_LEFT_MINUTES = 60;

    private final JWTProvider jwtProvider;
    private final RedisRefreshTokenRepository redisRefreshTokenRepository;

    @Operation(summary = "token refresh 요청.")
    @RequestMapping(RefreshTokenFilter.REFRESH_ENDPOINT)
    public ResponseEntity<CommonResponse<TokenResponseDTO>> refresh(
            @RequestHeader("Authorization") String authHeader,
            @CookieValue(name = "refreshToken", required = false) String refreshToken,
            HttpServletResponse response
    ) {

        if (refreshToken == null) {
            throw new CustomException(ErrorCode.TOKEN_INVALID);
        }

        if (authHeader == null || authHeader.length() < 7) {
            throw new CustomException(ErrorCode.TOKEN_INVALID);
        }

        String accessToken = authHeader.substring(7);

        Map<String, Object> claims = jwtProvider.validateToken(refreshToken);
        String userId = String.valueOf(UserDTO.userIdOf(claims));
        String name = (String) claims.get("name");

        if (!isExpired(accessToken)) {
            return ResponseEntity.ok(new CommonResponse<>("accessToken이 아직 만료되지 않았습니다..", 200, new TokenResponseDTO(accessToken, userId, name)));
        }

        Map<String, Object> userClaims = new HashMap<>(claims);
        userClaims.remove("exp");
        userClaims.remove("iat");

        String newAccessToken = jwtProvider.generateAccessToken(userClaims);

        if (expiresSoon(claims)) {
            String newRefreshToken = jwtProvider.generateRefreshToken(userClaims);
            // 쿠키와 Redis 가 같은 토큰을 가리켜야 다음 갱신이 통과하고, 이전 토큰은 거부된다.
            // 같은 쿠키로 동시에 갱신하면(탭 여러 개) 한 요청만 교체하고, 나머지는 새 액세스 토큰만 받는다.
            // 브라우저의 쿠키 저장소는 탭끼리 공유하므로 교체한 요청의 쿠키가 남는다.
            if (!redisRefreshTokenRepository.rotateRefreshToken(userId, refreshToken, newRefreshToken, REFRESH_TTL)) {
                return ResponseEntity.ok(new CommonResponse<>("accessToken이 교체되었습니다.", 200, new TokenResponseDTO(newAccessToken, userId, name)));
            }

            ResponseCookie refreshCookie = ResponseCookie.from("refreshToken", newRefreshToken)
                    .httpOnly(true)
                    .secure(true)
                    .path("/")
                    .sameSite("Strict")
                    .maxAge(REFRESH_TTL)
                    .build();

            response.setHeader(HttpHeaders.SET_COOKIE, refreshCookie.toString());
        }

        return ResponseEntity.ok(new CommonResponse<>("accessToken이 교체되었습니다.", 200, new TokenResponseDTO(newAccessToken, userId, name)));
    }

    private boolean expiresSoon(Map<String, Object> claims) {
        long expEpochSeconds = ((Number) claims.get("exp")).longValue();
        long leftMillis = expEpochSeconds * 1000 - System.currentTimeMillis();
        return Duration.ofMillis(leftMillis).toMinutes() < ROTATE_WHEN_LEFT_MINUTES;
    }

    private boolean isExpired(String token) {
        try {
            jwtProvider.validateToken(token);
            return false;
        } catch (CustomException e) {
            return ErrorCode.EXPIRED_JWT.getMessage().equals(e.getMessage());
        }
    }
}
