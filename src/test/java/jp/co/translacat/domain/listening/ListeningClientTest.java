package jp.co.translacat.domain.listening;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.web.server.ResponseStatusException;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ListeningClientTest {
    /** 내부 URL과 계정 헤더를 검사하고 공개 요청으로 들어온 임의 계정 정보를 사용하지 않는다. */
    @Test
    void sendsOnlyServerIdentityAndRejectsUnauthorizedRequests() throws Exception {
        // 준비
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var owner = new AtomicReference<String>();
        String token = "x".repeat(32);
        server.createContext("/internal/v1/listening/marks", exchange -> {
            try (exchange) {
                owner.set(exchange.getRequestHeaders().getFirst("X-Listening-Owner"));
                boolean valid = ("Bearer " + token).equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        && exchange.getRequestMethod().equals("PUT");
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                byte[] body = "true".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(valid ? 200 : 403, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();

        try {
            // 실행
            var client = new ListeningClient("http://127.0.0.1:" + server.getAddress().getPort(), token);
            var mark = new ListeningController.Mark("episode", 0, "rewind", true);
            var value = client.send(17L, HttpMethod.PUT, "/marks", mark);

            // 검증
            assertTrue(value.asBoolean());
            assertEquals("17", owner.get());
            assertThrows(ResponseStatusException.class, () -> new ListeningController(client, null).catalog(null));
        } finally {
            server.stop(0);
        }
    }
}
