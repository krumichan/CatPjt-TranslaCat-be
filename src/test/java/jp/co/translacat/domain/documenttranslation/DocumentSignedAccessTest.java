package jp.co.translacat.domain.documenttranslation;

import io.jsonwebtoken.JwtException;
import jp.co.translacat.global.security.JWTService;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DocumentSignedAccessTest {

    /** 별도 문서 프로세스가 기존 발급 access의 계정·세션을 읽고 refresh는 거부한다. */
    @Test
    void preservesIssuerClaimsAndRejectsRefresh() {
        // 준비: 운영 비밀 없이 같은 토큰 발급 구현을 사용한다.
        var key = Base64.getEncoder().encodeToString(new byte[32]);
        var jwt = new JWTService(key, 60_000, 120_000);
        var session = UUID.randomUUID().toString();
        String email = "document-worker@example.invalid";

        // 실행: access는 JDBC 계정 확인에 필요한 값으로만 변환한다.
        var identity = jwt.verifySignedAccessIdentity(jwt.generateAccessToken(8L, email, session));

        // 검증: 세션이 잘못되었거나 다른 용도이면 별도 프로세스에서도 거부한다.
        assertEquals(new JWTService.VerifiedAccessIdentity(8L, email, session), identity);
        assertThrows(JwtException.class, () -> jwt.verifySignedAccessIdentity(jwt.generateRefreshToken(8L, email)));
        assertThrows(JwtException.class,
                () -> jwt.verifySignedAccessIdentity(jwt.generateAccessToken(8L, email, "invalid")));
    }
}
