package org.nexusscode.backend.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.nexusscode.backend.support.IntegrationTestSupport;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 11번: 지원 공고 목록·검색이 공고마다 자소서를 다시 조회하지 않아야 한다.
 * 페이지 크기 1·10·20 에서 요청 1건이 쓰는 SQL 수가 같아야 한다(공고 수에 비례하지 않음).
 */
class ApplicationListQueryCountTest extends IntegrationTestSupport {

    @Autowired EntityManagerFactory emf;
    @Autowired ObjectMapper objectMapper;

    private TestUser user;
    private String token;

    @BeforeEach
    void seed() {
        user = createUser("list");
        for (int i = 0; i < 25; i++) createApplicationWithResume(user, "회사" + i);
        TestUser other = createUser("other");
        for (int i = 0; i < 5; i++) createApplicationWithResume(other, "남의회사" + i);
        token = accessTokenFor(user);
    }

    private long statementsFor(String url) throws Exception {
        Statistics stats = emf.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        MvcResult result = mockMvc.perform(get(url).header("Authorization", "Bearer " + token).header("userId", user.id()))
                .andExpect(status().isOk())
                .andReturn();
        long count = stats.getPrepareStatementCount();
        lastBody = objectMapper.readTree(result.getResponse().getContentAsString());
        return count;
    }

    private JsonNode lastBody;

    @ParameterizedTest(name = "목록 size={0}")
    @ValueSource(ints = {1, 10, 20})
    @DisplayName("목록: 요청당 SQL 수가 페이지 크기와 무관")
    void listQueryCountIsConstant(int size) throws Exception {
        long statements = statementsFor("/api/application?page=1&size=" + size);
        System.out.printf("QUERY_COUNT_MEASURE api=list size=%d statements=%d%n", size, statements);

        JsonNode page = lastBody.get("result");
        assertThat(page.get("content")).hasSize(size);
        assertThat(page.get("totalElements").asInt()).isEqualTo(25);
        JsonNode first = page.get("content").get(0);
        assertThat(first.get("resumeId").isNumber()).isTrue();
        assertThat(first.get("resumeFeedbackStatus").asText()).isNotBlank();
        assertThat(statements).isLessThanOrEqualTo(3);
    }

    @ParameterizedTest(name = "검색 size={0}")
    @CsvSource({"1", "10", "20"})
    @DisplayName("검색: 요청당 SQL 수가 페이지 크기와 무관하고, 남의 공고는 나오지 않음")
    void searchQueryCountIsConstant(int size) throws Exception {
        long statements = statementsFor("/api/application/search?page=1&size=" + size + "&searchWord=회사");
        System.out.printf("QUERY_COUNT_MEASURE api=search size=%d statements=%d%n", size, statements);

        JsonNode page = lastBody.get("result");
        assertThat(page.get("content")).hasSize(size);
        assertThat(page.get("totalElements").asInt()).isEqualTo(25);
        page.get("content").forEach(item -> assertThat(item.get("companyName").asText()).doesNotStartWith("남의"));
        assertThat(statements).isLessThanOrEqualTo(3);
    }
}
