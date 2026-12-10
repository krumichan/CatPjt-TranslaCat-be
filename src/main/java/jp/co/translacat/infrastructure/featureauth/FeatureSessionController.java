package jp.co.translacat.infrastructure.featureauth;

import jp.co.translacat.global.security.UserPrincipal;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** 분리 서비스가 Core 계정 DB나 JWT 서명 키 없이 현재 로그인 사용자를 확인하게 한다. */
@RestController
public class FeatureSessionController {
    private final FeatureServiceKeys keys;

    /**
     * 서비스별 내부 호출 자격 확인을 세션 조회에 연결한다.
     *
     * @param keys Core로 들어오는 방향에 배정된 검증 키
     */
    FeatureSessionController(FeatureServiceKeys keys) {
        this.keys = keys;
    }

    /**
     * Core의 JWT 필터가 검증한 계정 ID를 내부 호출자에게 반환한다. 사용자 본문을 읽거나 세션을 갱신하지 않는다.
     *
     * @param principal 기존 access JWT와 유효한 계정·세션을 확인한 Spring Security 인증 주체
     * @param callerKey 호출 서비스에 배정한 요청 방향 키
     * @return 인증이 모두 충족되면 200과 signed 64-bit 사용자 ID, 사용자 인증 실패는 401, 서비스 인증 실패는 403
     */
    @GetMapping("/internal/v1/auth/session")
    public ResponseEntity<?> resolve(
            @AuthenticationPrincipal UserPrincipal principal,
            @RequestHeader(value = "X-API-KEY", required = false) String callerKey) {
        // 사용자가 인증된 뒤에만 서비스별 분기로 들어간다. 모든 응답은 요청의 권한 판정에만 쓰도록 캐시를 막는다.
        if (principal == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).cacheControl(CacheControl.noStore()).build();
        }

        // 등록된 서비스 키에 맞춰 반환 필드를 결정한다. 문서는 소유자 ID만 받고, 가계부 권한은 인증 주체로부터 계산한다.
        if (keys.isDocument(callerKey)) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new SessionIdentity(principal.getId()));
        }
        if (keys.isAccountbook(callerKey)) {
            String role = principal.getAuthorities().stream()
                    .anyMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority())) ? "ROLE_ADMIN" : "ROLE_USER";
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(new AccountbookSessionIdentity(principal.getId(), role));
        }

        return ResponseEntity.status(HttpStatus.FORBIDDEN).cacheControl(CacheControl.noStore()).build();
    }

    /** 현재 사용자 ID만 포함하는 내부 조회 응답이다. */
    public record SessionIdentity(long userId) {}

    /** 가계부에서 현재 권한을 정책 검사에 적용하도록 ID와 Core 역할만 전달한다. */
    public record AccountbookSessionIdentity(long userId, String authority) {}
}
