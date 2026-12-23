package jp.co.translacat.domain.user.auth.account;

import jp.co.translacat.domain.user.auth.AuthException;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

final class AccountProofTokens {
    private static final SecureRandom RANDOM = new SecureRandom();

    private AccountProofTokens() {
    }

    // 호출자에게 한 번 전달할 증명 원문을 생성해 URL 안전 Base64로 반환한다. 저장할 때는 hash로 지문을 얻는다.
    static String issue() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    // 증명 원문의 입력 범위를 검증하고 저장·조회에 쓸 SHA-256 16진 문자열을 반환한다.
    static String hash(String token) {
        if (token == null || token.isBlank() || token.length() > 512) {
            throw new AuthException(
                    HttpStatus.BAD_REQUEST, "INVALID_AUTH_PROOF", "인증 확인 정보가 올바르지 않습니다.");
        }

        // 입력 검사를 통과한 원문만 해시하고 SHA-256 미지원은 런타임 설정 문제로 전파한다.
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }
}
