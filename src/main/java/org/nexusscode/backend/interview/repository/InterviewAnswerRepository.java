package org.nexusscode.backend.interview.repository;

import org.nexusscode.backend.interview.domain.AnswerStatus;
import org.nexusscode.backend.interview.domain.InterviewAnswer;
import org.nexusscode.backend.interview.dto.PendingAdviceTarget;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

public interface InterviewAnswerRepository extends JpaRepository<InterviewAnswer, Long> {

    /** 접수 시각이 [from, to) 인 답변 중 아직 평가가 끝나지 않은(PENDING) 것. 오래된 것부터. */
    @Query("""
            SELECT new org.nexusscode.backend.interview.dto.PendingAdviceTarget(a.question.id, a.audioUrl)
            FROM InterviewAnswer a
            WHERE a.answerStatus = :status AND a.createdAt >= :from AND a.createdAt < :to
            ORDER BY a.createdAt ASC, a.id ASC
            """)
    List<PendingAdviceTarget> findByStatusCreatedBetween(@Param("status") AnswerStatus status,
                                                         @Param("from") LocalDateTime from,
                                                         @Param("to") LocalDateTime to,
                                                         Pageable pageable);
}
