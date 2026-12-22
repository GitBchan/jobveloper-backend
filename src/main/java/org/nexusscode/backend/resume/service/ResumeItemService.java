package org.nexusscode.backend.resume.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.global.exception.ErrorCode;
import org.nexusscode.backend.resume.domain.Resume;
import org.nexusscode.backend.application.domain.JobApplication;
import org.nexusscode.backend.resume.domain.ResumeItem;
import org.nexusscode.backend.resume.domain.ResumeItemFeedback;
import org.nexusscode.backend.resume.dto.ResumeItemRequestDto;
import org.nexusscode.backend.resume.dto.ResumeItemResponseDto;
import org.nexusscode.backend.resume.repository.ResumeItemFeedbackRepository;
import org.nexusscode.backend.resume.repository.ResumeItemRepository;
import org.nexusscode.backend.user.domain.User;
import org.nexusscode.backend.user.service.UserService;
import org.nexusscode.backend.user.service.UserStatService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

@Log4j2
@Service
@RequiredArgsConstructor
public class ResumeItemService {

    private final UserService userService;
    private final ResumeService resumeService;
    private final ResumeItemRepository resumeItemRepository;
    private final ResumeItemFeedbackService resumeItemFeedbackService;
    private final ResumeItemFeedbackRepository resumeItemFeedbackRepository;
    private final ResumeFeedbackLimiterService resumeFeedbackLimiterService;
    private final UserStatService userStatService;

    private final TransactionTemplate transaction;

    private record Input(String question, String answer) {
        Input(ResumeItemRequestDto dto) {
            this(dto.getQuestion(), dto.getAnswer());
        }
    }

    public List<ResumeItemResponseDto> createResumeItems(Long userId, Long resumeId,
                                                        List<ResumeItemRequestDto> requests) {
        return generateAndSave(userId, resumeId, requests.stream().map(Input::new).toList(), true);
    }

    public ResumeItemResponseDto createResumeItem(Long userId, Long resumeId, ResumeItemRequestDto request) {
        return generateAndSave(userId, resumeId, List.of(new Input(request)), false).get(0);
    }

    private List<ResumeItemResponseDto> generateAndSave(Long userId, Long resumeId, List<Input> inputs,
                                                       boolean markComplete) {
        JobApplication application = transaction.execute(status ->
                resumeService.findOwnedWithApplication(resumeId, userId).getApplication());

        List<String> feedbacks = resumeFeedbackLimiterService.withReservation(userId, inputs.size(), reservation -> {
            List<String> results = new ArrayList<>();
            for (Input input : inputs) {
                results.add(resumeItemFeedbackService.createResumeFeedback(application, input.question(), input.answer()));
                reservation.markUsed();
            }
            return results;
        });

        // 모든 첨삭이 끝난 뒤에만 한 번에 저장한다.
        return transaction.execute(status -> {
            Resume resume = resumeService.findOwnedWithApplication(resumeId, userId);
            List<ResumeItemResponseDto> result = new ArrayList<>();
            for (int i = 0; i < inputs.size(); i++) {
                Input input = inputs.get(i);
                ResumeItem item = ResumeItem.builder()
                        .resume(resume).question(input.question()).answer(input.answer()).build();
                resume.addResumeItem(item);
                resumeItemRepository.save(item);
                ResumeItemFeedback feedback = ResumeItemFeedback.builder()
                        .resumeItem(item).feedbackText(feedbacks.get(i)).build();
                resumeItemFeedbackRepository.save(feedback);
                item.addResumeItemFeedback(feedback);
                resume.updateAiCount();
                userStatService.incrementResumeCount(userId);
                result.add(new ResumeItemResponseDto(item));
            }
            if (markComplete) resume.updateFeedbackStatus();
            return result;
        });
    }

    public List<ResumeItemResponseDto> getResumeItems(Long userId,Long resumeId) {
        User user = userService.findById(userId);
        Resume resume = resumeService.findById(resumeId);
        if (!user.getId().equals(resume.getUser().getId())) {
            throw new CustomException(ErrorCode.NOT_UNAUTHORIZED_RESUME);
        }
        List<ResumeItem> resumeItems = resumeItemRepository.findByResumeId(resume.getId())
            .orElseThrow(
                () -> new CustomException(ErrorCode.NOT_FOUND_RESUME_ITEM)
            );

        return resumeItems.stream().map(ResumeItemResponseDto::new).toList();
    }

    @Transactional
    public ResumeItemResponseDto updateResumeItem(Long userId, Long resumeItemId,
        ResumeItemRequestDto resumeItemRequestDto) {
        User user = userService.findById(userId);
        ResumeItem resumeItem = findById(resumeItemId);
        if (!user.getId().equals(resumeItem.getResume().getUser().getId())) {
            throw new CustomException(ErrorCode.NOT_UNAUTHORIZED_RESUME);
        }

        resumeItem.updateResumeItem(resumeItemRequestDto);
        resumeItemRepository.save(resumeItem);

        resumeItem.getResume().touch();
        resumeService.save(resumeItem.getResume());

        return new ResumeItemResponseDto(resumeItem);
    }

    @Transactional
    public void deleteResumeItem(Long userId, Long resumeItemId) {
        User user = userService.findById(userId);
        ResumeItem resumeItem = findById(resumeItemId);
        if (!user.getId().equals(resumeItem.getResume().getUser().getId())) {
            throw new CustomException(ErrorCode.NOT_UNAUTHORIZED_RESUME);
        }

        resumeItemRepository.delete(resumeItem);
    }

    public List<ResumeItemResponseDto> uploadResumeItemsFromFile(Long userId, Long resumeId, MultipartFile file) {
        resumeService.findOwnedWithApplication(resumeId, userId);
        try {
            String text;
            try (PDDocument document = PDDocument.load(file.getInputStream())) {
                text = new PDFTextStripper().getText(document);
            }
            List<Input> inputs = java.util.Arrays.stream(text.split("(?=\\n?\\s*(\\d+[.)]|[①-⑩]))"))
                    .map(String::trim)
                    .filter(section -> !section.isEmpty())
                    .map(section -> {
                        String[] lines = section.split("\\R+", 2);
                        String question = lines[0].replaceAll("^(\\d+[.)]|[①-⑩])\\s*", "").trim();
                        return new Input(question, lines.length > 1 ? lines[1].trim() : "");
                    }).toList();
            return generateAndSave(userId, resumeId, inputs, true);
        } catch (CustomException e) {
            throw e; // 한도 초과(429) 등은 그대로 전달한다
        } catch (Exception e) {
            log.warn("자소서 PDF 처리 실패 - resumeId={}, error={}", resumeId, e.getClass().getSimpleName());
            throw new CustomException(ErrorCode.UPLOAD_RESUME_FAILURE);
        }
    }


    public ResumeItem findById(Long id) {
        return resumeItemRepository.findById(id).orElseThrow(
            () -> new CustomException(ErrorCode.NOT_FOUND_RESUME_ITEM)
        );
    }

    public Optional<List<ResumeItem>> findByResumeId(Long resumeId) {
        return resumeItemRepository.findByResumeId(resumeId);
    }
}
