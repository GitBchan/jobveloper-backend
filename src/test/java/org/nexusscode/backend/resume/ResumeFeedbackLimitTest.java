package org.nexusscode.backend.resume;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.resume.dto.ResumeItemRequestDto;
import org.nexusscode.backend.resume.service.ResumeFeedbackLimiterService;
import org.nexusscode.backend.resume.service.ResumeItemService;
import org.nexusscode.backend.support.IntegrationTestSupport;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 6번: 자소서 AI 첨삭은 사용자당 하루 20문항.
 * 단건·다건·PDF 모두 같은 단위(문항 1개 = 1회)로 차감하고, 한도를 넘으면 AI 를 부르기 전에 거절한다.
 */
class ResumeFeedbackLimitTest extends IntegrationTestSupport {

    private static final int DAILY_LIMIT = 20;

    @Autowired ResumeFeedbackLimiterService limiter;
    @Autowired ResumeItemService resumeItemService;
    @Autowired ObjectMapper objectMapper;
    @Autowired PlatformTransactionManager transactionManager;

    private String keyOf(TestUser user) {
        return "resume_ai_feedback:" + user.id() + ":" + LocalDate.now();
    }

    private boolean tryOne(TestUser user) {
        try {
            limiter.checkLimit(user.id());
            return true;
        } catch (CustomException e) {
            assertThat(e.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
            return false;
        }
    }

    private List<ResumeItemRequestDto> items(int n) {
        return IntStream.range(0, n)
                .mapToObj(i -> objectMapper.convertValue(Map.of("question", "문항 " + i, "answer", "답변".repeat(260)), ResumeItemRequestDto.class))
                .toList();
    }

    @Test
    @DisplayName("단건: 20번째는 허용, 21번째는 거절")
    void twentiethAllowedTwentyFirstRejected() {
        TestUser user = createUser("resume");
        for (int i = 1; i <= DAILY_LIMIT; i++) {
            assertThat(tryOne(user)).as(i + "번째").isTrue();
        }
        assertThat(tryOne(user)).as("21번째").isFalse();
        assertThat(redisTemplate.getExpire(keyOf(user))).isPositive();
    }

    @Test
    @DisplayName("동시 30건이어도 정확히 20건만 통과")
    void concurrentRequestsRespectLimit() throws Exception {
        TestUser user = createUser("resume");
        int burst = 30;
        ExecutorService executor = Executors.newFixedThreadPool(burst);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        for (int i = 0; i < burst; i++) {
            results.add(executor.submit(() -> {
                start.await();
                return tryOne(user);
            }));
        }
        start.countDown();
        int passed = 0;
        for (Future<Boolean> f : results) if (f.get(30, TimeUnit.SECONDS)) passed++;
        executor.shutdown();

        System.out.printf("RESUME_LIMIT_MEASURE burst=%d passed=%d counter=%s%n", burst, passed, redisTemplate.opsForValue().get(keyOf(user)));
        assertThat(passed).isEqualTo(DAILY_LIMIT);
    }

    @Test
    @DisplayName("다건: 남은 횟수보다 문항이 많으면 AI 를 한 번도 부르지 않고 거절")
    void batchRejectedBeforeAnyAiCall() {
        TestUser user = createUser("resume");
        Long resumeId = resumeIdOf(createApplicationWithResume(user, "회사"));
        for (int i = 0; i < 18; i++) tryOne(user); // 남은 횟수 2

        assertThatThrownBy(() -> resumeItemService.createResumeItems(user.id(), resumeId, items(3)))
                .isInstanceOf(CustomException.class)
                .extracting("statusCode").isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

        verify(resumeItemFeedbackService, never()).createResumeFeedback(any(), anyString(), anyString());
        assertThat(((Number) redisTemplate.opsForValue().get(keyOf(user))).longValue()).as("거절된 요청은 차감하지 않는다").isEqualTo(18);
    }

    @Test
    @DisplayName("다건: 남은 횟수 안이면 문항 수만큼 차감")
    void batchConsumesPerItem() {
        TestUser user = createUser("resume");
        Long resumeId = resumeIdOf(createApplicationWithResume(user, "회사"));
        given(resumeItemFeedbackService.createResumeFeedback(any(), anyString(), anyString())).willReturn("첨삭 결과");

        resumeItemService.createResumeItems(user.id(), resumeId, items(3));

        assertThat(((Number) redisTemplate.opsForValue().get(keyOf(user))).longValue()).isEqualTo(3);
    }

    @Test
    @DisplayName("PDF: 일반 경로와 같은 한도를 적용 (남은 1회에 2문항 PDF → 거절, AI 호출 없음)")
    void pdfUsesSameLimit() throws Exception {
        TestUser user = createUser("resume");
        Long resumeId = resumeIdOf(createApplicationWithResume(user, "company"));
        for (int i = 0; i < DAILY_LIMIT - 1; i++) tryOne(user);

        MockMultipartFile pdf = new MockMultipartFile("file", "resume.pdf", "application/pdf",
                pdfWithSections("1. Why this company?", "Because ...", "2. Your strength?", "Persistence ..."));

        assertThatThrownBy(() -> resumeItemService.uploadResumeItemsFromFile(user.id(), resumeId, pdf))
                .isInstanceOf(CustomException.class)
                .extracting("statusCode").isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        verify(resumeItemFeedbackService, never()).createResumeFeedback(any(), anyString(), anyString());
    }

    /** 코드 리뷰 지적: 문항 수만큼 먼저 예약하는데, 중간에 실패해 아무것도 저장되지 않아도 예약한 횟수가 그대로 사라졌다. */
    @Test
    @DisplayName("다건: 첨삭 중 실패해 롤백되면 끝나지 않은 AI 호출만큼 돌려준다")
    void batchRefundedWhenFeedbackFails() {
        TestUser user = createUser("resume");
        Long resumeId = resumeIdOf(createApplicationWithResume(user, "회사"));
        given(resumeItemFeedbackService.createResumeFeedback(any(), anyString(), anyString()))
                .willReturn("첨삭 결과")
                .willThrow(new RuntimeException("GPT 503"));

        assertThatThrownBy(() -> resumeItemService.createResumeItems(user.id(), resumeId, items(3)));

        // 1번 문항 AI 호출은 끝났으므로 1회는 남기고, 실패한 2번·호출하지 않은 3번 몫(2회)은 돌려준다
        assertThat(((Number) redisTemplate.opsForValue().get(keyOf(user))).longValue()).as("사용 횟수").isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM resume_items WHERE resume_id = ?", Integer.class, resumeId)).isZero();
    }

    /**
     * 보안 리뷰 지적: 롤백되면 예약 전체를 돌려주면, AI 호출을 다 쓴 뒤 마지막 단계에서 일부러 실패를 일으켜
     * 횟수를 돌려받는 식으로 비용을 쓸 수 있다. 끝난 AI 호출은 롤백돼도 돌려주지 않는다.
     */
    @Test
    @DisplayName("AI 호출이 끝난 뒤 롤백되면 그만큼은 돌려주지 않는다")
    void completedCallsAreNotRefunded() {
        TestUser user = createUser("resume");
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        tx.executeWithoutResult(status -> {
            ResumeFeedbackLimiterService.Reservation reservation = limiter.reserve(user.id(), 3);
            reservation.markUsed();
            reservation.markUsed();
            reservation.markUsed();
            status.setRollbackOnly(); // AI 호출 3번이 끝난 뒤 저장 단계에서 실패한 상황
        });

        assertThat(((Number) redisTemplate.opsForValue().get(keyOf(user))).longValue()).isEqualTo(3);
    }

    @Test
    @DisplayName("PDF: 첨삭 중 실패하면 예약한 횟수를 돌려준다")
    void pdfRefundedWhenFeedbackFails() throws Exception {
        TestUser user = createUser("resume");
        Long resumeId = resumeIdOf(createApplicationWithResume(user, "company"));
        given(resumeItemFeedbackService.createResumeFeedback(any(), anyString(), anyString())).willThrow(new RuntimeException("GPT 503"));
        MockMultipartFile pdf = new MockMultipartFile("file", "resume.pdf", "application/pdf",
                pdfWithSections("1. Why this company?", "Because ...", "2. Your strength?", "Persistence ..."));

        assertThatThrownBy(() -> resumeItemService.uploadResumeItemsFromFile(user.id(), resumeId, pdf));

        Object used = redisTemplate.opsForValue().get(keyOf(user));
        assertThat(used == null ? 0L : ((Number) used).longValue()).as("사용 횟수").isZero();
    }

    private static byte[] pdfWithSections(String... lines) throws Exception {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(PDType1Font.HELVETICA, 12);
                cs.setLeading(16);
                cs.newLineAtOffset(50, 700);
                for (String line : lines) {
                    cs.showText(line);
                    cs.newLine();
                }
                cs.endText();
            }
            doc.save(out);
            return out.toByteArray();
        }
    }
}
