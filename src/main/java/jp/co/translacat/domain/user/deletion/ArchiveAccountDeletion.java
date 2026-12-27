package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 같은 SRC 단계를 유지하며 비공개 보관 서비스가 확정한 세대별 영수증만 수락한다. */
final class ArchiveAccountDeletion implements AccountDeletionDomainCleanup {
    private static final String ROUTE = "/internal/v1/archive/";
    private static final Duration TIMEOUT = Duration.ofSeconds(12);
    private final FeatureAccountDeletionProperties.Endpoint endpoint;
    private final String generation;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final ObjectMapper json = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    // 자격과 세대가 불완전하면 로컬 처리기로 대체하지 않고 기동을 거부한다.
    ArchiveAccountDeletion(URI origin, String key, String generation) {
        this.endpoint = new FeatureAccountDeletionProperties.Endpoint(origin, key);
        if (generation == null || !generation.matches("image-[0-9]{8}-v[1-9][0-9]{0,6}")) {
            throw new IllegalArgumentException("Invalid archive generation");
        }
        this.generation = generation;
    }

    /** {@inheritDoc} */
    @Override
    public String domain() {
        return "IMAGE_TRANSLATION";
    }

    /** {@inheritDoc} */
    @Override
    public void requireReady() {
        JsonNode reply = exchange("capability", null);
        if (reply.size() != 4 || !reply.path("ready").isBoolean() || !reply.path("ready").booleanValue()) {
            throw AccountDeletionRemoteClients.unavailable();
        }
    }

    /** {@inheritDoc} */
    @Override
    public boolean clean(AccountDeletionStore.Operation operation) {
        if (operation.userId() < 1 || !"PENDING".equals(operation.status()) || operation.requestedAtUtc() == null) {
            return false;
        }

        // 이미지 보관함은 감사 이메일이 필요 없다. 원장에 저장한 접수 시각은 재시도해도 바꾸지 않는다.
        String owner = Long.toString(operation.userId());
        String operationId = DeletionTokens.uuid(operation.operationId());
        String requested = operation.requestedAtUtc().toString();
        JsonNode reply = exchange("deletions", Map.of(
                "domain", "image", "generation", generation, "ownerId", owner,
                "operationId", operationId, "requestedAtUtc", requested, "auditIdentity", ""));

        // 다른 대상이나 이전 복원 세대의 완료 응답으로 현재 단계를 닫을 수 없다.
        return reply.size() == 7 && reply.path("complete").isBoolean() && reply.path("complete").booleanValue()
                && owner.equals(reply.path("ownerId").textValue())
                && operationId.equals(reply.path("operationId").textValue())
                && requested.equals(reply.path("requestedAtUtc").textValue());
    }

    // 전용 주소와 전용 키만 사용한다. 응답 크기와 전체 대기 시간을 제한하고 본문을 로그에 남기지 않는다.
    private JsonNode exchange(String route, Map<String, String> payload) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(endpoint.origin().resolve(ROUTE + route))
                    .timeout(TIMEOUT)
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
                if (result == null || !result.isObject() || !"archive-v1".equals(result.path("version").textValue())
                        || !"image".equals(result.path("domain").textValue())
                        || !generation.equals(result.path("generation").textValue())) {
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
