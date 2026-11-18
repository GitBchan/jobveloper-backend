package org.nexusscode.backend.application.dto;

import java.time.LocalDateTime;
import lombok.Getter;
import org.nexusscode.backend.resume.domain.ResumeFeedbackStatus;

@Getter
public class ApplicationSimpleDto {
    private Long applicationId;
    private String companyName;
    private String jobTitle;
    private String experienceLevel;
    private LocalDateTime createdAt;
    private Long resumeId;
    private String ResumeFeedbackStatus;

    /** JPQL 생성자 조회용(JobApplicationRepository#findSimplePageByUserId). */
    public ApplicationSimpleDto(Long applicationId, String companyName, String jobTitle, String experienceLevel,
        LocalDateTime createdAt, Long resumeId, ResumeFeedbackStatus feedbackStatus) {
        this.applicationId = applicationId;
        this.companyName = companyName;
        this.jobTitle = jobTitle;
        this.experienceLevel = experienceLevel;
        this.createdAt = createdAt;
        this.resumeId = resumeId;
        this.ResumeFeedbackStatus = feedbackStatus != null ? feedbackStatus.getStatus() : null;
    }
}
