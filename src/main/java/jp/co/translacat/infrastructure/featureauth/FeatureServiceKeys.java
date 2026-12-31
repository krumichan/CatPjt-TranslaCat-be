package jp.co.translacat.infrastructure.featureauth;

import org.springframework.beans.factory.annotation.Autowired;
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
    private final byte[] contentKey;

    // 기존 두 서비스만 등록하는 호출에서는 Content 권한을 부여하지 않는다.
    FeatureServiceKeys(boolean documentEnabled, String documentKey, boolean accountbookEnabled, String accountbookKey) {
        this(documentEnabled, documentKey, accountbookEnabled, accountbookKey, false, "", "");
    }

    /** 활성화한 서비스의 인증 키가 중복되거나 Content 삭제 경로의 전용 키가 빠지면 기동을 거부한다. */
    @Autowired
    FeatureServiceKeys(
            @Value("${translacat.feature-auth.document-enabled:false}") boolean documentEnabled,
            @Value("${translacat.feature-auth.document-api-key:}") String documentKey,
            @Value("${translacat.feature-auth.accountbook-enabled:false}") boolean accountbookEnabled,
            @Value("${translacat.feature-auth.accountbook-api-key:}") String accountbookKey,
            @Value("${translacat.feature-auth.content-enabled:false}") boolean contentEnabled,
            @Value("${translacat.feature-auth.content-api-key:}") String contentKey,
            @Value("${account.deletion.features.content.key:}") String cleanupKey) {
        this.documentKey = enabledKey(documentEnabled, documentKey);
        this.accountbookKey = enabledKey(accountbookEnabled, accountbookKey);
        this.contentKey = enabledKey(contentEnabled, contentKey);

        // 삭제 전용 키가 어떤 세션 조회 권한도 얻지 못하게 한다. 삭제 주소의 유효성은 설정 바인딩에서 확인한다.
        if (contentEnabled && !KEY_FORMAT.matcher(cleanupKey).matches()) {
            throw new IllegalArgumentException("Content cleanup key required");
        }
        if ((documentEnabled && isAccountbook(documentKey))
                || (contentEnabled && (isDocument(contentKey) || isAccountbook(contentKey)))
                || isDocument(cleanupKey) || isAccountbook(cleanupKey) || isContent(cleanupKey)) {
            throw new IllegalArgumentException("Feature service keys must be distinct");
        }
    }

    /** Content는 로그인한 소유자의 식별자만 확인할 수 있다. */
    boolean isContent(String callerKey) {
        return matches(callerKey, contentKey);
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
