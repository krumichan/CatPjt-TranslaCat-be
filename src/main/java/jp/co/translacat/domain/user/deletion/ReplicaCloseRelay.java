package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 승인된 보관 증명만 같은 작업의 V6로 중계한다. 기존 삭제 요청이나 영수증 응답은 수정하지 않는다. */
@Component
@ConditionalOnProperty(name = {"translacat.archive.accountbook-legacy.enabled",
        "translacat.archive.accountbook-legacy.replica-enabled"}, havingValue = "true")
final class ReplicaCloseRelay {
    private static final String VERSION = "replica-close-v1";
    private static final String ROUTE = "/internal/v1/accountbook/account-deletions/";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private final FeatureAccountDeletionProperties.Endpoint endpoint;
    private final String key;
    private final ObjectMapper json = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    /** V6 기존 탈퇴 키와 분리한 복제 비교 전용 키를 사용한다. */
    ReplicaCloseRelay(FeatureAccountDeletionProperties features,
            @Value("${translacat.archive.accountbook-legacy.replica-v6-key}") String key,
            @Value("${translacat.archive.accountbook-legacy.key}") String archiveKey) {
        this.endpoint = features.accountbook();
        if (endpoint == null || !key.matches("[!-~]{32,128}")
                || key.equals(endpoint.key()) || key.equals(archiveKey)) {
            throw new IllegalArgumentException("Invalid replica close direction key");
        }
        this.key = key;
    }

    /** 전체 승인 응답을 확인한 경우에만 기존 원격 삭제를 시작한다. 응답 유실은 같은 티켓으로 재시도한다. */
    boolean prepare(AccountDeletionStore.Operation op, String generation, JsonNode permits) {
        if (!validPermits(op, generation, permits)) {
            return false;
        }
        var permitList = java.util.stream.StreamSupport.stream(permits.spliterator(), false).toList();
        var replies = batch(permitList, p -> request(route(op), p));
        return replies.size() == permitList.size() && replies.stream().allMatch(reply -> reply.statusCode() == 204);
    }

    /** 검증 완료 V6 v1 영수증과 같은 작업 및 시각의 별도 CLOSE 확인만 보관에 중계한다. */
    ArrayNode receipts(AccountDeletionStore.Operation op, String generation, ObjectNode v6, JsonNode permits) {
        if (!validPermits(op, generation, permits)) {
            return null;
        }
        var permitList = java.util.stream.StreamSupport.stream(permits.spliterator(), false).toList();
        var closedBooks = new java.util.HashSet<Long>();
        for (JsonNode change : v6.path("books")) {
            if ("CLOSE".equals(change.path("decision").textValue()) && change.path("successorId").isNull()) {
                closedBooks.add(change.path("bookId").longValue());
            }
        }
        if (permitList.stream().anyMatch(p -> !closedBooks.contains(p.path("bookId").longValue()))) {
            return null;
        }
        var replies = batch(permitList, p -> request(route(op) + "/" + p.path("bookId").longValue()
                + "/" + p.path("ticket").textValue(), null));
        if (replies.size() != permitList.size()) {
            return null;
        }
        var verified = json.createArrayNode();
        try {
            for (int i = 0; i < replies.size(); i++) {
                var response = replies.get(i);
                JsonNode permit = permitList.get(i);
                JsonNode result = response.statusCode() == 200 ? json.readTree(response.body()) : null;
                if (!matches(op, v6, permit, result)) {
                    return null;
                }
                verified.add(result);
            }
        } catch (IOException malformed) {
            return null;
        }
        return verified;
    }

    // 하나의 응답이 망가지면 그 요청의 검증을 보류한다. 빈 승인 목록은 기존 경로를 허용한다.
    private boolean validPermits(AccountDeletionStore.Operation op, String generation, JsonNode permits) {
        if (permits == null || !permits.isArray() || permits.size() > 64) {
            return false;
        }
        var seen = new java.util.HashSet<Long>();
        for (JsonNode permit : permits) {
            if (!validPermit(op, generation, permit) || !seen.add(permit.path("bookId").longValue())) {
                return false;
            }
        }
        return true;
    }

    // 승인 원문을 새로 구성하지 않는다. 안전한 경로 조각과 동일 접수 시각만 검증한다.
    private boolean validPermit(AccountDeletionStore.Operation op, String generation, JsonNode permit) {
        try {
            var book = permit.path("bookId");
            String ticket = permit.path("ticket").asText();
            return permit.size() == 7 && VERSION.equals(permit.path("version").textValue())
                    && generation.equals(permit.path("generation").textValue()) && book.isIntegralNumber()
                    && book.canConvertToLong() && book.longValue() > 0 && UUID.fromString(ticket).toString().equals(ticket)
                    && op.requestedAtUtc().equals(Instant.parse(permit.path("requestedAtUtc").asText()))
                    && Instant.parse(permit.path("expiresAtUtc").asText()).isAfter(Instant.now().minusSeconds(604800))
                    && permit.path("expectedTag").asText().matches("[0-9a-f]{64}");
        } catch (IllegalArgumentException | java.time.DateTimeException malformed) {
            return false;
        }
    }

    // 승인 입력에 있던 원문 태그를 응답이나 Core 저장 요청에 쓰지 않는다.
    private boolean matches(AccountDeletionStore.Operation op, JsonNode v6, JsonNode permit, JsonNode reply) {
        if (reply == null || reply.size() != 10 || !reply.path("attestation").asText().matches("[0-9a-f]{128}")) {
            return false;
        }
        try {
            return VERSION.equals(reply.path("version").textValue())
                    && permit.path("generation").equals(reply.path("generation"))
                    && op.operationId().equals(reply.path("operationId").textValue())
                    && reply.path("userId").isIntegralNumber() && reply.path("userId").canConvertToLong()
                    && op.userId() == reply.path("userId").longValue()
                    && permit.path("bookId").equals(reply.path("bookId"))
                    && permit.path("ticket").equals(reply.path("ticket"))
                    && op.requestedAtUtc().equals(Instant.parse(reply.path("requestedAtUtc").asText()))
                    && Instant.parse(permit.path("expiresAtUtc").asText())
                            .equals(Instant.parse(reply.path("expiresAtUtc").asText()))
                    && Instant.parse(v6.path("completedAtUtc").asText())
                            .equals(Instant.parse(reply.path("completedAtUtc").asText()));
        } catch (java.time.DateTimeException malformed) {
            return false;
        }
    }

    private String route(AccountDeletionStore.Operation op) {
        return ROUTE + op.userId() + "/" + op.operationId() + "/replica-close";
    }

    // 한 작업의 여러 요청에 전체 5초 제한을 적용한다. 부분 실패는 성공으로 처리하지 않는다.
    private List<HttpResponse<byte[]>> batch(List<JsonNode> permits,
            java.util.function.Function<JsonNode, HttpRequest> requestFactory) {
        var pending = new java.util.ArrayList<CompletableFuture<HttpResponse<byte[]>>>();
        try {
            for (JsonNode permit : permits) {
                pending.add(http.sendAsync(requestFactory.apply(permit), ignored -> new AccountDeletionRemoteClients.BoundedBody()));
            }
            CompletableFuture.allOf(pending.toArray(CompletableFuture<?>[]::new))
                    .get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            return pending.stream().map(CompletableFuture::join).toList();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (ExecutionException | TimeoutException unavailable) {
            return List.of();
        } finally {
            pending.forEach(future -> future.cancel(true));
        }
    }

    // 검증한 경로 조각을 설정된 내부 전용판 주소에만 보낸다.
    private HttpRequest request(String route, JsonNode permit) {
        var request = HttpRequest.newBuilder(endpoint.origin().resolve(route)).timeout(TIMEOUT)
                .header("X-Accountbook-Replica-Key", key);
        if (permit == null) {
            return request.GET().build();
        }
        return request.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(permit.toString())).build();
    }
}
