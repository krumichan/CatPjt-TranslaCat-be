package jp.co.translacat.infrastructure.chat.core;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.global.security.UserPrincipal;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;

@RestController
public class ChatCoreIdentityController {
    private static final int MAX_BODY_BYTES = 16 * 1024;
    private final UserRepository users;
    private final ObjectMapper mapper = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    public ChatCoreIdentityController(UserRepository users) {
        this.users = users;
    }

    /**
     * 인증된 CHAT 호출의 대상 계정을 Core 원본에서 조회해 현재 인증 가능 여부를 반환한다.
     * @param caller 내부 필터가 검증한 대상 사용자 주체
     * @param request 대상 이메일과 사용자 ID를 담은 JSON 요청
     * @return 계정의 현재 식별 정보, 또는 형식·주체·계정 불일치에 따른 400·403·404 응답
     */
    @PostMapping(value = "/internal/v1/chat/identity", consumes = "application/json", produces = "application/json")
    public ResponseEntity<?> identity(@AuthenticationPrincipal ChatCorePrincipal caller, HttpServletRequest request) {
        // 최대 크기를 읽으면서 제한하고 요청 사용자 ID와 서비스 토큰의 주체를 먼저 결합한다.
        JsonNode body;
        try {
            byte[] bytes = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES)
                return rejected(400);
            body = mapper.readTree(bytes);
        } catch (IOException ignored) {
            return rejected(400);
        }

        // 읽기에 성공한 뒤 필드의 타입과 범위를 검사해야 다음 단계에서 안전하게 값을 꺼낼 수 있다.
        if (caller == null
                || body == null
                || !body.isObject()
                || body.size() != 2
                || !body.path("subject").isTextual()
                || body.path("subject").textValue().isBlank()
                || body.path("subject").textValue().length() > 320
                || !body.path("tokenUserId").isIntegralNumber()
                || !body.path("tokenUserId").canConvertToLong()) {
            return rejected(400);
        }
        // DB를 조회하기 전에 요청의 사용자 ID를 토큰 주체와 결합한다.
        long userId = body.path("tokenUserId").longValue();
        if (userId <= 0 || userId != caller.userId())
            return rejected(403);

        // 계정 소유 저장소의 현재 ID/email/role만 조회한다. get-or-create, profile 생성, 계정 복제는 없다.
        String email = body.path("subject").textValue();
        var user = users.findByEmail(email);
        if (user.isEmpty() || user.get().getId() == null || user.get().getId() != userId
                || !email.equals(user.get().getEmail()) || user.get().getAuthority() == null) {
            return rejected(404);
        }
        var principal = new UserPrincipal(user.get());
        // 탈퇴 접수 직후부터 계정 원본의 현재 상태를 반영한다. 캐시된 사용자 JWT 서명만으로 허용하지 않는다.
        boolean canAuthenticate = principal.isEnabled() && principal.isAccountNonLocked()
                && principal.isAccountNonExpired() && principal.isCredentialsNonExpired();
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(new IdentityResponse(
                        userId, principal.getUsername(), user.get().getAuthority().value(), canAuthenticate));
    }

    // 호출자가 지정한 HTTP 상태에 동일한 공개 오류 코드와 캐시 금지 헤더를 적용한다.
    private static ResponseEntity<?> rejected(int status) {
        return ResponseEntity.status(status)
                .header("Cache-Control", "no-store")
                .body(Map.of("code", "CHAT_CORE_IDENTITY_REJECTED"));
    }

    public record IdentityResponse(long userId, String email, String role, boolean canAuthenticate) {}
}
