package org.nexusscode.backend.interview;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.nexusscode.backend.interview.event.AdviceEventListener;
import org.nexusscode.backend.interview.event.AdviceGenerationEvent;
import org.nexusscode.backend.interview.service.InterviewAsyncService;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
class AdviceEventLoggingTest {
    @Test
    @DisplayName("평가 이벤트 실패 시 질문 ID와 오류 종류만 기록하고 음성 URL과 예외 본문은 남기지 않는다")
    void omitsAudioAndExceptionMessage(CapturedOutput output) {
        InterviewAsyncService service = mock(InterviewAsyncService.class);
        String audioUrl = "https://example.invalid/private-recording?signature=private-marker";
        when(service.generateAdviceAsync(42L, audioUrl))
                .thenThrow(new IllegalStateException("private-transcript"));

        new AdviceEventListener(service).handleAdviceEvent(new AdviceGenerationEvent(42L, audioUrl));

        assertThat(output.getAll())
                .contains("questionId=42", "IllegalStateException")
                .doesNotContain("private-recording", "private-marker", "private-transcript");
    }
}
