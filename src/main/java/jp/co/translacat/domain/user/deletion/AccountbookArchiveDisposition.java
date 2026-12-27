package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatterBuilder;
import java.util.HashSet;
import java.util.concurrent.TimeUnit;

/** 현행 가계부의 완료 영수증과 작업별 장부 결정을 같은 전용 연결에서 읽는다. */
final class AccountbookArchiveDisposition {
    private static final String ROUTE = "/internal/v1/accountbook/account-deletions/";
    private static final String VERSION = "accountbook-archive-disposition-v1";
    private static final int MAX_BOOKS = 128;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final java.time.format.DateTimeFormatter UTC = new DateTimeFormatterBuilder().appendInstant(-1)
            .toFormatter(java.util.Locale.ROOT);

    private final FeatureAccountDeletionProperties.Endpoint endpoint;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final ObjectMapper json = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** 기존 Core→가계부 탈퇴 방향 주소와 키를 필수로 받는다. */
    AccountbookArchiveDisposition(FeatureAccountDeletionProperties.Endpoint endpoint) {
        if (endpoint == null) {
            throw new IllegalStateException("Archive accountbook requires detached accountbook deletion endpoint");
        }
        this.endpoint = endpoint;
    }

    /** 현행 완료 전에는 null을 반환한다. 완료 후에도 원본의 증빙이 확인되어야 보관 요청을 구성한다. */
    ObjectNode read(AccountDeletionStore.Operation operation, String operationId) {
        String route = ROUTE + operation.userId() + "/" + operationId;
        JsonNode status = exchange(route);
        if (status == null || !matchesOperation(status, operation, operationId)
                || !"COMPLETED".equals(status.path("status").textValue())) {
            return null;
        }

        try {
            // 현행 영수증과 증빙의 동일 완료 시각, 접수 시각과 버전을 검증한다.
            Instant finished = timestamp(status.path("completedAtUtc"));
            JsonNode proof = exchange(route + "/archive-disposition");
            if (proof == null || proof.size() != 6 || !matchesOperation(proof, operation, operationId)
                    || !VERSION.equals(proof.path("version").textValue())
                    || !operation.requestedAtUtc().equals(timestamp(proof.path("requestedAtUtc")))
                    || !finished.equals(timestamp(proof.path("completedAtUtc")))
                    || finished.isBefore(operation.requestedAtUtc())) {
                return null;
            }
            return normalized(operation, operationId, finished, proof.path("books"));
        } catch (java.time.DateTimeException | NullPointerException invalidTimestamp) {
            return null;
        }
    }

    // 불명 결정과 잘못된 참조는 전달하지 않는다. 공개 DTO의 정수 ID는 보관 전송에서 정확한 문자열로 보존한다.
    private ObjectNode normalized(AccountDeletionStore.Operation operation, String operationId,
            Instant finished, JsonNode sourceBooks) {
        if (!sourceBooks.isArray() || sourceBooks.size() > MAX_BOOKS) {
            return null;
        }
        ObjectNode result = json.createObjectNode()
                .put("version", VERSION)
                .put("operationId", operationId)
                .put("ownerId", Long.toString(operation.userId()))
                .put("requestedAtUtc", UTC.format(operation.requestedAtUtc()))
                .put("completedAtUtc", UTC.format(finished));
        var seen = new HashSet<Long>();
        var books = result.putArray("books");

        for (JsonNode source : sourceBooks) {
            JsonNode id = source.path("bookId");
            JsonNode successor = source.path("successorId");
            String decision = source.path("decision").textValue();
            if (!source.isObject() || source.size() != 3 || !positiveId(id) || !seen.add(id.longValue())) {
                return null;
            }
            ObjectNode book = books.addObject().put("bookId", Long.toString(id.longValue())).put("decision", decision);
            if ("CLOSE".equals(decision) && successor.isNull()) {
                book.putNull("successorId");
            } else if ("TRANSFER".equals(decision) && positiveId(successor)
                    && successor.longValue() != operation.userId()) {
                book.put("successorId", Long.toString(successor.longValue()));
            } else {
                return null;
            }
        }
        return result;
    }

    // 같은 사람과 동일 작업의 업무 영수증만 검증 대상으로 사용한다.
    private boolean matchesOperation(JsonNode value, AccountDeletionStore.Operation operation, String id) {
        JsonNode user = value.path("userId");
        return positiveId(user) && user.longValue() == operation.userId()
                && id.equals(value.path("operationId").textValue());
    }

    // 실수나 Long 범위를 벗어난 숫자는 식별자로 사용하지 않는다.
    private boolean positiveId(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0;
    }

    // UTC 시간과 양쪽 런타임이 공통으로 처리할 날짜 범위를 확인한다.
    private Instant timestamp(JsonNode node) {
        String value = node.textValue();
        if (value == null || !value.endsWith("Z")) {
            throw new java.time.DateTimeException("Invalid accountbook timestamp");
        }
        OffsetDateTime parsed = OffsetDateTime.parse(value);
        if (parsed.getYear() < 1 || parsed.getYear() > 9999) {
            throw new java.time.DateTimeException("Invalid accountbook year");
        }
        return parsed.toInstant();
    }

    // 리다이렉트 없이 기존 방향 키로 GET만 한다. 본문 크기와 응답 시간을 제한하고 오류 본문을 보관하지 않는다.
    private JsonNode exchange(String route) {
        try {
            HttpRequest request = HttpRequest.newBuilder(endpoint.origin().resolve(route))
                    .timeout(TIMEOUT).header("X-API-KEY", endpoint.key()).GET().build();
            var pending = http.sendAsync(request, ignored -> new AccountDeletionRemoteClients.BoundedBody());
            try {
                var response = pending.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                if (response.statusCode() != 200) {
                    return null;
                }
                JsonNode result = json.readTree(response.body());
                return result != null && result.isObject() ? result : null;
            } finally {
                pending.cancel(true);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (java.io.IOException | java.util.concurrent.ExecutionException
                | java.util.concurrent.TimeoutException unavailable) {
            return null;
        }
    }
}
