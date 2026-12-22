package org.nexusscode.backend.security.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.global.exception.ErrorCode;
import org.nexusscode.backend.security.handler.CustomAuthenticationEntryPoint;
import org.nexusscode.backend.security.jwt.JWTProvider;
import org.nexusscode.backend.security.repository.RedisRefreshTokenRepository;
import org.nexusscode.backend.user.dto.UserDTO;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;

/**
 * 갱신 요청(/api/member/refresh)만 처리한다. 쿠키의 갱신 토큰이 서명·만료 검증을 통과하고
 * Redis 에 저장된 "현재 갱신 토큰"과 같을 때만 컨트롤러로 보낸다(교체된 이전 토큰은 거부).
 */
@Component
@RequiredArgsConstructor
@Log4j2
public class RefreshTokenFilter extends OncePerRequestFilter {

    public static final String REFRESH_ENDPOINT = "/api/member/refresh";

    private final JWTProvider jwtProvider;
    private final RedisRefreshTokenRepository redisRefreshTokenRepository;
    private final CustomAuthenticationEntryPoint authenticationEntryPoint;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().equals(REFRESH_ENDPOINT);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        try {
            String refreshToken = Arrays.stream(Optional.ofNullable(request.getCookies()).orElse(new Cookie[0]))
                    .filter(c -> "refreshToken".equals(c.getName()))
                    .map(Cookie::getValue)
                    .findFirst()
                    .orElseThrow(() -> new CustomException(ErrorCode.TOKEN_INVALID));

            Map<String, Object> claims = jwtProvider.validateRefreshToken(refreshToken);
            String userId = String.valueOf(UserDTO.userIdOf(claims));

            String storedToken = redisRefreshTokenRepository.getRefreshToken(userId)
                    .orElseThrow(() -> new CustomException(ErrorCode.TOKEN_INVALID));

            if (!storedToken.equals(refreshToken)) {
                throw new CustomException(ErrorCode.TOKEN_TAMPERED);
            }
        } catch (CustomException e) {
            reject(request, response, e);
            return;
        } catch (Exception e) {
            log.warn("RefreshTokenFilter - 처리 중 오류: {}", e.getClass().getSimpleName());
            reject(request, response, new CustomException(ErrorCode.JWT_VALIDATION_ERROR));
            return;
        }

        filterChain.doFilter(request, response);
    }

    private void reject(HttpServletRequest request, HttpServletResponse response, CustomException e) throws IOException {
        log.info("갱신 토큰 거부 - reason={}", e.getClass().getSimpleName());
        request.setAttribute("customException", e);
        authenticationEntryPoint.commence(request, response, new BadCredentialsException(e.getMessage()));
    }
}
