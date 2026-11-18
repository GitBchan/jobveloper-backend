package org.nexusscode.backend.interview.service;

import lombok.RequiredArgsConstructor;
import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.global.exception.ErrorCode;
import org.nexusscode.backend.interview.domain.InterviewQuestion;
import org.nexusscode.backend.interview.domain.InterviewSession;
import org.nexusscode.backend.interview.dto.InterviewAllSessionDTO;
import org.nexusscode.backend.interview.dto.InterviewSessionDTO;
import org.nexusscode.backend.interview.repository.InterviewQuestionRepository;
import org.nexusscode.backend.interview.repository.RedisRepository;
import org.nexusscode.backend.interview.service.delegation.InterviewQuestionService;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Transactional
public class InterviewCacheService {

    private final RedisRepository redisRepository;
    private static final Duration QUESTION_TTL = Duration.ofHours(1);

    private String getQuestionMapKey(Long sessionId) {
        return "interview:session:" + sessionId + ":questions";
    }

    /** questions 는 호출한 쪽 트랜잭션에서 이미 읽어 둔 목록이어야 한다(이 메서드는 다른 스레드에서 돈다). */
    @Async
    public void cacheQuestionsAsync(Long sessionId, List<InterviewQuestion> questions) {
        String key = getQuestionMapKey(sessionId);

        for (InterviewQuestion q : questions) {
            redisRepository.putHash(key, q.getSeq(), q);
        }

        redisRepository.expire(key, QUESTION_TTL);
    }

    /** 음성 준비 전 상태로 캐시된 문항을 준비가 끝난 문항으로 바꾼다. */
    public void refreshQuestion(Long sessionId, InterviewQuestion question) {
        String key = getQuestionMapKey(sessionId);
        redisRepository.putHash(key, question.getSeq(), question);
        redisRepository.expire(key, QUESTION_TTL);
    }

    public Optional<InterviewQuestion> getCachedQuestionBySeq(Long sessionId, int seq) {
        return redisRepository.getHash(getQuestionMapKey(sessionId), String.valueOf(seq), InterviewQuestion.class);
    }
}
