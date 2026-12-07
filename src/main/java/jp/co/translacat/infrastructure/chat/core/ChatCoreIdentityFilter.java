package jp.co.translacat.infrastructure.chat.core;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Collections;
import java.util.List;

final class ChatCoreIdentityFilter extends OncePerRequestFilter {
    private final ChatCoreIdentityTokenVerifier verifier;

    ChatCoreIdentityFilter(ChatCoreIdentityTokenVerifier verifier) {
        this.verifier = verifier;
    }

    /**
     * 내부 CHAT 요청의 경로에 맞는 서비스 토큰을 검증하고 해당 요청 동안만 인증 주체를 설치한다.
     * @throws ServletException 후속 필터의 서블릿 처리 오류
     * @throws IOException 거부 응답이나 후속 필터의 입출력 오류
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // 내부 서비스 토큰 한 개만 받는다. 외부의 X-User-Id/X-Role은 인증 자료가 아니다.
        var headers = Collections.list(request.getHeaders("Authorization"));
        String scope = serviceScope(request);
        Object principal = null;
        if (headers.size() == 1 && headers.get(0).startsWith("Bearer ")) {
            String token = headers.get(0).substring(7);
            principal = scope == null ? verifier.verify(token) : verifier.verifyService(token, scope);
        }

        // 인증 실패를 여기서 종결해 컨트롤러나 다음 인증 처리로 전달되지 않게 한다.
        if (principal == null) {
            response.setStatus(401);
            response.setHeader("Cache-Control", "no-store");
            response.setContentType("application/json");
            response.getWriter().write("{\"code\":\"CHAT_CORE_AUTH_REQUIRED\"}");
            return;
        }

        // 권한 검사는 아래 체인에서 수행한다. 처리가 끝나면 스레드에 인증 정보가 남지 않도록 정리한다.
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(
                principal, null, List.of(new SimpleGrantedAuthority(scope == null ? "chat:identity:read" : scope))));
        SecurityContextHolder.setContext(context);
        try {
            chain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    // 등록된 서비스 메서드·경로의 권한을 반환한다. null이면 필터에서 계정 조회용 주체를 검사한다.
    private static String serviceScope(HttpServletRequest request) {
        // method와 경로마다 단일 scope를 요구한다. identity token을 worker 호출에 재사용할 수 없다.
        return switch (request.getMethod() + " " + request.getServletPath()) {
            case "POST /internal/v1/chat/accounts/lookup" -> "chat:accounts:read";
            case "POST /internal/v1/chat/relations/query" -> "chat:relations:read";
            case "POST /internal/v1/chat/push-targets/query" -> "chat:push-targets:read";
            case "POST /internal/v1/chat/push-installations/invalidate" -> "chat:push-installations:invalidate";
            case "POST /internal/v1/chat/storage/urls" -> "chat:storage:read";
            case "PUT /internal/v1/chat/storage/objects" -> "chat:storage:write";
            case "DELETE /internal/v1/chat/storage/objects" -> "chat:storage:delete";
            default -> null;
        };
    }
}
