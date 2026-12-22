package org.nexusscode.backend.interview.service;

import lombok.extern.log4j.Log4j2;
import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.global.exception.ErrorCode;
import org.nexusscode.backend.interview.client.support.GptVoice;
import org.nexusscode.backend.interview.domain.*;
import org.nexusscode.backend.interview.dto.InterviewAdviceDTO;
import org.nexusscode.backend.interview.dto.InterviewSessionDetailDto;
import org.nexusscode.backend.interview.dto.InterviewSummaryDTO;
import org.nexusscode.backend.interview.event.InterviewSummaryNotifier;
import org.nexusscode.backend.interview.service.delegation.AnswerFeedbackService;
import org.nexusscode.backend.interview.service.delegation.InterviewQuestionService;
import org.nexusscode.backend.interview.service.delegation.InterviewSessionService;
import org.nexusscode.backend.interview.service.delegation.InterviewSummaryService;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

/**
 * 답변 음성 평가(STT → GPT 피드백)와 세션 후처리.
 *
 * STT 는 Transcribe 작업을 최대 40회(3~5초 간격) 폴링해서 수 분이 걸릴 수 있다. 수정 전에는 클래스 전체가
 * 하나의 트랜잭션이라 그동안 DB 커넥션을 잡고 있었다(동시 평가 10건이면 Hikari 기본 풀 10개가 전부 묶인다).
 * 지금은 "짧은 읽기 → 외부 호출(트랜잭션 밖) → 짧은 저장" 으로 나누고, 실패는 별도 트랜잭션으로 FAILED 를 확정한다.
 * 평가 뒤 후처리(추가 질문 생성·요약 생성)도 같은 방식으로 GPT·TTS 를 트랜잭션 밖에서 기다린다.
 *
 * 같은 답변의 평가가 동시에 두 번 돌지 않도록 Redis 에 처리 표시(claim)를 남긴다. 재시작 복구(AdviceRecoveryService)가
 * 아직 처리 중인 답변을 다시 보내도 STT·GPT 를 다시 호출하지 않는다. 서버가 처리 중에 멈추면 표시는 TTL 뒤에 사라진다.
 */
@Service
@Log4j2
public class InterviewAsyncService {

    private final GeneratorService generatorService;

    private final InterviewQuestionService interviewQuestionService;
    private final InterviewSessionService interviewSessionService;
    private final InterviewSummaryService interviewSummaryService;
    private final AnswerFeedbackService answerFeedbackService;
    private final AwsService awsService;

    private final InterviewSummaryNotifier summaryNotifier;

    // STT 폴링(최대 약 3.5분) + GPT 재시도보다 길게 둔다.
    static final Duration PROCESSING_CLAIM_TTL = Duration.ofMinutes(15);

    /** 내 표시일 때만 지운다. 처리가 TTL 보다 오래 걸려 다른 작업이 표시를 잡았으면 그 표시는 남긴다. */
    private static final RedisScript<Long> RELEASE_IF_OWNER = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    private final RedisTemplate<String, Object> redisTemplate;

    private final TransactionTemplate readTx;
    private final TransactionTemplate writeTx;
    private final TransactionTemplate failureTx;

    public InterviewAsyncService(GeneratorService generatorService,
                                 InterviewQuestionService interviewQuestionService,
                                 InterviewSessionService interviewSessionService,
                                 InterviewSummaryService interviewSummaryService,
                                 AnswerFeedbackService answerFeedbackService,
                                 AwsService awsService,
                                 InterviewSummaryNotifier summaryNotifier,
                                 RedisTemplate<String, Object> redisTemplate,
                                 PlatformTransactionManager transactionManager) {
        this.redisTemplate = redisTemplate;
        this.generatorService = generatorService;
        this.interviewQuestionService = interviewQuestionService;
        this.interviewSessionService = interviewSessionService;
        this.interviewSummaryService = interviewSummaryService;
        this.answerFeedbackService = answerFeedbackService;
        this.awsService = awsService;
        this.summaryNotifier = summaryNotifier;

        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setReadOnly(true);
        this.writeTx = new TransactionTemplate(transactionManager);
        // 평가가 어떤 트랜잭션 안에서 불려도(롤백되더라도) 실패 기록은 따로 커밋되게 한다.
        this.failureTx = new TransactionTemplate(transactionManager);
        this.failureTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public CompletableFuture<Void> generateAdviceAsync(Long questionId, String audioUrl) {
        String claimKey = "advice:processing:" + questionId;
        String token = UUID.randomUUID().toString();
        if (!claim(claimKey, token)) {
            log.info("이미 다른 처리가 평가 중인 답변 - 건너뜁니다. questionId: {}", questionId);
            return CompletableFuture.completedFuture(null);
        }
        try {
            return evaluate(questionId, audioUrl);
        } finally {
            release(claimKey, token);
        }
    }

    private boolean claim(String key, String token) {
        try {
            return Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(key, token, PROCESSING_CLAIM_TTL));
        } catch (Exception e) {
            // Redis 장애로 평가 자체를 멈추지는 않는다. 중복 저장은 아래 저장 단계의 확인과 DB unique 제약이 막는다.
            log.warn("평가 처리 표시를 남기지 못했습니다 - error={}", e.getClass().getSimpleName());
            return true;
        }
    }

    private void release(String key, String token) {
        try {
            redisTemplate.execute(RELEASE_IF_OWNER, List.of(key), token);
        } catch (Exception e) {
            log.warn("평가 처리 표시를 지우지 못했습니다(TTL 뒤 사라짐) - error={}", e.getClass().getSimpleName());
        }
    }

    private CompletableFuture<Void> evaluate(Long questionId, String audioUrl) {
        // 1) 짧은 읽기 트랜잭션: 평가할 답변이 있는지 확인하고, 프롬프트에 쓸 스냅샷을 만든다.
        InterviewQuestion snapshot;
        try {
            snapshot = readTx.execute(status -> findValidQuestion(questionId));
        } catch (Exception e) {
            log.error("음성 평가 대상 조회 실패 - questionId: {} - error={}", questionId, e.getClass().getSimpleName());
            return CompletableFuture.completedFuture(null);
        }

        InterviewAnswer answer = snapshot.getAnswer();
        if (answer == null || answer.getAnswerStatus() == AnswerStatus.PASS) {
            log.warn("questionId {} 에 대한 평가할 답변이 없습니다", questionId);
            return CompletableFuture.completedFuture(null);
        }
        if (answer.getAnswerFeedback() != null) {
            log.info("이미 평가가 끝난 답변 - 중복 이벤트를 무시합니다. questionId: {}", questionId);
            return CompletableFuture.completedFuture(null);
        }

        String transcript = null;
        int duration = 0;
        try {
            // 2) STT — 트랜잭션 밖
            Map<String, Object> sttResult = awsService.convertAudioText(audioUrl);
            if (sttResult == null) {
                throw new IllegalStateException("STT 결과가 비어 있습니다");
            }
            transcript = (String) sttResult.get("transcript");
            duration = sttResult.get("duration") instanceof Number n ? n.intValue() : 0;

            // 프롬프트는 DONE 상태의 답변만 transcript 를 넣는다. DB 가 아니라 분리된 스냅샷에만 반영한다.
            answer.saveScriptAndAudioLengthAndStatus(transcript, duration, AnswerStatus.DONE);

            // 3) GPT 피드백 — 트랜잭션 밖
            Map<String, String> advice = generatorService.generateAdviceFromInterviewQAndA(snapshot);

            // 4) 짧은 쓰기 트랜잭션: transcript·DONE·피드백을 한 번에 저장(화면에는 PENDING → DONE+피드백으로만 보인다)
            final String savedTranscript = transcript;
            final int savedDuration = duration;
            Boolean saved = writeTx.execute(status -> saveResult(questionId, savedTranscript, savedDuration, advice));
            if (!Boolean.TRUE.equals(saved)) {
                return CompletableFuture.completedFuture(null); // 다른 처리가 먼저 끝냈다 → 후처리도 그쪽에서 이미 했다
            }
        } catch (Exception e) {
            log.error("음성 평가 실패 - questionId: {} - error={}", questionId, e.getClass().getSimpleName());
            markFailed(questionId, transcript, duration);
            return CompletableFuture.completedFuture(null);
        }

        // 5) 세션 후처리(추가 질문 생성·요약) — 각자 짧은 트랜잭션으로 읽고 쓰고, GPT·TTS 는 그 사이에서 기다린다
        try {
            handleSessionPostProcessing(questionId);
        } catch (Exception e) {
            log.error("세션 후처리 실패 - questionId: {} - error={}", questionId, e.getClass().getSimpleName());
        }

        return CompletableFuture.completedFuture(null);
    }

    private InterviewQuestion findValidQuestion(Long questionId) {
        return interviewQuestionService.findById(questionId)
                .orElseThrow(() -> {
                    log.error("질문을 찾을 수 없습니다. questionId: {}", questionId);
                    return new CustomException(ErrorCode.QUESTION_NOT_FOUND);
                });
    }

    /** @return 이번 호출이 결과를 저장했으면 true */
    private boolean saveResult(Long questionId, String transcript, int duration, Map<String, String> advice) {
        if (advice == null || advice.isEmpty()) {
            throw new CustomException(ErrorCode.ANSWER_SAVE_FAILED);
        }
        InterviewAnswer answer = findValidQuestion(questionId).getAnswer();
        if (answer == null || answer.getAnswerStatus() == AnswerStatus.PASS || answer.getAnswerFeedback() != null) {
            log.info("저장 직전 상태가 바뀌어 결과를 저장하지 않습니다. questionId: {}", questionId);
            return false;
        }

        answer.saveScriptAndAudioLengthAndStatus(transcript, duration, AnswerStatus.DONE);
        answerFeedbackService.createFeedback(
                answer,
                advice.get("feedback"),
                advice.get("blindKeywords"),
                Boolean.parseBoolean(advice.get("isCompleteAnswer")),
                Boolean.parseBoolean(advice.get("isQuestionFulfilled"))
        );
        return true;
    }

    /**
     * STT·GPT·저장 중 하나라도 실패하면 답변을 FAILED 로 확정한다. 실패한 트랜잭션과 별개로 커밋된다.
     * STT 까지 성공했다면 transcript 는 남긴다(수정 전 동작과 같음).
     */
    private void markFailed(Long questionId, String transcript, int duration) {
        try {
            failureTx.executeWithoutResult(status -> interviewQuestionService.findById(questionId)
                    .map(InterviewQuestion::getAnswer)
                    .filter(answer -> answer.getAnswerStatus() != AnswerStatus.PASS && answer.getAnswerFeedback() == null)
                    .ifPresent(answer -> {
                        if (transcript != null) {
                            answer.saveScriptAndAudioLengthAndStatus(transcript, duration, AnswerStatus.FAILED);
                        } else {
                            answer.changeAnswerStatus(AnswerStatus.FAILED);
                        }
                    }));
        } catch (Exception e) {
            log.error("FAILED 상태 기록 실패 - questionId: {} - error={}", questionId, e.getClass().getSimpleName());
        }
    }

    private record PostProcessingTarget(Long sessionId, int seq, int questionCount, boolean additionalQuestion) {}

    private void handleSessionPostProcessing(Long questionId) {
        PostProcessingTarget target = readTx.execute(status -> {
            InterviewQuestion question = findValidQuestion(questionId);
            InterviewSession session = question.getSession();
            return new PostProcessingTarget(session.getId(), question.getSeq(), session.getQuestionCount(), session.isAdditionalQuestion());
        });

        if (target.questionCount() - 2 == target.seq() && !target.additionalQuestion()) {
            generateAdditionalQuestionsAsync(target.sessionId());
        } else if (target.questionCount() - 1 == target.seq()) {
            generateSummaryAsync(target.sessionId());
        }
    }

    private record AdditionalQuestionInput(List<InterviewSessionDetailDto> details, int questionSize, GptVoice voice, boolean alreadyAdded) {}

    /**
     * 추가 질문 생성. 수정 전에는 GPT 질문 생성과 TTS 생성·업로드를 전부 하나의 트랜잭션 안에서 기다렸다.
     * 1) 짧은 읽기: 지금까지의 문답·음성 종류  2) GPT·TTS(트랜잭션 밖)  3) 짧은 쓰기: 세션에 질문 추가
     */
    public void generateAdditionalQuestionsAsync(Long sessionId) {
        try {
            AdditionalQuestionInput input = readTx.execute(status -> {
                InterviewSession session = getValidSession(sessionId);
                return new AdditionalQuestionInput(getSessionDetails(session), session.getQuestions().size(),
                        session.getVoice(), session.isAdditionalQuestion());
            });
            if (input.alreadyAdded()) {
                return;
            }

            int count = ThreadLocalRandom.current().nextInt(1, 2);
            List<InterviewQuestion> newQuestions = generatorService.generateQuestionsFromInterviewResponses(
                    input.details(), count, input.questionSize());

            if (newQuestions == null || newQuestions.isEmpty()) {
                log.error("새로운 질문 생성 중 오류 발생 - sessionId: {}", sessionId);
                return;
            }

            processTTSForQuestions(newQuestions, input.voice());

            writeTx.executeWithoutResult(status -> {
                InterviewSession session = getValidSession(sessionId);
                if (session.isAdditionalQuestion()) {
                    log.info("다른 처리가 먼저 추가 질문을 붙였습니다 - sessionId: {}", sessionId);
                    return;
                }
                addQuestionsToSession(session, newQuestions);
            });

        } catch (Exception e) {
            log.error("generateAdditionalQuestionsAsync 실행 중 예외 발생 - sessionId: {} - error={}", sessionId, e.getClass().getSimpleName());
        }
    }


    private InterviewSession getValidSession(Long sessionId) {
        return interviewSessionService.findById(sessionId)
                .orElseThrow(() -> {
                    log.error("세션을 찾을 수 없습니다. sessionId: {}", sessionId);
                    return new CustomException(ErrorCode.NOT_FOUND);
                });
    }

    private List<InterviewSessionDetailDto> getSessionDetails(InterviewSession session) {
        return interviewSessionService.getSessionDetails(session.getId())
                .orElseThrow(() -> {
                    log.error("세션 상세 정보를 찾을 수 없습니다. sessionId: {}", session.getId());
                    return new CustomException(ErrorCode.INVALID_INPUT_VALUE);
                });
    }

    /**
     * TTS 업로드가 끝난 문항에만 파일명을 넣는다(AwsService 가 업로드 완료를 기다린다).
     * 실패한 문항은 파일명 없이 추가되고, 질문 조회에서 ttsReady=false 로 보인다.
     */
    private void processTTSForQuestions(List<InterviewQuestion> newQuestions, GptVoice voice) {
        List<CompletableFuture<Boolean>> futures = newQuestions.stream()
                .map(question -> generatorService.generateQuestionVoiceAsync(question, voice)
                        .thenApplyAsync(voiceFile -> {
                            try {
                                String url = awsService.uploadTtsAudio(voiceFile);
                                question.saveTTSFileName(url);
                                return true;
                            } catch (Exception e) {
                                log.error("TTS 업로드 실패 - questionSeq: {} - error={}", question.getSeq(), e.getClass().getSimpleName());
                                return false;
                            }
                        }).exceptionally(ex -> {
                            log.error("TTS 생성 실패 - questionSeq: {} - error={}", question.getSeq(), ex.getClass().getSimpleName());
                            return false;
                        })
                )
                .collect(Collectors.toList());

        // 모든 작업이 완료될 때까지 기다림
        CompletableFuture<Void> allDone = CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));

        try {
            allDone.get();
        } catch (Exception e) {
            log.error("TTS CompletableFuture 처리 중 예외 발생 - error={}", e.getClass().getSimpleName());
        }
    }

    private void addQuestionsToSession(InterviewSession session, List<InterviewQuestion> newQuestions) {
        try {
            session.addQuestion(newQuestions);
        } catch (Exception e) {
            log.error("세션에 질문 추가 실패 - sessionId: {} - error={}", session.getId(), e.getClass().getSimpleName());
            throw new CustomException(ErrorCode.QUESTION_SAVE_FAILED);
        }
    }

    private record SummaryInput(List<InterviewAdviceDTO> adviceDetails, List<InterviewQuestion> previousQuestions) {}

    /**
     * 요약 생성. 수정 전에는 GPT 요약을 트랜잭션 안에서 기다렸다.
     * 1) 짧은 읽기: 이번 면접의 문답·피드백, 이전 면접 문항  2) GPT(트랜잭션 밖)  3) 짧은 쓰기: 요약 저장 → 커밋 뒤 SSE 알림
     */
    public void generateSummaryAsync(Long sessionId) {
        try {
            SummaryInput input = readTx.execute(status -> {
                InterviewSession session = getValidSession(sessionId);
                return new SummaryInput(getAdviceDetails(session), getPreviousSessionQuestions(session));
            });

            InterviewSummaryDTO summary = generatorService.generateSummaryFromInterviewAdvice(input.adviceDetails(), input.previousQuestions());

            Boolean saved = writeTx.execute(status -> {
                if (interviewSummaryService.findBySessionId(sessionId).isPresent()) {
                    log.info("이미 요약이 있는 세션 - sessionId: {}", sessionId);
                    return false;
                }
                interviewSummaryService.createSummary(getValidSession(sessionId), summary);
                return true;
            });

            if (Boolean.TRUE.equals(saved)) {
                summaryNotifier.notifySummaryComplete(sessionId);
            }

        } catch (Exception e) {
            log.error("generateSummaryAsync 실행 중 예외 발생 - sessionId: {} - error={}", sessionId, e.getClass().getSimpleName());
        }
    }

    private List<InterviewAdviceDTO> getAdviceDetails(InterviewSession session) {
        return interviewSessionService.getInterviewAdvice(session.getId())
                .orElseThrow(() -> {
                    log.error("세션 요약에 필요한 조언 데이터를 찾을 수 없습니다. sessionId: {}", session.getId());
                    return new CustomException(ErrorCode.INVALID_INPUT_VALUE);
                });
    }

    /**
     * 같은 공고의 직전 면접 문항(생성 시각 내림차순 목록의 두 번째). 트랜잭션 밖의 GPT 호출에서 읽으므로
     * 여기서 문항·답변을 모두 읽어 둔다(답변은 역방향 OneToOne 이라 문항과 함께 로딩된다).
     */
    private List<InterviewQuestion> getPreviousSessionQuestions(InterviewSession session) {
        InterviewSession previousSession = interviewSessionService
                .findByApplicationId(session.getApplication().getId())
                .filter(list -> list.size() > 1)
                .map(list -> list.get(1))
                .orElse(null);

        if (previousSession == null) {
            return null;
        }
        List<InterviewQuestion> questions = new ArrayList<>(previousSession.getQuestions());
        questions.sort(Comparator.comparingInt(InterviewQuestion::getSeq));
        return questions;
    }

}
