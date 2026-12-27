package jp.co.translacat.domain.user.controller;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Core의 현재 관리자 권한을 다른 업무 서비스 없이 확인한다. */
@RestController
@PreAuthorize("hasRole('ADMIN')")
public class AdminAccessCheckController {
    /**
     * Core 보안 체인이 인증한 현재 관리자의 접근을 확인한다.
     *
     * @return 사용자 정보 없이 캐시할 수 없는 204 응답
     */
    @GetMapping("/api/v1/admin/access-check")
    public ResponseEntity<Void> check() {
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
}
