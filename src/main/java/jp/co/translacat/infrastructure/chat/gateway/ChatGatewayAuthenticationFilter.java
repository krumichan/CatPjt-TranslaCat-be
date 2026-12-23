package jp.co.translacat.infrastructure.chat.gateway;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Collections;

final class ChatGatewayAuthenticationFilter extends OncePerRequestFilter {
    private final ChatGatewayUserAuthenticator authenticator;

    ChatGatewayAuthenticationFilter(ChatGatewayUserAuthenticator authenticator) {
        this.authenticator = authenticator;
    }

    /**
     * CHAT HTTP 요청에만 현재 계정의 인증을 적용한다. 유효한 요청만 다음 필터에 전달한다.
     * @throws ServletException 후속 필터의 서블릿 처리 오류
     * @throws IOException 후속 필터의 입출력 오류
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!ChatGatewayTarget.isChatHttpPath(request.getServletPath())) {
            chain.doFilter(request, response);
            return;
        }

        // 브라우저가 서버 전용 credential을 제출할 수 없다. caller ID/role 헤더도 신뢰하지 않는다.
        var authorization = Collections.list(request.getHeaders("Authorization"));
        var current = authorization.size() == 1 && request.getHeader("X-Chat-Service-Authorization") == null
                ? authenticator.authenticate(authorization.get(0))
                : null;
        if (current == null) {
            response.setStatus(401);
            response.setHeader("Cache-Control", "no-store");
            return;
        }

        // 권한 검사에 현재 계정을 전달하고, 처리가 끝난 뒤 다른 요청이 같은 인증을 읽지 않게 비운다.
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(current, null, current.getAuthorities()));
        SecurityContextHolder.setContext(context);
        try {
            chain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
