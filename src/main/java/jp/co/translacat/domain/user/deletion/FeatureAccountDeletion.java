package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.infrastructure.novel.client.NovelGatewayProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 분리된 저장소의 탈퇴 접수와 완료 응답을 Core의 영속 단계에 맞춰 확인한다. */
@Component
class FeatureAccountDeletion {
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final String ACCOUNTBOOK_PATH = "/internal/v1/accountbook/account-deletions";
    private final FeatureAccountDeletionProperties properties;
    private final FeatureAccountDeletionProperties.Endpoint novel;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final ObjectMapper json = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    /** 저장소별 private origin과 방향 키로 bounded HTTP 클라이언트를 구성한다. */
    FeatureAccountDeletion(FeatureAccountDeletionProperties properties) {
        this(properties, new NovelGatewayProperties());
    }

    /** 소설 작업은 공개 JWT와 별개인 전용 bearer로 계속 조회할 수 있게 구성한다. */
    @Autowired
    FeatureAccountDeletion(FeatureAccountDeletionProperties properties, NovelGatewayProperties novelGateway) {
        this.properties = properties;
        var origin = novelGateway.deletionOrigin();
        this.novel = origin == null ? null
                : new FeatureAccountDeletionProperties.Endpoint(origin, novelGateway.getAccountDeletionToken());
    }

    /** 신규 요청의 트랜잭션에 함께 기록할 분리 서비스 단계를 반환한다. */
    List<String> requiredSteps() {
        List<String> steps = new ArrayList<>();
        if (properties.document() != null) {
            steps.add("DOCUMENT");
        }
        if (properties.wordbook() != null) {
            steps.add("WORDBOOK");
        }
        if (properties.webtoon() != null) {
            steps.add("WEBTOON");
        }
        if (properties.accountbook() != null) {
            steps.add("ACCOUNTBOOK");
        }
        if (properties.content() != null) {
            steps.add("CONTENT");
        }
        if (novel != null) {
            steps.add("NOVEL_REMOTE");
        }
        return List.copyOf(steps);
    }

    /** capability를 제공하는 서비스는 신청 접수 전에 현재 준비 여부를 확인한다. */
    void requireReady() {
        try {
            if (properties.webtoon() != null) {
                JsonNode response = body(send(
                        properties.webtoon(), "/internal/v1/webtoon/account-deletion/capability",
                        "GET", "X-Webtoon-Lifecycle-Key", null), 200);
                if (!response.path("ready").isBoolean() || !response.path("ready").booleanValue()
                        || !"webtoon-account-deletion-v1".equals(response.path("version").textValue())) {
                    throw AccountDeletionRemoteClients.unavailable();
                }
            }
            if (properties.wordbook() != null && send(
                    properties.wordbook(), "/healthz", "GET", null, null).statusCode() != 204) {
                throw AccountDeletionRemoteClients.unavailable();
            }
            if (properties.accountbook() != null) {
                JsonNode response = body(send(properties.accountbook(), ACCOUNTBOOK_PATH + "/capability",
                        "GET", "X-API-KEY", null), 200);
                if (!response.path("ready").isBoolean() || !response.path("ready").booleanValue()
                        || !"accountbook-account-deletion-v1".equals(response.path("version").textValue())) {
                    throw AccountDeletionRemoteClients.unavailable();
                }
            }
            // 번역 접수가 꺼져 있어도 Content에 데이터가 남으면 삭제 경로의 준비 여부를 확인한다.
            if (properties.content() != null) {
                JsonNode response = body(send(properties.content(),
                        "/internal/v1/content/account-deletion/capability", "GET", "X-API-KEY", null), 200);
                if (!response.path("ready").isBoolean() || !response.path("ready").booleanValue()
                        || !"content-account-deletion-v1".equals(response.path("version").textValue())) {
                    throw AccountDeletionRemoteClients.unavailable();
                }
            }
            if (novel != null && send(novel, "/healthz", "GET", null, null).statusCode() != 204) {
                throw AccountDeletionRemoteClients.unavailable();
            }
        } catch (IOException invalid) {
            throw AccountDeletionRemoteClients.unavailable();
        }
    }

    /** 해당 작업의 소유 서비스가 완전히 삭제했다고 확인한 경우에만 true를 반환한다. */
    boolean complete(String step, AccountDeletionStore.Operation operation) {
        try {
            return switch (step) {
                case "DOCUMENT" -> deleteDocument(operation.userId());
                case "WORDBOOK" -> properties.wordbook() != null && send(
                        properties.wordbook(), "/internal/v1/wordbook/owners/" + operation.userId(),
                        "DELETE", "Authorization", null).statusCode() == 204;
                case "WEBTOON" -> deleteWebtoon(operation);
                case "ACCOUNTBOOK" -> deleteAccountbook(operation);
                case "CONTENT" -> deleteContent(operation);
                case "NOVEL_REMOTE" -> deleteNovel(operation);
                default -> false;
            };
        } catch (IOException invalid) {
            throw AccountDeletionRemoteClients.unavailable();
        }
    }

    // 인증된 계정별 PUT이 돌려준 원래 작업 ID와 상태를 읽고 lease의 다음 재시도를 결정한다.
    private boolean deleteNovel(AccountDeletionStore.Operation operation) throws IOException {
        if (novel == null || operation.userId() <= 0) {
            return false;
        }
        String operationId = DeletionTokens.uuid(operation.operationId());
        String path = "/internal/v1/novel/account-deletions/" + operation.userId() + "/" + operationId;
        var response = send(novel, path, "PUT", "Authorization", null);
        if (response.statusCode() == 503) {
            return false;
        }

        // Go는 path의 actor와 고유 작업을 DB에 묶고 응답에는 작업 ID와 상태만 싣는다.
        boolean pending = response.statusCode() == 202;
        JsonNode ack = body(response, pending ? 202 : 200);
        if (!operationId.equals(ack.path("operationId").textValue())
                || !(pending ? "PENDING" : "COMPLETED").equals(ack.path("state").textValue())) {
            throw AccountDeletionRemoteClients.unavailable();
        }
        return !pending;
    }

    // 문서 서비스의 owner fence가 파일과 DB 정리를 끝내면 같은 사용자 요청에서도 DELETED가 반환된다.
    private boolean deleteDocument(long ownerId) throws IOException {
        if (properties.document() == null) {
            return false;
        }

        var response = send(properties.document(), "/internal/v1/document/account-deletions/" + ownerId,
                "POST", "X-API-KEY", null);
        if (response.statusCode() == 202 && "DELETING".equals(body(response, 202).path("status").textValue())) {
            return false;
        }
        return "DELETED".equals(body(response, 200).path("status").textValue());
    }

    // 이미 완료한 웹툰 작업은 쓰기 경로가 일시적으로 닫혀 있어도 상태 조회로 확인한다.
    private boolean deleteWebtoon(AccountDeletionStore.Operation operation) throws IOException {
        if (properties.webtoon() == null) {
            return false;
        }

        String path = "/internal/v1/webtoon/accounts/" + operation.userId() + "/delete";
        String statusPath = path + "?operationId=" + operation.operationId();
        var current = send(properties.webtoon(), statusPath, "GET", "X-Webtoon-Lifecycle-Key", null);
        if (current.statusCode() != 404 && webtoonCompleted(body(current, 200).path("body"), operation)) {
            return true;
        }

        // 최초 요청 또는 미완료 작업의 POST는 기존 요청 키로 재전송하고, 완료는 별도 GET으로만 판단한다.
        Map<String, String> payload = Map.of("operationId", operation.operationId(),
                "requestedAtUtc", operation.requestedAtUtc().toString());
        JsonNode receipt = body(send(properties.webtoon(), path, "POST",
                "X-Webtoon-Lifecycle-Key", payload), 202).path("body");
        requireMatchingWebtoonAck(receipt, operation);

        var confirmed = send(properties.webtoon(), statusPath, "GET", "X-Webtoon-Lifecycle-Key", null);
        return webtoonCompleted(body(confirmed, 200).path("body"), operation);
    }

    // 계정과 작업 ID가 같은 상태 응답에서 명시적으로 완료를 확인한다.
    private boolean webtoonCompleted(JsonNode body, AccountDeletionStore.Operation operation) {
        requireMatchingWebtoonAck(body, operation);
        return "COMPLETED".equals(body.path("status").textValue())
                && body.path("complete").isBoolean() && body.path("complete").booleanValue();
    }

    // 동일 작업 번호와 접수 시각으로만 재요청한다. 다른 사용자 또는 지연된 이전 작업의 응답은 거부한다.
    private boolean deleteContent(AccountDeletionStore.Operation operation) throws IOException {
        if (properties.content() == null) {
            return false;
        }
        var payload = Map.of("operationId", operation.operationId(),
                "requestedAtUtc", operation.requestedAtUtc().toString());
        var result = body(send(properties.content(), "/internal/v1/content/owners/" + operation.userId(),
                "DELETE", "X-API-KEY", payload), 200);

        // 진행 중이면 같은 단계의 임대만 해제하고, 실제 회수와 삭제가 끝난 뒤에만 완료한다.
        var owner = result.path("ownerId");
        if (!owner.isIntegralNumber() || !owner.canConvertToLong() || owner.longValue() != operation.userId()
                || !operation.operationId().equals(result.path("operationId").textValue())) {
            throw AccountDeletionRemoteClients.unavailable();
        }
        return "COMPLETED".equals(result.path("status").textValue());
    }

    // 다른 사용자나 요청의 응답은 완료 근거가 될 수 없다.
    private void requireMatchingWebtoonAck(JsonNode body, AccountDeletionStore.Operation operation) {
        if (!Long.toString(operation.userId()).equals(body.path("ownerId").textValue())
                || !operation.operationId().equals(body.path("operationId").textValue())) {
            throw AccountDeletionRemoteClients.unavailable();
        }
    }

    // 쓰기를 멈춘 공급자에서도 이미 확정한 ACK를 조회한다. 새 작업이나 PENDING만 POST로 진행한다.
    private boolean deleteAccountbook(AccountDeletionStore.Operation operation) throws IOException {
        if (properties.accountbook() == null) {
            return false;
        }

        String path = ACCOUNTBOOK_PATH + "/" + operation.userId();
        String statusPath = path + "/" + operation.operationId();
        var current = send(properties.accountbook(), statusPath, "GET", "X-API-KEY", null);
        if (current.statusCode() != 404 && requireMatchingAccountbookAck(body(current, 200), operation)) {
            return true;
        }

        // POST는 쓰기를 차단하고 정리를 진행한다. 이후 별도 GET이 영속 완료 상태를 증명한다.
        Map<String, String> payload = new HashMap<>();
        payload.put("operationId", operation.operationId());
        payload.put("requestedAtUtc", operation.requestedAtUtc().toString());
        if (operation.auditIdentity() != null) {
            // 접수 때 저장한 감사 식별자만 전용 키로 전달한다. 재시도 때 동일한 요청을 유지한다.
            payload.put("auditIdentity", operation.auditIdentity());
        }
        requireMatchingAccountbookAck(body(send(properties.accountbook(), path, "POST", "X-API-KEY", payload), 200),
                operation);

        JsonNode result = body(send(properties.accountbook(), statusPath,
                "GET", "X-API-KEY", null), 200);
        return requireMatchingAccountbookAck(result, operation);
    }

    // 숫자 사용자 ID와 작업 UUID를 정확히 비교하고 완료 시각이 있는 COMPLETED만 인정한다.
    private boolean requireMatchingAccountbookAck(JsonNode response, AccountDeletionStore.Operation operation) {
        JsonNode userId = response.path("userId");
        if (!userId.isIntegralNumber() || !userId.canConvertToLong() || userId.longValue() != operation.userId()
                || !operation.operationId().equals(response.path("operationId").textValue())) {
            throw AccountDeletionRemoteClients.unavailable();
        }
        String status = response.path("status").textValue();
        if ("PENDING".equals(status)) {
            return false;
        }
        String completedAt = response.path("completedAtUtc").textValue();
        if (!"COMPLETED".equals(status) || completedAt == null) {
            throw AccountDeletionRemoteClients.unavailable();
        }
        try {
            Instant.parse(completedAt);
            return true;
        } catch (DateTimeParseException invalid) {
            throw AccountDeletionRemoteClients.unavailable();
        }
    }

    // 공개 사용자 토큰, redirect 또는 입력 URL을 사용하지 않고 요청마다 전체 응답 시간과 크기를 제한한다.
    private HttpResponse<byte[]> send(FeatureAccountDeletionProperties.Endpoint endpoint, String path,
            String method, String keyHeader, Map<String, String> payload) {
        try {
            var request = HttpRequest.newBuilder(endpoint.origin().resolve(path)).timeout(TIMEOUT);
            if (keyHeader != null) {
                String key = "Authorization".equals(keyHeader) ? "Bearer " + endpoint.key() : endpoint.key();
                request.header(keyHeader, key);
            }
            if (payload == null) {
                request.method(method, HttpRequest.BodyPublishers.noBody());
            } else {
                request.header("Content-Type", "application/json")
                        .method(method, HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(payload)));
            }

            var pending = http.sendAsync(request.build(), ignored -> new AccountDeletionRemoteClients.BoundedBody());
            try {
                return pending.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            } finally {
                if (!pending.isDone()) {
                    pending.cancel(true);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw AccountDeletionRemoteClients.unavailable();
        } catch (Exception invalid) {
            throw AccountDeletionRemoteClients.unavailable();
        }
    }

    // 약속한 상태 코드와 객체를 먼저 확인하고 원문 오류는 저장하지 않는다.
    private JsonNode body(HttpResponse<byte[]> response, int status) throws IOException {
        if (response.statusCode() != status) {
            throw AccountDeletionRemoteClients.unavailable();
        }
        JsonNode object = json.readTree(response.body());
        if (object == null || !object.isObject()) {
            throw AccountDeletionRemoteClients.unavailable();
        }
        return object;
    }
}
