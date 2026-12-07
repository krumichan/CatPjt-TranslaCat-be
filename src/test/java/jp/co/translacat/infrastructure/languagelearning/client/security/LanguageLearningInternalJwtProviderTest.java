package jp.co.translacat.infrastructure.languagelearning.client.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Encoders;
import io.jsonwebtoken.security.Keys;
import jp.co.translacat.infrastructure.languagelearning.client.config.LanguageLearningClientProperties;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LanguageLearningInternalJwtProviderTest {
    private static final byte[] KEY = new byte[32];
    private static final Instant NOW = Instant.parse("2026-09-24T07:00:00Z");

    // 고정 시각의 사용자 토큰을 검증하고 LL이 사용하는 주체·권한·토큰 목적·만료가 일치하는지 확인한다.
    @Test
    void userTokenMatchesKtorInternalContract() {
        LanguageLearningClientProperties properties = properties();
        LanguageLearningInternalJwtProvider provider =
                new LanguageLearningInternalJwtProvider(properties, Clock.fixed(NOW, ZoneOffset.UTC));

        // 합성 키와 고정 시각으로 실제 토큰을 만들고 같은 조건의 파서로 서명과 필수 클레임을 검증한다.
        String token = provider.issueUserToken(123L);
        Claims claims = Jwts.parser()
                                .clock(() -> Date.from(NOW))
                                .verifyWith(Keys.hmacShaKeyFor(KEY))
                                .requireIssuer("translacat-be")
                                .requireAudience("translacat-ll")
                                .build()
                                .parseSignedClaims(token)
                                .getPayload();

        // 검증한 페이로드에서 주체와 역할을 확인하고 발급과 만료가 같은 기준 시각인지 대조한다.
        assertEquals("123", claims.getSubject());
        assertEquals("translacat-be", claims.get("service", String.class));
        assertEquals("ll-internal", claims.get("tokenUse", String.class));
        assertEquals(List.of("USER"), claims.get("roles", List.class));
        assertEquals(NOW, claims.getIssuedAt().toInstant());
        assertEquals(NOW.plusSeconds(120), claims.getExpiration().toInstant());
    }

    // 인증된 관리자 ID로 만든 내부 토큰을 검증해 역할이 ADMIN으로 보존되는지 확인한다.
    @Test
    void adminTokenUsesAdminRole() {
        LanguageLearningInternalJwtProvider provider =
                new LanguageLearningInternalJwtProvider(properties(), Clock.fixed(NOW, ZoneOffset.UTC));

        Claims claims = Jwts.parser()
                                .clock(() -> Date.from(NOW))
                                .verifyWith(Keys.hmacShaKeyFor(KEY))
                                .build()
                                .parseSignedClaims(provider.issueAdminToken(900L))
                                .getPayload();

        assertEquals(List.of("ADMIN"), claims.get("roles", List.class));
    }

    // 파싱할 수 없는 서명 키와 상한보다 긴 유효기간은 발급기 구성 단계에서 각각 실패해야 한다.
    @Test
    void invalidKeyAndTtlAreRejected() {
        LanguageLearningClientProperties invalidKey = properties();
        invalidKey.getInternalJwt().setSecretBase64("not-base64");
        assertThrows(IllegalArgumentException.class,
                () -> new LanguageLearningInternalJwtProvider(invalidKey, Clock.systemUTC()));


        // 키의 실패와 섞이지 않도록 새 설정에서 TTL만 바꿔 두 번째 가드를 확인한다.
        LanguageLearningClientProperties invalidTtl = properties();
        invalidTtl.getInternalJwt().setTtlSeconds(301);
        assertThrows(IllegalArgumentException.class,
                () -> new LanguageLearningInternalJwtProvider(invalidTtl, Clock.systemUTC()));
    }

    // 설정 읽기 서비스 토큰이 서비스 주체와 읽기 범위만 담고 계정 역할을 사용하지 않는지 확인한다.
    @Test
    void serviceReadTokenHasNoAdminRoleOrFabricatedUserId() {
        var provider = new LanguageLearningInternalJwtProvider(properties(), Clock.fixed(NOW, ZoneOffset.UTC));
        Claims claims = Jwts.parser()
                                .clock(() -> java.util.Date.from(NOW))
                                .verifyWith(Keys.hmacShaKeyFor(KEY))
                                .requireIssuer("translacat-be")
                                .requireAudience("translacat-ll")
                                .build()
                                .parseSignedClaims(provider.issueSettingsServiceToken())
                                .getPayload();
        assertEquals("translacat-be", claims.getSubject());
        assertEquals("ll-settings-service", claims.get("tokenUse", String.class));
        assertEquals(List.of("settings:read"), claims.get("scopes", List.class));
        org.junit.jupiter.api.Assertions.assertNull(claims.get("roles"));
        assertEquals(NOW.plusSeconds(120), claims.getExpiration().toInstant());
    }

    // 고정 테스트 키를 Base64로 설정한 새 클라이언트 구성을 반환한다.
    private LanguageLearningClientProperties properties() {
        LanguageLearningClientProperties properties = new LanguageLearningClientProperties();
        properties.setUrl("http://localhost:8081");
        properties.getInternalJwt().setSecretBase64(Encoders.BASE64.encode(KEY));
        return properties;
    }
}
