package org.nexusscode.backend.interview.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonManagedReference;
import jakarta.persistence.*;
import lombok.*;
import org.nexusscode.backend.application.domain.JobApplication;
import org.nexusscode.backend.global.Timestamped;
import org.nexusscode.backend.interview.client.support.GptVoice;
import org.nexusscode.backend.user.domain.User;

import java.util.ArrayList;
import java.util.List;

@Entity
@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class InterviewSession extends Timestamped {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "application_id")
    private JobApplication application;

    private String title;

    private int questionCount;

    private boolean additionalQuestion;

    @Enumerated(EnumType.STRING)
    private GptVoice voice;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id")
    private User user;

    // 전체 저장에 저장되었는가 체크하는 컬럼
    @Column(nullable = false)
    private boolean saved;

    @OneToMany(mappedBy = "session", fetch = FetchType.LAZY, cascade = CascadeType.ALL, orphanRemoval = true)
    @Builder.Default
    @JsonManagedReference("session-question")
    private List<InterviewQuestion> questions = new ArrayList<>();

    // 세션을 지울 때 요약도 함께 지운다(없으면 interview_summary.session_id FK 때문에 삭제가 실패한다).
    @JsonIgnore
    @OneToOne(mappedBy = "session", fetch = FetchType.LAZY, cascade = CascadeType.REMOVE)
    private InterviewSummary summary;

    public static InterviewSession createInterviewSession(
            JobApplication application, Long userId, String title, List<InterviewQuestion> questions, GptVoice interviewType
    ) {
        InterviewSession build = InterviewSession.builder()
                .application(application)
                .user(User.builder().id(userId).build())
                .title(title)
                .voice(interviewType)
                .build();

        build.questions.addAll(questions);

        build.questionCount = questions.size();

        for (InterviewQuestion question : questions) {
            question.saveSession(build);
        }

        application.addInterviewSession(build);

        return build;
    }

    public void addQuestion(List<InterviewQuestion> questions) {
        for (InterviewQuestion question : questions) {
            this.questions.add(question);
            question.saveSession(this);
        }
        this.questionCount = this.questions.size();
        this.additionalQuestion = true;
    }

    public void saveSessionToArchive() {
        this.saved = true;
    }

    public void deleteSessionToArchive() {
        this.saved = false;
    }
}