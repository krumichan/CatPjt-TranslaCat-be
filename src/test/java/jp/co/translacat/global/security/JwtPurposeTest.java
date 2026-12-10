package jp.co.translacat.global.security;

import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Base64;
import java.util.Date;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class JwtPurposeTest {
    private final byte[] key = new byte[32];
    private final JWTService jwt = new JWTService(Base64.getEncoder().encodeToString(key), 60_000, 600_000);

    // 고정 이메일과 지정 ID를 가진 합성 활성 사용자를 만들어 토큰의 계정 일치 비교에 사용한다.
    private UserPrincipal principal(long id) {
        User user = User.createLocalUser("cat@example.com", "encoded", "Cat", Role.USER, "fixture-public-id");
        user.setId(id);
        return new UserPrincipal(user);
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    // 정상 사용자의 액세스 토큰만 API 검증을 통과하고 갱신과 액세스 토큰이 서로의 경로에서 거절되는지 검증한다.
    @Test
    void refreshCannotAuthenticateApiAndAccessCannotRotateSession() {
        // 같은 사용자에게 두 용도의 토큰을 발급해 사용자 차이와 토큰 용도 차이를 따로 비교한다.
        String access = jwt.generateAccessToken(1L, "cat@example.com");
        String refresh = jwt.generateRefreshToken(1L, "cat@example.com");

        // 실행 / 검증
        assertThat(jwt.validateToken(access, principal(1L))).isTrue();
        assertThat(jwt.validateToken(access, principal(2L))).isFalse();
        assertThat(jwt.validateToken(refresh, principal(1L))).isFalse();
        assertThatThrownBy(() -> jwt.getAccessId(refresh)).isInstanceOf(JwtException.class);
        assertThatThrownBy(() -> jwt.getRefreshId(access)).isInstanceOf(JwtException.class);
        assertThat(jwt.getRefreshId(refresh)).isEqualTo(1L);
        assertThat(jwt.generateRefreshToken(1L, "cat@example.com")).isNotEqualTo(refresh);
    }

    // 용도 claim이 없는 과거 토큰은 수명이 짧을 때만 보호 API에 호환되며, 설정 수명이 같으면 거부되는지 검증한다.
    @Test
    void acceptsShortLegacyAccessButRejectsLegacyRefreshForApi() {
        // 용도 값이 없는 두 수명과 수명을 구별할 수 없는 설정을 함께 준비한다.
        String shortToken = legacy(60_000);
        String longToken = legacy(600_000);
        var ambiguous = new JWTService(Base64.getEncoder().encodeToString(key), 600_000, 600_000);

        // 실행 / 검증
        assertThat(jwt.validateToken(shortToken, principal(1L))).isTrue();
        assertThat(jwt.validateToken(longToken, principal(1L))).isFalse();
        assertThat(jwt.getRefreshId(longToken)).isEqualTo(1L);
        assertThat(ambiguous.validateToken(shortToken, principal(1L))).isFalse();
    }

    // 잘못된 Bearer 또는 갱신 토큰은 계정 조회 없이 필터 체인의 다음 단계로 넘어가며 인증 컨텍스트에 남지 않는지 검증한다.
    @Test
    void filterLeavesRefreshAndMalformedRequestsUnauthenticated() throws Exception {
        // 사용자 조회에 사용되는 컨텍스트를 대역으로 둬 실패 요청이 그 전에 차단되는지 확인한다.
        var context = mock(ApplicationContext.class);
        var filter = new JwtFilter(jwt, context);

        // 실행: 인증 실패는 다음 보안 필터가 처리하며 사용자 조회까지 진행하지 않는다.
        for (String token : new String[] {jwt.generateRefreshToken(1L, "cat@example.com"), "malformed"}) {
            var request = new MockHttpServletRequest("GET", "/api/v1/auth/account");
            request.addHeader("Authorization", "Bearer " + token);
            var continued = new AtomicBoolean();
            filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> continued.set(true));

            // 검증
            assertThat(continued).isTrue();
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        }
        verifyNoInteractions(context);
    }

    private String legacy(long lifetime) {
        long now = System.currentTimeMillis();
        return Jwts.builder()
                .subject("cat@example.com")
                .claim("id", 1L)
                .issuedAt(new Date(now))
                .expiration(new Date(now + lifetime))
                .signWith(Keys.hmacShaKeyFor(key))
                .compact();
    }
}
