package org.nexusscode.backend.interview.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.nexusscode.backend.interview.client.AwsClient;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Log4j2
public class AwsService {

    private final AwsClient awsClient;

    /**
     * S3 업로드가 끝난 뒤에만 파일명을 돌려준다(실패하면 S3_UPLOAD_FAILED). 호출한 쪽이 이 파일명을 문항에 저장하면
     * 화면에서 재생 가능으로 보이기 때문이다. 수정 전에는 업로드를 기다리지 않고 파일명을 돌려줘서, 업로드가 늦거나
     * 실패해도 없는 파일이 재생 가능으로 표시됐다.
     */
    public String uploadTtsAudio(byte[] audioData) {
        String fileName = UUID.randomUUID() + ".mp3";
        awsClient.putTtsAudio(audioData, fileName);
        return fileName;
    }

    public Map<String, Object> convertAudioText(String audioUrl) {
        return awsClient.convertAudioText(audioUrl);
    }
}
