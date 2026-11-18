package org.nexusscode.backend.application.dto;

import java.time.LocalDateTime;
import lombok.Getter;
import org.nexusscode.backend.application.domain.JobApplication;
import org.nexusscode.backend.resume.domain.Resume;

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
        LocalDateTime createdAt, Long resumeId, org.nexusscode.backend.resume.domain.ResumeFeedbackStatus feedbackStatus) {
        this.applicationId = applicationId;
        this.companyName = companyName;
        this.jobTitle = jobTitle;
        this.experienceLevel = experienceLevel;
        this.createdAt = createdAt;
        this.resumeId = resumeId;
        this.ResumeFeedbackStatus = feedbackStatus != null ? feedbackStatus.getStatus() : null;
    }

    public ApplicationSimpleDto(JobApplication jobApplication, Resume resume) {
        this.applicationId= jobApplication.getId();
        this.companyName = jobApplication.getCompanyName();
        this.jobTitle = jobApplication.getJobTitle();
        this.experienceLevel = jobApplication.getExperienceLevel();
        this.createdAt = jobApplication.getCreatedAt();
        this.resumeId=resume.getId();
        this.ResumeFeedbackStatus=resume.getFeedbackStatus().getStatus();
    }
}
