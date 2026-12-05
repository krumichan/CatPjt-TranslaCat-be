package jp.co.translacat.infrastructure.featureauth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.regex.Pattern;

/** Core 내부 사용자 조회의 호출 키를 소비 서비스마다 나누어 검증한다. */
@Component
class FeatureServiceKeys {
    private static final Pattern KEY_FORMAT = Pattern.compile("[A-Za-z0-9_-]{32,128}");
    private final byte[] documentKey;
    private final byte[] accountbookKey;

    FeatureServiceKeys(
            @Value("${translacat.feature-auth.document-enabled:false}") boolean documentEnabled,
            @Value("${translacat.feature-auth.document-api-key:}") String documentKey,
            @Value("${translacat.feature-auth.accountbook-enabled:false}") boolean accountbookEnabled,
            @Value("${translacat.feature-auth.accountbook-api-key:}") String accountbookKey) {
        this.documentKey = enabledKey(documentEnabled, documentKey);
        this.accountbookKey = enabledKey(accountbookEnabled, accountbookKey);
        if (this.documentKey != null && this.accountbookKey != null
                && MessageDigest.isEqual(this.documentKey, this.accountbookKey)) {
            throw new IllegalArgumentException("Feature service keys must be distinct");
        }
    }

    /** 문서의 세션 확인에 할당된 키인지 검증한다. */
    boolean isDocument(String callerKey) {
        return matches(callerKey, documentKey);
    }

    /** 가계부의 세션 확인과 내부 계정 조회에 할당된 키인지 검증한다. */
    boolean isAccountbook(String callerKey) {
        return matches(callerKey, accountbookKey);
    }

    // 미설정 기능의 키를 활성화하지 않으며 활성화된 키는 헤더에서 사용할 수 있는 형식을 요구한다.
    private static byte[] enabledKey(boolean enabled, String key) {
        if (!enabled) {
            return null;
        }
        if (!KEY_FORMAT.matcher(key).matches()) {
            throw new IllegalArgumentException("Feature service key must be 32-128 Base64url characters");
        }
        return key.getBytes(StandardCharsets.US_ASCII);
    }

    // 승인하는 방향의 키만 비교하고 실제 키 값을 오류나 로그에 노출하지 않는다.
    private static boolean matches(String callerKey, byte[] configured) {
        return configured != null && callerKey != null && KEY_FORMAT.matcher(callerKey).matches()
                && MessageDigest.isEqual(configured, callerKey.getBytes(StandardCharsets.US_ASCII));
    }
}
