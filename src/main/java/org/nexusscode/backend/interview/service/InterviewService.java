package org.nexusscode.backend.interview.service;

import org.nexusscode.backend.interview.dto.*;

import java.util.List;

/**
 * 세션·질문·답변을 다루는 메서드는 모두 로그인한 사용자 ID(userId)를 받아 소유권을 확인한 뒤 동작한다.
 */
public interface InterviewService {

    Long startInterview(InterviewStartRequest request, Long userId);

    List<InterviewSessionDTO> getList(Long applicationId, Long userId);

    QuestionAndHintDTO getQuestion(Long sessionId, Integer seq, Long userId);

    Long submitAnswer(InterviewAnswerRequest request, Long userId);

    InterviewAllSessionDTO getFullSessionDetail(Long sessionId, Long userId);

    void verifySessionOwner(Long sessionId, Long userId);

    String getUserVoicePreSignUrl(String fileName, Long userId);

    String getAIVoicePreSignUrl(String fileName, Long userId);

    String getAIVideoPreSignUrl(String fileName);

    String getUserVoicePutPreSignUrl(String fileName, Long userId);

    Boolean deleteSession(Long sessionId, Long userId);

    InterviewRecentSessionDTO getRecentSession(Long applicationId, Long userId);

    InterviewSessionDTO getRecentInterviewSessionByUserId(Long userId);

    Integer getInterviewCallCount(Long userId);

    Long passAnswer(Long questionId, Long userId);

    RateLimitStatusDTO getInterviewRateLimitStatus();
}
