package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 이름이 고정된 두 감사 전용 서비스의 loopback 요청과 완료 영수증을 검증한다. */
final class AuditArchiveClient {
    private static final Duration TIMEOUT = Duration.ofSeconds(12);
    private static final String PATH = "/internal/v1/archive/";
    private final AuditArchiveScope scope;
    private final FeatureAccountDeletionProperties.Endpoint endpoint;
    private final HttpClient http;
    private final ObjectMapper json = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** Core가 소유한 주소와 방향 키를 고정하고 HTTPS redirect나 프록시 경유를 허용하지 않는다. */
    AuditArchiveClient(AuditArchiveScope scope, String origin, String key) {
        URI address;
        try {
            address = URI.create(origin);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid audit archive origin");
        }
        if (!"127.0.0.1".equals(address.getHost()) || !"http".equals(address.getScheme())
                || address.getPort() < 1 || address.getPort() > 65535) {
            throw new IllegalArgumentException("Audit archive requires a dedicated loopback port");
        }
        this.scope = scope;
        this.endpoint = new FeatureAccountDeletionProperties.Endpoint(address, key);
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .proxy(HttpClient.Builder.NO_PROXY).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** 서로 다른 업무에 같은 방향 키나 loopback 포트를 사용할 수 없다. */
    boolean conflicts(String otherOrigin, String otherKey) {
        if (endpoint.key().equals(otherKey)) {
            return true;
        }
        if (otherOrigin == null) {
            return false;
        }
        try {
            URI other = URI.create(otherOrigin);
            return endpoint.origin().getHost().equals(other.getHost()) && endpoint.origin().getPort() == other.getPort();
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    /** 신규 접수 전에 보관 프로세스가 정확한 업무와 세대의 준비를 확인해야 한다. */
    void requireReady() {
        JsonNode reply = exchange("capability", null);
        if (reply.size() != 4 || !reply.path("ready").isBoolean() || !reply.path("ready").booleanValue()) {
            throw AccountDeletionRemoteClients.unavailable();
        }
    }

    /** 원래 계정과 요청 시각, 고정한 처리 경계가 같은 확정 영수증만 완료로 돌려준다. */
    boolean clean(AccountDeletionStore.Operation operation, Instant cutoff) {
        String owner = Long.toString(operation.userId());
        String id = DeletionTokens.uuid(operation.operationId());
        String requested = operation.requestedAtUtc().toString();
        String through = cutoff.toString();
        // 접수 원값은 이 한 요청에서만 사용하고 응답이나 로컬 증빙에 포함하지 않는다.
        var payload = Map.of("domain", scope.domain, "generation", scope.generation, "ownerId", owner,
                "operationId", id, "requestedAtUtc", requested, "auditCutoffUtc", through,
                "auditIdentity", operation.auditIdentity());
        JsonNode reply = exchange("deletions", payload);

        return reply.size() == 8 && reply.path("complete").isBoolean() && reply.path("complete").booleanValue()
                && owner.equals(reply.path("ownerId").textValue()) && id.equals(reply.path("operationId").textValue())
                && requested.equals(reply.path("requestedAtUtc").textValue())
                && through.equals(reply.path("auditCutoffUtc").textValue());
    }

    // 본문이나 내부 예외를 공개 오류에 전달하지 않고 응답 크기와 기다리는 시간을 제한한다.
    private JsonNode exchange(String action, Map<String, String> payload) {
        try {
            var request = HttpRequest.newBuilder(endpoint.origin().resolve(PATH + action)).timeout(TIMEOUT)
                    .header("X-Archive-Key", endpoint.key());
            if (payload != null) {
                request.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(payload)));
            }

            var pending = http.sendAsync(request.build(), ignored -> new AccountDeletionRemoteClients.BoundedBody());
            try {
                var response = pending.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                if (response.statusCode() != 200) {
                    throw AccountDeletionRemoteClients.unavailable();
                }
                JsonNode result = json.readTree(response.body());
                if (result == null || !result.isObject()
                        || !"archive-v1".equals(result.path("version").textValue())
                        || !scope.domain.equals(result.path("domain").textValue())
                        || !scope.generation.equals(result.path("generation").textValue())) {
                    throw AccountDeletionRemoteClients.unavailable();
                }
                return result;
            } finally {
                if (!pending.isDone()) {
                    pending.cancel(true);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw AccountDeletionRemoteClients.unavailable();
        } catch (Exception failure) {
            throw AccountDeletionRemoteClients.unavailable();
        }
    }
}
