package org.nexusscode.backend.interview;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexusscode.backend.support.IntegrationTestSupport;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 8번: 최근 면접·이어하기. 세션이 0·1·여러 건일 때 항상 같은 기준(생성 시각, 같으면 ID)으로 최신 1건.
 */
class InterviewRecentSessionTest extends IntegrationTestSupport {

    @Autowired ObjectMapper objectMapper;

    private ResultActions as(TestUser user, MockHttpServletRequestBuilder request) throws Exception {
        return mockMvc.perform(request.header("Authorization", "Bearer " + accessTokenFor(user)).header("userId", user.id()));
    }

    private JsonNode result(ResultActions actions) throws Exception {
        return objectMapper.readTree(actions.andReturn().getResponse().getContentAsString()).get("result");
    }

    @Test
    @DisplayName("최근 면접: 0건이면 null, 1건이면 그 세션")
    void recentWithZeroAndOne() throws Exception {
        TestUser user = createUser("recent");
        assertThat(result(as(user, get("/api/interview/recent")).andExpect(status().isOk())).isNull()).isTrue();

        Long applicationId = createApplicationWithResume(user, "회사");
        Long only = createSession(user, applicationId, 1, false, "NOW()");
        assertThat(result(as(user, get("/api/interview/recent")).andExpect(status().isOk())).get("sessionId").asLong()).isEqualTo(only);
    }

    @Test
    @DisplayName("최근 면접: 여러 건이면 생성 시각이 가장 늦은 것, 같으면 ID 가 큰 것")
    void recentWithMany() throws Exception {
        TestUser user = createUser("recent");
        Long applicationId = createApplicationWithResume(user, "회사");
        createSession(user, applicationId, 1, false, "'2026-01-01 00:00:00'");
        createSession(user, applicationId, 1, false, "'2026-01-02 00:00:00'");
        Long latest = createSession(user, applicationId, 1, false, "'2026-01-02 00:00:00'");
        createSession(createUser("someoneElse"), createApplicationWithResume(createUser("x"), "x"), 1, false, "'2027-01-01 00:00:00'");

        assertThat(result(as(user, get("/api/interview/recent")).andExpect(status().isOk())).get("sessionId").asLong()).isEqualTo(latest);
    }

    @Test
    @DisplayName("이어하기: 최신 세션의 첫 미답변 문항으로 연결, 세션이 없으면 404(500 아님)")
    void connection() throws Exception {
        TestUser user = createUser("connect");
        Long applicationId = createApplicationWithResume(user, "회사");

        as(user, get("/api/interview/{applicationId}/connection", applicationId)).andExpect(status().isNotFound());

        createSession(user, applicationId, 3, true, "'2026-01-01 00:00:00'");
        Long latest = createSession(user, applicationId, 3, false, "'2026-01-02 00:00:00'");
        // 최신 세션의 0번 문항만 답변 → 1번으로 연결돼야 한다
        Long q0 = questionIdsOf(latest).get(0);
        insert("INSERT INTO interview_answer (created_at, modified_at, answer_status, audio_length, cheated, question_id) VALUES (NOW(), NOW(), 'DONE', 1, b'0', ?)", q0);

        JsonNode body = result(as(user, get("/api/interview/{applicationId}/connection", applicationId)).andExpect(status().isOk()));
        assertThat(body.get("sessionId").asLong()).isEqualTo(latest);
        assertThat(body.get("seq").asInt()).isEqualTo(1);
    }
}
