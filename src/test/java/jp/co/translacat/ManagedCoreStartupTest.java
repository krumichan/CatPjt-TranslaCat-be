package jp.co.translacat;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.voice.websocket.service.VoiceConnectionRegistry;
import jp.co.translacat.global.config.DrainReporting;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;

import static org.awaitility.Awaitility.await;

import static org.assertj.core.api.Assertions.assertThat;

/** 합성 H2 사전만 미리 만든 뒤 전체 웹 애플리케이션 기동과 쓰기 없는 준비를 확인한다. */
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "translacat.runtime.scheduling-mode=managed",
        "translacat.runtime.drain-report-enabled=true",
        "translacat.runtime.scheduler-generation=green_01",
        "translacat.image-translation.enabled=true",
        "translacat.image-translation.public-origin=http://127.0.0.1:1",
        "spring.jpa.hibernate.ddl-auto=none",
        "spring.sql.init.mode=never",
        "spring.jpa.generate-ddl=false",
        "spring.flyway.enabled=false",
        "spring.liquibase.enabled=false",
        "server.address=127.0.0.1",
        "spring.main.lazy-initialization=false"
})
class ManagedCoreStartupTest {
    private static Path challenge;

    @LocalServerPort
    private int port;

    // 운영 연결 없이 기동 시 읽는 사전 하나만 준비하고, 이후 DDL과 DML을 감시한다.
    @DynamicPropertySource
    static void prepareDictionary(DynamicPropertyRegistry registry) throws Exception {
        String url = "jdbc:h2:mem:managed;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        try (var conn = DriverManager.getConnection(url, "sa", ""); var stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE japanese_dictionary (id BIGINT PRIMARY KEY, surface VARCHAR(20), "
                    + "reading VARCHAR(20), created_at TIMESTAMP, created_by VARCHAR(50), "
                    + "updated_at TIMESTAMP, updated_by VARCHAR(50))");
            stmt.execute("SET QUERY_STATISTICS TRUE");
        }
        var work = java.nio.file.Files.createTempDirectory(java.nio.file.Path.of("build").toAbsolutePath(), "gate");
        var gate = work.resolve("owner");
        challenge = work.resolve("owner.probe-green_01");
        String synthetic = java.util.UUID.randomUUID().toString();
        registry.add("translacat.image-translation.local-root", () -> work.resolve("images").toString());
        registry.add("translacat.image-translation.asset-secret", () -> synthetic);
        registry.add("translacat.runtime.scheduler-owner-file", gate::toString);
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> "sa");
        registry.add("spring.datasource.password", () -> "");
    }

    // 실제 루프백에서 상태 응답을 확인하고 등록된 작업과 사전 이외의 쓰기를 확인한다.
    @Test
    void startsWithoutSharedWorkers(@Autowired ApplicationContext app, @Autowired JdbcTemplate jdbc)
            throws Exception {
        // 준비
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/health"))
                .GET()
                .build();

        // 실행
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding());

        // 검증
        assertThat(response.statusCode()).isEqualTo(200);
        verifyReport(app.getBean(DrainReporting.class).status());
        assertThat(app.getBean(VoiceConnectionRegistry.class)).isNotNull();
        var tasks = app.getBean(ScheduledAnnotationBeanPostProcessor.class).getScheduledTasks();
        assertThat(tasks).hasSize(15);
        tasks.forEach(task -> task.getTask().getRunnable().run());
        var queries = jdbc.queryForList("SELECT sql_statement FROM information_schema.query_statistics", String.class);
        assertThat(queries).anyMatch(sql -> sql.toLowerCase(java.util.Locale.ROOT).contains("japanese_dictionary"));
        assertThat(queries).noneMatch(sql -> sql.matches("(?is)\\s*(insert|update|delete|merge|drop|create|alter|truncate)\\b.*"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM japanese_dictionary", Long.class)).isZero();
    }

    // 서버에 별도 관리 URL을 열지 않고 현재 프로세스만 아는 일회성 확인 번호로 응답을 찾는다.
    private void verifyReport(Path file) throws Exception {
        String nonce = java.util.UUID.randomUUID().toString().replace("-", "");
        Files.writeString(challenge, nonce);
        var mapper = new ObjectMapper();
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> {
            assertThat(file).isRegularFile();
            var report = mapper.readTree(Files.readAllBytes(file));
            assertThat(report.path("nonce").asText()).isEqualTo(nonce);
            assertThat(report.path("stable").asBoolean()).isTrue();
            assertThat(report.path("uptimeMillis").asLong()).isPositive();
            assertThat(report.at("/counts/ownership").asText()).isEqualTo("ABSENT");
            assertThat(report.at("/counts/requests").asLong()).isPositive();
            assertThat(report.at("/counts/activeRequests").asInt(-1)).isZero();
            assertThat(report.at("/counts/accepted").asLong(-1)).isZero();
            assertThat(report.path("borrowed").asInt(-1)).isZero();
            for (String kind : java.util.List.of("AUTH", "DELETION", "TICKET", "VOICE", "NOTES")) {
                assertThat(report.path("local").path(kind).asBoolean(true)).as(kind).isFalse();
            }
        });
    }
}
