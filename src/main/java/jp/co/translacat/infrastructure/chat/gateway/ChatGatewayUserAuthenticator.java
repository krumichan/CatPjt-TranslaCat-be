package jp.co.translacat.infrastructure.chat.gateway;

import jp.co.translacat.global.security.JWTService;
import jp.co.translacat.global.security.MyUserDetailsService;
import jp.co.translacat.global.security.UserPrincipal;

public final class ChatGatewayUserAuthenticator {
    private final JWTService jwt;
    private final MyUserDetailsService users;

    public ChatGatewayUserAuthenticator(JWTService jwt, MyUserDetailsService users) {
        this.jwt = jwt;
        this.users = users;
    }

    /**
     * 공개 사용자 자격을 기존 JWT 규칙과 현재 계정 상태로 검증한다.
     * @param authorization 클라이언트의 Bearer Authorization 헤더
     * @return 유효한 현재 계정 주체, 또는 자격이나 계정 상태가 맞지 않으면 null
     */
    public UserPrincipal authenticate(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() > 8200)
            return null;

        try {
            // 기존 서명·email 조회를 사용하되 현재 DB ID까지 대조한다. 공개 JWT 형식/발급은 변경하지 않는다.
            String token = authorization.substring(7);
            String email = jwt.extractUsername(token);
            if (email == null || email.isBlank())
                return null;
            // 이메일을 추출한 뒤 원본 계정을 조회한다. 토큰의 ID와 최신 계정 상태를 함께 확인해야 한다.
            var current = users.loadUserByUsername(email);
            if (!(current instanceof UserPrincipal principal)
                    || !jwt.validateToken(token, principal)
                    || principal.getId() == null
                    || principal.getId() <= 0
                    || !principal.getId().equals(jwt.getId(token))
                    || !principal.isEnabled()
                    || !principal.isAccountNonExpired()
                    || !principal.isAccountNonLocked()
                    || !principal.isCredentialsNonExpired())
                return null;
            return principal;
        } catch (Exception ignored) {
            // 원본 토큰, 계정 식별자, 라이브러리 예외를 외부로 노출하지 않는다.
            return null;
        }
    }

    /**
     * 열려 있는 WebSocket의 원래 사용자 자격이 아직 유효한지 다시 확인한다.
     * @param authorization 최초 인증에 사용한 Bearer 헤더
     * @return 만료와 세션 폐기 검사를 통과한 접근 토큰인지 여부
     */
    public boolean isSessionActive(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() > 8200)
            return false;
        try {
            // 연결 이후에도 같은 access의 서명·만료·sid 폐기 상태를 확인한다.
            return jwt.getAccessId(authorization.substring(7)) != null;
        } catch (Exception ignored) {
            return false;
        }
    }
}
