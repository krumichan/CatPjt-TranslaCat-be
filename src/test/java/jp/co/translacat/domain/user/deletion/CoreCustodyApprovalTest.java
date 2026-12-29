package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 실 Core SQL 원장과 독립 역할 서명을 사용하는 승인 접점 회귀다. */
class CoreCustodyApprovalTest {
    private static final Instant NOW = Instant.parse("2026-12-28T02:03:04Z");
    private static final String OPERATION = "00000000-0000-4000-8000-000000000001";
    private static final String TOKEN = "00000000-0000-4000-8000-000000000002";
    private static final String ACCEPTANCE = "a".repeat(64);
    private static final String NONCE = "b".repeat(64);
    private static final long ACTOR = 11;
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate jdbc;
    private KeyPair go;
    private KeyPair core;
    private KeyPair issuer;
    private CoreCustodyApproval approval;
    private String scope;
    private String registry;

    /** 기존 Store와 등록 원장을 연결하고 두 본인의 계정 상태를 분리한 합성 DB를 준비한다. */
    @BeforeEach
    void seed() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(source);
        var manager = new JdbcTransactionManager(source);
        jdbc.execute("""
                CREATE TABLE account_deletion_operation(
                  operation_id VARCHAR(36) PRIMARY KEY, user_id BIGINT, status VARCHAR(24), receipt_hash VARCHAR(64),
                  requested_at TIMESTAMP, completed_at TIMESTAMP, receipt_expires_at TIMESTAMP,
                  audit_identity VARCHAR(255), finalization_version INT, finalization_plan VARCHAR(18000),
                  finalization_plan_digest CHAR(64), finalization_evidence CHAR(64), novel_authority CHAR(64),
                  novel_acceptance CHAR(64) UNIQUE, novel_nonce CHAR(64), novel_lease BIGINT)
                """);
        jdbc.execute("""
                CREATE TABLE account_deletion_step(operation_id VARCHAR(36), step VARCHAR(24),
                  status VARCHAR(24), lease_id VARCHAR(36), next_attempt_at TIMESTAMP)
                """);
        jdbc.execute("CREATE TABLE `user`(id BIGINT PRIMARY KEY,account_state VARCHAR(24))");
        jdbc.update("INSERT INTO `user` VALUES (?,'DELETION_PENDING'),(12,'ACTIVE')", ACTOR);

        // 역할별 개인키를 공유하지 않고 Core의 실제 범위 태그와 고정 접수 계획을 만든다.
        var keys = KeyPairGenerator.getInstance("Ed25519");
        go = keys.generateKeyPair();
        core = keys.generateKeyPair();
        issuer = keys.generateKeyPair();
        byte[] correlation = new byte[32];
        new java.security.SecureRandom().nextBytes(correlation);
        var settlement = new NovelSettlement(URI.create("http://127.0.0.1:1"), "fixture",
                URI.create("https://127.0.0.1:1"), "c".repeat(64), correlation, core.getPrivate(),
                List.of(go.getPublic(), keys.generateKeyPair().getPublic(), keys.generateKeyPair().getPublic(),
                        keys.generateKeyPair().getPublic()));
        scope = settlement.rangeScope(new NovelSettlement.Claim(ACTOR, OPERATION, ACCEPTANCE, 1, TOKEN, NONCE,
                NOW.toEpochMilli() + 8000));
        var module = mock(DeletionFinalizationParticipant.class);
        var moduleRecord = new DeletionFinalizationParticipant.Registration(
                RegisteredNovelFinalizer.MODULE, "c".repeat(64), NovelSettlement.STEPS);
        when(module.id()).thenReturn(moduleRecord.module());
        when(module.matches(OPERATION, moduleRecord)).thenReturn(true);
        var steps = new ArrayList<>(NovelSettlement.STEPS);
        steps.addAll(List.of("CORE_FINALIZE", "BE_DATA", "BE_OBJECTS"));
        steps.sort(String::compareTo);
        var plan = json.writeValueAsString(new RegisteredDeletionFinalization.Plan(List.of(moduleRecord), steps));
        registry = DeletionTokens.hash(plan);
        jdbc.update("""
                INSERT INTO account_deletion_operation(operation_id,user_id,status,receipt_hash,requested_at,
                  finalization_version,finalization_plan,finalization_plan_digest,novel_authority,novel_acceptance,
                  novel_nonce,novel_lease) VALUES (?,?,'PENDING','receipt',?,2,?,?,?,?,?,1)
                """, OPERATION, ACTOR, AccountDeletionStore.ts(NOW), plan, registry,
                settlement.authority(), ACCEPTANCE, NONCE);
        for (String step : steps) {
            jdbc.update("INSERT INTO account_deletion_step VALUES (?,?,?, ?,?)", OPERATION, step,
                    step.startsWith("BE_") ? "COMPLETED" : "RUNNING", TOKEN, AccountDeletionStore.ts(NOW.plusSeconds(9)));
        }
        var store = new AccountDeletionStore(jdbc);
        var coordinator = new RegisteredDeletionFinalization(jdbc, store, null, null, manager, List.of(module), true);
        approval = new CoreCustodyApproval(jdbc, store, coordinator, settlement, issuer.getPublic(),
                manager, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    /** 현재 접수는 승인하되 실제 계정 차단이 풀리면 같은 바이트도 거절한다. */
    @Test
    void acceptsOnlyCurrentAccount() throws Exception {
        var packet = packet(true);
        verifyRoleZero(packet, approval.authorize(packet.raw(), null));
        jdbc.update("UPDATE `user` SET account_state='ACTIVE' WHERE id=?", ACTOR);
        assertThat(approval.authorize(packet.raw(), null)).isNull();
    }

    /** 실제 계획은 독립 발급과 현재 임대가 모두 유효해야 하며, 승인으로 업무 상태를 변경하지 않는다. */
    @Test
    void planRequiresIndependentExactGrant() throws Exception {
        var packet = packet(false);
        assertThat(approval.authorize(packet.raw(), null)).isNull();
        assertThat(approval.authorize(packet.raw(), grant(packet, go, TOKEN))).isNull();
        assertThat(approval.authorize(packet.raw(), grant(packet, issuer, "different lease"))).isNull();
        verifyRoleZero(packet, approval.authorize(packet.raw(), grant(packet, issuer, TOKEN)));
        assertThat(jdbc.queryForObject("SELECT status FROM account_deletion_operation WHERE operation_id=?",
                String.class, OPERATION)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT account_state FROM `user` WHERE id=12", String.class))
                .isEqualTo("ACTIVE");
    }

    /** 원래 임대의 단계가 복원 중 없어지면 이전의 유효한 증거도 다시 승인할 수 없다. */
    @Test
    void refusesAfterLeaseLosesRequiredStep() throws Exception {
        var packet = packet(false);
        String grant = grant(packet, issuer, TOKEN);
        jdbc.update("DELETE FROM account_deletion_step WHERE operation_id=? AND step='NOVEL_REMOTE'", OPERATION);
        assertThat(approval.authorize(packet.raw(), grant)).isNull();
    }

    /** 실제 근거에 고정한 빈 범위와 구 전용 범위는 Go의 null을 원본 그대로 서명한다. */
    @Test
    void acceptsAttestedZeroGoPositionsWithoutRewritingNull() throws Exception {
        var empty = packet(false, PathEncoding.NULL, 0);
        var legacy = packet(false, PathEncoding.NULL, 2);
        verifyRoleZero(empty, approval.authorize(empty.raw(), grant(empty, issuer, TOKEN, 0, 0, 0)));
        verifyRoleZero(legacy, approval.authorize(legacy.raw(), grant(legacy, issuer, TOKEN, 0, 2, 0)));
    }

    /** 미확정 범위·누락·다른 위치 수를 빈 계획으로 해석하지 않는다. */
    @Test
    void refusesMissingPathsAndUnattestedOrMismatchedRanges() throws Exception {
        var uncertain = packet(false, PathEncoding.NULL, 0);
        var missing = packet(false, PathEncoding.OMITTED, 0);
        var emptyArray = packet(false, PathEncoding.EMPTY_ARRAY, 0);
        var legacy = packet(false, PathEncoding.NULL, 2);
        var shared = packet(false, PathEncoding.ONE, 2);
        assertThat(approval.authorize(uncertain.raw(), null)).isNull();
        assertThat(approval.authorize(missing.raw(), grant(missing, issuer, TOKEN, 0, 0, 0))).isNull();
        assertThat(approval.authorize(emptyArray.raw(), grant(emptyArray, issuer, TOKEN, 0, 0, 0))).isNull();
        assertThat(approval.authorize(legacy.raw(), grant(legacy, issuer, TOKEN, 1, 2, 0))).isNull();
        assertThat(approval.authorize(legacy.raw(), grant(legacy, issuer, TOKEN, 0, 0, 0))).isNull();
        assertThat(approval.authorize(shared.raw(), grant(shared, issuer, TOKEN, 1, 2, 0))).isNull();
        verifyRoleZero(shared, approval.authorize(shared.raw(), grant(shared, issuer, TOKEN, 1, 2, 1)));
    }

    // Go 원본 순서대로 명령·응답을 구성한다. 실제 효과나 개인 자료를 포함하지 않는다.
    private Packet packet(boolean accept) throws Exception {
        return packet(accept, accept ? PathEncoding.NULL : PathEncoding.ONE, 0);
    }

    // 배열, 명시적 null과 누락을 서로 다른 바이트로 만들어 검증 결과를 대조한다.
    private Packet packet(boolean accept, PathEncoding paths, int legacy) throws Exception {
        ObjectNode command = json.createObjectNode().put("Action", accept ? "accept" : "plan")
                .put("Scope", scope).put("Challenge", NONCE).put("Nonce", "d".repeat(64))
                .put("Snapshot", accept ? "" : "e".repeat(64)).put("Previous", "").putNull("Prior");
        switch (paths) {
            case NULL -> command.putNull("Paths");
            case ONE -> command.putArray("Paths").addObject()
                    .put("Tag", "3".repeat(64)).put("Attempt", 1).put("Metadata", "4".repeat(64));
            case EMPTY_ARRAY -> command.putArray("Paths");
            case OMITTED -> { }
        }
        command.set("Plan", plan(true, 0));
        command.put("Start", 0).putNull("Overlap").put("Batch", "").put("Chain", "")
                .put("Deadline", NOW.toEpochMilli() + 1400).put("Acceptance", accept ? "" : ACCEPTANCE)
                .put("Lease", accept ? 0 : 1);
        ObjectNode offer = json.createObjectNode();
        offer.set("Plan", plan(accept, legacy));
        offer.put("Until", NOW.toEpochMilli() + 6000).put("Acceptance", ACCEPTANCE).put("Lease", 1)
                .put("Accepted", true).put("Exclusive", !accept).put("Drained", !accept).put("Objects", !accept)
                .put("Spool", !accept).put("Recovery", "");
        byte[] cmd = json.writeValueAsBytes(command);
        byte[] reply = json.writeValueAsBytes(offer);
        var message = json.createObjectNode().put("Command", cmd).put("Approval", reply)
                .put("GoProof", sign(go, json.writeValueAsBytes(List.of("novel/wav/1/command", command))))
                .putNull("CoreReply").putNull("LegacyReply");
        return new Packet(json.writeValueAsBytes(message), cmd, reply);
    }

    // 빈 계획과 현재 승인용 세대를 같은 규격으로 나타낸다.
    private ObjectNode plan(boolean empty, int legacy) {
        var plan = json.createObjectNode().put("Epoch", empty ? 0 : 2);
        if (empty) {
            plan.putNull("Legacy");
        } else {
            var spans = plan.putArray("Legacy");
            if (legacy > 0) {
                spans.addObject().put("Tag", "3".repeat(64)).put("Asset", 1).put("Write", 1)
                        .put("Pending", legacy).put("Links", 1);
            }
        }
        return plan.put("Versions", empty ? "" : "f".repeat(64));
    }

    // 역할별 독립 키와 현재 등록·임대·두 원문을 같은 도메인에 묶는다.
    private String grant(Packet packet, KeyPair key, String lease) throws Exception {
        return grant(packet, key, lease, 1, 0, 0);
    }

    // 독립 승인자가 확인한 두 범위의 위치 수와 교집합 수까지 서명한다.
    private String grant(Packet packet, KeyPair key, String lease, int go, int legacy, int joint) throws Exception {
        long until = NOW.toEpochMilli() + 1000;
        String token = HexFormat.of().formatHex(hash(lease.getBytes(StandardCharsets.UTF_8)));
        String range = registry + "/" + token + "/" + go + "/" + legacy + "/" + joint;
        String binding = range + "/" + HexFormat.of().formatHex(hash(packet.command())) + "/"
                + HexFormat.of().formatHex(hash(packet.reply())) + "/" + until;
        return "v2." + range.replace('/', '.') + "." + until + "." + sign(key,
                ("novel/core-custody-permit/2/" + binding).getBytes(StandardCharsets.UTF_8));
    }

    // 기존 Go가 검증하는 role 0 서명이 실제 Core 키에서 나왔는지 대조한다.
    private void verifyRoleZero(Packet packet, byte[] seal) throws Exception {
        assertThat(seal).hasSize(64);
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(core.getPublic());
        verifier.update(json.writeValueAsBytes(List.of("novel/wav/1/reply", 0,
                unsigned(hash(packet.command())), unsigned(hash(packet.reply())))));
        assertThat(verifier.verify(seal)).isTrue();
    }

    // 바이트 배열을 Go의 고정 숫자 배열로 표현한다.
    private static List<Integer> unsigned(byte[] value) {
        var numbers = new ArrayList<Integer>();
        for (byte next : value) {
            numbers.add(Byte.toUnsignedInt(next));
        }
        return numbers;
    }

    private static byte[] hash(byte[] value) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(value);
    }

    private static String sign(KeyPair keys, byte[] value) throws Exception {
        var signature = Signature.getInstance("Ed25519");
        signature.initSign(keys.getPrivate());
        signature.update(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(signature.sign());
    }

    private record Packet(byte[] raw, byte[] command, byte[] reply) {}

    private enum PathEncoding { NULL, ONE, EMPTY_ARRAY, OMITTED }
}
