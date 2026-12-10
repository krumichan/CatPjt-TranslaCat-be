package jp.co.translacat.domain.user.pushinstallation;

import io.jsonwebtoken.JwtException;
import jakarta.servlet.http.HttpServletRequest;
import jp.co.translacat.global.security.JWTService;
import jp.co.translacat.global.security.UserPrincipal;
import jp.co.translacat.global.utils.ResponseUtil;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;
import java.util.Set;

@RestController
@RequestMapping("/api/v1/users/me/push-installations")
public class PushInstallationController {
    private final PushInstallationService service;
    private final JWTService jwt;

    public PushInstallationController(PushInstallationService service, JWTService jwt) {
        this.service = service;
        this.jwt = jwt;
    }

    /**
     * 현재 로그인 세션에 설치를 등록하고 기기에서 다음 요청에 사용할 서버 상태를 반환한다.
     * @param principal 인증 필터가 확인한 사용자
     * @param installationId 등록할 설치 UUID
     * @param request Bearer와 엄격한 푸시 등록 JSON을 담은 요청
     * @return 캐시를 금지한 현재 설치 상태
     */
    @PutMapping("/{installationId}")
    public ResponseEntity<?> put(@AuthenticationPrincipal UserPrincipal principal, @PathVariable String installationId,
            HttpServletRequest request) {
        var actor = actor(principal, request);

        // 인증과 세션 확인 뒤에만 제한된 JSON을 읽어 계정 정보는 서버가 확인한 값을 쓴다.
        var body = PushInstallationValidation.body(request,
                Set.of("provider", "expoPushToken", "platform", "appEnvironment", "projectId", "installationProof",
                        "generation"));
        var input = new PushInstallationDtos.Put(PushInstallationValidation.text(body, "provider"),
                PushInstallationValidation.text(body, "expoPushToken"),
                PushInstallationValidation.text(body, "platform"),
                PushInstallationValidation.text(body, "appEnvironment"),
                PushInstallationValidation.text(body, "projectId"),
                PushInstallationValidation.text(body, "installationProof"),
                PushInstallationValidation.number(body, "generation"));
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(ResponseUtil.ok(service.put(actor, installationId, input)));
    }

    /**
     * 현재 세션의 설치 증명과 변경 세대를 확인하고 푸시 토큰을 해제한다.
     * @param principal 인증 필터가 확인한 사용자
     * @param installationId 해제할 설치 UUID
     * @param request 해제 증명과 순번을 담은 요청
     * @return 해제에 성공하면 캐시하지 않는 204 응답
     */
    @DeleteMapping("/{installationId}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal UserPrincipal principal,
            @PathVariable String installationId, HttpServletRequest request) {
        var actor = actor(principal, request);

        // 인증된 세션에서 받은 해제 입력만 읽어 설치 소유권과 변경 세대 확인을 서비스에 맡긴다.
        var body = PushInstallationValidation.body(request, Set.of("installationProof", "generation"));
        service.delete(actor, installationId,
                new PushInstallationDtos.Delete(PushInstallationValidation.text(body, "installationProof"),
                        PushInstallationValidation.number(body, "generation")));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    // 한 개의 Bearer에서 확인한 사용자 ID가 principal과 같고 세션 UUID가 있는 경우에만 설치 변경 주체를 반환한다.
    private PushInstallationDtos.Actor actor(UserPrincipal principal, HttpServletRequest request) {
        var headers = Collections.list(request.getHeaders("Authorization"));
        if (principal == null
                || principal.getId() == null
                || headers.size() != 1
                || !headers.getFirst().startsWith("Bearer ")
                || headers.getFirst().length() > 8199) {
            throw PushInstallationException.unauthorized();
        }
        try {
            String token = headers.getFirst().substring(7);
            Long id = jwt.getAccessId(token);
            String sid = jwt.getSessionId(token);
            if (!principal.getId().equals(id) || !PushInstallationValidation.isUuid(sid))
                throw PushInstallationException.unauthorized();
            return new PushInstallationDtos.Actor(id, sid);
        } catch (JwtException | IllegalArgumentException ignored) {
            throw PushInstallationException.unauthorized();
        }
    }
}
