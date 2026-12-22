package org.nexusscode.backend.support;

import org.nexusscode.backend.interview.service.GeneratorService;
import org.nexusscode.backend.resume.service.ResumeItemFeedbackService;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

public abstract class IntegrationTestSupport extends DatabaseTestSupport {
    @MockitoBean protected GeneratorService generatorService;
    @MockitoBean protected ResumeItemFeedbackService resumeItemFeedbackService;
}
