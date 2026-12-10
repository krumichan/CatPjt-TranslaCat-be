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

    /** 기능이 활성화된 서비스의 호출 키만 검증에 등록한다. 활성 키 형식이 잘못됐거나 키가 같으면 초기화에 실패한다. */
    FeatureServiceKeys(
            @Value("${translacat.feature-auth.document-enabled:false}") boolean documentEnabled,
            @Value("${translacat.feature-auth.document-api-key:}") String documentKey,
            @Value("${translacat.feature-auth.accountbook-enabled:false}") boolean accountbookEnabled,
            @Value("${translacat.feature-auth.accountbook-api-key:}") String accountbookKey) {
        this.documentKey = enabledKey(documentEnabled, documentKey);
        this.accountbookKey = enabledKey(accountbookEnabled, accountbookKey);

        // 유효한 활성 키끼리 중복을 확인해 같은 키로 두 서비스의 조회 범위를 얻지 못하게 한다.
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

    // 비활성 서비스면 키를 보관하지 않는다. 활성 서비스는 형식을 검사한 뒤 비교에 사용할 ASCII 바이트를 반환한다.
    private static byte[] enabledKey(boolean enabled, String key) {
        if (!enabled) {
            return null;
        }

        // 활성화 여부를 먼저 판단해 해당 서비스의 설정만 검증한다.
        if (!KEY_FORMAT.matcher(key).matches()) {
            throw new IllegalArgumentException("Feature service key must be 32-128 Base64url characters");
        }
        return key.getBytes(StandardCharsets.US_ASCII);
    }

    // 승인하는 방향의 키만 비교하고 실제 키 값을 오류나 로그에 노출하지 않는다.
    private static boolean matches(String callerKey, byte[] configured) {
        return configured != null
                && callerKey != null
                && KEY_FORMAT.matcher(callerKey).matches()
                && MessageDigest.isEqual(configured, callerKey.getBytes(StandardCharsets.US_ASCII));
    }
}
