package jp.co.translacat.domain.user.deletion;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** 대체 처리기의 사용자·세대 격리와 실패 시 재시도 조건을 확인한다. */
class ArchiveAccountDeletionTest {
    private static final String OP = "54d79a61-e467-4152-854e-db53e75b08a3";
    private static final String KEY = "x".repeat(48);
    private static final String GEN = "image-20261227-v1";
    private static final String STAMP = "2026-12-27T01:20:00.123456Z";
    private static final String BASE = "{\"version\":\"archive-v1\",\"domain\":\"image\",\"generation\":\"" + GEN + "\"";
    private static final String CONFIRMED = BASE + ",\"operationId\":\"" + OP + "\",\"ownerId\":\"17\","
            + "\"requestedAtUtc\":\"" + STAMP + "\",\"complete\":true}";
    private final AtomicReference<String> reply = new AtomicReference<>(CONFIRMED);
    private final AtomicReference<String> sent = new AtomicReference<>();
    private final AccountDeletionStore.Operation operation = new AccountDeletionStore.Operation(
            OP, 17, "test", "PENDING", Instant.parse(STAMP), null, null, "not-forwarded@example.invalid");
    private HttpServer server;
    private ArchiveAccountDeletion client;

    // 실제 외부 요청 없이 테스트별 전용 키와 로컬 응답을 구성한다.
    @BeforeEach
    void open() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/archive/", exchange -> {
            try (exchange) {
                if (!KEY.equals(exchange.getRequestHeaders().getFirst("X-Archive-Key"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                sent.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] data = reply.get().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(data.length == 0 ? 503 : 200, data.length);
                exchange.getResponseBody().write(data);
            }
        });
        server.start();
        client = new ArchiveAccountDeletion(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), KEY, GEN);
    }

    // 테스트가 실패해도 리스너를 회수한다.
    @AfterEach
    void close() {
        server.stop(0);
    }

    // 원래 작업과 동일한 완료 응답만 허용하고 감사 이메일은 보내지 않는다.
    @Test
    void confirmsExactReceiptAndOmitsIdentity() throws Exception {
        reply.set(BASE + ",\"ready\":true}");
        client.requireReady();
        assertThat(client.domain()).isEqualTo("IMAGE_TRANSLATION");

        reply.set(CONFIRMED);
        assertThat(client.clean(operation)).isTrue();
        var request = new ObjectMapper().readTree(sent.get());
        assertThat(request.size()).isEqualTo(6);
        assertThat(request.get("auditIdentity").textValue()).isEmpty();
        assertThat(request.get("requestedAtUtc").textValue()).isEqualTo(STAMP);
        assertThat(request.get("ownerId").textValue()).isEqualTo("17");
        assertThat(sent.get()).doesNotContain(operation.auditIdentity());
    }

    // 사용자나 작업, 시각 또는 완료 타입이 바뀌면 기존 임대의 재시도 대상으로 남긴다.
    @Test
    void incompleteOrUnrelatedReceiptCannotFinish() {
        for (String wrong : new String[] {CONFIRMED.replace("\"17\"", "\"18\""),
                CONFIRMED.replace(OP, "other"), CONFIRMED.replace(STAMP, "old"),
                CONFIRMED.replace("true", "\"true\""), CONFIRMED.replace("true", "false")}) {
            reply.set(wrong);
            assertThat(client.clean(operation)).isFalse();
        }
    }

    // 세대 불일치와 비정상 응답은 삭제 성공이 아니다.
    @Test
    void rejectsInvalidOrUnavailableRemote() {
        for (String wrong : new String[] {"", CONFIRMED.replace(GEN, "image-20261227-v2"),
                CONFIRMED + " {}", CONFIRMED.replace("\"complete\":", "\"complete\":false,\"complete\":")}) {
            reply.set(wrong);
            assertThatThrownBy(() -> client.clean(operation)).isInstanceOf(RuntimeException.class);
        }
        reply.set(BASE + ",\"ready\":\"true\"}");
        assertThatThrownBy(client::requireReady).isInstanceOf(RuntimeException.class);
    }

    // 설정이 사라진 일반 설치와 잘못된 원격 모드를 구분한다.
    @Test
    void rejectsMixedOrPartialConfigurations() {
        MockEnvironment env = new MockEnvironment();
        new ArchiveDeletionConfiguration(env);

        env.setProperty("translacat.archive.image.generation", GEN);
        assertThatThrownBy(() -> new ArchiveDeletionConfiguration(env)).isInstanceOf(IllegalStateException.class);
        env.setProperty("translacat.archive.image.enabled", "true");
        env.setProperty("translacat.image-translation.enabled", "true");
        assertThatThrownBy(() -> new ArchiveDeletionConfiguration(env)).isInstanceOf(IllegalStateException.class);
        env.setProperty("translacat.image-translation.enabled", "false");
        var config = new ArchiveDeletionConfiguration(env);
        assertThatThrownBy(() -> config.imageArchiveDeletion(env)).isInstanceOf(IllegalStateException.class);
    }
}
