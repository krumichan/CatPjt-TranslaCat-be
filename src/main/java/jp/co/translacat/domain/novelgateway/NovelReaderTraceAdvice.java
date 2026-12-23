package jp.co.translacat.domain.novelgateway;

import jp.co.translacat.infrastructure.novel.client.NovelGatewayTrace;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

import java.util.LinkedHashSet;
import java.util.Locale;

@RestControllerAdvice(
        assignableTypes = {NovelReaderController.class, NovelCatalogController.class, NovelReaderExceptionAdvice.class})
public class NovelReaderTraceAdvice implements ResponseBodyAdvice<Object> {
    @Override
    public boolean supports(MethodParameter type, Class<? extends HttpMessageConverter<?>> converter) {
        return type.getContainingClass() == NovelReaderController.class
                || type.getContainingClass() == NovelCatalogController.class
                || type.getContainingClass() == NovelReaderExceptionAdvice.class;
    }

    /**
     * 지원하는 소설 응답에 요청 추적 ID와 측정된 단계별 시간을 추가한다.
     * @param body 원래 응답 본문
     * @param request 추적 ID를 보유할 수 있는 HTTP 요청
     * @param response 공개 추적 헤더를 추가할 HTTP 응답
     * @return 직렬화 대상인 원래 본문. Servlet 요청이 아니면 추적 헤더를 추가하지 않는다.
     */
    @Override
    public Object beforeBodyWrite(Object body, MethodParameter type, MediaType contentType,
            Class<? extends HttpMessageConverter<?>> converter, ServerHttpRequest request,
            ServerHttpResponse response) {
        if (!(request instanceof ServletServerHttpRequest servletRequest)) {
            return body;
        }
        // 여러 단계가 기록한 동일 요청 추적값을 사용하고 이미 공개 중인 응답 헤더는 보존한다.
        var trace = NovelGatewayTrace.forRequest(servletRequest.getServletRequest());
        response.getHeaders().set(NovelGatewayTrace.HEADER, trace.id());
        var exposed = new LinkedHashSet<>(response.getHeaders().getAccessControlExposeHeaders());
        exposed.add(NovelGatewayTrace.HEADER);

        // 응답이 commit되기 전에 기록한다. 전체 BE 값은 body 직렬화/네트워크 송신 전까지의 시간이다.
        put(response, exposed, "X-Novel-Be-Duration-Ms", trace.elapsedMs());
        put(response, exposed, "X-Novel-Be-Auth-Dispatch-Ms", trace.authDispatchMs());
        put(response, exposed, "X-Novel-Upstream-Headers-Ms", trace.upstreamHeadersMs());
        put(response, exposed, "X-Novel-Upstream-Duration-Ms", trace.upstreamMs());
        put(response, exposed, "X-Novel-Be-Validation-Ms", trace.validationMs());

        // 모든 추적 헤더를 모은 뒤 CORS 공개 목록을 갱신해 브라우저가 추가된 값을 읽을 수 있게 한다.
        if (response instanceof ServletServerHttpResponse servletResponse) {
            // Spring의 addHeader 단계와 중복되지 않게 기존 CORS 값은 Servlet 응답에서 한 번만 교체한다.
            response.getHeaders().remove("Access-Control-Expose-Headers");
            servletResponse.getServletResponse().setHeader("Access-Control-Expose-Headers", String.join(", ", exposed));
        } else {
            response.getHeaders().setAccessControlExposeHeaders(exposed.stream().toList());
        }
        return body;
    }

    private void put(ServerHttpResponse response, LinkedHashSet<String> exposed, String name, Double value) {
        if (value != null) {
            response.getHeaders().set(name, String.format(Locale.ROOT, "%.3f", value));
            exposed.add(name);
        }
    }
}
