package org.nexusscode.backend.user.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.nexusscode.backend.application.repository.JobApplicationRepository;
import org.nexusscode.backend.applicationReportMemo.repository.ApplicationReportMemoRepository;
import org.nexusscode.backend.applicationReportMemo.repository.ReportMemoInputSetRepository;
import org.nexusscode.backend.global.exception.CustomException;
import org.nexusscode.backend.global.exception.ErrorCode;
import org.nexusscode.backend.interview.domain.InterviewSession;
import org.nexusscode.backend.interview.domain.InterviewSummaryStorageBox;
import org.nexusscode.backend.interview.repository.InterviewSessionRepository;
import org.nexusscode.backend.interview.repository.InterviewStorageBoxRepository;
import org.nexusscode.backend.resume.repository.ResumeRepository;
import org.nexusscode.backend.survey.repository.SurveyResultRepository;
import org.nexusscode.backend.user.domain.*;
import org.nexusscode.backend.user.dto.*;
import org.nexusscode.backend.user.dto.EmailFindRequestDto;
import org.nexusscode.backend.user.dto.PasswordFindRequestDto;
import org.nexusscode.backend.user.dto.ProfileResponseDto;
import org.nexusscode.backend.user.dto.ProfileUpdateRequestDto;
import org.nexusscode.backend.user.dto.UserRequestDto;
import org.nexusscode.backend.user.repository.UserRepository;
import org.nexusscode.backend.user.repository.UserStatRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional
@Log4j2
public class UserService {
    private final UserRepository userRepository;
    private final UserStatService userStatService;
    private final PasswordEncoder passwordEncoder;
    private final UserDeleteService userDeleteService;

    @Value("${oauth.kakao.rest-api-key}")
    private String kakaoRestApiKey;

    @Value("${oauth.kakao.redirect-uri}")
    private String kakaoRedirectUri;

    @Value("${oauth.kakao.auth-uri}")
    private String kakaoAuthUri;

    // 테스트에서 가짜 카카오 서버로 바꿀 수 있게 설정값으로 둔다(기본값은 기존 주소).
    @Value("${oauth.kakao.token-uri:https://kauth.kakao.com/oauth/token}")
    private String kakaoTokenUri;

    @Value("${oauth.kakao.user-info-uri:https://kapi.kakao.com/v2/user/me}")
    private String kakaoUserInfoUri;

    public void signup(UserRequestDto userRequestDto) {
        if (isEmailDuplicate(userRequestDto.getEmail())) {
            throw new CustomException(ErrorCode.EMAIL_EXIST);
        }
        DevType devType = DevType.from(userRequestDto.getDevType());
        ExperienceLevel experienceLevel = ExperienceLevel.from(userRequestDto.getExperienceLevel());

        User user = User.builder()
                .email(userRequestDto.getEmail())
                .password(passwordEncoder.encode(userRequestDto.getPassword()))
                .name(userRequestDto.getName())
                .phoneNumber(userRequestDto.getPhoneNumber())
                .devType(devType)
                .experienceLevel(experienceLevel)
                .build();

        userStatService.createUserStat(user);

        user.addUserRole(MemberRole.USER);

        userRepository.save(user);
    }

    public User findById(Long userId){
        return userRepository.findById(userId).orElseThrow(
            ()->new CustomException(ErrorCode.NOT_FOUND_USER)
        );
    }

    public void modifyUser(UserModifyDTO userModifyDTO) {
        User user = userRepository.findByEmail(userModifyDTO.getEmail()).orElseThrow(() -> new CustomException(ErrorCode.NOT_FOUND_USER));

        // change(password, name) 순서. 비밀번호는 가입과 같이 인코딩해서 저장하고, 비어 있으면 기존 값을 유지한다.
        String rawPassword = userModifyDTO.getPassword();
        String password = (rawPassword == null || rawPassword.isBlank()) ? user.getPassword() : passwordEncoder.encode(rawPassword);
        user.change(password, userModifyDTO.getName());
    }

    public UserDTO getKakaoMember(String accessToken) {
        KakaoAccount kakaoAccount = getEmailFromKakaoAccessToken(accessToken);
        String email = kakaoAccount.getEmail();

        Optional<User> result = userRepository.findByEmail(email);

        if(result.isPresent()) {
            UserDTO userDTO = entityToDTO(result.get());

            return userDTO;
        }

        // 프로필 제공에 동의하지 않은 사용자는 profile 이 없다(수정 전에는 NPE → 500).
        String nickname = kakaoAccount.getProfile() != null ? kakaoAccount.getProfile().getNickname() : null;
        User socialMember = makeSocialUser(email, nickname);

        userRepository.save(socialMember);

        UserDTO userDTO = entityToDTO(socialMember);

        return userDTO;
    }

    private User makeSocialUser(String email, String nickname) {
        String tempPassword = makeTempPassword();


        String name = (nickname == null || nickname.isBlank()) ? "소셜회원" : nickname;

        User user = User.builder()
                .email(email)
                .password(passwordEncoder.encode(tempPassword))
                .name(name)
                .social(true)
                .build();

        user.addUserRole(MemberRole.USER);

        return user;
    }

    private String makeTempPassword() {
        StringBuffer buffer = new StringBuffer();

        for (int i = 0; i < 10; i++) {
            buffer.append((char) ((int) (Math.random() * 55) + 65));
        }

        return buffer.toString();
    }

    public UserDTO entityToDTO(User member) {
        UserDTO dto = new UserDTO(
                member.getId(),
                member.getEmail(),
                member.getPassword(),
                member.getName(),
                member.isSocial(),
                member.getUserRoleList().stream().map(userRole -> userRole.name()).collect(Collectors.toList())
        );
        return dto;
    }

    public KakaoAccount getEmailFromKakaoAccessToken(String accessToken) {
        String kakaoGetUserURL = kakaoUserInfoUri;

        if (accessToken == null || accessToken.isBlank()) {
            throw new CustomException(ErrorCode.TOKEN_INVALID);
        }

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(accessToken);
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        HttpEntity<Void> entity = new HttpEntity<>(headers);

        ResponseEntity<KakaoUserResponse> response;
        try {
            response = new RestTemplate().exchange(
                    kakaoGetUserURL,
                    HttpMethod.GET,
                    entity,
                    KakaoUserResponse.class
            );
        } catch (HttpClientErrorException e) {
            log.warn("카카오 사용자 정보 요청 거절 - status: {}", e.getStatusCode());
            throw new CustomException(ErrorCode.KAKAO_AUTH_FAILED);
        } catch (RestClientException e) {
            log.error("카카오 사용자 정보 요청 실패 - error={}", e.getClass().getSimpleName());
            throw new CustomException(ErrorCode.KAKAO_USER_FETCH_FAILED);
        }

        KakaoUserResponse userResponse = response.getBody();

        if (userResponse == null || userResponse.getKakao_account() == null) {
            throw new CustomException(ErrorCode.KAKAO_USER_FETCH_FAILED);
        }

        KakaoAccount account = userResponse.getKakao_account();

        if (!Boolean.TRUE.equals(account.getHas_email()) ||
                !Boolean.TRUE.equals(account.getIs_email_valid()) ||
                !Boolean.TRUE.equals(account.getIs_email_verified()) ||
                account.getEmail() == null) {
            throw new CustomException(ErrorCode.EMAIL_NOT_PROVIDED);
        }

        return account;
    }

    public UserDTO requestAccessTokenFromKakao(String code) {
        RestTemplate restTemplate = new RestTemplate();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);

        MultiValueMap<String, String> params = new LinkedMultiValueMap<>();
        params.add("grant_type", "authorization_code");
        params.add("client_id", kakaoRestApiKey);
        params.add("redirect_uri", kakaoRedirectUri);
        params.add("code", code);

        HttpEntity<MultiValueMap<String, String>> tokenRequest = new HttpEntity<>(params, headers);

        ResponseEntity<KakaoTokenResponse> response;
        try {
            response = restTemplate.postForEntity(
                    kakaoTokenUri,
                    tokenRequest,
                    KakaoTokenResponse.class
            );
        } catch (HttpClientErrorException e) {
            // 만료됐거나 이미 쓴 인가 코드(invalid_grant 등). 수정 전에는 예외가 그대로 올라가 500 이었다.
            log.warn("카카오 토큰 발급 거절 - status: {}", e.getStatusCode());
            throw new CustomException(ErrorCode.KAKAO_AUTH_FAILED);
        } catch (RestClientException e) {
            log.error("카카오 토큰 발급 요청 실패 - error={}", e.getClass().getSimpleName());
            throw new CustomException(ErrorCode.KAKAO_USER_FETCH_FAILED);
        }

        if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
            throw new CustomException(ErrorCode.KAKAO_USER_FETCH_FAILED);
        }

        return getKakaoMember(response.getBody().getAccessToken());
    }

    public String findEmail(EmailFindRequestDto emailFindRequestDto) {
        User user = userRepository.findByNameAndPhoneNumber(emailFindRequestDto.getName(),emailFindRequestDto.getPhoneNumber());
        if(user==null){
            throw new CustomException(ErrorCode.NOT_FOUND_USER);
        }
        return user.getEmail();
    }

    public String findPassword(PasswordFindRequestDto passwordFindRequestDto) {
        User user = userRepository.findByEmailAndNameAndPhoneNumber(passwordFindRequestDto.getEmail(),passwordFindRequestDto.getName(),passwordFindRequestDto.getPhoneNumber());
        if(user==null){
            throw new CustomException(ErrorCode.NOT_FOUND_USER);
        }
        return user.getPassword();
    }

    public ProfileResponseDto getProfile(Long userId) {
        //로그인 유저 프로필 조회
        User user = findById(userId);
        return new ProfileResponseDto(user);

    }

    @Transactional
    public ProfileResponseDto updateProfile(Long userId, ProfileUpdateRequestDto profileUpdateRequestDto) {
        //로그인 유저 프로필 조회
        User user = findById(userId);
        user.updateProfile(profileUpdateRequestDto);
        userRepository.save(user);
        return new ProfileResponseDto(user);
    }

    public String generateKakaoLoginUrl() {
        return UriComponentsBuilder.fromHttpUrl(kakaoAuthUri)
                .queryParam("client_id", kakaoRestApiKey)
                .queryParam("redirect_uri", kakaoRedirectUri)
                .queryParam("response_type", "code")
                .toUriString();
    }

    public boolean isEmailDuplicate(String email) {
        return userRepository.findByEmail(email).isPresent();
    }

    @Transactional
    public void withdraw(Long userId) {
        User user = findById(userId);
        userDeleteService.deleteUser(user);
        userRepository.delete(user);
    }


    public void save(User user){
        userRepository.save(user);
    }
}

