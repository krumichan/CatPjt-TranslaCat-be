package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** 현재 Core 원장이 허용하는 OV2 승인만 발급한다. 업무 효과·사용자 상태는 수정하지 않는다. */
final class CoreCustodyApproval {
    static final String PATH = "/internal/v1/novel/private-settlement/reply";
    static final String GRANT_HEADER = "X-Core-Custody-Grant";
    static final int MAX_MESSAGE = 4 << 20;
    private static final Base64.Encoder ENCODE = Base64.getUrlEncoder().withoutPadding();
    private static final List<String> COMMAND_FIELDS = List.of(
            "Action", "Scope", "Challenge", "Nonce", "Snapshot", "Previous", "Prior", "Paths", "Plan", "Start",
            "Overlap", "Batch", "Chain", "Deadline", "Acceptance", "Lease");
    private static final List<String> APPROVAL_FIELDS = List.of(
            "Plan", "Until", "Acceptance", "Lease", "Accepted", "Exclusive", "Drained", "Objects", "Spool", "Recovery");
    private static final List<String> PLAN_FIELDS = List.of("Epoch", "Legacy", "Versions");
    private static final List<String> SPAN_FIELDS = List.of("Tag", "Asset", "Write", "Pending", "Links");
    private static final List<String> PATH_FIELDS = List.of("Tag", "Attempt", "Metadata");
    private static final int MAX_POSITIONS = 640;
    private final ObjectMapper json = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final JdbcTemplate jdbc;
    private final AccountDeletionStore store;
    private final RegisteredDeletionFinalization coordinator;
    private final NovelSettlement settlement;
    private final PublicKey grantAuthority;
    private final PublicKey go;
    private final TransactionTemplate tx;
    private final Clock clock;

    /** 역할별 신뢰 기준과 Core의 원래 트랜잭션 관리자를 사용한다. */
    CoreCustodyApproval(JdbcTemplate jdbc, AccountDeletionStore store, RegisteredDeletionFinalization coordinator,
            NovelSettlement settlement, PublicKey grantAuthority, PlatformTransactionManager manager, Clock clock) {
        this.jdbc = jdbc;
        this.store = store;
        this.coordinator = coordinator;
        this.settlement = settlement;
        this.grantAuthority = grantAuthority;
        this.go = settlement.rangeAuthorities().get(ScopedNovelEvidence.Owner.GO);
        this.tx = new TransactionTemplate(manager);
        this.clock = clock;
    }

    /**
     * 검증한 명령에 기존 역할 0의 고정 바이트 서명을 반환한다.
     *
     * @return 정확히 64바이트의 서명 또는 미등록·불일치·권한 소실 시 null
     */
    byte[] authorize(byte[] raw, String permit) {
        try {
            if (raw.length == 0 || raw.length > MAX_MESSAGE) {
                return null;
            }
            var message = json.readValue(raw, Message.class);
            if (!Arrays.equals(raw, json.writeValueAsBytes(message)) || message.coreReply() != null
                    || message.legacyReply() != null) {
                return null;
            }
            var proposal = proposal(message, permit);
            return proposal == null ? null : tx.execute(status -> signCurrent(proposal));
        } catch (IOException | GeneralSecurityException | RuntimeException denied) {
            return null;
        }
    }

    // 외부 입력과 현재 승인 검증을 먼저 끝내고, Core 원장 잠금을 짧게 유지한다.
    private Proposal proposal(Message message, String permit) throws IOException, GeneralSecurityException {
        var command = parse(message.command(), COMMAND_FIELDS);
        var approval = parse(message.approval(), APPROVAL_FIELDS);
        if (command == null || approval == null || !verifyGo(message)) {
            return null;
        }
        var claim = new Proposal(text(command, "Scope"), text(command, "Challenge"), text(approval, "Acceptance"),
                number(approval, "Lease"), number(command, "Deadline"), number(approval, "Until"), null,
                hash(message.command()), hash(message.approval()));
        long now = clock.millis();
        if (!digest(claim.scope()) || !digest(claim.challenge()) || !digest(claim.acceptance()) || claim.lease() <= 0
                || !digest(text(command, "Nonce")) || claim.commandUntil() <= now || claim.commandUntil() > now + 2000
                || claim.approvalUntil() <= now || !bool(approval, "Accepted", true)
                || !"".equals(text(approval, "Recovery"))) {
            return null;
        }
        var plan = approval.get("Plan");
        if (!fields(plan, PLAN_FIELDS)) {
            return null;
        }
        String action = text(command, "Action");
        if ("accept".equals(action)) {
            return permit == null && zeroPlan(plan) && acceptOnly(command)
                    && proofFlags(approval, false) ? claim : null;
        }
        if (!List.of("plan", "apply", "confirm").contains(action) || !proofFlags(approval, true)
                || !claim.acceptance().equals(text(command, "Acceptance")) || claim.lease() != number(command, "Lease")
                || number(plan, "Epoch") <= 0 || !digest(text(plan, "Versions"))
                || !digest(text(command, "Snapshot")) || !"".equals(text(command, "Previous"))
                || !command.get("Prior").isNull()) {
            return null;
        }
        if (("plan".equals(action) && !zeroPlan(command.get("Plan")))
                || (!"plan".equals(action) && !plan.equals(command.get("Plan")))) {
            return null;
        }
        var authorized = trustedGrant(claim, permit);
        return authorized != null && rangeMatches(command, plan, action, authorized.grant()) ? authorized : null;
    }

    // 계정·등록·고정 단계가 같은 현재 임대를 유지할 때만 역할 0의 서명을 만든다.
    private byte[] signCurrent(Proposal proposal) {
        var ids = jdbc.queryForList("""
                select operation_id from account_deletion_operation where novel_acceptance=? limit 2
                """, String.class, proposal.acceptance());
        if (ids.size() != 1) {
            return null;
        }
        String id = ids.getFirst();
        var operation = store.operation(id, true).orElse(null);
        if (operation == null || !"PENDING".equals(operation.status())) {
            return null;
        }
        var plan = coordinator.load(id);
        if (plan == null || !coordinator.available(id, plan) || !store.pendingNovelAccount(operation.userId())) {
            return null;
        }
        var row = jdbc.queryForMap("""
                select finalization_plan_digest,novel_authority,novel_acceptance,novel_nonce,novel_lease
                from account_deletion_operation where operation_id=?
                """, id);
        var registry = row.get("finalization_plan_digest");
        if (!settlement.authority().equals(row.get("novel_authority"))
                || !proposal.acceptance().equals(row.get("novel_acceptance"))
                || !proposal.challenge().equals(row.get("novel_nonce"))
                || !(row.get("novel_lease") instanceof Number current) || current.longValue() != proposal.lease()
                || !(registry instanceof String digest) || !digest(digest)
                || (proposal.grant() != null && !proposal.grant().registry().equals(digest))) {
            return null;
        }

        // 등록에 고정한 전 단계의 임대와 기한을 같은 Core 잠금 아래 확인한다.
        var lease = jdbc.queryForObject("""
                select lease_id from account_deletion_step
                where operation_id=? and step='CORE_FINALIZE' and status='RUNNING'
                """, String.class, id);
        var steps = jdbc.queryForList("""
                select step from account_deletion_step
                where operation_id=? and status='RUNNING' and lease_id=? and next_attempt_at>=? for update
                """, String.class, id, lease, AccountDeletionStore.ts(Instant.ofEpochMilli(
                        Math.max(proposal.commandUntil(), proposal.approvalUntil()))));
        if (lease == null || !steps.containsAll(plan.heldSteps()) || !steps.containsAll(NovelSettlement.STEPS)) {
            return null;
        }
        var claim = new NovelSettlement.Claim(operation.userId(), id, proposal.acceptance(), proposal.lease(),
                lease, proposal.challenge(), proposal.approvalUntil());
        if (!proposal.scope().equals(settlement.rangeScope(claim)) || !fresh(proposal)) {
            return null;
        }
        try {
            if (proposal.grant() != null && !proposal.grant().tokenDigest().equals(HexFormat.of().formatHex(
                    hash(utf(lease))))) {
                return null;
            }
            byte[] reply = settlement.signCustodyReply(proposal.commandHash(), proposal.approvalHash());
            return fresh(proposal) ? reply : null;
        } catch (Exception denied) {
            return null;
        }
    }

    // 신규 효과 승인에는 Go가 제시한 플래그와 별도로 같은 원장·요청 쌍에 발급된 증거가 있어야 한다.
    private Proposal trustedGrant(Proposal proposal, String permit) throws GeneralSecurityException {
        if (permit == null || permit.length() > 255) {
            return null;
        }
        String[] parts = permit.split("\\.", -1);
        if (parts.length != 8 || !"v2".equals(parts[0]) || !digest(parts[1]) || !digest(parts[2])
                || !parts[3].matches("0|[1-9][0-9]{0,2}") || !parts[4].matches("0|[1-9][0-9]{0,2}")
                || !parts[5].matches("0|[1-9][0-9]{0,2}") || !parts[6].matches("[1-9][0-9]{10,15}")) {
            return null;
        }
        int goCount = Integer.parseInt(parts[3]);
        int legacyCount = Integer.parseInt(parts[4]);
        int jointCount = Integer.parseInt(parts[5]);
        long until = Long.parseLong(parts[6]);
        long now = clock.millis();
        if (until <= now || until > proposal.commandUntil() || until > proposal.approvalUntil()
                || jointCount > Math.min(goCount, legacyCount) || goCount + legacyCount - jointCount > MAX_POSITIONS
                || !verified(grantAuthority, utf("novel/core-custody-permit/2/" + parts[1] + "/" + parts[2] + "/"
                        + parts[3] + "/" + parts[4] + "/" + parts[5] + "/"
                        + HexFormat.of().formatHex(proposal.commandHash()) + "/"
                        + HexFormat.of().formatHex(proposal.approvalHash()) + "/" + until), parts[7])) {
            return null;
        }
        return new Proposal(proposal.scope(), proposal.challenge(), proposal.acceptance(), proposal.lease(),
                proposal.commandUntil(), proposal.approvalUntil(),
                new Grant(parts[1], parts[2], until, goCount, legacyCount, jointCount),
                proposal.commandHash(), proposal.approvalHash());
    }

    // Go의 0개는 원본 null이다. 확인한 구 범위는 자산·쓰기·미결 상한의 합으로 따로 대조한다.
    private static boolean rangeMatches(JsonNode command, JsonNode plan, String action, Grant grant) {
        var paths = command.get("Paths");
        if (grant.goCount() == 0) {
            if (!paths.isNull() || "apply".equals(action)) {
                return false;
            }
        } else if (!paths.isArray() || paths.size() != grant.goCount()) {
            return false;
        }
        var legacy = plan.get("Legacy");
        if (!legacy.isArray() || legacy.size() > MAX_POSITIONS) {
            return false;
        }
        var maxima = new HashMap<String, Long>();
        int positions = 0;
        for (JsonNode span : legacy) {
            String tag = text(span, "Tag");
            if (!fields(span, SPAN_FIELDS) || !digest(tag)) {
                return false;
            }
            long asset = number(span, "Asset");
            long write = number(span, "Write");
            long pending = number(span, "Pending");
            long links = number(span, "Links");
            long end = Math.max(asset, Math.max(write, pending));
            if (Math.min(asset, Math.min(write, pending)) < 0 || links < 0 || (links > 0 && asset == 0)
                    || end <= 0 || end > MAX_POSITIONS - positions || maxima.putIfAbsent(tag, end) != null) {
                return false;
            }
            positions += (int) end;
        }
        return positions == grant.legacyCount()
                && overlap(paths, command.get("Overlap"), maxima, "plan".equals(action)) == grant.jointCount();
    }

    // 같은 태그의 시도는 고정 오름차순이어야 한다. 검증된 구 상한으로만 위치 교집합을 센다.
    private static int overlap(JsonNode paths, JsonNode mask, Map<String, Long> maxima, boolean planning) {
        if (planning ? !mask.isNull() : !mask.isArray() || mask.size() != paths.size()) {
            return -1;
        }
        String previous = "";
        long previousAttempt = 0;
        int count = 0;
        int index = 0;
        for (JsonNode path : paths) {
            String tag = text(path, "Tag");
            long attempt = number(path, "Attempt");
            String metadata = text(path, "Metadata");
            if (!fields(path, PATH_FIELDS) || !digest(tag) || attempt < 1 || attempt > 10000
                    || (!"".equals(metadata) && !digest(metadata))) {
                return -1;
            }
            int order = previous.compareTo(tag);
            if (order > 0 || (order == 0 && attempt <= previousAttempt)) {
                return -1;
            }
            boolean shared = attempt <= maxima.getOrDefault(tag, 0L);
            if (!planning && (!mask.get(index).isBoolean() || mask.get(index).booleanValue() != shared)) {
                return -1;
            }
            if (shared) {
                count++;
            }
            index++;
            previous = tag;
            previousAttempt = attempt;
        }
        return count;
    }

    // Go 서명 원문에 Java JSON과 섞인 표현을 허용하지 않는다.
    private boolean verifyGo(Message message) throws GeneralSecurityException {
        var signature = Signature.getInstance("Ed25519");
        byte[] seal = decodeSignature(message.goProof());
        if (seal == null) {
            return false;
        }
        signature.initVerify(go);
        signature.update(utf("[\"novel/wav/1/command\","));
        signature.update(message.command());
        signature.update((byte) ']');
        return signature.verify(seal);
    }

    // 두 서명 기한을 요청 뒤에도 지켜 지연된 긍정 응답을 내보내지 않는다.
    private boolean fresh(Proposal proposal) {
        long now = clock.millis();
        return now < proposal.commandUntil() && now < proposal.approvalUntil()
                && (proposal.grant() == null || now < proposal.grant().until());
    }

    // 모호한 직렬화와 여분 필드를 승인 전에 거부한다.
    private JsonNode parse(byte[] source, List<String> expected) throws IOException {
        if (source == null || source.length == 0 || source.length > (2 << 20)) {
            return null;
        }
        var value = json.readTree(source);
        return fields(value, expected) && Arrays.equals(source, json.writeValueAsBytes(value)) ? value : null;
    }

    // 최초 접수는 효과나 계획 필드를 받아들이지 않는다.
    private static boolean acceptOnly(JsonNode command) {
        return List.of("Snapshot", "Previous", "Batch", "Chain", "Acceptance").stream()
                .allMatch(field -> "".equals(text(command, field)))
                && command.get("Prior").isNull() && command.get("Paths").isNull() && command.get("Overlap").isNull()
                && number(command, "Start") == 0 && number(command, "Lease") == 0 && zeroPlan(command.get("Plan"));
    }

    // 빈 계획 표식은 Go의 zero value와 같은 경우만 허용한다.
    private static boolean zeroPlan(JsonNode plan) {
        return fields(plan, PLAN_FIELDS) && number(plan, "Epoch") == 0 && plan.get("Legacy").isNull()
                && "".equals(text(plan, "Versions"));
    }

    // 외부 효과 플래그는 명령 단계의 기대값과 비교한다. 실제 권한은 별도로 검사한다.
    private static boolean proofFlags(JsonNode node, boolean expected) {
        return List.of("Exclusive", "Drained", "Objects", "Spool").stream().allMatch(key -> bool(node, key, expected));
    }

    // 고정된 직렬화 필드 목록과 순서만 승인 입력에 사용한다.
    private static boolean fields(JsonNode node, List<String> expected) {
        if (node == null || !node.isObject()) {
            return false;
        }
        var actual = new ArrayList<String>();
        node.fieldNames().forEachRemaining(actual::add);
        return actual.equals(expected);
    }

    // 문자열·숫자·불리언은 서로 변환하지 않는다.
    private static String text(JsonNode node, String name) {
        return node.path(name).textValue();
    }

    private static long number(JsonNode node, String name) {
        var value = node.path(name);
        return value.isIntegralNumber() && value.canConvertToLong() ? value.longValue() : -1;
    }

    private static boolean bool(JsonNode node, String name, boolean expected) {
        return node.path(name).isBoolean() && node.path(name).booleanValue() == expected;
    }

    // 승인에 필요한 표준 SHA-256과 무패딩 Ed25519 직렬화만 처리한다.
    private static boolean digest(String value) {
        return value != null && value.matches("[0-9a-f]{64}") && !value.equals("0".repeat(64));
    }

    private static byte[] hash(byte[] raw) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-256").digest(raw);
    }

    private static byte[] utf(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] decodeSignature(String encoded) {
        if (encoded == null || !encoded.matches("[A-Za-z0-9_-]{86}")) {
            return null;
        }
        byte[] bytes = Base64.getUrlDecoder().decode(encoded);
        return ENCODE.encodeToString(bytes).equals(encoded) ? bytes : null;
    }

    private static boolean verified(PublicKey key, byte[] payload, String value) throws GeneralSecurityException {
        byte[] signature = decodeSignature(value);
        if (signature == null) {
            return false;
        }
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(key);
        verifier.update(payload);
        return verifier.verify(signature);
    }

    @JsonPropertyOrder({"Command", "Approval", "GoProof", "CoreReply", "LegacyReply"})
    private record Message(@JsonProperty("Command") byte[] command, @JsonProperty("Approval") byte[] approval,
                           @JsonProperty("GoProof") String goProof, @JsonProperty("CoreReply") byte[] coreReply,
                           @JsonProperty("LegacyReply") byte[] legacyReply) {}

    private record Grant(String registry, String tokenDigest, long until, int goCount, int legacyCount, int jointCount) {}

    private record Proposal(String scope, String challenge, String acceptance, long lease, long commandUntil,
                            long approvalUntil, Grant grant, byte[] commandHash, byte[] approvalHash) {}
}
