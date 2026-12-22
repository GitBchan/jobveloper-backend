package org.nexusscode.backend.applicationReportMemo.service;

import lombok.RequiredArgsConstructor;
import org.nexusscode.backend.applicationReportMemo.domain.ApplicationReportMemo;
import org.nexusscode.backend.applicationReportMemo.domain.ReportMemoInputSet;
import org.nexusscode.backend.applicationReportMemo.dto.*;
import org.nexusscode.backend.applicationReportMemo.repository.ApplicationReportMemoRepository;
import org.nexusscode.backend.applicationReportMemo.repository.ReportMemoInputSetRepository;
import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.global.exception.ErrorCode;
import org.nexusscode.backend.interview.client.GPTClient;
import org.nexusscode.backend.interview.service.support.PromptType;
import org.springframework.transaction.support.TransactionTemplate;
import org.nexusscode.backend.user.domain.User;
import org.nexusscode.backend.user.repository.UserRepository;
import org.nexusscode.backend.user.service.UserService;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.nexusscode.backend.interview.service.support.InterviewServiceUtil.buildPrompt;

@Service
@RequiredArgsConstructor
public class ApplicationReportMemoService {

    private final ApplicationReportMemoRepository applicationReportMemoRepository;
    private final ReportMemoInputSetRepository reportMemoInputSetRepository;
    private final UserRepository userRepository;
    private final GPTClient gptClient;
    private final TransactionTemplate transaction;
    private final UserService userService;

    @Transactional
    public ReportMemoDetailResponse saveUserInput(Long userId, ReportMemoInputSetRequest request) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND));

        if (request.getCompanyAtmosphere() == null || request.getInterviewers() == null ||
                request.getStartTime() == null || request.getFinishedTime() == null ||
                request.getCompanyName() == null || request.getPosition() == null ||
                request.getInterviewDate() == null) {
            throw new CustomException(ErrorCode.NULL_FIELD_VALUE);
        }

        ApplicationReportMemo reportMemo = ApplicationReportMemo.builder()
                .user(user)
                .companyAtmosphere(request.getCompanyAtmosphere())
                .interviewers(request.getInterviewers())
                .startTime(request.getStartTime())
                .finishedTime(request.getFinishedTime())
                .companyName(request.getCompanyName())
                .position(request.getPosition())
                .interviewDate(request.getInterviewDate())
                .build();
        ApplicationReportMemo savedReportMemo = applicationReportMemoRepository.save(reportMemo);

        List<ReportMemoInputSet> inputSets = request.getMemoList().stream()
                .map(memo -> ReportMemoInputSet.builder()
                        .user(user)
                        .question(memo.getQuestion())
                        .answer(memo.getAnswer())
                        .applicationReportMemo(savedReportMemo)
                        .build())
                .toList();
        savedReportMemo.getInputSetList().addAll(inputSets);
        reportMemoInputSetRepository.saveAll(inputSets);

        List<ReportMemoDetailResponse.MemoOutput> memoOutputs = reportMemo.getInputSetList().stream()
                .map(input -> new ReportMemoDetailResponse.MemoOutput(
                        input.getQuestion(),
                        input.getAnswer()
                ))
                .collect(Collectors.toList());

        return ReportMemoDetailResponse.builder()
                .reportMemoId(reportMemo.getId())
                .companyName(reportMemo.getCompanyName())
                .position(reportMemo.getPosition())
                .companyAtmosphere(reportMemo.getCompanyAtmosphere())
                .interviewers(reportMemo.getInterviewers())
                .startTime(reportMemo.getStartTime())
                .finishedTime(reportMemo.getFinishedTime())
                .interviewDate(reportMemo.getInterviewDate())
                .memoList(memoOutputs)
                .build();
    }

    public ReportMemoAnalysisResponse getAnalysisForGpt(Long userId, Long reportMemoId) {
        String inputText = transaction.execute(status -> {
            List<ReportMemoInputSet> inputs = ownedMemo(userId, reportMemoId).getInputSetList();
            if (inputs.isEmpty()) {
                throw new CustomException(ErrorCode.NOT_FOUND);
            }
            return makeTextFromInputSets(inputs);
        });

        PromptTemplate promptTemplate = buildPrompt(PromptType.REPORT_MEMO, 0);
        Map<String, String> analysisResult = gptClient.generateReportMemoAnalysis(inputText, promptTemplate);

        if (analysisResult == null || analysisResult.isEmpty()) {
            throw new CustomException(ErrorCode.GPT_ANALYSIS_FAILED);
        }

        String prosAndCons = analysisResult.getOrDefault("prosAndCons", "");
        String analysisResultText = analysisResult.getOrDefault("analysisResult", "");

        transaction.executeWithoutResult(status ->
                ownedMemo(userId, reportMemoId).updateAnalysisResult(prosAndCons, analysisResultText));

        return ReportMemoAnalysisResponse.builder()
                .prosAndCons(prosAndCons)
                .analysisResult(analysisResultText)
                .build();
    }

    private ApplicationReportMemo ownedMemo(Long userId, Long reportMemoId) {
        return applicationReportMemoRepository.findByIdAndUser_Id(reportMemoId, userId)
                .orElseThrow(() -> new CustomException(ErrorCode.NOT_FOUND));
    }

    private String makeTextFromInputSets(List<ReportMemoInputSet> inputSets) {
        StringBuilder text = new StringBuilder();
        for (ReportMemoInputSet input : inputSets) {
            text.append("질문: ").append(input.getQuestion()).append("\n");
            text.append("답변: ").append(input.getAnswer()).append("\n\n");
        }
        return text.toString();
    }

    @Transactional(readOnly = true)
    public ReportMemoDetailResponse getMemoDetail(Long userId, Long reportMemoId) {
        ApplicationReportMemo reportMemo = applicationReportMemoRepository.findById(reportMemoId)
                .orElseThrow(() -> new CustomException(ErrorCode.NOT_FOUND));

        if (!reportMemo.getUser().getId().equals(userId)) {
            throw new CustomException(ErrorCode.FORBIDDEN);
        }

        List<ReportMemoInputSet> inputSets = reportMemo.getInputSetList();

        List<ReportMemoDetailResponse.MemoOutput> memoOutputs = inputSets.stream()
                .map(input -> new ReportMemoDetailResponse.MemoOutput(
                        input.getQuestion(),
                        input.getAnswer()
                ))
                .collect(Collectors.toList());

        return ReportMemoDetailResponse.builder()
                .reportMemoId(reportMemo.getId())
                .companyName(reportMemo.getCompanyName())
                .position(reportMemo.getPosition())
                .companyAtmosphere(reportMemo.getCompanyAtmosphere())
                .interviewers(reportMemo.getInterviewers())
                .startTime(reportMemo.getStartTime())
                .finishedTime(reportMemo.getFinishedTime())
                .interviewDate(reportMemo.getInterviewDate())
                .prosAndCons(reportMemo.getProsAndCons())
                .analysisResult(reportMemo.getAnalysisResult())
                .isSaved(reportMemo.isSaved())
                .memoList(memoOutputs)
                .build();
    }

    @Transactional(readOnly = true)
    public List<ReportMemoAllResponse> getAllReportMemosByUserId(Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND));

        List<ApplicationReportMemo> memos = applicationReportMemoRepository.findAllByUser(user);

        return memos.stream()
                .map(memo -> ReportMemoAllResponse.builder()
                        .id(memo.getId())
                        .companyName(memo.getCompanyName())
                        .position(memo.getPosition())
                        .companyAtmosphere(memo.getCompanyAtmosphere())
                        .interviewers(memo.getInterviewers())
                        .startTime(memo.getStartTime())
                        .finishedTime(memo.getFinishedTime())
                        .interviewDate(memo.getInterviewDate())
                        .build()
                )
                .collect(Collectors.toList());
    }

    @Transactional
    public void saveReportMemoInArchive(Long userId, Long reportMemoId) {
        User user = userService.findById(userId);
        ApplicationReportMemo reportMemo = findById(reportMemoId);
        if (!user.getId().equals(reportMemo.getUser().getId())) {
            throw new CustomException(ErrorCode.NOT_UNAUTHORIZED_REPORT_MEMO);
        }

        if(reportMemo.isSaved()) {
            throw new CustomException(ErrorCode.ALREADY_SAVED_REPORT_MEMO);
        }
        reportMemo.updateSaveStatus(true);
        applicationReportMemoRepository.save(reportMemo);
    }

    @Transactional
    public void cancelReportMemoFromArchieve(Long userId,Long reportMemoId) {
        User user = userService.findById(userId);
        ApplicationReportMemo reportMemo = findById(reportMemoId);
        if (!user.getId().equals(reportMemo.getUser().getId())) {
            throw new CustomException(ErrorCode.NOT_UNAUTHORIZED_RESUME);
        }
        if(!reportMemo.isSaved()) {
            throw new CustomException(ErrorCode.NOT_SAVED_REPORT_MEMO);
        }
        reportMemo.updateSaveStatus(false);
        applicationReportMemoRepository.save(reportMemo);
    }

    @Transactional(readOnly = true)
    public ApplicationReportMemo findById(Long id) {
        return applicationReportMemoRepository.findById(id).orElseThrow(
                () -> new CustomException(ErrorCode.NOT_FOUND_REPORT_MEMO)
        );
    }

    public Page<ReportMemoSavedResponseDto> getSavedReportMemos(Long userId, String searchWord, int page, int size) {
        User user = userService.findById(userId);
        Pageable pageable = PageRequest.of(page, size);

        if (searchWord != null && !searchWord.isEmpty()) {
            Page<ApplicationReportMemo> resultPage = applicationReportMemoRepository.searchSavedByUserAndCompanyOrPosition(user, searchWord, pageable);
            List<ReportMemoSavedResponseDto> dtoList = resultPage.getContent().stream()
                    .map(memo -> new ReportMemoSavedResponseDto(memo.getId(), memo.getCompanyName()))
                    .toList();
            return new PageImpl<>(dtoList, pageable, resultPage.getTotalElements());
        }

        Page<ApplicationReportMemo> savedPage = applicationReportMemoRepository.findAllByUserAndIsSaved(user, true, pageable);
        return savedPage.map(memo -> new ReportMemoSavedResponseDto(memo.getId(), memo.getCompanyName()));
    }

}
