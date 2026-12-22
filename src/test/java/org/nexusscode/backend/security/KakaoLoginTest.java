package org.nexusscode.backend.security;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.nexusscode.backend.support.IntegrationTestSupport;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.web.servlet.MvcResult;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 카카오 로그인을 가짜 카카오 서버(127.0.0.1:18089, application-test.yml)로 끝까지 실행한다.
 * 인가 코드 → 카카오 토큰 → 카카오 사용자 정보 → 회원 생성/조회 → 우리 JWT 발급.
 *
 * 인가 코드 형식: "<시나리오>.<id>" — 가짜 서버가 시나리오에 맞는 응답을 준다. 이메일은 "<id>@kakao.test".
 */
@ExtendWith(OutputCaptureExtension.class)
class KakaoLoginTest extends IntegrationTestSupport {

    private static HttpServer kakao;

    @BeforeAll
    static void startFakeKakao() throws IOException {
        kakao = HttpServer.create(new InetSocketAddress("127.0.0.1", 18089), 0);
        kakao.createContext("/oauth/token", KakaoLoginTest::token);
        kakao.createContext("/v2/user/me", KakaoLoginTest::userInfo);
        kakao.start();
    }

    @AfterAll
    static void stopFakeKakao() {
        kakao.stop(0);
    }

    private static void token(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String code = null;
        for (String pair : body.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv[0].equals("code")) code = URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
        }
        if (code == null || code.startsWith("expired.")) {
            respond(exchange, 400, "{\"error\":\"invalid_grant\",\"error_description\":\"authorization code not found\"}");
            return;
        }
        String accessToken = "kakao-at-" + Base64.getUrlEncoder().encodeToString(code.getBytes(StandardCharsets.UTF_8));
        respond(exchange, 200, "{\"access_token\":\"" + accessToken + "\",\"token_type\":\"bearer\",\"expires_in\":21599}");
    }

    private static void userInfo(HttpExchange exchange) throws IOException {
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        String code = new String(Base64.getUrlDecoder().decode(auth.substring("Bearer kakao-at-".length())), StandardCharsets.UTF_8);
        String scenario = code.substring(0, code.indexOf('.'));
        String email = code.substring(code.indexOf('.') + 1) + "@kakao.test";

        String account = switch (scenario) {
            case "nickname" -> "{\"profile\":{\"nickname\":\"카카오닉\"},\"has_email\":true,\"is_email_valid\":true,\"is_email_verified\":true,\"email\":\"" + email + "\"}";
            // 프로필 제공에 동의하지 않은 사용자: profile 필드가 없다
            case "noprofile" -> "{\"has_email\":true,\"is_email_valid\":true,\"is_email_verified\":true,\"email\":\"" + email + "\"}";
            case "noemail" -> "{\"profile\":{\"nickname\":\"카카오닉\"},\"has_email\":false}";
            default -> throw new IllegalArgumentException(scenario);
        };
        respond(exchange, 200, "{\"id\":1234,\"kakao_account\":" + account + "}");
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private MvcResult kakaoLogin(String code) throws Exception {
        return mockMvc.perform(get("/api/user/kakao").param("accessToken", code)).andReturn();
    }

    private static String newId() {
        return "k" + UUID.randomUUID().toString().substring(0, 8);
    }

    @Test
    @DisplayName("처음 로그인하면 소셜 회원을 만들고 JWT·갱신 토큰을 발급한다. 두 번째 로그인은 같은 회원")
    void firstAndSecondLogin(CapturedOutput output) throws Exception {
        String id = newId();
        MvcResult first = kakaoLogin("nickname." + id);
        MvcResult second = kakaoLogin("nickname." + id);

        assertThat(first.getResponse().getStatus()).isEqualTo(200);
        assertThat(second.getResponse().getStatus()).isEqualTo(200);

        String body = first.getResponse().getContentAsString();
        String accessToken = JsonPath.read(body, "$.result.accessToken");
        String userId = JsonPath.read(body, "$.result.userId");
        assertThat((String) JsonPath.read(second.getResponse().getContentAsString(), "$.result.userId")).isEqualTo(userId);

        Map<String, Object> user = jdbc.queryForMap("SELECT id, name, social FROM user WHERE email = ?", id + "@kakao.test");
        assertThat(String.valueOf(user.get("id"))).isEqualTo(userId);
        assertThat(user.get("name")).isEqualTo("카카오닉");
        assertThat(user.get("social")).isEqualTo(true);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user WHERE email = ?", Integer.class, id + "@kakao.test")).isEqualTo(1);

        assertThat(jwtProvider.validateAccessToken(accessToken)).doesNotContainKey("password").containsEntry("social", true);
        assertThat(first.getResponse().getHeader("Set-Cookie")).startsWith("refreshToken=");
        assertThat(redisTemplate.hasKey("refresh:" + userId)).as("갱신 토큰 Redis 저장").isTrue();

        assertThat(output.getAll()).as("로그에 이메일을 남기지 않는다").doesNotContain(id + "@kakao.test");
    }

    @Test
    @DisplayName("프로필 제공에 동의하지 않은 사용자도 로그인된다(이름은 '소셜회원')")
    void loginWithoutProfile() throws Exception {
        String id = newId();
        MvcResult result = kakaoLogin("noprofile." + id);

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT name FROM user WHERE email = ?", String.class, id + "@kakao.test")).isEqualTo("소셜회원");
    }

    @Test
    @DisplayName("이메일 제공에 동의하지 않으면 400")
    void loginWithoutEmail() throws Exception {
        assertThat(kakaoLogin("noemail." + newId()).getResponse().getStatus()).isEqualTo(400);
    }

    @Test
    @DisplayName("만료되거나 이미 쓴 인가 코드는 500 이 아니라 401")
    void expiredAuthorizationCode() throws Exception {
        assertThat(kakaoLogin("expired." + newId()).getResponse().getStatus()).isEqualTo(401);
    }
}
