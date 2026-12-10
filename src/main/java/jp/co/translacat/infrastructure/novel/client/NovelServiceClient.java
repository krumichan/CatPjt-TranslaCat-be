package jp.co.translacat.infrastructure.novel.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 검증된 Core 관리자 주체를 소설 전용 JWT로 위임하고 크기가 제한된 JSON 응답을 돌려준다. */
@Component
@ConditionalOnProperty(prefix = "novel.gateway", name = "native-enabled", havingValue = "true")
public class NovelServiceClient {
    private final NovelGatewayProperties properties;
    private final ObjectMapper mapper;
    private final HttpClient client;
    private final URI base;
    private final NovelGatewayTokenIssuer issuer;

    /** 별도 origin과 서명 키가 필요하며 활성 전환의 경우 탈퇴 방향 설정도 검증한다. */
    public NovelServiceClient(NovelGatewayProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
        client = HttpClient.newBuilder()
                         .followRedirects(HttpClient.Redirect.NEVER)
                         .connectTimeout(Duration.ofSeconds(3))
                         .build();
        // 이 별도 client를 명시적으로 만드는 경우 목적지와 인증키를 반드시 검증한다.
        base = validateBase(properties.getBaseUrl());
        if (properties.isNativeEnabled()) {
            properties.deletionOrigin();
        }
        if (properties.getTimeoutSeconds() < 1 || properties.getTimeoutSeconds() > 90) {
            throw new IllegalStateException("Invalid Novel gateway timeout.");
        }
        issuer = new NovelGatewayTokenIssuer(properties.getSecretBase64(), Clock.systemUTC());
    }

    /** 인증된 주체의 내부 객체를 조회한다. 오류는 공개 어댑터에서 매핑할 코드로 반환한다. */
    public JsonNode get(long actor, String path) {
        return get(actor, path, Map.of());
    }

    /** 검증된 내부 경로와 공개 어댑터가 정한 쿼리 필드만 전송한다. */
    public JsonNode get(long actor, String path, Map<String, String> query) {
        return exchange(actor, "GET", path, query, null, 8192);
    }

    /** 상태 변경 요청을 한 번 전송한다. 재전송 결정은 기존 작업 키를 가진 호출자가 담당한다. */
    public JsonNode post(long actor, String path, Object body) {
        return exchange(actor, "POST", path, Map.of(), body, 8192);
    }

    /** 관리자 준비 도구의 기존 음성 업로드 한도를 유지하고 본문은 한 번만 전달한다. */
    public JsonNode putPreparedAudio(long actor, String path, Object body) {
        return exchange(actor, "PUT", path, Map.of(), body, 6_750_000);
    }

    /** 현재 원문 revision의 준비 상태를 확정하도록 요청한다. */
    public void publishPreparedAudio(long actor, String path, Map<String, String> query) {
        exchange(actor, "PUT", path, query, null, 0);
    }

    /** 공개 카탈로그 DTO를 원문 카드 없이 전송한다. */
    public JsonNode postCatalog(long actor, String path, Object body) {
        if (!path.matches("/internal/v1/novel/catalog/(syosyetu|kakuyomu)/snapshots")) {
            throw new NovelGatewayException(400, "NOVEL_REQUEST_INVALID", false);
        }
        return exchange(actor, "POST", path, Map.of(), body, 16384);
    }

    // 지정 origin·경로·쿼리를 먼저 결정한 뒤 사용자 세션 대신 actor 전용 JWT를 발급한다.
    private JsonNode exchange(long actor, String method, String path, Map<String, String> query,
            Object body, int bodyLimit) {
        var trace = NovelGatewayTrace.current();
        trace.requireValid();
        trace.markDispatch();
        if (!path.matches("/internal/v1/novel/[A-Za-z0-9/_-]{1,512}")) {
            throw new NovelGatewayException(400, "NOVEL_REQUEST_INVALID", false);
        }
        try {
            byte[] payload = body == null ? new byte[0] : mapper.writeValueAsBytes(body);
            if (payload.length > bodyLimit)
                throw new NovelGatewayException(413, "NOVEL_REQUEST_TOO_LARGE", false);
            var address = UriComponentsBuilder.fromUri(base.resolve(path));
            query.forEach(address::queryParam);
            var request = HttpRequest.newBuilder(address.build().encode().toUri())
                                  .timeout(Duration.ofSeconds(properties.getTimeoutSeconds()))
                                  .header("Authorization", "Bearer " + issuer.issue(actor))
                                  .header("Content-Type", "application/json")
                                  .header("X-Request-ID", trace.id())
                                  .header(NovelGatewayTrace.HEADER, trace.id())
                                  .method(method,
                                          payload.length == 0 ? HttpRequest.BodyPublishers.noBody()
                                                              : HttpRequest.BodyPublishers.ofByteArray(payload))
                                  .build();

            // 중계 계층은 재시도하지 않는다. headers 이후 본문 대기도 같은 전체 deadline에 포함한다.
            long upstreamStarted = System.nanoTime();
            var pending = client.sendAsync(request, ignored -> {
                trace.markUpstreamHeaders(upstreamStarted);
                return new NovelGatewayBodySubscriber();
            });
            try {
                var response = pending.get(properties.getTimeoutSeconds(), TimeUnit.SECONDS);
                trace.markUpstreamComplete(upstreamStarted);
                long validationStarted = System.nanoTime();
                try {
                    return validateResponse(response, "PUT".equals(method) && path.endsWith("/publication"));
                } finally {
                    trace.markValidation(validationStarted);
                }
            } finally {
                trace.markUpstreamIncomplete(upstreamStarted);
                if (!pending.isDone())
                    pending.cancel(true);
            }
        } catch (NovelGatewayException failure) {
            throw failure;
        } catch (TimeoutException failure) {
            throw new NovelGatewayException(504, "NOVEL_GATEWAY_TIMEOUT", true);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new NovelGatewayException(502, "NOVEL_GATEWAY_INTERRUPTED", true);
        } catch (Exception failure) {
            // 원문·키·upstream 본문/예외는 공개 오류나 로그로 전달하지 않는다.
            throw new NovelGatewayException(502, "NOVEL_GATEWAY_UNAVAILABLE", true);
        }
    }

    // 공개 확정만 내부 API의 true 응답을 허용한다. 다른 응답은 기존 객체 계약을 지킨다.
    private JsonNode validateResponse(java.net.http.HttpResponse<byte[]> response, boolean publication)
            throws java.io.IOException {
        // 상태·본문 검증을 실제 HTTP 대기와 구분한다. 기존 오류/재시도 정책은 유지한다.
        int status = response.statusCode();
        if (status == 401 || status == 403) {
            throw new NovelGatewayException(502, "NOVEL_INTERNAL_AUTH_FAILED", false);
        }
        if (status >= 300 && status < 400) {
            throw new NovelGatewayException(502, "NOVEL_REDIRECT_REJECTED", false);
        }
        JsonNode decoded = mapper.readTree(response.body());
        if (publication && status >= 200 && status < 300 && decoded != null) {
            if (decoded.isBoolean() && decoded.booleanValue()) {
                return decoded;
            }
            throw new NovelGatewayException(502, "NOVEL_RESPONSE_INVALID", false);
        }
        if (decoded == null || !decoded.isObject()) {
            throw new NovelGatewayException(502, "NOVEL_RESPONSE_INVALID", false);
        }
        if (status < 200 || status >= 300) {
            JsonNode error = decoded.has("detail") ? decoded.get("detail") : decoded;
            String code = error.path("code").asText("");
            if (!code.matches("[A-Z][A-Z0-9_]{1,79}"))
                code = "NOVEL_UPSTREAM_ERROR";
            int safeStatus = java.util.Set.of(400, 404, 409, 413, 422, 429, 503, 504).contains(status) ? status : 502;
            throw new NovelGatewayException(safeStatus, code, error.path("retryable").asBoolean(false));
        }
        return decoded;
    }

    // 구성에서 지정한 소설 서비스 origin을 검증한다. 유효하지 않으면 구성값을 노출하지 않고 시작을 막는다.
    static URI validateBase(String value) {
        try {
            URI uri = URI.create(value);
            boolean local = java.util.Set.of("127.0.0.1", "localhost", "[::1]").contains(uri.getHost());

            // 호출 경로는 클라이언트에서 별도로 구성하므로 주소에 경로나 다른 요청 정보를 허용하지 않는다.
            if (!("https".equals(uri.getScheme()) || (local && "http".equals(uri.getScheme())))
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getQuery() != null
                    || uri.getFragment() != null
                    || !(uri.getPath().isEmpty() || uri.getPath().equals("/"))) {
                throw new IllegalArgumentException();
            }
            return uri;
        } catch (Exception ignored) {
            throw new IllegalStateException("Invalid Novel internal service base URL.");
        }
    }
}
