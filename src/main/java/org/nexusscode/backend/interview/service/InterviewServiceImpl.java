package org.nexusscode.backend.interview.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.nexusscode.backend.application.domain.JobApplication;
import org.nexusscode.backend.global.aop.limit.RateLimit;
import org.nexusscode.backend.global.aop.lock.RedissonLock;
import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.global.exception.ErrorCode;
import org.nexusscode.backend.interview.client.AwsClient;
import org.nexusscode.backend.interview.client.support.GptVoice;
import org.nexusscode.backend.interview.domain.AnswerStatus;
import org.nexusscode.backend.interview.domain.InterviewAnswer;
import org.nexusscode.backend.interview.domain.InterviewQuestion;
import org.nexusscode.backend.interview.domain.InterviewSession;
import org.nexusscode.backend.interview.domain.InterviewSummary;
import org.nexusscode.backend.interview.dto.*;
import org.nexusscode.backend.interview.event.AdviceGenerationEvent;
import org.nexusscode.backend.interview.event.TtsProcessingEvent;
import org.nexusscode.backend.interview.service.delegation.InterviewAnswerService;
import org.nexusscode.backend.interview.service.delegation.InterviewQuestionService;
import org.nexusscode.backend.interview.service.delegation.InterviewSessionService;
import org.nexusscode.backend.interview.service.delegation.InterviewSummaryService;
import org.nexusscode.backend.resume.domain.Resume;
import org.nexusscode.backend.resume.domain.ResumeItem;
import org.nexusscode.backend.resume.service.ResumeService;
import org.nexusscode.backend.user.dto.UserDTO;
import org.nexusscode.backend.user.service.UserStatService;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@Log4j2
public class InterviewServiceImpl implements InterviewService {

    private final TransactionTemplate transaction;
    private final ResumeService resumeService;
    private final UserStatService userStatService;

    private final AwsClient awsClient;
    private final UserRecordingPath recordingPath;
    private final GeneratorService generatorService;
    private final AwsService awsService;

    private final InterviewCacheService interviewCacheService;
    private final InterviewSessionService interviewSessionService;
    private final InterviewQuestionService interviewQuestionService;
    private final InterviewAnswerService interviewAnswerService;
    private final InterviewSummaryService interviewSummaryService;

    private final ApplicationEventPublisher applicationEventPublisher;
    private final AdviceDispatchMarker adviceDispatchMarker;
    private final RedisTemplate<String, Object> redisTemplate;

    @Override
    @Transactional(propagation = Propagation.NEVER)
    @RateLimit(limit = 5, duration = 24, timeUnit = ChronoUnit.HOURS)
    @RedissonLock(key = "'start:' + #userId + ':' + #request.applicationId")
    public Long startInterview(InterviewStartRequest request, Long userId) {
        Long applicationId = request.getApplicationId();
        List<ResumeItem> items = transaction.execute(status ->
                List.copyOf(ownedResume(applicationId, userId).getResumeItems()));

        List<InterviewQuestion> questions = generatorService.generateQuestionsFromResume(items, 3);
        processFirstQuestionTTS(questions.get(0), request);

        return transaction.execute(status -> {
            JobApplication application = ownedResume(applicationId, userId).getApplication();
            InterviewSession session = interviewSessionService.createSession(
                    application.getCompanyName() + " " + application.getJobTitle() + "면접",
                    questions, application, userId, request.getInterviewType());
            registerPostCommitAsyncProcessing(session, questions.subList(1, questions.size()), request);
            userStatService.getUserStatAndIncrement(userId);
            return session.getId();
        });
    }

    private Resume ownedResume(Long applicationId, Long userId) {
        interviewSessionService.verifyApplicationOwner(applicationId, userId);
        Resume resume = resumeService.findResumeListByApplicationId(applicationId);
        if (!userId.equals(resume.getUser().getId())) {
            throw new CustomException(ErrorCode.NOT_FOUND_RESUME);
        }
        return resume;
    }

    /**
     * 첫 문항 음성은 면접 시작 응답 전에 만든다. 업로드가 실패해도 면접은 시작하고, 그 문항은 파일명 없이 두어
     * 질문 조회에서 ttsReady=false(텍스트만)로 보이게 한다. 이미 차감한 하루 시작 횟수를 S3 오류로 날리지 않기 위해서다.
     */
    private void processFirstQuestionTTS(InterviewQuestion firstQuestion, InterviewStartRequest request) {
        try {
            byte[] voiceFile = generatorService.generateQuestionVoiceSync(firstQuestion, request.getInterviewType());
            String fileName = awsService.uploadTtsAudio(voiceFile);
            firstQuestion.saveTTSFileName(fileName);
        } catch (Exception e) {
            log.warn("첫 문항 음성 준비 실패 - 음성 없이 시작합니다 - error={}", e.getClass().getSimpleName());
        }
    }

    private void registerPostCommitAsyncProcessing(InterviewSession session, List<InterviewQuestion> remainingQuestions, InterviewStartRequest request) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                interviewCacheService.cacheQuestionsAsync(session.getId(), List.copyOf(session.getQuestions()));
                processRemainingQuestionsTTS(remainingQuestions, request);
            }
        });
    }

    private void processRemainingQuestionsTTS(List<InterviewQuestion> questions, InterviewStartRequest request) {
        questions.forEach(q -> {
            applicationEventPublisher.publishEvent(new TtsProcessingEvent(q, request.getInterviewType()));
        });
    }


    @Override
    public void verifySessionOwner(Long sessionId, Long userId) {
        interviewSessionService.verifySessionOwner(sessionId, userId);
    }

    @Override
    public QuestionAndHintDTO getQuestion(Long sessionId, Integer seq, Long userId) {
        // 캐시(Redis)에서 질문을 꺼내는 경로가 있으므로 캐시를 보기 전에 소유권부터 확인한다.
        interviewSessionService.verifySessionOwner(sessionId, userId);

        Optional<InterviewQuestion> cached = interviewCacheService.getCachedQuestionBySeq(sessionId, seq);
        InterviewQuestion question;
        if (cached.isPresent() && cached.get().getTtsFileName() != null) {
            question = cached.get();
        } else {
            // 캐시에 없거나, 음성(TTS)이 준비되기 전에 캐시에 들어간 문항이면 DB 를 다시 본다.
            // (면접 시작 직후 캐시에 넣을 때 두 번째 문항부터는 TTS 가 아직 만들어지는 중이다)
            question = interviewQuestionService.findQuestionAndHint(sessionId, seq)
                    .orElseThrow(() -> new CustomException(ErrorCode.NOT_FOUND));

            if (cached.isEmpty()) {
                InterviewSession session = interviewSessionService.findById(sessionId)
                        .orElseThrow(() -> new CustomException(ErrorCode.SESSION_LIST_EMPTY));
                // 문항은 이 요청의 트랜잭션 안에서 모두 읽어서 넘긴다. 엔티티의 지연 로딩 컬렉션을 다른 스레드에서 읽으면
                // 요청이 쓰던 영속성 컨텍스트를 여러 스레드가 함께 쓰게 된다(OSIV 덕에 대부분 동작했지만 보장되지 않는다).
                interviewCacheService.cacheQuestionsAsync(sessionId, List.copyOf(session.getQuestions()));
            } else if (question.getTtsFileName() != null) {
                interviewCacheService.refreshQuestion(sessionId, question);
            }
        }

        InterviewSession session = interviewSessionService.findById(sessionId)
                .orElseThrow(() -> new CustomException(ErrorCode.SESSION_LIST_EMPTY));

        // 음성 파일명은 S3 업로드가 끝난 뒤에만 저장된다. 없으면 재생 가능으로 보이지 않게 ttsUrl 을 주지 않는다.
        boolean ttsReady = question.getTtsFileName() != null;

        return QuestionAndHintDTO.builder()
                .interviewQuestionId(question.getId())
                .questionText(question.getQuestionText())
                .intentText(question.getIntentText())
                .seq(question.getSeq())
                .type(question.getInterviewType())
                .ttsUrl(ttsReady ? signQuestionVoice(question.getTtsFileName()) : null)
                .ttsReady(ttsReady)
                .videoUrl(changeVoiceTypeToVideoUrl(session.getVoice()))
                .countAll(session.getQuestionCount())
                .build();
    }

    private String changeVoiceTypeToVideoUrl(GptVoice voice) {
        if (voice == GptVoice.ONYX) {
            return getAIVideoPreSignUrl("onyx_video.mp4");
        } else if (voice == GptVoice.ALLOY) {
            return getAIVideoPreSignUrl("alloy_video.mp4");
        } else if (voice == GptVoice.NOVA) {
            return getAIVideoPreSignUrl("nova_video.mp4");
        }else if (voice == GptVoice.ECHO) {
            return getAIVideoPreSignUrl("echo_video.mp4");
        }
        throw new CustomException(ErrorCode.TYPE_NOT_FOUND);
    }

    /**
     * 질문 하나의 최종 답변은 한 번만 확정한다. 제출과 패스는 같은 락 키를 쓰고, 락은 커밋 뒤에 풀린다.
     * - 같은 음성으로 다시 보낸 요청(응답 유실 후 재시도 등)은 기존 답변 ID 를 돌려주고 평가를 다시 시작하지 않는다.
     * - 이미 패스했거나 다른 음성으로 확정된 질문이면 409.
     * 락이 만료되는 등으로 동시에 들어와도 interview_answer.question_id unique 제약이 두 번째 저장을 막는다(409).
     */
    @Override
    @Transactional
    @RedissonLock(key = "'answer:' + #userId + ':' + #request.questionId")
    public Long submitAnswer(InterviewAnswerRequest request, Long userId) {
        InterviewQuestion question = findOwnedQuestion(request.getQuestionId(), userId);

        String recording = recordingPath.recordingUri(userId, request.getAudioUrl());
        InterviewAnswer existing = question.getAnswer();
        if (existing != null) {
            if (existing.getAnswerStatus() != AnswerStatus.PASS && Objects.equals(existing.getAudioUrl(), recording)) {
                return existing.getId();
            }
            throw new CustomException(ErrorCode.ANSWER_ALREADY_EXISTS);
        }

        InterviewAnswerRequest answer = InterviewAnswerRequest.builder()
                .questionId(question.getId()).audioUrl(recording).isCheated(request.getIsCheated()).build();
        Long answerId = interviewAnswerService.saveAnswer(answer, question);
        processGenerateAdvice(answer);

        return answerId;
    }

    private InterviewQuestion findOwnedQuestion(Long questionId, Long userId) {
        InterviewQuestion question = interviewQuestionService.findById(questionId)
                .orElseThrow(() -> new CustomException(ErrorCode.NOT_FOUND));
        interviewSessionService.verifySessionOwner(question.getSession().getId(), userId);
        return question;
    }

    private void processGenerateAdvice(InterviewAnswerRequest request) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                // 평가 대기열에 넣었다는 표시. 대기열에서 오래 기다리는 동안 재시작 복구가 같은 답변을 또 넣지 않게 한다.
                adviceDispatchMarker.markDispatched(request.getQuestionId());
                applicationEventPublisher.publishEvent(new AdviceGenerationEvent(request.getQuestionId(), request.getAudioUrl()));
            }
        });
    }


    @Override
    public List<InterviewSessionDTO> getList(Long applicationId, Long userId) {
        interviewSessionService.verifyApplicationOwner(applicationId, userId);
        return interviewSessionService
                .findSessionList(applicationId)
                .orElseThrow(() -> new CustomException(ErrorCode.SESSION_LIST_EMPTY));
    }

    /**
     * 캐시 키에 사용자 ID 를 넣는다. A 가 채운 캐시는 A 의 키로만 꺼내지고, B 의 요청은 캐시를 놓친 뒤
     * 아래 소유권 확인에서 막힌다. (키가 sessionId 뿐이면 캐시 명중 경로로 남의 결과가 나간다.)
     */
    @Override
    @Cacheable(value = InterviewSessionService.FULL_DETAIL_CACHE, key = "#userId + ':' + #sessionId")
    public InterviewAllSessionDTO getFullSessionDetail(Long sessionId, Long userId) {
        interviewSessionService.verifySessionOwner(sessionId, userId);

        InterviewSession session = interviewSessionService.findById(sessionId)
                .orElseThrow(() -> new CustomException(ErrorCode.NOT_FOUND));

        List<InterviewQnADTO> questions = interviewSessionService.findInterviewQnA(sessionId)
                .orElseThrow(() -> new CustomException(ErrorCode.QUESTION_NOT_FOUND));

        InterviewSummary summary = interviewSummaryService.findBySessionId(sessionId)
                .orElseThrow(() -> new CustomException(ErrorCode.SUMMARY_NOT_FOUND));

        return InterviewAllSessionDTO.createAllSessionDTO(session, questions, summary);
    }


    @Override
    public String getUserVoicePreSignUrl(String fileName, Long userId) {
        return awsClient.generateUserVoicePresignedUrl(recordingPath.key(userId, fileName), Duration.ofSeconds(600));
    }

    @Override
    public String getAIVoicePreSignUrl(String fileName, Long userId) {
        interviewQuestionService.verifyVoiceOwner(fileName, userId);
        return signQuestionVoice(fileName);
    }

    private String signQuestionVoice(String fileName) {
        return awsClient.generateAIVoicePresignedUrl(fileName, Duration.ofSeconds(600));
    }

    @Override
    public String getAIVideoPreSignUrl(String fileName) {
        if (java.util.Arrays.stream(GptVoice.values())
                .noneMatch(voice -> (voice.getVoiceId() + "_video.mp4").equals(fileName))) {
            throw new CustomException(ErrorCode.NOT_FOUND);
        }
        return awsClient.generateAIVideoPresignedUrl(fileName, Duration.ofSeconds(600));
    }

    @Override
    public String getUserVoicePutPreSignUrl(String fileName, Long userId) {
        return awsClient.generateUserVoicePutPresignURL(recordingPath.key(userId, fileName), Duration.ofSeconds(600));
    }

    /**
     * 클래스 기본값이 readOnly 트랜잭션이라, 여기에 쓰기 트랜잭션을 걸지 않으면 삭제가 flush 되지 않는다
     * (수정 전에는 200 을 돌려주고 실제로는 아무것도 지우지 않았다).
     */
    @Override
    @Transactional
    public Boolean deleteSession(Long sessionId, Long userId) {
        return interviewSessionService.deleteSession(sessionId, userId);
    }

    @Override
    public InterviewRecentSessionDTO getRecentSession(Long applicationId, Long userId) {
        interviewSessionService.verifyApplicationOwner(applicationId, userId);

        InterviewSession session = interviewSessionService.findByApplicationId(applicationId)
                .filter(list -> !list.isEmpty())
                .map(list -> list.get(0)) // 생성 시각·ID 내림차순 정렬
                .orElseThrow(() -> new CustomException(ErrorCode.NOT_CONNECT_SESSION));

        List<InterviewQuestion> questions = session.getQuestions().stream()
                .sorted(java.util.Comparator.comparingInt(InterviewQuestion::getSeq))
                .toList();

        for (InterviewQuestion question : questions) {
            if (question.getAnswer() == null) {
                return InterviewRecentSessionDTO.builder().sessionId(session.getId()).seq(question.getSeq()).build();
            }
        }
        throw new CustomException(ErrorCode.NOT_CONNECT_SESSION);
    }

    @Override
    public InterviewSessionDTO getRecentInterviewSessionByUserId(Long userId) {
        return interviewSessionService.findRecentSessionByUserId(userId);
    }

    @Override
    public Integer getInterviewCallCount(Long userId) {
        return userStatService.getUserStat(userId).getTotalInterviews();
    }

    /** 제출과 같은 락 키. 패스를 다시 보내면 같은 ID, 이미 제출한 질문이면 409. */
    @Override
    @Transactional
    @RedissonLock(key = "'answer:' + #userId + ':' + #questionId")
    public Long passAnswer(Long questionId, Long userId) {
        InterviewQuestion question = findOwnedQuestion(questionId, userId);

        InterviewAnswer existing = question.getAnswer();
        if (existing != null) {
            if (existing.getAnswerStatus() == AnswerStatus.PASS) {
                return existing.getId();
            }
            throw new CustomException(ErrorCode.ANSWER_ALREADY_EXISTS);
        }

        return interviewAnswerService.saveAnswer(question);
    }

    @Override
    public RateLimitStatusDTO getInterviewRateLimitStatus() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();

        if (!(auth.getPrincipal() instanceof UserDTO user)) {
            throw new CustomException(ErrorCode.UNAUTHORIZED);
        }

        String userEmail = user.getEmail();
        String key = "rate:startInterview:" + userEmail;

        Object raw = redisTemplate.opsForValue().get(key);
        long count = raw != null ? ((Number) raw).longValue() : 0L;
        count = Math.min(5, count);

        Long ttlSeconds = redisTemplate.getExpire(key, TimeUnit.SECONDS);
        long remaining = Math.max(0, 5 - count);

        return new RateLimitStatusDTO(
                5,
                count,
                remaining,
                ttlSeconds != null && ttlSeconds > 0 ? ttlSeconds : 0
        );
    }

}

