package org.nexusscode.backend.interview.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 서버가 뜬 뒤 1분부터, 1분마다 PENDING 으로 남은 답변을 확인한다. */
@Component
@RequiredArgsConstructor
@Log4j2
public class AdviceRecoveryScheduler {

    private final AdviceRecoveryService adviceRecoveryService;

    @Scheduled(initialDelayString = "${interview.advice-recovery.initial-delay-ms:60000}",
               fixedDelayString = "${interview.advice-recovery.interval-ms:60000}")
    public void recover() {
        try {
            int count = adviceRecoveryService.republishStalePendingAnswers();
            if (count > 0) {
                log.info("음성 평가 재시작 복구 - {}건", count);
            }
        } catch (Exception e) {
            log.error("음성 평가 재시작 복구 실패 - error={}", e.getClass().getSimpleName());
        }
    }
}
