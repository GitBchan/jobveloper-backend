package org.nexusscode.backend.interview.repository;

import jakarta.persistence.Entity;
import org.nexusscode.backend.interview.domain.InterviewSession;
import org.nexusscode.backend.interview.dto.InterviewAdviceDTO;
import org.nexusscode.backend.interview.dto.InterviewQnADTO;
import org.nexusscode.backend.interview.dto.InterviewSessionDTO;
import org.nexusscode.backend.interview.dto.InterviewSessionDetailDto;
import org.nexusscode.backend.user.domain.User;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface InterviewSessionRepository extends JpaRepository<InterviewSession, Long> {
    @Query("""
            SELECT new org.nexusscode.backend.interview.dto.InterviewSessionDetailDto(
                s.id,
                s.title,
                q.id,
                q.questionText,
                a.id,
                a.transcript
            )
            FROM InterviewSession s
            JOIN s.questions q
            LEFT JOIN InterviewAnswer a ON a.question = q
            WHERE s.id = :sessionId
            ORDER BY q.seq
    """)
    Optional<List<InterviewSessionDetailDto>> findInterviewSessionDetail(@Param("sessionId") Long sessionId);

    @Query("""
    SELECT new org.nexusscode.backend.interview.dto.InterviewAdviceDTO(
        q.id,
        q.questionText,
        a.id,
        a.transcript,
        f.id,
        f.feedbackText
    )
    FROM InterviewSession s
    JOIN s.questions q
    LEFT JOIN InterviewAnswer a ON a.question = q
    LEFT JOIN AnswerFeedback f ON f.answer = a
    WHERE s.id = :sessionId
    ORDER BY q.seq
""")
    Optional<List<InterviewAdviceDTO>> findInterviewAdviceBySessionId(@Param("sessionId") Long sessionId);

    @Query("""
    SELECT new org.nexusscode.backend.interview.dto.InterviewQnADTO(
        q.id, q.questionText, a.transcript, f.feedbackText, a.audioLength, a.cheated, f.completeAnswer, f.questionFulfilled, f.blindKeywords
    )
    FROM InterviewSession s
    JOIN s.questions q
    LEFT JOIN InterviewAnswer a ON a.question = q
    LEFT JOIN AnswerFeedback f ON f.answer = a
    WHERE s.id = :sessionId
    ORDER BY q.seq
""")
    Optional<List<InterviewQnADTO>> findInterviewQnABySessionId(@Param("sessionId") Long sessionId);

    @Query("""
        SELECT new org.nexusscode.backend.interview.dto.InterviewSessionDTO(
            s.id, s.title, s.createdAt
        )
        FROM InterviewSession s
        WHERE s.application.id = :applicationId
        ORDER BY s.createdAt DESC
    """)
    Optional<List<InterviewSessionDTO>> findSessionListByApplicationId(@Param("applicationId") Long applicationId);

    @EntityGraph(attributePaths = {"questions", "questions.answer", "summary", "questions.answer.answerFeedback"})
    Optional<InterviewSession> findById(Long sessionId);


    @EntityGraph(attributePaths = {"summary", "questions", "questions.answer"})
    @Query("""
        SELECT s
        FROM InterviewSession s
        WHERE s.application.id = :applicationId
        ORDER BY s.createdAt DESC, s.id DESC
""")
    Optional<List<InterviewSession>> findByApplicationId(Long applicationId);

    /** 최신순(생성 시각, 같으면 ID). 가장 최근 1건은 PageRequest.of(0, 1) 로 읽는다. */
    @Query("""
        SELECT new org.nexusscode.backend.interview.dto.InterviewSessionDTO(
            s.id, s.title, s.createdAt
        )
        FROM InterviewSession s
        WHERE s.user.id = :userId
        ORDER BY s.createdAt DESC, s.id DESC
""")
    List<InterviewSessionDTO> findRecentSessionsByUserId(@Param("userId") Long userId, Pageable pageable);

    boolean existsByIdAndUser_Id(Long id, Long userId);

    Optional<InterviewSession> findByIdAndUser_Id(Long id, Long userId);

    void deleteAllByUser(User user);
}
