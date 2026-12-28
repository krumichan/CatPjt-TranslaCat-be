package jp.co.translacat.domain.user.deletion;

import jp.co.translacat.domain.user.profile.storage.port.ImageStoragePort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.util.Set;

@Component
public class AccountDeletionPersonalData {
    private final JdbcTemplate jdbc;
    private final ObjectProvider<ImageStoragePort> storage;
    private final List<AccountDeletionDomainCleanup> domains;
    private final TransactionTemplate tx;

    // 원격 탈퇴 계약이 필수인 원격 전용 모드에서만 기존 스키마를 명시적으로 퇴역시킬 수 있다.
    @Value("#{ ${novel.gateway.native-enabled:false} and !${novel.gateway.legacy-cleanup-enabled:true} }")
    private boolean legacyNovelRetired;

    public AccountDeletionPersonalData(JdbcTemplate jdbc, ObjectProvider<ImageStoragePort> storage,
            List<AccountDeletionDomainCleanup> domains, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.storage = storage;
        this.domains = domains;
        this.tx = new TransactionTemplate(manager);
    }

    // 원격 단계와 같은 도메인 이름도 기존 24자 열 안에서 별도 소유자로 기록한다.
    List<String> ownerSteps() {
        return domains.stream().map(domain -> {
            String name = domain.domain();
            if (!name.matches("[A-Z][A-Z0-9_]{0,19}")) {
                throw new IllegalStateException("Invalid account cleanup owner");
            }
            return "SRC:" + name;
        }).sorted().toList();
    }

    // 접수 후 처리기가 사라지면 미완료를 유지한다. 모르는 단계를 다른 서비스에 전달하지 않는다.
    boolean cleanOwner(String step, AccountDeletionStore.Operation operation) {
        return domains.stream()
                .filter(domain -> step.equals("SRC:" + domain.domain()))
                .findFirst()
                .map(domain -> domain.clean(operation))
                .orElse(false);
    }

    /**
     * 계정 삭제 접수 전에 필수 정리 모듈과 객체 저장소 및 큐 테이블을 검사한다.
     * @throws RuntimeException 필수 모듈 또는 저장소 상태를 확인하지 못한 경우
     */
    public void requireReady() {
        // 필수 데이터 소유 모듈을 빼먹고 완료할 수 없도록 이름과 실제 준비 상태를 함께 검사한다.
        Set<String> owners = new HashSet<>(ownerSteps());
        if (owners.size() != domains.size() || !owners.contains("SRC:VOICE")
                || (!legacyNovelRetired && !owners.contains("SRC:NOVEL"))
                || storage.getIfAvailable() == null
                || !storage.getIfAvailable().supportsAccountDeletion())
            throw new IllegalStateException("Account deletion cleanup modules are not ready");

        // 필수 모듈과 저장 기능을 확인한 뒤 실제 큐 테이블과 각 도메인별 스키마가 존재하는지 검사한다.
        jdbc.queryForObject("select count(*) from account_deletion_object", Long.class);
        jdbc.queryForObject("select count(*) from profile_object_write", Long.class);
        domains.forEach(AccountDeletionDomainCleanup::requireReady);
    }

    public void captureProfileObjects(String operationId, long userId) {
        jdbc.queryForList("select object_key from profile_object_write where user_id=?", String.class, userId)
                .forEach(key -> captureObject(operationId, userId, key));
        if (!table("user_profile"))
            return;
        for (String column : List.of("profile_image_object_key", "profile_background_image_object_key")) {
            jdbc.queryForList("select " + column + " from user_profile where user_id=? and " + column + " is not null",
                        String.class, userId)
                    .forEach(key -> captureObject(operationId, userId, key));
        }
    }

    private void captureObject(String operationId, long userId, String key) {
        // DB의 잘못된 참조도 다른 계정/시스템 객체를 삭제할 권한으로 해석하지 않는다.
        if (!ProfileObjectWriteRegistry.ownedProfileKey(userId, key))
            return;
        String hash = DeletionTokens.hash(key);
        if (jdbc.queryForObject("select count(*) from account_deletion_object where operation_id=? and object_hash=?",
                    Long.class, operationId, hash)
                == 0) {
            jdbc.update(
                    "insert into account_deletion_object (operation_id,object_hash,object_key,completed) values (?,?,?,false)",
                    operationId, hash, key);
        }
    }

    public void removeAuthenticationAndProfile(long userId, String email) {
        execute("refresh_token", "delete from refresh_token where user_id=?", userId);
        execute("auth_google_intent", "delete from auth_google_intent where user_id=?", userId);
        execute("auth_reauthentication_grant", "delete from auth_reauthentication_grant where user_id=?", userId);
        execute("auth_email_challenge", "delete from auth_email_challenge where user_id=? or email=?", userId, email);
        execute("auth_mobile_request", "delete from auth_mobile_request where approved_user_id=?", userId);
        execute("user_allowed", "delete from user_allowed where lower(email)=lower(?)", email);
        execute("user_profile", "delete from user_profile where user_id=?", userId);
        // 비동기 도메인 정리를 기다리는 동안에도 친구/요청/차단 목록에 계정 연결을 남기지 않는다.
        execute("friend_request", "delete from friend_request where requester_user_id=? or receiver_user_id=?", userId,
                userId);
        execute("friend", "delete from friend where user_low_id=? or user_high_id=?", userId, userId);
        execute("user_block", "delete from user_block where blocker_user_id=? or blocked_user_id=?", userId, userId);
    }

    public boolean clean(AccountDeletionStore.Operation operation) {
        // 한 도메인의 미확정 파일 때문에 나머지 도메인과 일반 개인정보 삭제를 계속 보류하지 않는다.
        boolean complete = true;
        RuntimeException firstFailure = null;
        // 구버전 작업만 기존 일괄 처리를 사용한다. 신규 작업의 각 소유자는 자체 임대와 완료 기록을 가진다.
        boolean legacy = jdbc.queryForObject(
                "select count(*) from account_deletion_step where operation_id=? and step like 'SRC:%'",
                Long.class, operation.operationId()) == 0;
        for (AccountDeletionDomainCleanup domain : legacy ? domains : List.<AccountDeletionDomainCleanup>of()) {
            try {
                if (!domain.clean(operation))
                    complete = false;
            } catch (RuntimeException error) {
                complete = false;
                if (firstFailure == null)
                    firstFailure = error;
            }
        }

        // 외부 객체 호출과 별개로 처리 가능한 개인 DB 정리를 커밋한다. 같은 작업 재시도도 멱등이다.
        tx.executeWithoutResult(status -> {
            // 완료 worker와 같은 operation 행을 잠근다. 오래된 lease의 결과는 이메일 재가입 후 감사 값을 건드리지 않는다.
            var current = jdbc.queryForMap(
                    "select status,audit_identity from account_deletion_operation where operation_id=? for update",
                    operation.operationId());
            long user = operation.userId();
            execute("friend_request", "delete from friend_request where requester_user_id=? or receiver_user_id=?",
                    user, user);
            execute("friend", "delete from friend where user_low_id=? or user_high_id=?", user, user);
            execute("user_block", "delete from user_block where blocker_user_id=? or blocked_user_id=?", user, user);
            // 원격 소설도 게이트웨이가 계정의 열람 이력을 기록한다. 구 소설 정리기의 등록과 별개다.
            execute("recent_view", "delete from recent_view where user_id=?", user);
            execute("board_post_view", "delete from board_post_view where viewer_id=?", user);
            execute("board_post_vote", "delete from board_post_vote where voter_id=?", user);
            cleanSupport(user);
            if ("PENDING".equals(current.get("status"))) {
                // 모든 소유 서비스가 끝날 때까지 이메일 재가입이 예약되므로 접수 전 시작해 늦게 커밋한 감사 값도 제거한다.
                scrubAudit((String) current.get("audit_identity"), Instant.now());
            }
        });
        if (firstFailure != null)
            throw firstFailure;
        return complete;
    }

    /**
     * 해당 탈퇴 작업의 프로필 객체를 정리하고 접수 후 보호 시간이 지나면 계정 경로를 다시 검사한다.
     *
     * @param operationId Core가 접수한 탈퇴 작업 ID
     * @return 객체와 쓰기 기록이 모두 정리됐으면 true, 아직 확인할 내용이 있으면 false
     */
    public boolean cleanObjects(String operationId) {
        return cleanObjectsWithVerifiedOwners(operationId, List.of());
    }

    /** 결합 도메인의 현재 임대와 양쪽 증거를 확인한 워커에서만 호출한다. */
    boolean cleanObjectsAfterJointProof(String operationId) {
        return cleanObjectsWithVerifiedOwners(operationId, List.of("SRC:ACCOUNTBOOK", "SRC:NOVEL"));
    }

    /** 같은 임대에서 실제 증명한 소유자 목록만 기존 객체 검사에서 제외한다. */
    boolean cleanObjectsWithVerifiedOwners(String operationId, List<String> verifiedOwners) {
        var parameters = new java.util.ArrayList<Object>();
        parameters.add(operationId);
        parameters.addAll(verifiedOwners);
        String owners = """
                select count(*) from account_deletion_step where operation_id=? and step like 'SRC:%'
                  and status<>'COMPLETED'
                """;
        if (!verifiedOwners.isEmpty()) {
            owners += " and step not in ("
                    + String.join(",", java.util.Collections.nCopies(verifiedOwners.size(), "?")) + ")";
        }
        if (jdbc.queryForObject(
                    "select count(*) from account_deletion_step where operation_id=? and step='BE_DATA' and status='COMPLETED'",
                    Long.class, operationId)
                != 1 || jdbc.queryForObject(owners, Long.class, parameters.toArray()) != 0)
            return false;

        ImageStoragePort objects = storage.getIfAvailable();
        if (objects == null)
            return false;

        // 접수 저장소와 같은 JDBC 읽기로 DATETIME을 Instant로 해석해 보호 시간을 비교한다.
        ProfileCleanupTarget target = jdbc.queryForObject(
                "select user_id,requested_at from account_deletion_operation where operation_id=?",
                (row, index) -> new ProfileCleanupTarget(row.getLong("user_id"),
                        row.getTimestamp("requested_at").toInstant()), operationId);
        long userId = target.userId();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
        for (String key : jdbc.queryForList(
                     "select object_key from account_deletion_object where operation_id=? and completed=false limit 100",
                     String.class, operationId)) {
            if (System.nanoTime() >= deadline)
                return false;
            // 저장된 큐도 다시 확인한다. foreign prefix/경로 탈출은 실제 저장소에 전달하지 않는다.
            if (!ProfileObjectWriteRegistry.ownedProfileKey(userId, key))
                return false;
            objects.delete(key);
            jdbc.update(
                    "update account_deletion_object set completed=true,object_key=null where operation_id=? and object_hash=?",
                    operationId, DeletionTokens.hash(key));
        }
        if (jdbc.queryForObject("select count(*) from account_deletion_object where operation_id=? and completed=false",
                    Long.class, operationId)
                != 0)
            return false;

        // 접수 전 시작한 저장 요청의 최대 client deadline 이후 한 번 더 계정 prefix 전체를 확인한다.
        if (Instant.now().isBefore(target.requestedAtUtc().plusSeconds(45)) || System.nanoTime() >= deadline)
            return false;
        boolean empty = objects.deleteUserProfileObjects(userId);
        // 불명확한 외부 PUT은 삭제 후에도 늦게 완료될 수 있다. 객체가 지금 없다는 사실만으로 완료하지 않는다.
        long uncertain = jdbc.queryForObject(
                "select count(*) from profile_object_write where user_id=? and state<>'ACKNOWLEDGED'", Long.class,
                userId);
        if (!empty || uncertain != 0)
            return false;
        jdbc.update("delete from profile_object_write where user_id=? and state='ACKNOWLEDGED'", userId);
        return true;
    }

    private record ProfileCleanupTarget(long userId, Instant requestedAtUtc) {}

    private void cleanSupport(long userId) {
        execute("support_notification", "delete from support_notification where recipient_id=?", userId);
        execute("support_notice_dismissal", "delete from support_notice_dismissal where user_id=?", userId);
        if (table("support_inquiry")) {
            for (Long id : jdbc.queryForList("select id from support_inquiry where user_id=?", Long.class, userId)) {
                execute("support_notification",
                        "delete from support_notification where target_type='INQUIRY' and target_id=?", id);
                execute("support_reply", "update support_reply set parent_id=null where inquiry_id=?", id);
                execute("support_reply", "delete from support_reply where inquiry_id=?", id);
                jdbc.update("delete from support_inquiry where id=?", id);
            }
        }
        // 다른 문의에 남긴 답글과 공지는 tombstone 작성자를 참조하고, 개인 문의/쪽지는 제거한다.
        if (table("support_message")) {
            if (table("support_inquiry"))
                jdbc.update(
                        "update support_inquiry set related_message_id=null where related_message_id in (select id from support_message where sender_id=? or recipient_id=?)",
                        userId, userId);
            jdbc.update("delete from support_message where sender_id=? or recipient_id=?", userId, userId);
        }
    }

    // 작업이 아직 이메일을 예약하는 동안 그 주소에 해당하는 감사 기록을 기준 시각까지 익명화한다.
    private void scrubAudit(String email, Instant requestedAt) {
        if (email == null)
            return;
        // 역사적 이메일 감사 값만 변경한다. 같은 이메일의 재가입 이후 생성/수정된 데이터는 건드리지 않는다.
        Map<String, Set<String>> audit = auditColumns();
        for (String table : tables()) {
            Set<String> columns = audit.getOrDefault(table, Set.of());
            for (String field : List.of("created_by", "updated_by")) {
                String time = field.equals("created_by") ? "created_at" : "updated_at";
                // 감사 필드와 해당 시각 필드가 모두 존재하는 테이블에만 변경을 실행한다.
                if (columns.contains(field) && columns.contains(time)) {
                    jdbc.update("update `" + table + "` set " + field + "='DELETED' where " + field + "=? and " + time
                                    + "<=?",
                            email, Timestamp.from(requestedAt));
                }
            }
        }
    }

    private void execute(String table, String sql, Object... args) {
        if (table(table))
            jdbc.update(sql, args);
    }

    private boolean table(String name) {
        return tables().contains(name);
    }

    private Set<String> tables() {
        return jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Set<String>>) connection -> {
            Set<String> result = new HashSet<>();
            try (var rows = connection.getMetaData().getTables(
                         connection.getCatalog(), connection.getSchema(), "%", new String[] {"TABLE"})) {
                while (rows.next()) {
                    String name = rows.getString("TABLE_NAME").toLowerCase(Locale.ROOT);
                    if (name.matches("[a-z][a-z0-9_]*"))
                        result.add(name);
                }
            }
            return result;
        });
    }

    // 전체 스키마를 테이블마다 재조회하지 않고 한 번 읽어 감사 열 네 종류만 분류한다.
    private Map<String, Set<String>> auditColumns() {
        Set<String> fields = Set.of("created_by", "updated_by", "created_at", "updated_at");
        return jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Map<String, Set<String>>>) connection -> {
            Map<String, Set<String>> result = new HashMap<>();
            try (var rows = connection.getMetaData().getColumns(
                         connection.getCatalog(), connection.getSchema(), "%", "%")) {
                while (rows.next()) {
                    String field = rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT);
                    if (fields.contains(field)) {
                        String table = rows.getString("TABLE_NAME").toLowerCase(Locale.ROOT);
                        result.computeIfAbsent(table, ignored -> new HashSet<>()).add(field);
                    }
                }
            }
            return result;
        });
    }
}
