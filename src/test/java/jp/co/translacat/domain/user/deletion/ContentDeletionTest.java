package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import jp.co.translacat.domain.user.auth.AuthException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;

import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ContentDeletionTest {
    private static final String KEY = "synthetic_cleanup_for_content_test_001";
    private static final String ID = "14653268-8ca3-4d7e-ae43-481167f71894";

    /** 준비 상태와 동일한 작업 번호, 사용자, 완료 상태를 실제 HTTP 요청으로 확인한다. */
    @Test
    void requiresMatchingDeletion() throws Exception {
        // 준비: 외부 주소 대신 임의 루프백 포트에서 삭제 방향과 전달 필드를 확인한다.
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var response = new AtomicReference<>(Map.<String, Object>of("ready", false));
        var operation = new AccountDeletionStore.Operation(ID, 42L, null, "PENDING", Instant.EPOCH, null, null, null);
        var mapper = new ObjectMapper();
        server.createContext("/internal/v1/content/", request -> {
            try (request) {
                var path = request.getRequestURI().getPath();
                boolean valid = path.endsWith("/account-deletion/capability")
                        && "GET".equals(request.getRequestMethod());
                if (path.endsWith("/owners/42") && "DELETE".equals(request.getRequestMethod())) {
                    var payload = mapper.readTree(request.getRequestBody());
                    valid = payload.size() == 2 && ID.equals(payload.path("operationId").textValue())
                            && Instant.EPOCH.toString().equals(payload.path("requestedAtUtc").textValue());
                }
                var bytes = mapper.writeValueAsBytes(response.get());
                boolean authenticated = KEY.equals(request.getRequestHeaders().getFirst("X-API-KEY"));
                request.sendResponseHeaders(valid && authenticated ? 200 : 403, bytes.length);
                request.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            // 실행: 세션 권한이 꺼진 상태에서도 정리 설정을 바인딩하고 접수 전에 준비 상태를 검사한다.
            String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            var environment = new MockEnvironment()
                    .withProperty("account.deletion.features.content.origin", origin)
                    .withProperty("account.deletion.features.content.key", KEY);
            var config = Binder.get(environment).bind("account.deletion.features",
                    FeatureAccountDeletionProperties.class).get();
            var client = new FeatureAccountDeletion(config);
            assertThat(client.requiredSteps()).containsExactly("CONTENT");
            assertThatThrownBy(client::requireReady).isInstanceOf(AuthException.class);
            response.set(Map.of("ready", true, "version", "content-account-deletion-v1"));
            client.requireReady();

            // 검증: 미완료, 다른 사용자, 다른 작업은 완료 근거가 될 수 없다.
            response.set(Map.of("ownerId", 42, "operationId", ID, "status", "PENDING"));
            assertThat(client.complete("CONTENT", operation)).isFalse();
            response.set(Map.of("ownerId", 43, "operationId", ID, "status", "COMPLETED"));
            assertThatThrownBy(() -> client.complete("CONTENT", operation)).isInstanceOf(AuthException.class);
            response.set(Map.of("ownerId", 42, "operationId", "other", "status", "COMPLETED"));
            assertThatThrownBy(() -> client.complete("CONTENT", operation)).isInstanceOf(AuthException.class);
            response.set(Map.of("ownerId", 42, "operationId", ID, "status", "COMPLETED"));
            assertThat(client.complete("CONTENT", operation)).isTrue();
            assertThat(client.complete("CONTENT", operation)).isTrue();
        } finally {
            server.stop(0);
        }
    }
}
