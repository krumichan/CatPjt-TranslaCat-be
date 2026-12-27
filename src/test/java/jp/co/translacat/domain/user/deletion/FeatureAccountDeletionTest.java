package jp.co.translacat.domain.user.deletion;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jp.co.translacat.domain.user.auth.AuthException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FeatureAccountDeletionTest {
    private static final String OPERATION_ID = "14653268-8ca3-4d7e-ae43-481167f71894";
    private static final String KEY = "synthetic_only_account_deletion_key";
    private static final AccountDeletionStore.Operation OPERATION = new AccountDeletionStore.Operation(
            OPERATION_ID, 42L, null, "PENDING", Instant.parse("2026-12-05T02:00:00Z"), null, null, null);

    /** 같은 작업의 피드백에 실제 완료가 있어야 분리 서비스 단계를 닫는다. */
    @Test
    void requiresCompleteAcksFromEveryConfiguredProtocol() throws IOException {
        // 준비: 세 서비스의 내구성 있는 완료 신호를 전용 루프백 대역으로 제공한다.
        HttpServer stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger submissions = new AtomicInteger();
        AtomicBoolean wrongWebtoonOwner = new AtomicBoolean();
        stub.createContext("/healthz", request -> respond(request, 204, ""));
        stub.createContext("/internal/v1/wordbook/owners/42", request -> {
            var authenticated = "DELETE".equals(request.getRequestMethod())
                    && ("Bearer " + KEY).equals(request.getRequestHeaders().getFirst("Authorization"));
            respond(request, authenticated ? 204 : 403, "");
        });
        stub.createContext("/internal/v1/document/account-deletions/42", request -> {
            boolean pending = submissions.getAndIncrement() == 0;
            respond(request, pending ? 202 : 200, pending ? "{\"status\":\"DELETING\"}" : "{\"status\":\"DELETED\"}");
        });
        stub.createContext("/internal/v1/webtoon/account-deletion/capability", request ->
                respond(request, 200, "{\"version\":\"webtoon-account-deletion-v1\",\"ready\":true}"));
        stub.createContext("/internal/v1/webtoon/accounts/42/delete", request -> {
            boolean post = "POST".equals(request.getRequestMethod());
            String owner = wrongWebtoonOwner.get() && !post ? "43" : "42";
            String state = post ? "PENDING" : "COMPLETED";
            if (!post && !("operationId=" + OPERATION_ID).equals(request.getRequestURI().getRawQuery())) {
                respond(request, 400, "{}");
                return;
            }
            respond(request, post ? 202 : 200, """
                    {"body":{"ownerId":"%s","operationId":"%s","complete":%s,"status":"%s"}}
                    """.formatted(owner, OPERATION_ID, !post, state));
        });
        stub.start();

        var endpoint = new FeatureAccountDeletionProperties.Endpoint(
                URI.create("http://127.0.0.1:" + stub.getAddress().getPort()), KEY);
        var client = new FeatureAccountDeletion(new FeatureAccountDeletionProperties(endpoint, endpoint, endpoint, null));
        try {
            // 실행과 검증: 202는 완료가 아니며 200도 다른 계정 ACK라면 거부한다.
            client.requireReady();
            assertThat(client.requiredSteps()).containsExactly("DOCUMENT", "WORDBOOK", "WEBTOON");
            assertThat(client.complete("DOCUMENT", OPERATION)).isFalse();
            assertThat(client.complete("DOCUMENT", OPERATION)).isTrue();
            assertThat(client.complete("WORDBOOK", OPERATION)).isTrue();
            assertThat(client.complete("WEBTOON", OPERATION)).isTrue();
            wrongWebtoonOwner.set(true);
            assertThatThrownBy(() -> client.complete("WEBTOON", OPERATION)).isInstanceOf(AuthException.class);
        } finally {
            stub.stop(0);
        }
    }

    /** 쓰기 경로 장애가 이미 기록한 같은 웹툰 작업의 완료 확인을 막지 않는지 검사한다. */
    @Test
    void verifiesCompletedWebtoonWithoutResubmittingToOfflineWriter() throws IOException {
        // 준비: 접수 전 404, 접수 후 PENDING, 쓰기 장애 중 완료 응답을 같은 인증 경로에서 재현한다.
        String path = "/internal/v1/webtoon/accounts/42/delete";
        String pending = """
                {"body":{"ownerId":"42","operationId":"%s","complete":false,"status":"PENDING"}}
                """.formatted(OPERATION_ID);
        String done = pending.replace("false", "true").replace("PENDING", "COMPLETED");
        var currentState = new AtomicReference<String>();
        var writerOnline = new AtomicBoolean(true);
        var submissions = new AtomicInteger();
        var received = new AtomicReference<String>();
        HttpServer stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext(path, request -> {
            if (!KEY.equals(request.getRequestHeaders().getFirst("X-Webtoon-Lifecycle-Key"))) {
                respond(request, 403, "{}");
            } else if ("POST".equals(request.getRequestMethod())) {
                submissions.incrementAndGet();
                if (!writerOnline.get()) {
                    respond(request, 503, "{}");
                    return;
                }
                received.set(new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                currentState.compareAndSet(null, pending);
                respond(request, 202, pending);
            } else if ("GET".equals(request.getRequestMethod())
                    && ("operationId=" + OPERATION_ID).equals(request.getRequestURI().getRawQuery())) {
                String reply = currentState.get();
                respond(request, reply == null ? 404 : 200, reply == null ? "{}" : reply);
            } else {
                respond(request, 400, "{}");
            }
        });
        stub.start();

        var endpoint = new FeatureAccountDeletionProperties.Endpoint(
                URI.create("http://127.0.0.1:" + stub.getAddress().getPort()), KEY);
        var client = new FeatureAccountDeletion(new FeatureAccountDeletionProperties(null, null, endpoint, null));
        try {
            // 실행과 검증: 새 요청은 접수만 한다. 응답 유실 뒤 쓰기가 중단되어도 확인된 완료는 읽는다.
            assertThat(client.complete("WEBTOON", OPERATION)).isFalse();
            assertThat(received.get()).contains(OPERATION_ID, OPERATION.requestedAtUtc().toString());
            assertThat(submissions.get()).isOne();
            currentState.set(done);
            writerOnline.set(false);

            assertThat(client.complete("WEBTOON", OPERATION)).isTrue();
            assertThat(submissions.get()).isOne();

            // 완료 표식이 있더라도 다른 작업 ID인 응답은 종료 근거가 될 수 없다.
            currentState.set(done.replace(OPERATION_ID, "6960c0bf-0078-4ef0-a5ca-53c96755056b"));
            assertThatThrownBy(() -> client.complete("WEBTOON", OPERATION)).isInstanceOf(AuthException.class);
            assertThat(submissions.get()).isOne();
        } finally {
            stub.stop(0);
        }
    }

    /** Core는 가계부의 별도 상태 GET에서 동일 계정과 작업의 완료를 확인해야 삭제 단계를 끝낸다. */
    @Test
    void verifiesTheLedgerDurableStatusAcrossRetries() throws IOException {
        // 준비: 가계부의 실제 경로, 방향 키, 숫자 ID와 영속 상태 예를 사용한다.
        String base = "/internal/v1/accountbook/account-deletions";
        String pending = """
                {"operationId":"%s","userId":42,"status":"PENDING","completedAtUtc":null}
                """.formatted(OPERATION_ID);
        String completed = pending.replace("PENDING", "COMPLETED").replace("null", "\"2026-12-05T02:01:03Z\"");
        var response = new AtomicReference<String>();
        var ready = new AtomicBoolean(false);
        var writer = new AtomicBoolean(true);
        var received = new AtomicReference<String>();
        var replay = new AtomicReference<String>();
        HttpServer stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext(base + "/capability", exchange -> respond(exchange,
                ready.get() && KEY.equals(exchange.getRequestHeaders().getFirst("X-API-KEY")) ? 200 : 503,
                "{\"version\":\"accountbook-account-deletion-v1\",\"ready\":true}"));
        stub.createContext(base + "/42", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (!KEY.equals(exchange.getRequestHeaders().getFirst("X-API-KEY"))) {
                respond(exchange, 403, "{}");
            } else if ("POST".equals(exchange.getRequestMethod()) && (base + "/42").equals(path)) {
                if (!writer.get()) {
                    respond(exchange, 503, "{}");
                    return;
                }
                String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (!received.compareAndSet(null, request)) {
                    replay.set(request);
                }
                response.compareAndSet(null, pending);
                respond(exchange, 200, completed);
            } else if ("GET".equals(exchange.getRequestMethod()) && (base + "/42/" + OPERATION_ID).equals(path)) {
                String current = response.get();
                respond(exchange, current == null ? 404 : 200, current == null ? "{}" : current);
            } else {
                respond(exchange, 404, "{}");
            }
        });
        stub.start();

        var endpoint = new FeatureAccountDeletionProperties.Endpoint(
                URI.create("http://127.0.0.1:" + stub.getAddress().getPort()), KEY);
        var client = new FeatureAccountDeletion(new FeatureAccountDeletionProperties(null, null, null, endpoint));
        var operation = new AccountDeletionStore.Operation(OPERATION_ID, 42L, null, "PENDING",
                OPERATION.requestedAtUtc(), null, null, "synthetic@example.invalid");
        try {
            // 실행과 검증: 미준비, POST-only 완료, 잘못된 ACK, 시간 오류 후 동일 내용으로 복구한다.
            assertThat(client.requiredSteps()).containsExactly("ACCOUNTBOOK");
            assertThatThrownBy(client::requireReady).isInstanceOf(AuthException.class);
            ready.set(true);
            client.requireReady();
            assertThat(client.complete("ACCOUNTBOOK", operation)).isFalse();
            assertThat(client.complete("ACCOUNTBOOK", operation)).isFalse();
            response.set(completed.replace("\"userId\":42", "\"userId\":43"));
            assertThatThrownBy(() -> client.complete("ACCOUNTBOOK", operation)).isInstanceOf(AuthException.class);
            response.set(completed.replace(OPERATION_ID, "04894d20-87bc-4796-9f32-73c60826b132"));
            assertThatThrownBy(() -> client.complete("ACCOUNTBOOK", operation)).isInstanceOf(AuthException.class);
            response.set(completed.replace("2026-12-05T02:01:03Z", "invalid"));
            assertThatThrownBy(() -> client.complete("ACCOUNTBOOK", operation)).isInstanceOf(AuthException.class);
            response.set(completed);
            writer.set(false);
            assertThat(client.complete("ACCOUNTBOOK", operation)).isTrue();
            assertThat(replay.get()).isEqualTo(received.get())
                    .contains(OPERATION_ID, "2026-12-05T02:00:00Z", "synthetic@example.invalid");
        } finally {
            stub.stop(0);
        }
    }

    // 합성 응답만 보내고 204는 바디 없이 연결을 닫는다.
    private static void respond(HttpExchange exchange, int status, String response) throws IOException {
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            if (status == 204) {
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
