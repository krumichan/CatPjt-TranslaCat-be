package jp.co.translacat.infrastructure.featureauth;

import jp.co.translacat.global.security.UserPrincipal;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.regex.Pattern;

/** 웹툰 공개 입구의 인증 하위 요청에 현재 Core 계정 ID를 전달한다. */
@RestController
@ConditionalOnProperty(prefix = "translacat.feature-auth", name = "webtoon-enabled", havingValue = "true")
public class WebtoonEdgeSessionController {
    private static final Pattern KEY_FORMAT = Pattern.compile("[A-Za-z0-9_-]{32,128}");
    private final byte[] key;

    /**
     * 공개 입구가 Core에만 보내는 별도 인증 방향 키를 설정한다.
     *
     * @param key 32~128자 Base64url 문자로 구성된 입구 전용 키
     * @throws IllegalArgumentException 설정이 없거나 헤더 형식에 맞지 않을 때
     */
    public WebtoonEdgeSessionController(@Value("${translacat.feature-auth.webtoon-api-key}") String key) {
        if (key == null || !KEY_FORMAT.matcher(key).matches()) {
            throw new IllegalArgumentException("Invalid webtoon edge session key");
        }
        this.key = key.getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * 기존 JWT 필터가 확인한 access token과 입구 키가 모두 유효하면 204와 소유자 헤더를 돌려준다.
     * 공개 요청의 소유자 헤더는 사용하지 않으며 계정 상태를 변경하지 않는다.
     *
     * @param principal 요청의 현재 Core 인증 주체
     * @param edgeKey 공개 입구가 Core에 주입한 호출 키
     * @return 인증 실패 401, 입구 자격 불일치 403, 또는 `X-Webtoon-Principal`을 포함한 204
     */
    @GetMapping("/internal/v1/webtoon/edge-session")
    public ResponseEntity<Void> authorize(
            @AuthenticationPrincipal UserPrincipal principal,
            @RequestHeader(name = "X-API-KEY", required = false) String edgeKey) {
        // 전달할 소유자 ID는 Core 인증에서만 얻는다. 계정이 사용할 수 없는 상태면 입구 키 검사 전 401을 반환한다.
        if (principal == null
                || principal.getId() == null
                || principal.getId() <= 0
                || !principal.isEnabled()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).cacheControl(CacheControl.noStore()).build();
        }

        // 입구 키 형식을 먼저 확인한 뒤 설정값과 비교한다. 두 인증 모두 통과한 응답에서만 소유자 헤더를 보낸다.
        if (edgeKey == null || !KEY_FORMAT.matcher(edgeKey).matches()
                || !MessageDigest.isEqual(key, edgeKey.getBytes(StandardCharsets.US_ASCII))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore()).build();
        }

        // signed 64-bit ID를 정밀도 손실 없이 다음 HTTP 홉에 전달한다.
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore())
                .header("X-Webtoon-Principal", principal.getId().toString()).build();
    }
}
