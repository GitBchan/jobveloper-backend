package org.nexusscode.backend.interview.service;

import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.global.exception.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

@Component
public class UserRecordingPath {
    private static final Pattern FILE_NAME = Pattern.compile(
            "[\\p{L}\\p{N}_-][\\p{L}\\p{N}_.-]*\\.(mp3|mp4|webm|m4a|wav|flac)");
    private final String s3Root;
    private final String httpsRoot;

    public UserRecordingPath(@Value("${aws.s3.bucket-name}") String bucket,
                             @Value("${aws.s3.user-upload-path}") String prefix) {
        s3Root = "s3://" + bucket + "/" + prefix + "/";
        httpsRoot = "https://" + bucket + ".s3.ap-northeast-2.amazonaws.com/" + prefix + "/";
    }

    public String key(Long userId, String fileName) {
        if (userId == null || fileName == null || !FILE_NAME.matcher(fileName).matches()) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE);
        }
        return "users/" + userId + "/" + fileName;
    }

    // 서명이나 임의의 외부 주소를 저장하지 않는다. STT에는 서버가 구성한 S3 URI만 넘긴다.
    public String recordingUri(Long userId, String input) {
        if (input == null) throw new CustomException(ErrorCode.INVALID_INPUT_VALUE);
        String name = input.substring(input.lastIndexOf('/') + 1);
        String key = key(userId, name);
        if (!input.equals(name) && !input.equals(s3Root + key) && !input.equals(httpsRoot + key)) {
            throw new CustomException(ErrorCode.INVALID_INPUT_VALUE);
        }
        String uri = s3Root + key;
        if (uri.length() > 255) throw new CustomException(ErrorCode.INVALID_INPUT_VALUE);
        return uri;
    }
}
