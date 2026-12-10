package jp.co.translacat.infrastructure.novel.client;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;

import javax.crypto.SecretKey;
import java.time.Clock;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.UUID;

public final class NovelGatewayTokenIssuer {
    private final SecretKey key;
    private final Clock clock;

    public NovelGatewayTokenIssuer(String secretBase64, Clock clock) {
        this.clock = clock;
        try {
            byte[] bytes = Base64.getDecoder().decode(secretBase64);
            if (bytes.length < 32 || bytes.length > 128)
                throw new IllegalArgumentException();
            key = Keys.hmacShaKeyFor(bytes);
        } catch (Exception ignored) {
            throw new IllegalStateException("Novel dedicated internal key is missing or invalid.");
        }
    }

    /**
     * 이미 검증된 관리자 계정의 소설 작업에만 사용할 단기 위임 토큰을 발급한다.
     * @param actorId 공개 Core 인증에서 확인한 관리자 ID
     * @return 내부 소설 서비스에 전달할 토큰
     * @throws NovelGatewayException 계정 ID가 양수가 아니면 404
     */
    public String issue(long actorId) {
        if (actorId < 1)
            throw new NovelGatewayException(404, "NOVEL_NOT_FOUND", false);

        // 유효한 계정 ID를 확인한 뒤 한 시각에서 발급·만료 값을 계산하고 소설 서비스 전용 키로 서명한다.
        var now = clock.instant();
        return Jwts.builder()
                .issuer("translacat-be")
                .audience()
                .add("translacat-novel")
                .and()
                .subject(Long.toString(actorId))
                .claim("service", "translacat-be")
                .claim("tokenUse", "novel-internal")
                .claim("roles", List.of("ADMIN"))
                .id(UUID.randomUUID().toString())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(60)))
                .signWith(key, Jwts.SIG.HS256)
                .compact();
    }
}
