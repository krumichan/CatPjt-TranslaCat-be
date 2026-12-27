package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jp.co.translacat.domain.user.auth.AuthException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AuditArchiveLifecycleTest {
    private static final String ACK_KEY = "synthetic-audit-key-not-for-any-environment";
    private static final String LL_KEY = "synthetic-second-key-not-for-any-environment";
    private static final String ADDRESS = "person@example.invalid";
    private static final Instant REQUESTED = Instant.parse("2026-01-05T11:22:33.123450Z");

    private final ObjectMapper json = new ObjectMapper();
    private final List<HttpServer> sockets = new ArrayList<>();
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager manager;
    private AccountDeletionStore store;
    private TransactionTemplate tx;

    /** 실제 원장과 이관 migration을 작업별 H2 카탈로그에만 적용한다. */
    @BeforeEach
    void prepare() throws IOException {
        var dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;NON_KEYWORDS=USER;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        manager = new DataSourceTransactionManager(dataSource);
        tx = new TransactionTemplate(manager);
        store = new AccountDeletionStore(jdbc);
        jdbc.execute("create table `user` (id bigint primary key)");
        jdbc.update("insert into `user` (id) values (1)");
        migrate("20261023_account_deletion.sql");
    }

    /** 합성 루프백 요청과 인메모리 DB를 이 테스트에서 정리한다. */
    @AfterEach
    void close() {
        sockets.forEach(server -> server.stop(0));
        jdbc.execute("drop all objects");
    }

    @Test
    void disabledLeavesBaselineUntouchedAndAnIncompleteBindingRejectsIntake() throws IOException {
        // 준비: migration 이전에는 종전 카탈로그와 단계만 사용한다.
        var disabled = lifecycle(new MockEnvironment());
        disabled.requireReady();
        var baseline = accept(disabled);

        // 검증: 전환하지 않은 작업에 새 감사 단계를 예약하지 않는다.
        assertThat(store.remaining(baseline.operationId())).noneMatch(step -> AuditArchiveScope.forStep(step).isPresent());

        // 검증: 전환 원장이 설치된 뒤 등록 행이나 원표가 빠지면 신규 요청을 허용하지 않는다.
        createLocalTables();
        migrate("20261227_account_deletion_audit_archives.sql");
        disabled.requireReady();
        jdbc.update("delete from account_deletion_audit_archive_binding where domain='chataudit'");
        assertThatThrownBy(disabled::requireReady).isInstanceOf(AuthException.class);
    }

    @Test
    void activeRoutesAreIndependentAndNeverShareKeysPortsOrGenerations() throws IOException {
        // 준비: 서로 다른 고정 세대와 주소로 두 구 감사 범위만 보관으로 교대한다.
        createLocalTables();
        migrate("20261227_account_deletion_audit_archives.sql");
        move(AuditArchiveScope.CHAT);
        move(AuditArchiveScope.LL);
        var chat = endpoint(AuditArchiveScope.CHAT, ACK_KEY, UnaryOperator.identity());
        var ll = endpoint(AuditArchiveScope.LL, LL_KEY, UnaryOperator.identity());
        var environment = configure(new MockEnvironment(), AuditArchiveScope.CHAT, chat, ACK_KEY);
        configure(environment, AuditArchiveScope.LL, ll, LL_KEY);
        var routing = lifecycle(environment);
        routing.requireReady();

        // 실행 및 검증: 접수는 두 SRC 단계와 각자의 원장 세대를 확정한다.
        var operation = accept(routing);
        assertThat(store.remaining(operation.operationId())).contains("CHAT", "LL",
                AuditArchiveScope.CHAT.step, AuditArchiveScope.LL.step);
        assertThat(routing.clean(AuditArchiveScope.CHAT.step, operation, claim(operation, AuditArchiveScope.CHAT)))
                .isTrue();
        assertThat(routing.clean(AuditArchiveScope.LL.step, operation, claim(operation, AuditArchiveScope.LL)))
                .isTrue();

        // 검증: 설정 일부 누락, 세대·키·포트 교차 및 이미지 키 재사용은 시작 시 거부한다.
        assertThatThrownBy(() -> lifecycle(configure(configure(new MockEnvironment(), AuditArchiveScope.CHAT, chat,
                ACK_KEY), AuditArchiveScope.LL, ll, ACK_KEY))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> lifecycle(configure(configure(new MockEnvironment(), AuditArchiveScope.CHAT, chat,
                ACK_KEY), AuditArchiveScope.LL, chat, LL_KEY))).isInstanceOf(IllegalStateException.class);
        var wrong = configure(new MockEnvironment(), AuditArchiveScope.CHAT, chat, ACK_KEY);
        wrong.setProperty("translacat.archive.chataudit.generation", AuditArchiveScope.LL.generation);
        assertThatThrownBy(() -> lifecycle(wrong)).isInstanceOf(IllegalStateException.class);
        var image = configure(new MockEnvironment(), AuditArchiveScope.CHAT, chat, ACK_KEY);
        image.setProperty("translacat.archive.image.enabled", "true");
        image.setProperty("translacat.archive.image.key", ACK_KEY);
        assertThatThrownBy(() -> lifecycle(image)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> lifecycle(new MockEnvironment()
                .withProperty("translacat.archive.chataudit.enabled", "true")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void retryPinsPreciseCutoffAndRejectsMalformedOrOtherGenerationAcknowledgements() throws IOException {
        var seen = new AtomicReference<JsonNode>();
        var mode = new AtomicInteger();
        var chat = endpoint(AuditArchiveScope.CHAT, ACK_KEY, response -> {
            if (mode.get() == 0) {
                response.put("auditCutoffUtc", "2026-12-27T11:22:34Z");
            } else if (mode.get() == 1) {
                response.put("generation", "chataudit-20261227-v2");
            } else if (mode.get() == 3) {
                response.put("ownerId", "2");
            } else if (mode.get() == 4) {
                response.put("operationId", "10000000-0000-1000-8000-000000000000");
            } else if (mode.get() == 5) {
                response.put("requestedAtUtc", "2026-01-05T11:22:33.123451Z");
            }
            return response;
        }, seen);
        var routing = moveOnlyChat(chat);
        var operation = accept(routing);
        String lease = claim(operation, AuditArchiveScope.CHAT);

        // 실행: 변조된 처리 시각은 200이어도 실패하며 동일 임대로 첫 시각을 보존한다.
        assertThat(routing.clean(AuditArchiveScope.CHAT.step, operation, lease)).isFalse();
        JsonNode first = seen.get();
        Instant cutoff = Instant.parse(first.path("auditCutoffUtc").asText());
        assertThat(cutoff).isAfter(REQUESTED);
        assertThat(cutoff.getNano() % 1000).isZero();
        assertThat(first.path("requestedAtUtc").asText()).isEqualTo(REQUESTED.toString());
        assertThat(first.path("auditIdentity").asText()).isEqualTo(ADDRESS);
        var stored = jdbc.queryForObject("select audit_cutoff_at from account_deletion_audit_archive_task",
                (rs, row) -> rs.getObject(1, LocalDateTime.class));
        assertThat(stored.toInstant(ZoneOffset.UTC)).isEqualTo(cutoff);

        // 검증: 다음 임대에서 세대가 다른 ACK와 늦게 도착한 구 임대는 모두 실패한다.
        store.finish(operation.operationId(), AuditArchiveScope.CHAT.step, lease, false, Instant.now());
        jdbc.update("update account_deletion_step set next_attempt_at=? where operation_id=? and step=?",
                Timestamp.from(Instant.now().minusSeconds(1)), operation.operationId(), AuditArchiveScope.CHAT.step);
        String retry = claim(operation, AuditArchiveScope.CHAT);
        mode.set(1);
        assertThatThrownBy(() -> routing.clean(AuditArchiveScope.CHAT.step, operation, retry))
                .isInstanceOf(AuthException.class);
        assertThat(seen.get()).isEqualTo(first);
        assertThat(routing.clean(AuditArchiveScope.CHAT.step, operation, lease)).isFalse();

        // 검증: 같은 경로의 ACK라도 계정·작업·접수 시각 중 하나가 달라지면 완료하지 않는다.
        for (int invalid = 3; invalid <= 5; invalid++) {
            mode.set(invalid);
            assertThat(routing.clean(AuditArchiveScope.CHAT.step, operation, retry)).isFalse();
        }

        // 검증: 재기동한 Core 인스턴스도 원장에 저장한 기존 요청과 정확히 같은 영수증만 수락한다.
        var restarted = lifecycle(configure(new MockEnvironment(), AuditArchiveScope.CHAT, chat, ACK_KEY));
        mode.set(2);
        assertThat(restarted.clean(AuditArchiveScope.CHAT.step, operation, retry)).isTrue();
        assertThat(seen.get()).isEqualTo(first);
    }

    @Test
    void workerKeepsWrongGenerationPendingAndCompletesOnlyAfterRestartedHandlerAcknowledges() throws IOException {
        // 준비: 일반 단계가 성공해도 구 감사 ACK 세대가 맞지 않는 한 계정과 영수증을 완료할 수 없다.
        var mode = new AtomicInteger();
        var seen = new AtomicReference<JsonNode>();
        var chat = endpoint(AuditArchiveScope.CHAT, ACK_KEY, response -> {
            if (mode.get() == 0) {
                response.put("generation", "chataudit-20261227-v2");
            }
            return response;
        }, seen);
        var routing = moveOnlyChat(chat);
        var operation = accept(routing);
        jdbc.update("update `user` set account_state='DELETION_PENDING' where id=1");
        var personal = mock(AccountDeletionPersonalData.class);
        var remote = mock(AccountDeletionRemoteClients.class);
        when(remote.delete(anyString(), any())).thenReturn(true);
        when(personal.clean(any())).thenReturn(true);
        when(personal.cleanObjects(anyString())).thenReturn(true);
        var properties = new AccountDeletionProperties();
        properties.setWorkerEnabled(true);

        // 실행: 최초 ACK를 거부하고 동일 작업이 다음 임대에서만 다시 보내지게 한다.
        var worker = new AccountDeletionWorker(properties, store, remote, personal, jdbc, manager, routing);
        worker.process(operation.operationId());
        JsonNode first = seen.get();
        assertThat(store.remaining(operation.operationId())).containsExactly(AuditArchiveScope.CHAT.step);
        assertThat(store.operation(operation.operationId(), false).orElseThrow().status()).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("select account_state from `user` where id=1", String.class))
                .isEqualTo("DELETION_PENDING");

        // 검증: 재기동한 올바른 처리기의 영수증이 확정된 후에만 PII와 원장의 완료 시각을 정리한다.
        jdbc.update("update account_deletion_step set next_attempt_at=? where operation_id=? and step=?",
                Timestamp.from(Instant.now().minusSeconds(1)), operation.operationId(), AuditArchiveScope.CHAT.step);
        mode.set(1);
        var restarted = lifecycle(configure(new MockEnvironment(), AuditArchiveScope.CHAT, chat, ACK_KEY));
        new AccountDeletionWorker(properties, store, remote, personal, jdbc, manager, restarted)
                .process(operation.operationId());
        assertThat(seen.get()).isEqualTo(first);
        var completed = store.operation(operation.operationId(), false).orElseThrow();
        assertThat(completed.status()).isEqualTo("COMPLETED");
        assertThat(completed.auditIdentity()).isNull();
        assertThat(jdbc.queryForObject("select account_state from `user` where id=1", String.class)).isEqualTo("DELETED");
    }

    @Test
    void restoredOrMissingHandlerAndMissingStepNeverLoseTheRecordedObligation() throws IOException {
        var chat = endpoint(AuditArchiveScope.CHAT, ACK_KEY, UnaryOperator.identity());
        var routing = moveOnlyChat(chat);
        var operation = accept(routing);

        // 준비: 일반 정리는 끝났으나 감사 위임 단계는 원장에 남아 있다.
        jdbc.update("update account_deletion_step set status='COMPLETED' where step not like 'SRC:%'");
        var properties = new AccountDeletionProperties();
        properties.setWorkerEnabled(true);
        var personal = mock(AccountDeletionPersonalData.class);
        var remote = mock(AccountDeletionRemoteClients.class);
        var worker = new AccountDeletionWorker(properties, store, remote, personal, jdbc, manager, routing);

        // 실행·검증: 복원 중 원표가 다시 보이거나 핸들러를 제거하면 새 접수와 원격 실행을 보류한다.
        var disabled = lifecycle(new MockEnvironment());
        assertThatThrownBy(disabled::requireReady).isInstanceOf(AuthException.class);
        String lease = claim(operation, AuditArchiveScope.CHAT);
        assertThat(disabled.clean(AuditArchiveScope.CHAT.step, operation, lease)).isFalse();
        jdbc.execute("create table chat_message (id bigint primary key)");
        assertThatThrownBy(routing::requireReady).isInstanceOf(AuthException.class);
        assertThat(routing.clean(AuditArchiveScope.CHAT.step, operation, lease)).isFalse();

        // 검증: 단계가 사라진 불완전한 복원에서는 실제 워커도 Core 최종 완료를 쓰지 않는다.
        jdbc.update("delete from account_deletion_step where step=?", AuditArchiveScope.CHAT.step);
        worker.process(operation.operationId());
        assertThat(store.operation(operation.operationId(), false).orElseThrow().status()).isEqualTo("PENDING");
        assertThat(routing.canComplete(operation.operationId())).isFalse();

        // 검증: 원표를 다시 옮겨도 task와 단계가 모두 빠진 작업은 실행·완료되지 않는다.
        jdbc.execute("drop table chat_message");
        jdbc.update("delete from account_deletion_audit_archive_task where operation_id=?", operation.operationId());
        assertThat(routing.canProcess(operation.operationId())).isFalse();
        worker.process(operation.operationId());
        assertThat(routing.canComplete(operation.operationId())).isFalse();
        assertThat(store.operation(operation.operationId(), false).orElseThrow().status()).isEqualTo("PENDING");

        // 검증: 다른 세대나 꺼진 바인딩을 현재 핸들러 대신 적용하지 않는다.
        assertThatThrownBy(() -> jdbc.update(
                "update account_deletion_audit_archive_binding set generation='chataudit-20261227-v2'"
                        + " where domain='chataudit'")).isInstanceOf(RuntimeException.class);
        jdbc.update("update account_deletion_audit_archive_binding set generation=null where domain='chataudit'");
        assertThatThrownBy(routing::requireReady).isInstanceOf(AuthException.class);
    }

    // 테스트 SQL은 실제 migration의 제약을 사용하고 MySQL에서만 필요한 구문을 제외한다.
    private void migrate(String filename) throws IOException {
        String sql = Files.readString(Path.of("scripts/sql", filename))
                .replaceAll("(?m)^--.*$", "")
                .replaceAll("(?m)^\\s*INDEX .*\\n", "")
                .replaceAll(",\\s*\\)", ")")
                .replace("ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin", "")
                .replace("ENGINE=InnoDB", "");
        for (String statement : sql.split(";")) {
            if (!statement.isBlank()) {
                jdbc.execute(statement);
            }
        }
    }

    // 고정 범위의 실제 이동을 H2 기본표의 존재 여부로만 재현한다.
    private void createLocalTables() {
        for (var scope : AuditArchiveScope.values()) {
            scope.tables.forEach(name -> jdbc.execute("create table " + name + " (id bigint primary key)"));
        }
    }

    // 활성 세대는 원표 이동이 끝난 뒤 별도 소유자에게만 등록한다.
    private void move(AuditArchiveScope scope) {
        scope.tables.forEach(name -> jdbc.execute("drop table " + name));
        jdbc.update("update account_deletion_audit_archive_binding set generation=? where domain=?",
                scope.generation, scope.domain);
    }

    private AuditArchiveLifecycle moveOnlyChat(String origin) throws IOException {
        createLocalTables();
        migrate("20261227_account_deletion_audit_archives.sql");
        move(AuditArchiveScope.CHAT);
        return lifecycle(configure(new MockEnvironment(), AuditArchiveScope.CHAT, origin, ACK_KEY));
    }

    // 제품 접수와 같은 트랜잭션 및 실제 작업 원장에 감사 단계를 고정한다.
    private AccountDeletionStore.Operation accept(AuditArchiveLifecycle routing) {
        String id = UUID.randomUUID().toString();
        return tx.execute(status -> {
            store.create(id, 1, DeletionTokens.issue(), ADDRESS, REQUESTED);
            routing.register(id, REQUESTED);
            return store.operation(id, false).orElseThrow();
        });
    }

    private String claim(AccountDeletionStore.Operation operation, AuditArchiveScope scope) {
        String lease = UUID.randomUUID().toString();
        assertThat(store.claim(operation.operationId(), scope.step, lease, Instant.now())).isTrue();
        return lease;
    }

    private AuditArchiveLifecycle lifecycle(MockEnvironment environment) {
        return new AuditArchiveLifecycle(jdbc, store, manager, environment);
    }

    private MockEnvironment configure(MockEnvironment env, AuditArchiveScope scope, String origin, String key) {
        String prefix = "translacat.archive." + scope.domain + ".";
        return env.withProperty(prefix + "enabled", "true").withProperty(prefix + "origin", origin)
                .withProperty(prefix + "key", key).withProperty(prefix + "generation", scope.generation);
    }

    private String endpoint(AuditArchiveScope scope, String key, UnaryOperator<com.fasterxml.jackson.databind.node.ObjectNode> ack)
            throws IOException {
        return endpoint(scope, key, ack, new AtomicReference<>());
    }

    // 운영 서비스 대신 고정 루프백의 인증·요청 형식과 변조된 응답 경계를 관찰한다.
    private String endpoint(AuditArchiveScope scope, String key,
            UnaryOperator<com.fasterxml.jackson.databind.node.ObjectNode> ack, AtomicReference<JsonNode> seen)
            throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/internal/v1/archive/capability", exchange -> {
            int status = key.equals(exchange.getRequestHeaders().getFirst("X-Archive-Key")) ? 200 : 401;
            respond(exchange, status, json.createObjectNode().put("version", "archive-v1")
                    .put("domain", scope.domain).put("generation", scope.generation).put("ready", true));
        });
        server.createContext("/internal/v1/archive/deletions", exchange -> {
            if (!key.equals(exchange.getRequestHeaders().getFirst("X-Archive-Key"))) {
                respond(exchange, 401, json.createObjectNode());
                return;
            }
            JsonNode incoming = json.readTree(exchange.getRequestBody());
            seen.set(incoming);
            if (incoming.size() != 7 || !scope.domain.equals(incoming.path("domain").textValue())
                    || !scope.generation.equals(incoming.path("generation").textValue())
                    || !ADDRESS.equals(incoming.path("auditIdentity").textValue())) {
                respond(exchange, 400, json.createObjectNode());
                return;
            }
            var result = json.createObjectNode().put("version", "archive-v1").put("domain", scope.domain)
                    .put("generation", scope.generation).put("complete", true);
            for (String name : List.of("ownerId", "operationId", "requestedAtUtc", "auditCutoffUtc")) {
                result.set(name, incoming.path(name));
            }
            respond(exchange, 200, ack.apply(result));
        });
        sockets.add(server);
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void respond(HttpExchange exchange, int status, JsonNode result) throws IOException {
        byte[] body = result.toString().getBytes(StandardCharsets.UTF_8);
        try (exchange) {
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }
}
