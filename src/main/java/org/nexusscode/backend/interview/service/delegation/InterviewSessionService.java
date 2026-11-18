package org.nexusscode.backend.interview.service.delegation;

import lombok.RequiredArgsConstructor;
import org.nexusscode.backend.application.domain.JobApplication;
import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.global.exception.ErrorCode;
import org.nexusscode.backend.interview.client.support.GptVoice;
import org.nexusscode.backend.interview.domain.InterviewQuestion;
import org.nexusscode.backend.interview.domain.InterviewSession;
import org.nexusscode.backend.interview.dto.InterviewAdviceDTO;
import org.nexusscode.backend.interview.dto.InterviewQnADTO;
import org.nexusscode.backend.interview.dto.InterviewSessionDTO;
import org.nexusscode.backend.interview.dto.InterviewSessionDetailDto;
import org.nexusscode.backend.application.repository.JobApplicationRepository;
import org.nexusscode.backend.interview.repository.InterviewSessionRepository;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class InterviewSessionService {

    public static final String FULL_DETAIL_CACHE = "interviewFullDetailCache";
    private static final String SESSION_LIST_CACHE = "interview:sessionList";
    private static final String SESSION_QNA_CACHE = "interview:sessionQnA";

    private final InterviewSessionRepository interviewSessionRepository;
    private final JobApplicationRepository jobApplicationRepository;
    private final CacheManager cacheManager;

    /**
     * 세션 소유자가 아니면 존재 여부도 알려 주지 않도록 404 로 거절한다(보관함 조회와 같은 규칙).
     */
    public void verifySessionOwner(Long sessionId, Long userId) {
        if (sessionId == null || userId == null || !interviewSessionRepository.existsByIdAndUser_Id(sessionId, userId)) {
            throw new CustomException(ErrorCode.NOT_FOUND);
        }
    }

    public void verifyApplicationOwner(Long applicationId, Long userId) {
        if (applicationId == null || userId == null || !jobApplicationRepository.existsByIdAndUser_Id(applicationId, userId)) {
            throw new CustomException(ErrorCode.NOT_FOUND_APPLICATION);
        }
    }

    public InterviewSession createSession(String title, List<InterviewQuestion> questions, JobApplication application, Long userId, GptVoice interviewType) {
        InterviewSession session = InterviewSession.createInterviewSession(application, userId, title, questions, interviewType);

        try {
            InterviewSession result = interviewSessionRepository.save(session);

            return result;
        } catch (Exception e) {
            throw new CustomException(ErrorCode.SESSION_SAVE_FAILED);
        }
    }

    public void addQuestions(Long sessionId, List<InterviewQuestion> questions) {
        InterviewSession session = interviewSessionRepository.findById(sessionId)
                .orElseThrow(() -> new CustomException(ErrorCode.NOT_FOUND));

        session.addQuestion(questions);
    }

    public boolean saveSessionToArchive(Long sessionId) {
        InterviewSession session = interviewSessionRepository.findById(sessionId)
                .orElseThrow(() -> new CustomException(ErrorCode.NOT_FOUND));

        session.saveSessionToArchive();

        return true;
    }

    public boolean deleteSessionFromArchive(Long sessionId) {
        InterviewSession session = interviewSessionRepository.findById(sessionId)
                .orElseThrow(() -> new CustomException(ErrorCode.NOT_FOUND));

        session.deleteSessionToArchive();

        return true;
    }

    public Optional<InterviewSession> findById(Long sessionId) {
        return interviewSessionRepository.findById(sessionId);
    }

    @Cacheable(value = "interview:sessionList", key = "#applicationId")
    public Optional<List<InterviewSessionDTO>> findSessionList(Long applicationId) {
        return interviewSessionRepository.findSessionListByApplicationId(applicationId);
    }

    @Cacheable(value = "interview:sessionQnA", key = "#sessionId")
    public Optional<List<InterviewQnADTO>> findInterviewQnA(Long sessionId) {
        return findInterviewQnAFromDB(sessionId);
    }

    public Optional<List<InterviewQnADTO>> findInterviewQnAFromDB(Long sessionId) {
        return interviewSessionRepository.findInterviewQnABySessionId(sessionId);
    }

    public Optional<List<InterviewSessionDetailDto>> getSessionDetails(Long sessionId) {
        return interviewSessionRepository.findInterviewSessionDetail(sessionId);
    }

    public Optional<List<InterviewAdviceDTO>> getInterviewAdvice(Long sessionId) {
        return interviewSessionRepository.findInterviewAdviceBySessionId(sessionId);
    }

    /**
     * 소유자의 세션만 지운다. 질문·답변·피드백·요약은 엔티티 cascade 로 함께 지워진다.
     * 지운 세션이 캐시에서 계속 보이지 않도록 관련 캐시도 비운다.
     */
    @Transactional
    public Boolean deleteSession(Long sessionId, Long userId) {
        InterviewSession session = interviewSessionRepository.findByIdAndUser_Id(sessionId, userId)
                .orElseThrow(() -> new CustomException(ErrorCode.NOT_FOUND));
        Long applicationId = session.getApplication() != null ? session.getApplication().getId() : null;

        interviewSessionRepository.delete(session);

        evict(FULL_DETAIL_CACHE, userId + ":" + sessionId);
        evict(SESSION_QNA_CACHE, sessionId);
        if (applicationId != null) {
            evict(SESSION_LIST_CACHE, applicationId);
        }
        return true;
    }

    private void evict(String cacheName, Object key) {
        Cache cache = cacheManager.getCache(cacheName);
        if (cache != null) {
            cache.evict(key);
        }
    }

    public Optional<List<InterviewSession>> findByApplicationId(Long applicationId) {
        return interviewSessionRepository.findByApplicationId(applicationId);
    }

    /** 가장 최근 세션 1건. 세션이 없으면 null(기존 응답 형태 유지). */
    public InterviewSessionDTO findRecentSessionByUserId(Long userId) {
        return interviewSessionRepository.findRecentSessionsByUserId(userId, PageRequest.of(0, 1))
                .stream()
                .findFirst()
                .orElse(null);
    }
}
