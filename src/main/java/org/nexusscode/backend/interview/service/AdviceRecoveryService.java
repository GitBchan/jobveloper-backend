package org.nexusscode.backend.interview.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.nexusscode.backend.interview.domain.AnswerStatus;
import org.nexusscode.backend.interview.dto.PendingAdviceTarget;
import org.nexusscode.backend.interview.event.AdviceGenerationEvent;
import org.nexusscode.backend.interview.repository.InterviewAnswerRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 음성 평가 재시작 복구.
 *
 * 답변 제출은 PENDING 답변(질문 ID·음성 주소)을 커밋한 뒤 메모리 이벤트로 평가를 시작한다. 커밋 직후 서버가 멈추면
 * 이벤트는 사라지지만 PENDING 답변은 DB 에 남는다. 이 답변 행을 처리할 작업 기록으로 보고, 접수 후 일정 시간이 지나도
 * PENDING 인 답변의 평가를 다시 시작한다.
 *
 * 중복 방지: 대기열에 이미 넣은 답변은 AdviceDispatchMarker 표시로 다시 넣지 않고, 평가 중인 답변은 InterviewAsyncService 가
 * Redis 처리 표시로 건너뛰며, 이미 피드백이 있으면 저장하지 않고, answer_feedback.answer_id unique 제약이 마지막으로 막는다.
 */
@Service
@RequiredArgsConstructor
@Log4j2
public class AdviceRecoveryService {

    /** 정상이라면 이벤트는 커밋 직후 처리를 시작한다. 이만큼 지나도 PENDING 이면 이벤트가 사라졌다고 본다. */
    static final Duration STALE_AFTER = Duration.ofMinutes(2);
    /** 이보다 오래된 PENDING 은 다시 돌리지 않는다(배포 직후 과거 데이터를 한꺼번에 평가해 비용이 튀지 않게). */
    static final Duration LOOKBACK = Duration.ofHours(24);
    static final int BATCH_SIZE = 20;

    private final InterviewAnswerRepository interviewAnswerRepository;
    private final ApplicationEventPublisher applicationEventPublisher;
    private final AdviceDispatchMarker adviceDispatchMarker;

    /** @return 다시 평가를 시작한 답변 수 */
    public int republishStalePendingAnswers() {
        LocalDateTime now = LocalDateTime.now();
        List<PendingAdviceTarget> targets = interviewAnswerRepository.findByStatusCreatedBetween(
                AnswerStatus.PENDING, now.minus(LOOKBACK), now.minus(STALE_AFTER), PageRequest.of(0, BATCH_SIZE));

        int republished = 0;
        for (PendingAdviceTarget target : targets) {
            if (!adviceDispatchMarker.tryMarkDispatched(target.questionId())) {
                continue; // 대기열에 있거나 평가 중이다
            }
            log.info("PENDING 으로 남은 답변의 평가를 다시 시작합니다 - questionId: {}", target.questionId());
            applicationEventPublisher.publishEvent(new AdviceGenerationEvent(target.questionId(), target.audioUrl()));
            republished++;
        }
        return republished;
    }
}
