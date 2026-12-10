package jp.co.translacat.infrastructure.languagelearning.client.security;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import jp.co.translacat.infrastructure.languagelearning.client.config.LanguageLearningClientProperties;

import javax.crypto.SecretKey;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.List;

public class LanguageLearningInternalJwtProvider {
    private static final long MIN_TTL_SECONDS = 15;
    private static final long MAX_TTL_SECONDS = 300;

    private final String issuer;
    private final String audience;
    private final String callerService;
    private final long ttlSeconds;
    private final SecretKey key;
    private final Clock clock;

    public LanguageLearningInternalJwtProvider(LanguageLearningClientProperties properties, Clock clock) {
        LanguageLearningClientProperties.InternalJwt jwt = properties.getInternalJwt();

        this.issuer = requireText(jwt.getIssuer(), "issuer");
        this.audience = requireText(jwt.getAudience(), "audience");
        this.callerService = requireText(jwt.getCallerService(), "caller-service");
        this.ttlSeconds = jwt.getTtlSeconds();
        this.clock = clock;

        if (ttlSeconds < MIN_TTL_SECONDS || ttlSeconds > MAX_TTL_SECONDS) {
            throw new IllegalArgumentException("내부 JWT TTL은 15~300초 범위여야 합니다.");
        }

        byte[] decoded = decodeKey(jwt.getSecretBase64());
        if (decoded.length < 32 || decoded.length > 128) {
            throw new IllegalArgumentException("내부 JWT 키는 Base64 디코딩 후 32~128바이트여야 합니다.");
        }
        this.key = Keys.hmacShaKeyFor(decoded);
    }

    /**
     * 외부 Listening 정책 조회를 Ktor Settings에 전달하는 서비스 전용 토큰이다.
     */
    public String issueSettingsServiceToken() {
        // 발급 시간과 만료 시간은 같은 시계 값을 기준으로 계산하고 Settings 읽기 범위만 부여한다.
        Instant now = clock.instant();
        return Jwts.builder()
                .issuer(issuer)
                .audience()
                .add(audience)
                .and()
                .subject(callerService)
                .claim("service", callerService)
                .claim("tokenUse", "ll-settings-service")
                .claim("scopes", List.of("settings:read"))
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(ttlSeconds)))
                .signWith(key, Jwts.SIG.HS256)
                .compact();
    }

    /** 계획 capability의 소유자 검증은 LL이 하며 서비스 토큰에 임의 userId를 넣지 않는다. */
    public String issueWebAiServiceToken() {
        // 호출 서비스에만 권한을 부여한다. 실제 소유자는 LL이 계획 토큰으로 확인하므로 사용자 ID를 싣지 않는다.
        Instant now = clock.instant();
        return Jwts.builder()
                .issuer(issuer)
                .audience()
                .add(audience)
                .and()
                .subject(callerService)
                .claim("service", callerService)
                .claim("tokenUse", "ll-web-ai-service")
                .claim("scopes", List.of("web-ai:external"))
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(ttlSeconds)))
                .signWith(key, Jwts.SIG.HS256)
                .compact();
    }

    /**
     * 인증된 주체만 전달한다. 키워드 적용 시점에 필요한 학습 사실은 LL이 조회한다.
     */
    public String issueKeywordUserToken(Long userId) {
        return issueKeywordToken(userId, false);
    }

    public String issueKeywordAdminToken(Long adminUserId) {
        return issueKeywordToken(adminUserId, true);
    }

    // 이미 인증된 양수 사용자 ID로 키워드 전용 토큰을 서명한다. 관리자 여부는 호출자가 확인한 권한을 받는다.
    private String issueKeywordToken(Long userId, boolean admin) {
        if (userId == null || userId <= 0)
            throw new IllegalArgumentException("내부 JWT userId는 양수여야 합니다.");
        // 유효한 사용자 ID를 확인한 뒤 키워드용 목적과 역할을 넣고 짧은 유효기간을 설정한다.
        Instant now = clock.instant();
        return Jwts.builder()
                .issuer(issuer)
                .audience()
                .add(audience)
                .and()
                .subject(userId.toString())
                .claim("service", callerService)
                .claim("tokenUse", "ll-keywords")
                .claim("roles", List.of(admin ? "ADMIN" : "USER"))
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(ttlSeconds)))
                .signWith(key, Jwts.SIG.HS256)
                .compact();
    }

    public String issueUserToken(Long userId) {
        return issue(userId, false);
    }

    public String issueAdminToken(Long userId) {
        return issue(userId, true);
    }

    // 이미 인증된 사용자 또는 관리자의 일반 LL 내부 토큰을 반환한다. 사용자 ID가 양수가 아니면 발급하지 않는다.
    private String issue(Long userId, boolean administrator) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("내부 JWT userId는 양수여야 합니다.");
        }

        // 주체와 역할을 확정한 뒤 같은 시각을 발급·만료의 기준으로 사용해 토큰에 서명한다.
        Instant now = clock.instant();
        return Jwts.builder()
                .issuer(issuer)
                .audience()
                .add(audience)
                .and()
                .subject(userId.toString())
                .claim("service", callerService)
                .claim("tokenUse", "ll-internal")
                .claim("roles", List.of(administrator ? "ADMIN" : "USER"))
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(ttlSeconds)))
                .signWith(key, Jwts.SIG.HS256)
                .compact();
    }

    private byte[] decodeKey(String secretBase64) {
        if (secretBase64 == null || secretBase64.isBlank()) {
            throw new IllegalArgumentException("내부 JWT Base64 비밀키 설정이 필요합니다.");
        }
        try {
            return Decoders.BASE64.decode(secretBase64);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("내부 JWT 비밀키는 유효한 Base64여야 합니다.", e);
        }
    }

    private String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("내부 JWT " + name + " 설정이 필요합니다.");
        }
        return value;
    }
}
