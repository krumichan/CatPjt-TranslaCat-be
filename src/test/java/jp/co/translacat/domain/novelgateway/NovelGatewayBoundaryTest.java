package jp.co.translacat.domain.novelgateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.infrastructure.novel.client.NovelCatalogSourceAdapter;
import jp.co.translacat.infrastructure.novel.client.NovelGatewayException;
import jp.co.translacat.infrastructure.novel.client.NovelServiceClient;
import jp.co.translacat.novel.application.CatalogFacade;
import jp.co.translacat.novel.application.NovelFacade;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class NovelGatewayBoundaryTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final NovelServiceClient client = mock(NovelServiceClient.class);

    // 원격 구성에 내장 Facade나 Core 수집기가 없어도 기동하고, 실패한 쓰기를 재전송하지 않는다.
    @Test
    void remoteStartsWithoutEmbeddedReaderCatalogOrAudio() {
        var context = new ApplicationContextRunner()
                .withPropertyValues("novel.gateway.native-enabled=true")
                .withBean(NovelServiceClient.class, () -> client)
                .withUserConfiguration(NovelEmbeddedService.class, NovelRemoteService.class,
                        NovelCatalogCommandService.class, NovelCatalogSourceAdapter.class,
                        NovelAudioPreparationController.class, NovelRemotePreparationController.class,
                        NovelVoiceController.class);
        var command = new NovelCatalogRequest("SEARCH", null, null, "猫", 1, "ko", "request");
        String path = "/internal/v1/novel/catalog/syosyetu/snapshots";
        when(client.postCatalog(7L, path, command)).thenThrow(new NovelGatewayException(503, "UNAVAILABLE", true));

        // 기동과 실제 명령 실행을 함께 확인한다. 지연 생성된 내장 어댑터 의존도 없어야 한다.
        context.run(beans -> {
            assertThat(beans).hasSingleBean(NovelGateway.class).hasSingleBean(NovelRemotePreparationController.class)
                    .doesNotHaveBean(NovelEmbeddedService.class).doesNotHaveBean(NovelCatalogSourceAdapter.class)
                    .doesNotHaveBean(NovelAudioPreparationController.class);
            var service = beans.getBean(NovelCatalogCommandService.class);
            assertThatThrownBy(() -> service.start(7L, "syosyetu", command)).hasMessage("UNAVAILABLE");
            verify(client).postCatalog(7L, path, command);
        });
    }

    // 설정이 빠진 기존 구성은 내장 리더가 담당하고, 원격에서만 지원할 새 음성을 거절한다.
    @Test
    void defaultRemainsEmbeddedAndKeepsVoiceValidation() {
        var context = new ApplicationContextRunner()
                .withBean(NovelFacade.class, () -> mock(NovelFacade.class))
                .withBean(CatalogFacade.class, () -> mock(CatalogFacade.class))
                .withBean(ObjectMapper.class, () -> mapper)
                .withUserConfiguration(NovelEmbeddedService.class, NovelRemoteService.class);
        var address = new NovelReaderAddress("syosetu", "n123aa", "0");
        var request = new NovelReaderCommandService.AudioRequest("rev", "part", "ja", 0, "ko", "future");

        // 같은 DTO가 원격에서는 서버 정책으로 전달되는지도 비교한다.
        context.run(beans -> {
            assertThat(beans).hasSingleBean(NovelGateway.class).hasSingleBean(NovelEmbeddedService.class);
            assertThatThrownBy(() -> beans.getBean(NovelGateway.class).audio(7L, address, request))
                    .hasMessage("NOVEL_AUDIO_VOICE_INVALID");
        });
        new NovelRemoteService(client).audio(7L, address, request);
        verify(client).post(7L, "/internal/v1/novel/syosyetu/n123aa/episodes/short/audio", request);
    }

    // 내장 엔진은 선행 구간 완료 여부를 알 수 없다. 합성을 시작하기 전에 기존 409를 반환한다.
    @Test
    void embeddedReadAheadRejectsBeforeSynthesis() {
        var reader = mock(NovelFacade.class);
        var service = new NovelEmbeddedService(reader, mock(CatalogFacade.class), mapper);
        var address = new NovelReaderAddress("syosetu", "n123aa", "1");
        var request = new NovelReaderCommandService.AudioRequest(
                "rev", "next", "ja", 0, "ko", "qwen-prepared-01", 3000, 0, "first");

        // 사용자 요청의 순서를 바꿀 수 있는 단독 합성이나 원격 재전송이 없어야 한다.
        assertThatThrownBy(() -> service.audio(7L, address, request))
                .hasMessage("NOVEL_AUDIO_READ_AHEAD_UNAVAILABLE");
        verifyNoInteractions(reader);
    }

    // 클라이언트 빈이 이미 있어도 제목 전환 설정을 생략하거나 하나만 켜면 기존 조회를 유지한다.
    @Test
    void localTitlesRemainAvailableUntilBothFlagsAreEnabled() {
        var db = historyDatabase();
        db.execute("CREATE TABLE novel(id INT,platform_id INT,identifier VARCHAR(32),title VARCHAR(128))");
        db.execute("CREATE TABLE episode(novel_id INT,identifier VARCHAR(32),title VARCHAR(128))");
        db.update("INSERT INTO novel VALUES (11,1,'n123aa','既存作品')");
        db.update("INSERT INTO episode VALUES (11,'2','既存回')");
        String nativeOn = "novel.gateway.native-enabled=true";
        String originsOn = "novel.gateway.remote-origins-enabled=true";

        // 회차 제목이 없으면 본인 기록만 사용하고, 저장된 원제는 그대로 표시한다.
        try (var actor = mockStatic(NovelReaderFacade.class)) {
            actor.when(NovelReaderFacade::actor).thenReturn(7L);
            for (var context : List.of(originsContext(db, nativeOn),
                    originsContext(db, nativeOn, "novel.gateway.remote-origins-enabled=false"),
                    originsContext(db, "novel.gateway.native-enabled=false", originsOn))) {
                context.run(beans -> {
                    var controller = beans.getBean(NovelWordbookOrigins.class);
                    var result = controller.lookup(List.of("syosetu/n123aa/1", "syosetu/n123aa/2"))
                                         .getBody().getBody();
                    assertThat(result)
                            .containsEntry("syosetu/n123aa/1", new NovelWordbookOrigins.Titles("既存作品", "本人"))
                            .containsEntry("syosetu/n123aa/2", new NovelWordbookOrigins.Titles("既存作品", "既存回"));
                });
            }
            verifyNoInteractions(client);
        }
    }

    // 두 설정을 켠 Core는 소설 테이블 없이 원격 공개 제목과 계정별 이력을 결합한다.
    @Test
    void remoteTitlesBatchOnceAndUseOnlyActorHistory() {
        var db = historyDatabase();
        String first = "syosetu/n123aa/1";
        String second = "syosyetu/n123aa/2";
        String path = "/internal/v1/novel/wordbook/origins";
        var reply = mapper.createObjectNode();
        reply.putObject(first).put("work", "作品");
        reply.putObject("ignored").put("work", "対象外");
        when(client.post(7L, path, Set.of(first, second))).thenReturn(reply);

        // 중복과 잘못된 출처를 제거하고, 응답에 요청하지 않은 출처나 타인 기록이 노출되지 않는지 본다.
        try (var actor = mockStatic(NovelReaderFacade.class)) {
            actor.when(NovelReaderFacade::actor).thenReturn(7L);
            originsContext(db, "novel.gateway.native-enabled=true", "novel.gateway.remote-origins-enabled=true")
                    .run(beans -> {
                        var controller = beans.getBean(NovelWordbookOrigins.class);
                        var result = controller.lookup(List.of(first, first, second, "invalid")).getBody().getBody();
                        assertThat(result).containsOnlyKeys(first, second)
                                .containsEntry(first, new NovelWordbookOrigins.Titles("作品", "本人"))
                                .containsEntry(second, new NovelWordbookOrigins.Titles("", ""));
                    });
            verify(client).post(7L, path, Set.of(first, second));
        }
    }

    // 미지원 라우트와 일시 장애 때는 재요청이나 소설 테이블 조회 없이 개인 기록만 반환한다.
    @Test
    void unavailableOriginsUseOnlyActorHistoryWithoutRetries() {
        var db = historyDatabase();
        var controller = new NovelWordbookOrigins(db, Optional.of(client), true, true);
        String first = "syosetu/n123aa/1";
        String second = "syosetu/n123aa/2";
        String path = "/internal/v1/novel/wordbook/origins";
        when(client.post(7L, path, Set.of(first, second)))
                .thenThrow(new NovelGatewayException(404, "ROUTE_NOT_FOUND", false))
                .thenThrow(new NovelGatewayException(502, "NOVEL_GATEWAY_UNAVAILABLE", true))
                .thenThrow(new NovelGatewayException(503, "NOVEL_DEPENDENCY_UNAVAILABLE", true))
                .thenThrow(new NovelGatewayException(504, "NOVEL_GATEWAY_TIMEOUT", true));

        // 타인의 더 최근 작품명·회차명은 반환하지 않으며 이력이 없는 키도 유지한다.
        try (var actor = mockStatic(NovelReaderFacade.class)) {
            actor.when(NovelReaderFacade::actor).thenReturn(7L);
            for (int i = 0; i < 4; i++) {
                var response = controller.lookup(List.of(first, second));
                assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
                assertThat(response.getBody().getBody()).containsOnlyKeys(first, second)
                        .containsEntry(first, new NovelWordbookOrigins.Titles("", "本人"))
                        .containsEntry(second, new NovelWordbookOrigins.Titles("", ""));
                verify(client, times(i + 1)).post(7L, path, Set.of(first, second));
            }
        }
    }

    // 위임 인증·권한 실패와 입력 오류는 이력으로 대체하지 않고 원래 공개 계약대로 전파한다.
    @Test
    void remoteAuthorizationAndInputErrorsNeverReadHistory() {
        var db = mock(JdbcTemplate.class);
        var controller = new NovelWordbookOrigins(db, Optional.of(client), true, true);
        String source = "syosetu/n123aa/1";
        String path = "/internal/v1/novel/wordbook/origins";
        var failures = List.of(new NovelGatewayException(401, "UNAUTHORIZED", false),
                new NovelGatewayException(403, "NOVEL_ADMIN_REQUIRED", false),
                new NovelGatewayException(502, "NOVEL_INTERNAL_AUTH_FAILED", false),
                new NovelGatewayException(404, "NOVEL_NOT_FOUND", false),
                new NovelGatewayException(400, "NOVEL_REQUEST_INVALID", false));

        // 운영 클라이언트가 내부 401·403을 변환한 502도 같은 예외 객체로 전달해야 한다.
        try (var actor = mockStatic(NovelReaderFacade.class)) {
            actor.when(NovelReaderFacade::actor).thenReturn(7L);
            for (var failure : failures) {
                doThrow(failure).when(client).post(7L, path, Set.of(source));
                assertThatThrownBy(() -> controller.lookup(List.of(source))).isSameAs(failure);
            }
            verifyNoInteractions(db);
        }
    }

    // 두 경로 모두 Core 권한 검사를 원격 호출과 SQL보다 먼저 실행한다.
    @Test
    void missingCoreAuthorityBlocksBothModesBeforeLookup() {
        var db = mock(JdbcTemplate.class);
        var denial = new NovelGatewayException(404, "NOVEL_NOT_FOUND", false);

        // 숨김 응답이 이력 보완으로 바뀌거나 외부 요청으로 이어지지 않아야 한다.
        try (var actor = mockStatic(NovelReaderFacade.class)) {
            actor.when(NovelReaderFacade::actor).thenThrow(denial);
            for (boolean enabled : List.of(false, true)) {
                var controller = new NovelWordbookOrigins(db, Optional.of(client), true, enabled);
                assertThatThrownBy(() -> controller.lookup(List.of("syosetu/n123aa/1"))).isSameAs(denial);
            }
            verifyNoInteractions(client, db);
        }
    }

    // 원격 빈의 존재와 무관하게 실제 Spring 설정값과 기본값을 검증한다.
    private ApplicationContextRunner originsContext(JdbcTemplate db, String... properties) {
        return new ApplicationContextRunner()
                .withPropertyValues(properties)
                .withBean(JdbcTemplate.class, () -> db)
                .withBean(NovelServiceClient.class, () -> client)
                .withUserConfiguration(NovelWordbookOrigins.class);
    }

    // 소설 테이블을 의도적으로 만들지 않아 활성 경로의 우발적인 공용 DB 접근도 실패하게 한다.
    private JdbcTemplate historyDatabase() {
        var db = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        db.execute("CREATE TABLE platform(id INT,code VARCHAR(32))");
        db.execute("CREATE TABLE recent_view(platform_id INT,novel_id VARCHAR(32),episode_id VARCHAR(32),"
                + "user_id BIGINT,recent_view_type VARCHAR(16),title VARCHAR(128),viewed_at INT)");

        // 조회 대상보다 다른 계정의 이력을 최신으로 두어 사용자 조건 누락을 검출한다.
        db.update("INSERT INTO platform VALUES (1,'SYOSETU')");
        db.update("INSERT INTO recent_view VALUES (1,'n123aa','1',7,'EPISODE','本人',1),"
                + "(1,'n123aa','1',8,'EPISODE','他人',2),(1,'n123aa',NULL,8,'NOVEL','秘密',2)");
        return db;
    }
}
