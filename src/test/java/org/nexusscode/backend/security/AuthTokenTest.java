package org.nexusscode.backend.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.nexusscode.backend.security.jwt.JwtProperties;
import org.nexusscode.backend.security.repository.RedisRefreshTokenRepository;
import org.nexusscode.backend.support.IntegrationTestSupport;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 2번: 토큰·로그에 비밀번호·토큰이 남지 않는다.
 * 4번: 만료된 access token 을 갱신할 수 있고, 갱신 토큰 교체 뒤 이전 쿠키는 거부된다. 인증 실패는 500 이 아니라 401.
 * (추가) 회원 정보 수정이 비밀번호를 평문으로 이름 칸에 넣던 문제.
 */
@ExtendWith(OutputCaptureExtension.class)
class AuthTokenTest extends IntegrationTestSupport {

    @Autowired ObjectMapper objectMapper;
    @Autowired JwtProperties jwtProperties;
    @Autowired RedisRefreshTokenRepository refreshTokenRepository;

    record Login(String accessToken, String refreshToken) {}

    private Login login(String email, String password) throws Exception {
        MockHttpServletResponse res = mockMvc.perform(post("/api/user/login").param("username", email).param("password", password))
                .andExpect(status().isOk()).andReturn().getResponse();
        return new Login(objectMapper.readTree(res.getContentAsString()).get("accessToken").asText(), refreshCookieOf(res));
    }

    private static String refreshCookieOf(MockHttpServletResponse res) {
        String header = res.getHeader(HttpHeaders.SET_COOKIE);
        if (header == null || !header.startsWith("refreshToken=")) return null;
        return header.substring("refreshToken=".length(), header.indexOf(';'));
    }

    private JsonNode payloadOf(String jwt) throws Exception {
        return objectMapper.readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]));
    }

    private String expiredToken(TestUser user) {
        return expiredToken(user, "access");
    }

    private String expiredToken(TestUser user, String purpose) {
        Map<String, Object> claims = new HashMap<>(user.principal().getClaims());
        claims.put("token_use", purpose);
        Instant past = Instant.now().minus(Duration.ofHours(2));
        return Jwts.builder().setClaims(claims)
                .setIssuedAt(Date.from(past)).setExpiration(Date.from(past.plus(Duration.ofMinutes(10))))
                .signWith(Keys.hmacShaKeyFor(jwtProperties.getSecret().getBytes(StandardCharsets.UTF_8)), SignatureAlgorithm.HS256)
                .compact();
    }

    private MockHttpServletResponse refresh(String accessToken, String refreshCookie) throws Exception {
        return mockMvc.perform(post("/api/member/refresh")
                        .header("Authorization", "Bearer " + accessToken)
                        .cookie(new Cookie("refreshToken", refreshCookie)))
                .andReturn().getResponse();
    }

    private int callProtected(TestUser user, String accessToken) throws Exception {
        return mockMvc.perform(get("/api/interview/rate-limit").header("Authorization", "Bearer " + accessToken).header("userId", user.id()))
                .andReturn().getResponse().getStatus();
    }

    @Test
    void tokensAreBoundToPurposeAndAccount() throws Exception {
        TestUser user = createUser("purpose");
        Login login = login(user.email(), PASSWORD);
        TestUser other = createUser("different");
        assertThat(callProtected(user, login.refreshToken())).isEqualTo(401);
        assertThat(refresh(accessTokenFor(other), login.refreshToken()).getStatus()).isEqualTo(401);
        assertThat(refresh(expiredToken(other), login.refreshToken()).getStatus()).isEqualTo(401);
        assertThat(refresh("invalid", login.refreshToken()).getStatus()).isEqualTo(400);
        assertThat(refresh(login.refreshToken(), login.refreshToken()).getStatus()).isEqualTo(401);
        assertThat(refresh(login.accessToken(), login.refreshToken()).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("로그인 토큰에 password 가 없어도 보호된 API 가 동작하고, 로그에 해시·토큰·claims 가 남지 않는다")
    void tokenHasNoPasswordAndLogsAreClean(CapturedOutput output) throws Exception {
        TestUser user = createUser("auth");
        Login login = login(user.email(), PASSWORD);

        JsonNode payload = payloadOf(login.accessToken());
        assertThat(payload.has("password")).isFalse();
        assertThat(payload.get("userId").asLong()).isEqualTo(user.id());

        assertThat(callProtected(user, login.accessToken())).isEqualTo(200);

        String passwordHash = jdbc.queryForObject("SELECT password FROM user WHERE id = ?", String.class, user.id());
        assertThat(output.getAll())
                .doesNotContain(user.email(), PASSWORD)
                .doesNotContain(passwordHash)
                .doesNotContain(login.accessToken())
                .doesNotContain(login.refreshToken())
                .doesNotContain("JWT Claims");
    }

    @Test
    @DisplayName("인증 실패는 500 이 아니라 ErrorCode 의 상태로 응답 (없음·만료 401, 형식 오류 400)")
    void authFailuresAreNot500() throws Exception {
        TestUser user = createUser("auth");
        mockMvc.perform(get("/api/interview/rate-limit").header("userId", user.id())).andExpect(status().isUnauthorized());
        assertThat(callProtected(user, expiredToken(user))).as("만료 → 프론트가 갱신을 시도할 수 있는 401").isEqualTo(401);
        // 형식이 깨진 토큰은 기존 ErrorCode.MALFORMED_JWT(400) 그대로
        mockMvc.perform(get("/api/interview/rate-limit").header("userId", user.id()).header("Authorization", "Bearer abc.def.ghi"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("만료된 access token 으로 갱신 성공 → 새 쿠키로 다음 갱신 성공 → 이전 쿠키는 거부")
    void refreshAndRotate() throws Exception {
        TestUser user = createUser("auth");
        Login login = login(user.email(), PASSWORD);

        MockHttpServletResponse first = refresh(expiredToken(user), login.refreshToken());
        assertThat(first.getStatus()).isEqualTo(200);
        String newAccess = objectMapper.readTree(first.getContentAsString()).get("result").get("accessToken").asText();
        assertThat(callProtected(user, newAccess)).isEqualTo(200);

        // 테스트 설정은 갱신 토큰 만료가 30분이라 갱신할 때마다 교체된다
        String rotated = refreshCookieOf(first);
        assertThat(rotated).isNotNull().isNotEqualTo(login.refreshToken());
        assertThat(refreshTokenRepository.getRefreshToken(user.id().toString())).contains(rotated);

        assertThat(refresh(expiredToken(user), rotated).getStatus()).as("새 쿠키로 다음 갱신").isEqualTo(200);
        assertThat(refresh(expiredToken(user), login.refreshToken()).getStatus()).as("교체 전 쿠키").isEqualTo(401);
    }

    /**
     * 코드 리뷰 지적: 탭 두 개가 같은 갱신 토큰으로 동시에 갱신하면 둘 다 새 토큰을 Redis 에 쓰고 쿠키로 내려서,
     * 브라우저에 남는 쿠키와 Redis 값이 어긋날 수 있었다(다음 갱신 401 → 로그아웃).
     */
    @Test
    @DisplayName("같은 갱신 토큰으로 동시에 갱신해도, 내려간 갱신 쿠키는 모두 Redis 값과 같다")
    void concurrentRefreshKeepsCookieAndRedisInSync() throws Exception {
        TestUser user = createUser("auth");
        Login login = login(user.email(), PASSWORD);
        final int TABS = 4;

        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(TABS);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.List<java.util.concurrent.Future<MockHttpServletResponse>> futures = new java.util.ArrayList<>();
        for (int i = 0; i < TABS; i++) {
            futures.add(executor.submit(() -> {
                start.await();
                return refresh(expiredToken(user), login.refreshToken());
            }));
        }
        start.countDown();
        java.util.List<Integer> statuses = new java.util.ArrayList<>();
        java.util.List<String> cookies = new java.util.ArrayList<>();
        for (var f : futures) {
            MockHttpServletResponse res = f.get(10, java.util.concurrent.TimeUnit.SECONDS);
            statuses.add(res.getStatus());
            String cookie = refreshCookieOf(res);
            if (cookie != null) cookies.add(cookie);
        }
        executor.shutdown();
        String stored = refreshTokenRepository.getRefreshToken(user.id().toString()).orElseThrow();
        System.out.println("REFRESH_RACE statuses=" + statuses + " cookies=" + cookies.size() + " distinct=" + cookies.stream().distinct().count());

        assertThat(statuses).contains(200);
        assertThat(cookies).as("내려간 갱신 쿠키").isNotEmpty().allMatch(stored::equals);
    }

    @Test
    @DisplayName("만료된 갱신 토큰은 401")
    void expiredRefreshRejected() throws Exception {
        TestUser user = createUser("auth");
        String expiredRefresh = expiredToken(user, "refresh");
        refreshTokenRepository.saveRefreshToken(user.id().toString(), expiredRefresh, Duration.ofMinutes(5));
        assertThat(refresh(expiredToken(user), expiredRefresh).getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("회원 정보 수정: 이름·비밀번호가 제자리에 저장되고(비밀번호는 해시) 새 비밀번호로 로그인된다")
    void modifyStoresFieldsCorrectly() throws Exception {
        TestUser user = createUser("modify");
        Login login = login(user.email(), PASSWORD);

        mockMvc.perform(put("/api/user/modify")
                        .header("Authorization", "Bearer " + login.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + user.email() + "\",\"password\":\"newPass123!\",\"name\":\"새이름\"}"))
                .andExpect(status().isOk());

        Map<String, Object> row = jdbc.queryForMap("SELECT name, password FROM user WHERE id = ?", user.id());
        assertThat(row.get("name")).isEqualTo("새이름");
        assertThat(passwordEncoder.matches("newPass123!", (String) row.get("password"))).isTrue();

        login(user.email(), "newPass123!");
        mockMvc.perform(post("/api/user/login").param("username", user.email()).param("password", PASSWORD))
                .andExpect(status().is4xxClientError());
    }
}
