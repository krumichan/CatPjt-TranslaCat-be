package jp.co.translacat.infrastructure.chat.gateway;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

import javax.crypto.SecretKey;
import java.time.Clock;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Set;

public final class ChatGatewayTokenIssuer {
    private final ChatGatewayProperties properties;
    private final Clock clock;
    private final SecretKey key;

    public ChatGatewayTokenIssuer(ChatGatewayProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;

        // BE→CHAT 키는 사용자 JWT와 CHAT→BE 키와 별도로 주입한다. 값이나 토큰을 로그에 남기지 않는다.
        try {
            if (blank(properties.getEnvironment()) || blank(properties.getIssuer()) || blank(properties.getAudience())
                    || blank(properties.getService()) || properties.getTokenLifetimeSeconds() < 1
                    || properties.getTokenLifetimeSeconds() > 120)
                throw new IllegalArgumentException();
            byte[] decoded = Base64.getDecoder().decode(properties.getSecretBase64());
            if (decoded.length < 32 || decoded.length > 128)
                throw new IllegalArgumentException();
            this.key = Keys.hmacShaKeyFor(decoded);
        } catch (Exception ignored) {
            throw new IllegalStateException("Chat gateway service authentication settings are invalid or missing.");
        }
    }

    /**
     * 인증된 사용자와 한 가지 CHAT 작업 권한을 결합한 단기 서버 토큰을 발급한다.
     * @param userId 요청을 수행하는 현재 계정의 양의 ID
     * @param scope 호출자가 요청 경로에 따라 선택한 CHAT 권한
     * @return 게이트웨이가 상류 서비스 요청에만 사용하는 서명된 토큰
     * @throws IllegalArgumentException 사용자 ID나 권한이 계약에 맞지 않을 때
     */
    public String issue(long userId, String scope) {
        if (userId <= 0 || !Set.of("chat:http", "chat:realtime", "chat:admin").contains(scope)) {
            throw new IllegalArgumentException("Invalid Chat gateway subject or scope.");
        }
        // 주체와 권한을 검증한 후 한 시각을 기준으로 발급·만료 시간을 계산한다.
        var now = clock.instant();
        return Jwts.builder()
                .issuer(properties.getIssuer())
                .audience()
                .add(properties.getAudience())
                .and()
                .subject(Long.toString(userId))
                .claim("service", properties.getService())
                .claim("tokenUse", "chat-ingress")
                .claim("environment", properties.getEnvironment())
                .claim("scopes", List.of(scope))
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(properties.getTokenLifetimeSeconds())))
                .signWith(key, Jwts.SIG.HS256)
                .compact();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
