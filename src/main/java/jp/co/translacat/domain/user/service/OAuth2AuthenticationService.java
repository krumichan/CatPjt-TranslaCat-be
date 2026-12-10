package jp.co.translacat.domain.user.service;

import jp.co.translacat.domain.user.dto.UserLoginResponseDto;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.strategy.OAuth2Strategy;
import jp.co.translacat.domain.user.auth.AuthException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;

import java.util.List;

@Service
@RequiredArgsConstructor
public class OAuth2AuthenticationService {
    private final List<OAuth2Strategy> strategies;
    private final UserService userService;

    /**
     * 지원하는 외부 제공자를 찾아 ID 토큰을 인증하고 현재 계정에 로그인 세션을 발급한다.
     * @param providerName 요청한 인증 제공자 이름
     * @param idToken 해당 공급자가 발행한 토큰
     * @return 외부 계정과 연결된 사용자용 로그인 응답
     * @throws AuthException 지원하지 않는 제공자이거나 인증에 실패한 경우
     */
    public UserLoginResponseDto loginViaSocial(String providerName, String idToken) {
        OAuth2Strategy strategy =
                strategies.stream()
                        .filter(p -> p.getProviderType().name().equalsIgnoreCase(providerName))
                        .findFirst()
                        .orElseThrow(() -> new AuthException(
                                HttpStatus.BAD_REQUEST, "AUTH_PROVIDER_UNSUPPORTED", "지원하지 않는 로그인 방식입니다."));

        // 지원하는 인증 전략을 찾은 뒤 해당 공급자의 토큰 검사를 거쳐 사용자를 확인한다.
        User user = strategy.authenticate(idToken);

        // 인증 전략이 사용자 확인을 마친 경우에만 새 서버 세션을 발급한다.
        return userService.generateUserTokens(user);
    }
}
