package org.nexusscode.backend.security.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.global.exception.ErrorCode;
import org.nexusscode.backend.security.handler.CustomAuthenticationEntryPoint;
import org.nexusscode.backend.security.jwt.JWTProvider;
import org.nexusscode.backend.user.dto.UserDTO;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Map;

@Log4j2
@Component
@RequiredArgsConstructor
public class JWTCheckFilter extends OncePerRequestFilter {
    private final JWTProvider jwtProvider;
    private final CustomAuthenticationEntryPoint authenticationEntryPoint;
    private final AntPathMatcher pathMatcher = new AntPathMatcher();

    private static final List<String> EXCLUDE_URLS = List.of(
            "/swagger-ui/**",
            "/v3/api-docs/**",
            "/swagger-resources/**",
            "/webjars/**",
            "/configuration/**",
             "/internal-actuator/health/**",
             //커뮤니티나 인증 필요없는 부분 나중에 수정하기

            "/api/user/signup",
            "/api/user/kakao",
            "/api/user/kakao/login-link",
            "/api/user/find/email",
            "/api/user/find/password",
            "/api/user/check-email",
            "/api/user/login",
            "/api/sms/**",
            // 갱신 요청은 만료된 access token 을 들고 오므로 여기서 거르지 않고 RefreshTokenFilter 가 갱신 토큰을 검증한다.
            RefreshTokenFilter.REFRESH_ENDPOINT
    );

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();

        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }

        return EXCLUDE_URLS.stream().anyMatch(pattern -> pathMatcher.match(pattern, path));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {

        String authHeader = request.getHeader("Authorization");

        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            reject(request, response, new CustomException(ErrorCode.NO_AUTH_HEADER));
            return;
        }

        try {
            Map<String, Object> claims = jwtProvider.validateToken(authHeader.substring(7));
            UserDTO principal = UserDTO.fromClaims(claims);

            UsernamePasswordAuthenticationToken authentication =
                    new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
            SecurityContextHolder.getContext().setAuthentication(authentication);

        } catch (CustomException e) {
            reject(request, response, e);
            return;
        } catch (Exception e) {
            log.warn("JWT 처리 중 오류 - uri={}, error={}", request.getRequestURI(), e.getClass().getSimpleName());
            reject(request, response, new CustomException(ErrorCode.JWT_VALIDATION_ERROR));
            return;
        }

        filterChain.doFilter(request, response);
    }

    /**
     * 이 필터는 ExceptionTranslationFilter 보다 앞에 있어서 예외를 던지면 401 이 아니라 500 이 나간다.
     * 응답을 직접 401 로 쓰고 체인을 멈춘다. 로그에는 토큰·claims 를 남기지 않는다.
     */
    private void reject(HttpServletRequest request, HttpServletResponse response, CustomException e) throws IOException {
        log.debug("JWT 인증 실패 - uri={}, reason={}", request.getRequestURI(), e.getMessage());
        SecurityContextHolder.clearContext();
        request.setAttribute("customException", e);
        authenticationEntryPoint.commence(request, response, new BadCredentialsException(e.getMessage()));
    }
}
