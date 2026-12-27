package jp.co.translacat.domain.user.deletion;

import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Core의 보관 권한과 접수·임대 상태를 일치시켜 감사 전용 작업의 생략이나 세대 교체를 거부한다. */
@Component
final class AuditArchiveLifecycle {
    private static final String BINDING = "account_deletion_audit_archive_binding";
    private static final String TASK = "account_deletion_audit_archive_task";
    private final JdbcTemplate jdbc;
    private final AccountDeletionStore store;
    private final TransactionTemplate tx;
    private final EnumMap<AuditArchiveScope, AuditArchiveClient> clients = new EnumMap<>(AuditArchiveScope.class);

    /** 시작 시 설정 형식·방향 분리를 확인하며 DB 전환이나 원격 호출을 시작하지 않는다. */
    AuditArchiveLifecycle(JdbcTemplate jdbc, AccountDeletionStore store, PlatformTransactionManager manager,
            Environment environment) {
        this.jdbc = jdbc;
        this.store = store;
        this.tx = new TransactionTemplate(manager);
        for (AuditArchiveScope scope : AuditArchiveScope.values()) {
            String prefix = "translacat.archive." + scope.domain + ".";
            String enabled = environment.getProperty(prefix + "enabled", "false");
            String origin = environment.getProperty(prefix + "origin");
            String key = environment.getProperty(prefix + "key");
            String generation = environment.getProperty(prefix + "generation");
            if ("false".equals(enabled) && origin == null && key == null && generation == null) {
                continue;
            }
            if (!"true".equals(enabled) || !scope.generation.equals(generation) || origin == null || key == null) {
                throw new IllegalStateException("Incomplete or invalid audit archive configuration");
            }

            // 대상을 함께 실행해도 자격 또는 포트가 섞일 수 없는지 먼저 확인한다.
            var client = new AuditArchiveClient(scope, origin, key);
            boolean sharesImage = "true".equalsIgnoreCase(environment.getProperty("translacat.archive.image.enabled"))
                    && client.conflicts(environment.getProperty("translacat.archive.image.origin"),
                            environment.getProperty("translacat.archive.image.key"));
            if (sharesImage || clients.values().stream().anyMatch(existing -> existing.conflicts(origin, key))) {
                throw new IllegalStateException("Audit archives require separate loopback ports and keys");
            }
            clients.put(scope, client);
        }
    }

    /** 계정 변경 전에 등록 목록·실제 카탈로그 및 모든 등록된 원격 준비 상태를 확인한다. */
    void requireReady() {
        for (AuditArchiveScope scope : route(false, catalogTables()).keySet()) {
            clients.get(scope).requireReady();
        }
    }

    /** 계정 탈퇴 접수 트랜잭션과 같은 단위로 단계와 세대를 영속한다. */
    void register(String operationId, Instant now) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Audit archive registration requires the acceptance transaction");
        }
        for (var binding : route(true, catalogTables()).entrySet()) {
            String step = binding.getKey().step;
            store.addRequiredSteps(operationId, List.of(step), now);
            jdbc.update("""
                    insert into account_deletion_audit_archive_task (operation_id,step,generation)
                    values (?,?,?)
                    """, operationId, step, binding.getValue());
        }
    }

    /** 유효한 임대에서 처리 경계를 한 번 저장하고, DB 잠금을 해제한 뒤 동일 요청을 재전송한다. */
    boolean clean(String step, AccountDeletionStore.Operation operation, String leaseId) {
        var scope = AuditArchiveScope.forStep(step).orElseThrow(AccountDeletionRemoteClients::unavailable);
        var client = clients.get(scope);
        if (client == null || !Collections.disjoint(scope.tables, catalogTables())) {
            return false;
        }
        Prepared request = tx.execute(status -> prepare(scope, operation, leaseId));
        return request != null && client.clean(request.operation(), request.cutoff());
    }

    /** 활성 세대의 task나 단계가 빠진 복원 원장은 실행하지 않는다. */
    boolean canProcess(String operationId) {
        return matchesRecordedSteps(operationId, false);
    }

    /** 활성 세대별 영속 작업과 완료한 단계가 모두 맞을 때만 Core 최종 완료를 허용한다. */
    boolean canComplete(String operationId) {
        return matchesRecordedSteps(operationId, true);
    }

    // 전환 경계는 미완료 0건이다. 남은 PENDING에는 현재 활성 세대별 접수 기록이 반드시 있어야 한다.
    private boolean matchesRecordedSteps(String id, boolean mustBeComplete) {
        try {
            Set<String> catalog = catalogTables();
            var expected = route(false, catalog);
            if (!catalog.contains(TASK)) {
                return expected.isEmpty();
            }
            var byStep = new HashMap<String, RecordedStep>();
            jdbc.query("""
                    select t.step,t.generation,s.status from account_deletion_audit_archive_task t
                    left join account_deletion_step s on s.operation_id=t.operation_id and s.step=t.step
                    where t.operation_id=?
                    """, row -> {
                byStep.put(row.getString("step"),
                        new RecordedStep(row.getString("generation"), row.getString("status")));
            }, id);
            if (expected.size() != byStep.size()) {
                return false;
            }
            return expected.entrySet().stream().allMatch(entry -> {
                var step = byStep.get(entry.getKey().step);
                return step != null && entry.getValue().equals(step.generation())
                        && (mustBeComplete ? "COMPLETED".equals(step.status())
                                : step.status() != null && List.of("PENDING", "RUNNING", "COMPLETED").contains(step.status()));
            });
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    // 신규 작업에서만 지역 원본과 위임 세대 중 현재 책임지는 하나를 확정한다.
    private EnumMap<AuditArchiveScope, String> route(boolean lock, Set<String> catalog) {
        var routed = new EnumMap<AuditArchiveScope, String>(AuditArchiveScope.class);
        if (!catalog.contains(BINDING) && !catalog.contains(TASK) && clients.isEmpty()) {
            return routed;
        }
        if (!catalog.contains(BINDING) || !catalog.contains(TASK)) {
            throw AccountDeletionRemoteClients.unavailable();
        }
        checkMysqlSchema();

        var bindings = new HashMap<String, String>();
        jdbc.query("select domain,generation from " + BINDING + (lock ? " for update" : ""),
                row -> { bindings.put(row.getString("domain"), row.getString("generation")); });
        if (bindings.size() != AuditArchiveScope.values().length) {
            throw AccountDeletionRemoteClients.unavailable();
        }
        for (AuditArchiveScope scope : AuditArchiveScope.values()) {
            if (!bindings.containsKey(scope.domain)) {
                throw AccountDeletionRemoteClients.unavailable();
            }
            String generation = bindings.get(scope.domain);
            if (generation == null && !clients.containsKey(scope) && catalog.containsAll(scope.tables)) {
                continue;
            }
            if (!scope.generation.equals(generation) || !clients.containsKey(scope)
                    || !Collections.disjoint(scope.tables, catalog)) {
                throw AccountDeletionRemoteClients.unavailable();
            }
            routed.put(scope, generation);
        }
        return routed;
    }

    // 유효한 접수·임대·세대를 다시 확인하고 기존 Core 방식과 같은 처리 시각을 한 번만 고정한다.
    private Prepared prepare(AuditArchiveScope scope, AccountDeletionStore.Operation original, String leaseId) {
        String id = original.operationId();
        var operation = store.operation(id, true).orElse(null);
        if (operation == null || !"PENDING".equals(operation.status()) || operation.userId() != original.userId()
                || operation.auditIdentity() == null || operation.auditIdentity().isBlank()) {
            return null;
        }
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        if (jdbc.queryForObject("""
                select count(*) from account_deletion_step
                where operation_id=? and step=? and status='RUNNING' and lease_id=? and next_attempt_at>?
                """, Long.class, id, scope.step, leaseId, Timestamp.from(now)) != 1) {
            return null;
        }

        String active = jdbc.query("select generation from " + BINDING + " where domain=?",
                rows -> rows.next() ? rows.getString(1) : null, scope.domain);
        if (!scope.generation.equals(active)) {
            return null;
        }
        StoredTask task = jdbc.query("""
                select generation,audit_cutoff_at from account_deletion_audit_archive_task
                where operation_id=? and step=? for update
                """, rows -> {
            if (!rows.next()) {
                return null;
            }
            LocalDateTime cutoff = rows.getObject("audit_cutoff_at", LocalDateTime.class);
            return new StoredTask(rows.getString("generation"),
                    cutoff == null ? null : cutoff.toInstant(ZoneOffset.UTC));
        }, id, scope.step);
        if (task == null || !active.equals(task.generation()) || now.isBefore(operation.requestedAtUtc())) {
            return null;
        }
        if (task.cutoff() != null) {
            return new Prepared(operation, task.cutoff());
        }

        int saved = jdbc.update("""
                update account_deletion_audit_archive_task set audit_cutoff_at=?
                where operation_id=? and step=? and generation=? and audit_cutoff_at is null
                """, LocalDateTime.ofInstant(now, ZoneOffset.UTC), id, scope.step, active);
        return saved == 1 ? new Prepared(operation, now) : null;
    }

    // 기존 Core 감사 열거와 동일한 현재 JDBC 카탈로그의 기본표만 검사한다.
    private Set<String> catalogTables() {
        return jdbc.execute((ConnectionCallback<Set<String>>) connection -> {
            var names = new HashSet<String>();
            try (var rows = connection.getMetaData().getTables(
                    connection.getCatalog(), connection.getSchema(), "%", new String[] {"TABLE"})) {
                while (rows.next()) {
                    names.add(rows.getString("TABLE_NAME").toLowerCase(Locale.ROOT));
                }
            }
            return names;
        });
    }

    // MySQL은 카탈로그 기본 collation이 다를 수 있다. 기존 부모 및 위임 표의 실제 정의를 확인한다.
    private void checkMysqlSchema() {
        boolean mysql = Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) connection ->
                "MySQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())));
        if (!mysql) {
            return;
        }
        long columns = jdbc.queryForObject("""
                select count(*) from information_schema.columns where table_schema=database() and (
                    (table_name in ('account_deletion_operation','account_deletion_step',
                                    'account_deletion_audit_archive_task')
                     and column_name='operation_id' and data_type='varchar' and character_maximum_length=36
                     and collation_name='utf8mb4_bin' and is_nullable='NO')
                 or (table_name in ('account_deletion_step','account_deletion_audit_archive_task')
                     and column_name='step' and data_type='varchar' and character_maximum_length=24
                     and collation_name='utf8mb4_bin' and is_nullable='NO')
                 or (table_name='account_deletion_operation' and column_name='audit_identity'
                     and data_type='varchar' and character_maximum_length=320 and is_nullable='YES')
                 or (table_name in ('account_deletion_audit_archive_binding','account_deletion_audit_archive_task')
                     and column_name='generation' and data_type='varchar' and character_maximum_length=40
                     and collation_name='utf8mb4_bin' and
                         ((table_name='account_deletion_audit_archive_binding' and is_nullable='YES')
                       or (table_name='account_deletion_audit_archive_task' and is_nullable='NO')))
                 or (table_name='account_deletion_audit_archive_binding' and column_name='domain'
                     and data_type='varchar' and character_maximum_length=12
                     and collation_name='utf8mb4_bin' and is_nullable='NO')
                 or (table_name='account_deletion_audit_archive_task' and column_name='audit_cutoff_at'
                     and data_type='datetime' and datetime_precision=6 and is_nullable='YES')
                )
                """, Long.class);
        long ownColumns = jdbc.queryForObject("""
                select count(*) from information_schema.columns where table_schema=database()
                and table_name in ('account_deletion_audit_archive_binding','account_deletion_audit_archive_task')
                """, Long.class);
        long parentFk = jdbc.queryForObject("""
                select count(*) from information_schema.key_column_usage where table_schema=database()
                and table_name='account_deletion_audit_archive_task' and column_name='operation_id'
                and referenced_table_schema=database() and referenced_table_name='account_deletion_operation'
                and referenced_column_name='operation_id'
                """, Long.class);
        if (columns != 10 || ownColumns != 6 || parentFk != 1) {
            throw AccountDeletionRemoteClients.unavailable();
        }
    }

    private record StoredTask(String generation, Instant cutoff) {}

    private record RecordedStep(String generation, String status) {}

    private record Prepared(AccountDeletionStore.Operation operation, Instant cutoff) {}
}
