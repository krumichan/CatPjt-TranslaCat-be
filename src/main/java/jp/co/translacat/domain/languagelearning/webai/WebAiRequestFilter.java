package jp.co.translacat.domain.languagelearning.webai;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.security.SecurityProperties;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Set;

@Component
@Order(SecurityProperties.DEFAULT_FILTER_ORDER + 1)
public class WebAiRequestFilter extends OncePerRequestFilter {
    static final int BODY_LIMIT = 2 * 1024 * 1024;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/v1/language-learning/web-ai/");
    }

    /**
     * Web AI 응답에 캐시 금지 헤더를 추가한다. 쓰기 요청의 본문이 2 MiB를 넘으면 413으로 종료한다.
     * 한도 이내에서 읽은 요청 본문은 동기 MVC 소비자가 다시 읽도록 감싸서 체인에 전달한다.
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        // 본문 검사로 일찍 종료하더라도 캐시 금지 정책을 적용하도록 헤더를 먼저 설정한다.
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Pragma", "no-cache");
        if (!Set.of("POST", "PUT", "PATCH").contains(request.getMethod())) {
            chain.doFilter(request, response);
            return;
        }

        // Content-Length가 없는 요청도 MVC 파싱 전에 제한하며 계획의 문제 수에는 상한을 두지 않는다.
        byte[] body = request.getInputStream().readNBytes(BODY_LIMIT + 1);
        if (body.length > BODY_LIMIT) {
            response.setStatus(413);
            response.setContentType("application/json");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write("{\"resultCode\":413,\"message\":\"Web AI 요청 본문이 너무 큽니다.\","
                    + "\"body\":{\"errorCode\":\"WEB_AI_REQUEST_TOO_LARGE\"}}");
            return;
        }

        // 크기 검사에서 원본 스트림을 소비했으므로 MVC에는 검사한 바이트로 다시 읽을 수 있는 요청을 넘긴다.
        chain.doFilter(new HttpServletRequestWrapper(request) {
            // 호출마다 검사한 본문을 처음부터 읽는 동기 스트림을 반환한다. 비동기 리스너는 지원하지 않는다.
            @Override
            public ServletInputStream getInputStream() {
                ByteArrayInputStream input = new ByteArrayInputStream(body);
                return new ServletInputStream() {
                    @Override
                    public int read() {
                        return input.read();
                    }

                    @Override
                    public boolean isFinished() {
                        return input.available() == 0;
                    }

                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setReadListener(ReadListener listener) {
                        throw new UnsupportedOperationException("Asynchronous request bodies are not supported.");
                    }
                };
            }

            @Override
            public BufferedReader getReader() {
                return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
            }
        }, response);
    }
}
