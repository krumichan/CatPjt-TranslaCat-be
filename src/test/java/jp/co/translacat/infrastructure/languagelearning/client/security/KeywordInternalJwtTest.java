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

import static org.junit.jupiter.api.Assertions.*;

class KeywordInternalJwtTest {
    private static final Instant NOW = Instant.parse("2026-09-24T01:00:00Z");
    private static final byte[] KEY = new byte[32];

    // 합성 키와 고정 시각을 묶은 새 테스트 발급기를 반환한다.
    private LanguageLearningInternalJwtProvider provider() {
        var properties = new LanguageLearningClientProperties();
        properties.getInternalJwt().setSecretBase64(Encoders.BASE64.encode(KEY));
        return new LanguageLearningInternalJwtProvider(properties, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    // 합성 키·고정 시각과 발행자·수신자가 일치할 때 서명된 토큰의 클레임을 반환한다.
    private Claims claims(String token) {
        // 발급기와 검증기의 시간을 모두 고정한다. 실제 날짜가 바뀌어도 테스트가 만료되지 않는다.
        return Jwts.parser()
                .clock(() -> Date.from(NOW))
                .verifyWith(Keys.hmacShaKeyFor(KEY))
                .requireIssuer("translacat-be")
                .requireAudience("translacat-ll")
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    // 키워드 사용자 토큰이 인증 주체·권한·짧은 유효기간을 담고 학습 상태를 포함하지 않는지 확인한다.
    @Test
    void userTokenCarriesVerifiedIdentityWithoutCoreLearningState() {
        // 준비·실행: LL이 학습 사실을 조회하므로 BE는 인증 주체만 서명한다.
        Claims started = claims(provider().issueKeywordUserToken(123L));

        // 검증
        assertEquals("123", started.getSubject());
        assertEquals("ll-keywords", started.get("tokenUse"));
        assertEquals("translacat-be", started.get("service"));
        assertEquals(List.of("USER"), started.get("roles", List.class));
        assertNull(started.get("keywordLearningStarted"));
        assertEquals(NOW, started.getIssuedAt().toInstant());
        assertEquals(NOW.plusSeconds(120), started.getExpiration().toInstant());
    }

    // 키워드 관리자 토큰은 행위자 ID와 ADMIN 역할 및 키워드 목적을 쓰는지 확인한다.
    @Test
    void administratorTokenUsesActualActorAndDistinctKeywordPurpose() {
        Claims value = claims(provider().issueKeywordAdminToken(900L));

        // 서명을 검증한 뒤 관리자 ID와 역할, 키워드 토큰 목적을 동시에 확인한다.
        assertEquals("900", value.getSubject());
        assertEquals(List.of("ADMIN"), value.get("roles", List.class));
        assertEquals("ll-keywords", value.get("tokenUse"));
        assertNull(value.get("scopes"));
    }

    // 키워드 토큰 추가 후에도 일반 내부 토큰과 설정 서비스 토큰의 목적이 유지되는지 확인한다.
    @Test
    void originalSettingsTokenPurposesAreNotChanged() {
        assertEquals("ll-internal", claims(provider().issueUserToken(123L)).get("tokenUse"));
        assertEquals("ll-settings-service", claims(provider().issueSettingsServiceToken()).get("tokenUse"));
        assertNull(claims(provider().issueUserToken(123L)).get("keywordLearningStarted"));
    }

    // 누락·0·음수 사용자 및 관리자 ID로 토큰을 발급하려 하면 실패하는지 확인한다.
    @Test
    void invalidSubjectsAreRejectedBeforeSigning() {
        assertThrows(IllegalArgumentException.class, () -> provider().issueKeywordUserToken(0L));
        assertThrows(IllegalArgumentException.class, () -> provider().issueKeywordUserToken(null));
        assertThrows(IllegalArgumentException.class, () -> provider().issueKeywordAdminToken(-1L));
    }
}
