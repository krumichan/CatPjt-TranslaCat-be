package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 기존 SRC:ACCOUNTBOOK 소유자를 유지하면서 동결된 구 장부의 처리를 보관 서비스에 위임한다. */
@Component
@ConditionalOnProperty(name = "translacat.archive.accountbook-legacy.enabled", havingValue = "true")
public class CoreArchiveBookBridge implements AccountDeletionDomainCleanup {
    private static final String PREFIX = "/internal/v1/archive/accountbook-legacy/";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final URI origin;
    private final String key;
    private final String generation;
    private final AccountbookArchiveDisposition v6;
    private ReplicaCloseRelay replicaClose;

    /** 복제 비교 구성이 켜졌을 때만 기존 방향과 분리된 중계를 함께 사용한다. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void installReplicaClose(ReplicaCloseRelay relay) {
        this.replicaClose = relay;
    }
    private final ObjectMapper json = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    /** 기존 전용판 방향 주소·키와 별도의 보관 주소·키를 받는다. */
    public CoreArchiveBookBridge(JdbcTemplate jdbc, PlatformTransactionManager manager,
            @Value("${translacat.archive.accountbook-legacy.origin}") URI origin,
            @Value("${translacat.archive.accountbook-legacy.key}") String key,
            @Value("${translacat.archive.accountbook-legacy.generation}") String generation,
            FeatureAccountDeletionProperties features) {
        if (!validOrigin(origin) || key.length() < 32 || key.length() > 256
                || !key.matches("[!-~]+") || !generation.matches("accountbook-[0-9]{8}-v[1-9][0-9]{0,6}")) {
            throw new IllegalArgumentException("Invalid legacy accountbook archive configuration");
        }
        if (features.accountbook() != null && key.equals(features.accountbook().key())) {
            throw new IllegalArgumentException("Accountbook Archive and V6 require separate direction keys");
        }
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
        this.origin = origin;
        this.key = key;
        this.generation = generation;
        this.v6 = new AccountbookArchiveDisposition(features.accountbook());
    }

    @Override
    public String domain() {
        return "ACCOUNTBOOK";
    }

    /** 이관이 끝나 원표가 사라졌고 보관 세대와 신규 원장이 사용 가능할 때만 접수를 허용한다. */
    @Override
    public void requireReady() {
        CoreBookArchiveOwnership.requireArchive(jdbc, generation);
        jdbc.queryForObject("select count(*) from core_book_bridge_flight where 1=0", Integer.class);
        jdbc.queryForObject("select count(*) from core_book_bridge_pin where 1=0", Integer.class);
        JsonNode ready = exchange("capability", json.createObjectNode().put("generation", generation));
        if (ready == null || ready.size() != 2 || !ready.path("ready").isBoolean() || !ready.path("ready").booleanValue()
                || !generation.equals(ready.path("generation").textValue())) {
            throw new IllegalStateException("Legacy accountbook archive is not ready");
        }
    }

    /** 양도·폐쇄와 별도 감사 완료를 확인한다. 같은 업무 작업과 시각을 재시도에도 유지한다. */
    @Override
    public boolean clean(AccountDeletionStore.Operation operation) {
        CoreBookArchiveOwnership.requireArchivedRegistration(jdbc, operation.operationId(), generation);
        Flight active = flight(operation, "DATA");
        if (active == null || !"DONE".equals(active.state())) {
            if (active != null && "OPEN".equals(active.state()) && settleRemote(operation, active)) {
                return processAudit(operation);
            }

            // 두 서비스의 응답 읽기에는 Core DB 잠금이 없다. 계획을 받은 뒤만 후보 계정을 예약한다.
            ObjectNode proof = numericProof(operation);
            if (proof == null) {
                return false;
            }
            if (replicaClose != null) {
                var receipts = replicaClose.receipts(operation, generation, proof,
                        exchange("replica-permits", binding(operation, "DATA")));
                if (receipts == null) {
                    return false;
                }
                if (!receipts.isEmpty()) {
                    proof.set("_replicaReceipts", receipts);
                }
            }
            JsonNode plan = exchange("plan", binding(operation, "DATA"));
            active = reserve(operation, "DATA", plan, proof);
            if (active == null || !apply(operation, active, proof)) {
                return false;
            }
        }
        return processAudit(operation);
    }

    /** 전용판의 기존 삭제 단계 앞에서 같은 작업의 비교 승인을 확정한다. */
    boolean prepareReplicaClose(AccountDeletionStore.Operation operation) {
        CoreBookArchiveOwnership.requireArchivedRegistration(jdbc, operation.operationId(), generation);
        JsonNode permits = exchange("replica-reserve", binding(operation, "DATA"));
        if (replicaClose == null) {
            return permits != null && permits.isArray() && permits.isEmpty();
        }
        return replicaClose.prepare(operation, generation, permits);
    }

    // 현재 전용판의 같은 작업 완료·V6 귀속을 기존 전용 키로 검증한다.
    private ObjectNode numericProof(AccountDeletionStore.Operation operation) {
        ObjectNode proof = v6.read(operation, operation.operationId());
        if (proof == null) {
            return null;
        }
        proof.remove("ownerId");
        proof.put("userId", operation.userId());
        for (JsonNode raw : proof.withArray("books")) {
            ObjectNode decision = (ObjectNode) raw;
            decision.put("bookId", Long.parseLong(decision.path("bookId").textValue()));
            if (!decision.path("successorId").isNull()) {
                decision.put("successorId", Long.parseLong(decision.path("successorId").textValue()));
            }
        }
        return proof;
    }

    // 원본이 동결된 뒤에는 첫 감사 기준 시각을 고정한다. 원문은 기존 Core 접수 레코드에만 남긴다.
    private boolean processAudit(AccountDeletionStore.Operation operation) {
        if (operation.auditIdentity() == null || operation.auditIdentity().isBlank()) {
            return false;
        }
        Flight active = flight(operation, "AUDIT");
        if (active != null) {
            if ("DONE".equals(active.state())) {
                return verifyCompletedAudit(operation);
            }
            if (settleRemote(operation, active)) {
                return true;
            }
        }
        active = reserve(operation, "AUDIT", null, null);
        return active != null && apply(operation, active, null);
    }

    /** 같은 영수증으로도 현재 보관본에 미처리 값이 복귀했는지 확인한다. */
    boolean verifyCompletedAudit(AccountDeletionStore.Operation operation) {
        CoreBookArchiveOwnership.requireArchivedRegistration(jdbc, operation.operationId(), generation);
        Flight audit = flight(operation, "AUDIT");
        if (audit == null || !"DONE".equals(audit.state()) || operation.auditIdentity() == null) {
            return false;
        }
        JsonNode result = exchange("status", fullCommand(operation, audit));
        return matches(operation, audit, result) && "DONE".equals(result.path("state").textValue());
    }

    // Core 등록 및 실제 설정의 세대 일치를 확인하는 데 사용한다.
    String boundGeneration() {
        return generation;
    }

    // 응답 유실은 ABSENT만으로 해결하지 않는다. 취소 또는 커밋의 영속 확인 후에만 예약을 해제한다.
    private boolean settleRemote(AccountDeletionStore.Operation op, Flight active) {
        if (!"OPEN".equals(active.state())) {
            return "DONE".equals(active.state());
        }
        ObjectNode cmd = fullCommand(op, active);
        if (cmd == null) {
            return false;
        }
        JsonNode result = exchange("status", cmd);
        if (matches(op, active, result) && "ABSENT".equals(result.path("state").textValue())) {
            result = exchange("cancel", cmd);
        }
        return retireIfTerminal(op, active, result);
    }

    // 새 결과는 현재 시도 티켓과 일치해야 하며, 오류 시 같은 티켓의 조회를 다음 임대에 맡긴다.
    private boolean apply(AccountDeletionStore.Operation op, Flight flight, ObjectNode proof) {
        if (!"OPEN".equals(flight.state())) {
            return "DONE".equals(flight.state());
        }
        if ("DATA".equals(flight.phase()) && (proof == null || !flight.proof().equals(proof.toString()))) {
            return false;
        }
        ObjectNode payload = fullCommand(op, flight);
        return payload != null && retireIfTerminal(op, flight, exchange("apply", payload));
    }

    // 후보 계정 상태를 숫자 순서로 잠가 읽고, 구 장부 단계끼리만 순서를 예약한다.
    // 예약은 새 탈퇴 접수나 다른 업무 단계의 계정 변경을 차단하지 않는다.
    private Flight reserve(AccountDeletionStore.Operation op, String phase, JsonNode plan, ObjectNode proof) {
        List<Long> candidates = "DATA".equals(phase) ? candidates(op, plan) : List.of();
        if ("DATA".equals(phase) && candidates.isEmpty()) {
            return null;
        }
        return tx.execute(status -> {
            lockOperation(op);
            Flight prior = flight(op, phase);
            if (prior != null && !"CANCELED".equals(prior.state())) {
                return prior;
            }
            String ticket = UUID.randomUUID().toString();
            ObjectNode accounts = json.createObjectNode();
            for (long id : candidates) {
                String observed = jdbc.queryForObject("select account_state from `user` where id=? for update",
                        String.class, id);
                if (id == op.userId() && !"DELETION_PENDING".equals(observed)) {
                    throw new IllegalStateException("Accountbook owner is not pending deletion");
                }
                if (!List.of("ACTIVE", "DELETION_PENDING", "DELETED").contains(observed)) {
                    throw new IllegalStateException("Unknown account state for legacy accountbook");
                }
                accounts.put(Long.toString(id), "DELETED".equals(observed) ? "INACTIVE" : observed);
                jdbc.update("insert into core_book_bridge_pin (user_id,operation_id,ticket) values (?,?,?)",
                        id, op.operationId(), ticket);
            }

            // 이미 사용한 시도로 되돌아가지 않는다. 감사 취소 후에도 원래 시각을 재사용한다.
            String scope = plan == null ? null : plan.path("scope").textValue();
            Instant cutoff = "DATA".equals(phase) ? null : prior == null
                    ? Instant.now().truncatedTo(ChronoUnit.MICROS) : prior.cutoff();
            String frozenProof = proof == null ? null : proof.toString();
            long attempt = prior == null ? 1 : prior.attempt() + 1;
            if (prior == null) {
                jdbc.update("""
                        insert into core_book_bridge_flight
                        (operation_id,phase,generation,attempt,ticket,state,scope,accounts,v6_proof,audit_cutoff)
                        values (?,?,?,?,?,'OPEN',?,?,?,?)
                        """, op.operationId(), phase, generation, attempt, ticket, scope, accounts.toString(),
                        frozenProof, cutoff == null ? null : Timestamp.from(cutoff));
            } else {
                jdbc.update("""
                        update core_book_bridge_flight set attempt=?,ticket=?,state='OPEN',scope=?,accounts=?,v6_proof=?
                        where operation_id=? and phase=? and generation=? and state='CANCELED'
                        """, attempt, ticket, scope, accounts.toString(), frozenProof, op.operationId(), phase, generation);
            }
            return new Flight(phase, attempt, ticket, "OPEN", scope, accounts.toString(), frozenProof, cutoff);
        });
    }

    // 같은 접수·세대를 잠가 중복 worker의 오래된 결과가 새 시도의 예약을 풀지 못하게 한다.
    private boolean retireIfTerminal(AccountDeletionStore.Operation op, Flight active, JsonNode result) {
        if (!matches(op, active, result)) {
            return false;
        }
        String state = result.path("state").textValue();
        if (!"DONE".equals(state) && !"CANCELED".equals(state)) {
            return false;
        }
        return Boolean.TRUE.equals(tx.execute(status -> {
            lockOperation(op);
            Flight prior = flight(op, active.phase());
            if (prior == null || prior.attempt() != active.attempt() || !prior.ticket().equals(active.ticket())) {
                return false;
            }
            if ("OPEN".equals(prior.state())) {
                jdbc.update("""
                        update core_book_bridge_flight set state=?,accounts=null,v6_proof=null
                        where operation_id=? and phase=? and generation=? and ticket=?
                        """, state, op.operationId(), active.phase(), generation, active.ticket());
                jdbc.update("delete from core_book_bridge_pin where operation_id=? and ticket=?",
                        op.operationId(), active.ticket());
            } else if (!state.equals(prior.state())) {
                return false;
            }
            return "DONE".equals(state);
        }));
    }

    // 이미 최종 완료되었거나 다른 계정으로 교체된 Core 원장은 수정하지 않는다.
    private void lockOperation(AccountDeletionStore.Operation op) {
        String state = jdbc.queryForObject("""
                select status from account_deletion_operation where operation_id=? and user_id=?
                and requested_at=? for update
                """, String.class, op.operationId(), op.userId(), Timestamp.from(op.requestedAtUtc()));
        if (!"PENDING".equals(state)) {
            throw new IllegalStateException("Legacy accountbook operation is not pending");
        }
        CoreBookArchiveOwnership.requireArchivedRegistration(jdbc, op.operationId(), generation);
    }

    // 다른 세대로 자동 재결합하지 않는다. 복원·세대 변경은 이전 완료 영수증과 먼저 조정한다.
    private Flight flight(AccountDeletionStore.Operation op, String phase) {
        var rows = jdbc.query("""
                select generation,attempt,ticket,state,scope,accounts,v6_proof,audit_cutoff
                from core_book_bridge_flight where operation_id=? and phase=?
                """, (row, number) -> {
                    if (!generation.equals(row.getString("generation"))) {
                        throw new IllegalStateException("Legacy accountbook generation changed during deletion");
                    }
                    Timestamp cutoff = row.getTimestamp("audit_cutoff");
                    return new Flight(phase, row.getLong("attempt"), row.getString("ticket"), row.getString("state"),
                            row.getString("scope"), row.getString("accounts"), row.getString("v6_proof"),
                            cutoff == null ? null : cutoff.toInstant());
                }, op.operationId(), phase);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    // 인증된 계획의 후보 지도 전체를 확인한다. 잘린 목록, 중복, 다른 계정이면 보류한다.
    private List<Long> candidates(AccountDeletionStore.Operation operation, JsonNode plan) {
        if (plan == null || !plan.path("scope").asText().matches("[0-9a-f]{64}")
                || !plan.path("candidates").isArray() || plan.path("candidates").size() > 512) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>();
        long last = 0;
        for (JsonNode node : plan.path("candidates")) {
            if (!node.isIntegralNumber() || !node.canConvertToLong() || node.longValue() <= last) {
                return List.of();
            }
            last = node.longValue();
            ids.add(last);
        }
        return ids.contains(operation.userId()) ? ids : List.of();
    }

    private ObjectNode binding(AccountDeletionStore.Operation op, String phase) {
        return json.createObjectNode().put("generation", generation).put("phase", phase)
                .put("operationId", op.operationId()).put("ownerId", op.userId())
                .put("requestedAtUtc", op.requestedAtUtc().toString());
    }

    // 상태 조회와 취소도 최초 처리 내용과 동일한 지문으로 조회한다. 신규 식별값을 수집하지 않는다.
    private ObjectNode fullCommand(AccountDeletionStore.Operation op, Flight active) {
        ObjectNode cmd = binding(op, active.phase()).put("ticket", active.ticket()).put("attempt", active.attempt());
        if ("AUDIT".equals(active.phase())) {
            return cmd.put("auditCutoffUtc", active.cutoff().toString()).put("auditIdentity", op.auditIdentity());
        }
        try {
            cmd.put("scope", active.scope());
            cmd.set("accounts", json.readTree(active.accounts()));
            var proof = (ObjectNode) json.readTree(active.proof());
            JsonNode receipts = proof.remove("_replicaReceipts");
            if (receipts != null) {
                cmd.set("replica", receipts);
            }
            cmd.set("proof", proof);
            return cmd;
        } catch (java.io.IOException invalidSnapshot) {
            return null;
        }
    }

    // 불확정 응답을 성공으로 해석하지 않는다. 응답의 전체 처리 키가 동일해야 한다.
    private boolean matches(AccountDeletionStore.Operation op, Flight active, JsonNode result) {
        if (result == null) {
            return false;
        }
        try {
            return result.size() == 8 && generation.equals(result.path("generation").textValue())
                    && active.phase().equals(result.path("phase").textValue())
                    && op.operationId().equals(result.path("operationId").textValue())
                    && result.path("ownerId").isIntegralNumber() && result.path("ownerId").canConvertToLong()
                    && op.userId() == result.path("ownerId").longValue()
                    && op.requestedAtUtc().equals(Instant.parse(result.path("requestedAtUtc").asText()))
                    && result.path("attempt").isIntegralNumber() && result.path("attempt").canConvertToLong()
                    && active.attempt() == result.path("attempt").longValue()
                    && active.ticket().equals(result.path("ticket").textValue());
        } catch (java.time.DateTimeException malformed) {
            return false;
        }
    }

    // 연결, 회수 시간과 본문 크기를 기존 계정 삭제 클라이언트와 같이 제한한다.
    private JsonNode exchange(String path, ObjectNode body) {
        try {
            var request = HttpRequest.newBuilder(origin.resolve(PREFIX + path)).timeout(TIMEOUT)
                    .header("X-Archive-Key", key).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
            var pending = http.sendAsync(request, ignored -> new AccountDeletionRemoteClients.BoundedBody());
            try {
                var response = pending.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                return response.statusCode() == 200 ? json.readTree(response.body()) : null;
            } finally {
                pending.cancel(true);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return null;
        } catch (java.io.IOException | java.util.concurrent.ExecutionException
                | java.util.concurrent.TimeoutException unavailable) {
            return null;
        }
    }

    // 설정으로 고정된 HTTPS 또는 같은 호스트 loopback만 허용한다.
    private static boolean validOrigin(URI origin) {
        return origin != null && "127.0.0.1".equals(origin.getHost())
                && origin.getPort() > 0 && origin.getPort() <= 65535
                && origin.getRawUserInfo() == null
                && origin.getRawFragment() == null && origin.getRawQuery() == null
                && (origin.getRawPath().isEmpty() || "/".equals(origin.getRawPath()))
                && ("https".equals(origin.getScheme()) || "http".equals(origin.getScheme()));
    }

    private record Flight(String phase, long attempt, String ticket, String state, String scope, String accounts,
            String proof, Instant cutoff) {}
}
