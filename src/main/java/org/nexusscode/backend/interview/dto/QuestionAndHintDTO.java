package org.nexusscode.backend.interview.dto;

import lombok.Builder;
import lombok.Data;
import lombok.ToString;
import org.nexusscode.backend.interview.domain.InterviewType;

@Data
@Builder
@ToString
public class QuestionAndHintDTO {
    private Long interviewQuestionId;
    private String questionText;
    private String intentText;
    private Integer seq;
    private InterviewType type;
    private String ttsUrl;
    // 질문 음성(TTS)이 S3 에 올라가 재생할 수 있으면 true. false 면 ttsUrl 은 null 이고, 잠시 뒤 다시 조회하면 된다.
    private boolean ttsReady;
    private String videoUrl;
    private Integer countAll;
}
