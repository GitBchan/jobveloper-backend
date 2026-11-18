package org.nexusscode.backend.support;

import org.junit.jupiter.api.BeforeEach;
import org.nexusscode.backend.interview.client.AwsClient;
import org.nexusscode.backend.interview.service.AwsService;
import org.nexusscode.backend.interview.service.GeneratorService;
import org.nexusscode.backend.resume.service.ResumeItemFeedbackService;
import org.nexusscode.backend.security.jwt.JWTProvider;
import org.nexusscode.backend.user.dto.UserDTO;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 통합 테스트 공통 기반.
 * - DB/Redis: load-test/docker-compose.yml 의 일회용 컨테이너 (application-test.yml)
 * - 외부 호출(GPT·TTS·STT·S3)이 있는 빈은 전부 목으로 대체한다. 모든 테스트가 같은 목 구성을 써서 컨텍스트를 하나만 띄운다.
 */
@SpringBootTest
@AutoConfigureMockMvc
public abstract class IntegrationTestSupport {

    public static final String PASSWORD = "test1234!";

    @MockitoBean protected AwsService awsService;
    @MockitoBean protected AwsClient awsClient;
    @MockitoBean protected GeneratorService generatorService;
    @MockitoBean protected ResumeItemFeedbackService resumeItemFeedbackService;

    @Autowired protected MockMvc mockMvc;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected RedisTemplate<String, Object> redisTemplate;
    @Autowired protected JWTProvider jwtProvider;
    @Autowired protected PasswordEncoder passwordEncoder;

    @BeforeEach
    void flushRedis() {
        redisTemplate.execute(connection -> {
            connection.serverCommands().flushDb();
            return null;
        }, true);
        SecurityContextHolder.clearContext();
    }

    public record TestUser(Long id, String email, String name) {
        public UserDTO principal() {
            return new UserDTO(id, email, "", name, false, List.of("USER"));
        }
    }

    protected TestUser createUser(String prefix) {
        String email = prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@test.com";
        String name = prefix;
        Long id = insert("INSERT INTO user (email, password, name, social, created_at, modified_at) VALUES (?, ?, ?, b'0', NOW(), NOW())",
                email, passwordEncoder.encode(PASSWORD), name);
        jdbc.update("INSERT INTO user_user_role_list (user_id, user_role_list) VALUES (?, 'USER')", id);
        jdbc.update("INSERT INTO user_stat (user_id, total_interviews, total_resumes, created_at, modified_at) VALUES (?, 0, 0, NOW(), NOW())", id);
        return new TestUser(id, email, name);
    }

    protected Long createApplicationWithResume(TestUser user, String company) {
        Long applicationId = insert("INSERT INTO job_applications (user_id, saramin_job_id, company_name, job_title, status, experience_level, created_at, modified_at) " +
                "VALUES (?, ?, ?, '백엔드', 'IN_PROGRESS', '신입', NOW(), NOW())", user.id(), "T-" + UUID.randomUUID(), company);
        insert("INSERT INTO resumes (application_id, user_id, is_saved, feedback_status, ai_count, created_at, modified_at) " +
                "VALUES (?, ?, b'0', 'BEFORE_FEEDBACK', 0, NOW(), NOW())", applicationId, user.id());
        return applicationId;
    }

    protected Long resumeIdOf(Long applicationId) {
        return jdbc.queryForObject("SELECT id FROM resumes WHERE application_id = ?", Long.class, applicationId);
    }

    /** 세션 1개 + 질문 questionCount개. answered=true 면 질문마다 DONE 답변·피드백, 마지막에 요약까지 만든다. */
    protected Long createSession(TestUser user, Long applicationId, int questionCount, boolean answered, String createdAtExpr) {
        Long sessionId = insert("INSERT INTO interview_session (created_at, modified_at, additional_question, question_count, saved, title, voice, application_id, user_id) " +
                "VALUES (" + createdAtExpr + ", NOW(), b'0', ?, b'0', ?, 'ONYX', ?, ?)", questionCount, user.name() + "의 면접", applicationId, user.id());
        for (int seq = 0; seq < questionCount; seq++) {
            Long questionId = insert("INSERT INTO interview_question (created_at, modified_at, question_text, intent_text, interview_type, seq, session_id) " +
                    "VALUES (NOW(), NOW(), ?, '의도', 'TECHNICAL', ?, ?)", user.name() + "의 질문 " + seq, seq, sessionId);
            if (answered) {
                Long answerId = insert("INSERT INTO interview_answer (created_at, modified_at, answer_status, audio_length, cheated, transcript, question_id) " +
                        "VALUES (NOW(), NOW(), 'DONE', 30, b'0', ?, ?)", user.name() + "의 비공개 답변", questionId);
                insert("INSERT INTO answer_feedback (created_at, modified_at, feedback_text, complete_answer, question_fulfilled, answer_id) " +
                        "VALUES (NOW(), NOW(), ?, b'1', b'1', ?)", user.name() + "의 비공개 피드백", answerId);
            }
        }
        if (answered) {
            insert("INSERT INTO interview_summary (created_at, modified_at, overall_assessment, session_id) VALUES (NOW(), NOW(), ?, ?)",
                    user.name() + "의 비공개 총평", sessionId);
        }
        return sessionId;
    }

    protected Long createPendingAnswer(Long questionId) {
        return insert("INSERT INTO interview_answer (created_at, modified_at, answer_status, audio_length, cheated, audio_url, question_id) " +
                "VALUES (NOW(), NOW(), 'PENDING', 0, b'0', 'voice.webm', ?)", questionId);
    }

    /** DONE 답변 + 피드백 1건 */
    protected Long createDoneAnswer(Long questionId, String transcript) {
        Long answerId = insert("INSERT INTO interview_answer (created_at, modified_at, answer_status, audio_length, cheated, transcript, audio_url, question_id) " +
                "VALUES (NOW(), NOW(), 'DONE', 30, b'0', ?, 'done.webm', ?)", transcript, questionId);
        insert("INSERT INTO answer_feedback (created_at, modified_at, feedback_text, complete_answer, question_fulfilled, answer_id) " +
                "VALUES (NOW(), NOW(), '피드백', b'1', b'1', ?)", answerId);
        return answerId;
    }

    /** 비동기 처리 결과를 기다린다. timeout 안에 조건이 참이 되지 않으면 false. */
    protected boolean awaitUntil(java.util.function.BooleanSupplier condition, java.time.Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return true;
            Thread.sleep(50);
        }
        return condition.getAsBoolean();
    }

    protected List<Long> questionIdsOf(Long sessionId) {
        return jdbc.queryForList("SELECT id FROM interview_question WHERE session_id = ? ORDER BY seq", Long.class, sessionId);
    }

    protected String accessTokenFor(TestUser user) {
        Map<String, Object> claims = new HashMap<>(user.principal().getClaims());
        return jwtProvider.generateAccessToken(claims);
    }

    protected void loginAs(TestUser user) {
        UserDTO principal = user.principal();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }

    protected Long insert(String sql, Object... args) {
        GeneratedKeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return ps;
        }, keyHolder);
        return keyHolder.getKey().longValue();
    }
}
