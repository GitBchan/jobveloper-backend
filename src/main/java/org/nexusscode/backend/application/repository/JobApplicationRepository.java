package org.nexusscode.backend.application.repository;

import org.nexusscode.backend.application.domain.JobApplication;
import org.nexusscode.backend.application.dto.ApplicationSimpleDto;
import org.nexusscode.backend.user.domain.User;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface JobApplicationRepository extends JpaRepository<JobApplication, Long> {

    @Query("""
    SELECT a FROM JobApplication a
    WHERE a.user = :user AND (
          LOWER(a.companyName) LIKE LOWER(CONCAT('%', :searchWord, '%')) OR
          LOWER(a.jobTitle) LIKE LOWER(CONCAT('%', :searchWord, '%'))
    )
    """)
    Page<JobApplication> searchByUserAndCompanyOrTitle(@Param("user") User user,
        @Param("searchWord") String searchWord,
        Pageable pageable);

    Page<JobApplication> findAllByUser(User user, Pageable pageable);

    /**
     * 목록 화면용. 공고와 자소서를 한 번에 읽는다(공고마다 자소서를 다시 조회하던 N+1 제거).
     * 엔티티가 아니라 DTO 로 읽어서, JobApplication.resume(@OneToOne mappedBy)의 즉시 로딩도 일어나지 않는다.
     */
    @Query(value = """
    SELECT new org.nexusscode.backend.application.dto.ApplicationSimpleDto(
        a.id, a.companyName, a.jobTitle, a.experienceLevel, a.createdAt, r.id, r.feedbackStatus)
    FROM JobApplication a LEFT JOIN a.resume r
    WHERE a.user.id = :userId
    """,
        countQuery = "SELECT COUNT(a) FROM JobApplication a WHERE a.user.id = :userId")
    Page<ApplicationSimpleDto> findSimplePageByUserId(@Param("userId") Long userId, Pageable pageable);

    @Query(value = """
    SELECT new org.nexusscode.backend.application.dto.ApplicationSimpleDto(
        a.id, a.companyName, a.jobTitle, a.experienceLevel, a.createdAt, r.id, r.feedbackStatus)
    FROM JobApplication a LEFT JOIN a.resume r
    WHERE a.user.id = :userId AND (
          LOWER(a.companyName) LIKE LOWER(CONCAT('%', :searchWord, '%')) OR
          LOWER(a.jobTitle) LIKE LOWER(CONCAT('%', :searchWord, '%'))
    )
    """,
        countQuery = """
    SELECT COUNT(a) FROM JobApplication a
    WHERE a.user.id = :userId AND (
          LOWER(a.companyName) LIKE LOWER(CONCAT('%', :searchWord, '%')) OR
          LOWER(a.jobTitle) LIKE LOWER(CONCAT('%', :searchWord, '%'))
    )
    """)
    Page<ApplicationSimpleDto> searchSimplePageByUserId(@Param("userId") Long userId,
        @Param("searchWord") String searchWord,
        Pageable pageable);

    boolean existsByIdAndUser_Id(Long id, Long userId);

    void deleteAllByUser(User user);
}
