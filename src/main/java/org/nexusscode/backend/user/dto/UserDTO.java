package org.nexusscode.backend.user.dto;

import lombok.Getter;
import org.nexusscode.backend.user.domain.MemberRole;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Getter
public class UserDTO extends User {
    private Long userId;
    private String email;
    private String password;
    private String name;
    private boolean social;
    private List<String> roleNames = new ArrayList<>();

    public UserDTO(Long userId, String email, String password, String name, boolean social, List<String> roleNames) {
        super(email, password, roleNames.stream().map(str -> new SimpleGrantedAuthority("ROLE_" + str)).collect(Collectors.toList()));

        this.userId = userId;
        this.email = email;
        this.password = password;
        this.name = name;
        this.social = social;
        this.roleNames = roleNames;
    }

    /**
     * JWT 에 넣을 값. 식별·인가에 필요한 필드만 넣는다(비밀번호 해시는 넣지 않는다).
     */
    public Map<String, Object> getClaims() {
        Map<String, Object> dataMap = new HashMap<>();

        dataMap.put("userId", userId);
        dataMap.put("email", email);
        dataMap.put("name", name);
        dataMap.put("social", social);
        dataMap.put("roleNames", roleNames);

        return dataMap;

    }

    /**
     * 검증된 JWT claims 로 인증 주체를 만든다. 토큰에는 비밀번호가 없으므로 빈 문자열을 넘긴다
     * (상위 클래스 {@link User} 는 null 비밀번호를 허용하지 않는다).
     */
    @SuppressWarnings("unchecked")
    public static UserDTO fromClaims(Map<String, Object> claims) {
        return new UserDTO(
                userIdOf(claims),
                (String) claims.get("email"),
                "",
                (String) claims.get("name"),
                Boolean.TRUE.equals(claims.get("social")),
                (List<String>) claims.get("roleNames")
        );
    }

    /**
     * claims 의 userId 는 발급 직후에는 Long, JWT 를 파싱하면 Integer 로 들어온다. 어느 쪽이든 Long 으로 맞춘다.
     */
    public static Long userIdOf(Map<String, Object> claims) {
        return ((Number) claims.get("userId")).longValue();
    }

    public void update(String password, String name) {
        this.password = password;
        this.name = name;
    }

}
