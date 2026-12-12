package jp.co.translacat.infrastructure.languagelearning.client.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import jp.co.translacat.domain.languagelearning.setting.dto.request.UserSettingUpdateRequestDto;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningServiceException;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningSettingsClient;
import jp.co.translacat.infrastructure.languagelearning.client.security.LanguageLearningInternalJwtProvider;
import jp.co.translacat.support.SettingsSnapshotFixtures;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * mock request factory가 놓치는 실제 JDK PATCH 전송을 loopback HTTP로 검증한다. DB는 사용하지 않는다.
 */
class LanguageLearningTransportTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    // 임의 로컬 포트와 합성 키를 사용하는 독립 LL 클라이언트 설정을 만든다.
    private LanguageLearningClientProperties properties(int port) {
        var p = new LanguageLearningClientProperties();
        p.setUrl("http://127.0.0.1:" + port);
        p.getInternalJwt().setSecretBase64(Base64.getEncoder().encodeToString(new byte[32]));
        return p;
    }

    // 실제 JDK 전송이 loopback의 설정 요청에 PATCH·인증 헤더·JSON 본문을 붙이고 응답을 해석하는지 확인한다.
    @Test
    void actualJdkTransportSendsPatchAndJwt() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var method = new AtomicReference<String>();
        var bearer = new AtomicReference<String>();
        var body = new AtomicReference<String>();
        byte[] response = mapper.writeValueAsBytes(SettingsSnapshotFixtures.userDto());

        // 먼저 서버에 실제 수신 메서드·헤더·본문을 따로 저장해 클라이언트 값에 의존하지 않고 검증한다.
        server.createContext("/internal/v1/language-learning/settings", exchange -> {
            try (exchange) {
                method.set(exchange.getRequestMethod());
                bearer.set(exchange.getRequestHeaders().getFirst("Authorization"));
                body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            var p = properties(server.getAddress().getPort());
            var config = new LanguageLearningClientConfiguration();
            var client = new LanguageLearningSettingsClient(config.languageLearningRestClient(RestClient.builder(), p),
                    new LanguageLearningInternalJwtProvider(p, Clock.systemUTC()), mapper);
            var result = client.updateUserSettings(
                    123L, new UserSettingUpdateRequestDto(null, null, null, 7, null, null, null, null, null));

            // 설정 변경을 실행한 후 전송에 기록된 세 항목과 역직렬화 결과를 함께 대조한다.
            assertEquals("PATCH", method.get());
            assertTrue(bearer.get().startsWith("Bearer "));
            assertEquals(7, mapper.readTree(body.get()).get("dailySentenceCount").asInt());
            assertEquals("ko", result.originLanguage());
        } finally {
            server.stop(0);
        }
    }

    // 리다이렉트 응답이 와도 그 경로로 내부 토큰이나 요청을 넘기지 않는지 검증한다.
    @Test
    void redirectNeverForwardsBearerToAnotherPath() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var redirected = new AtomicInteger();
        server.createContext("/internal/v1/language-learning/settings", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().add("Location", "/unexpected");
                exchange.sendResponseHeaders(302, -1);
            }
        });

        // 원래 경로가 반환한 Location을 따라 갔는지 별도 경로의 진입 횟수로 확인한다.
        server.createContext("/unexpected", exchange -> {
            redirected.incrementAndGet();
            exchange.close();
        });
        server.start();
        try {
            var p = properties(server.getAddress().getPort());
            var client = new LanguageLearningSettingsClient(
                    new LanguageLearningClientConfiguration().languageLearningRestClient(RestClient.builder(), p),
                    new LanguageLearningInternalJwtProvider(p, Clock.systemUTC()), mapper);
            assertThrows(LanguageLearningServiceException.class, () -> client.getUserSettings(123L));
            assertEquals(0, redirected.get());
        } finally {
            server.stop(0);
        }
    }

    // 자격 증명·추가 경로·쿼리 및 원격 평문 HTTP를 원점 설정에서 거부하는지 확인한다.
    @Test
    void credentialsAndUnexpectedBasePathsAreRejected() {
        var p = properties(8081);
        for (String value : new String[] {"http://user:pass@localhost:8081", "http://localhost:8081/api",
                     "http://localhost:8081?key=secret", "http://example.test:8081"}) {
            p.setUrl(value);
            assertThrows(IllegalStateException.class, () -> LanguageLearningClientConfiguration.validate(p));
        }

        // 거절 케이스를 확인한 뒤 정상 원격 HTTPS 원점은 허용되는지 대조한다.
        p.setUrl("https://ll.example.test");
        LanguageLearningClientConfiguration.validate(p);
    }
}
