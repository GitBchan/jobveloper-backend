package org.nexusscode.backend.interview.dto;

/** 다시 평가를 시작할 답변: 질문 ID 와 사용자 음성 주소 */
public record PendingAdviceTarget(Long questionId, String audioUrl) {
}
