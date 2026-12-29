package jp.co.translacat.domain.user.deletion;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * #3996 이후 Core의 직접 처리권과 분리 소설 적용 상태를 확인한다.
 * 원격 운용에서는 Core의 부모 원장만 읽는다. 별도 공급자가 자신의 SPLIT 상태를 검증한다.
 */
@Component
@Lazy(false)
public final class NovelSuccessorReleaseGuard implements NovelRetainedOwnership, NovelHistoryPlacement,
        SmartInitializingSingleton {
    private static final String UUID = "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    private static final String REMOTE_PARENT = """
            SELECT p.id FROM novel_gate p
              JOIN novel_successor_dispatch d ON d.singleton=1
                AND BINARY d.parent_generation=BINARY p.generation
            WHERE p.id=1 AND BINARY p.generation=BINARY ?
              AND BINARY d.child_generation=BINARY ? AND BINARY d.instance_id=BINARY @@server_uuid
              AND d.state='OPEN'
              AND phase='REMOTE' AND epoch=2 AND boundary17='DELEGATED' AND physical='UNVERIFIED'
              AND owner_drained=0 AND metadata_approved=0 AND moving_session IS NULL AND moving_fence IS NULL
            """;
    private static final String BASE = """
            SELECT p.id FROM novel_gate p
              JOIN translacat_novel_legacy.move17 m ON BINARY m.parent=BINARY p.generation
              JOIN translacat_novel_legacy.tx_guard g ON g.singleton=m.singleton
            WHERE p.id=1 AND m.singleton=1 AND BINARY p.generation=BINARY ?
              AND BINARY m.generation=BINARY ? AND BINARY m.origin=BINARY p.origin
              AND BINARY m.target=BINARY @@server_uuid
              AND p.phase='REMOTE' AND p.epoch=2 AND p.boundary17='DELEGATED' AND p.physical='UNVERIFIED'
              AND p.owner_drained=0 AND p.metadata_approved=0 AND p.moving_session IS NULL AND p.moving_fence IS NULL
            """;
    // 단일 custody 설치는 업무표와 분리된 위치·정지 원장만 읽는다.
    private static final String CUSTODY_BASE = BASE.replace("translacat_novel_legacy.", "translacat_novel_custody.")
            .replace("WHERE p.id=1", """
                    JOIN translacat_novel_custody.tx_site s ON s.singleton=m.singleton
                    WHERE s.state='STOPPED' AND BINARY s.instance_id=BINARY m.target AND p.id=1""");
    private static final String RETAINED = """
              AND m.stage='HOME' AND m.sent IS NULL AND m.returned IS NULL
              AND g.phase='STOPPED' AND g.request_generation=0 AND g.live_generation=0
            """;
    private static final String HANDED_OFF = """
              AND m.stage='AWAY' AND m.sent IS NOT NULL AND m.returned IS NULL
              AND g.phase='SPLIT' AND BINARY g.policy=BINARY m.policy
              AND g.request_generation=m.request_generation AND g.live_generation=m.live_generation
            """;

    private final JdbcTemplate jdbc;
    private final ObjectProvider<NovelAccountDeletionCleanup> cleanup;
    private final String parent;
    private final String child;
    private final boolean retained;
    private final String retainedSite;
    private final boolean successorCustody;

    /**
     * 별도로 등록한 두 세대와 Go·탈퇴 설정을 받는다.
     *
     * @param jdbc Core와 두 제어 원장을 지정된 권한으로 읽는 연결
     * @param env 해당 배치의 명시적 설정
     * @param cleanup 기존 직접 처리자가 존재하는지 확인하는 공급자
     * @throws IllegalStateException 세대 또는 선택이 틀리거나 등록형 원격 운용 설정이 빠진 경우
     */
    public NovelSuccessorReleaseGuard(JdbcTemplate jdbc, Environment env,
            ObjectProvider<NovelAccountDeletionCleanup> cleanup) {
        this.jdbc = jdbc;
        this.cleanup = cleanup;
        parent = env.getProperty("novel.release.generation", "");
        child = env.getProperty("novel.release.child-generation", "");
        String local = env.getProperty("novel.gateway.legacy-cleanup-enabled");
        retained = "true".equals(local);
        retainedSite = env.getProperty("novel.release.retained-site-id", "");
        if (!retainedSite.isEmpty() && !retainedSite.matches(UUID)) {
            throw new IllegalStateException("NOVEL_SUCCESSOR_CONFIGURATION");
        }
        String custody = env.getProperty("novel.release.successor-custody", "false");
        successorCustody = "true".equals(custody);
        if (!parent.matches(UUID) || !child.matches(UUID) || parent.equals(child)
                || (!retained && !"false".equals(local))
                || (!successorCustody && !"false".equals(custody))
                || !"true".equals(env.getProperty("novel.gateway.native-enabled"))
                || !"false".equals(env.getProperty("novel.gateway.providers.enabled"))
                || !Boolean.toString(successorCustody).equals(env.getProperty("novel.settlement.enabled"))) {
            throw new IllegalStateException("NOVEL_SUCCESSOR_CONFIGURATION");
        }

        // 분리판과 완전한 등록형 전송이 명시된 경우에만 원격 운용을 시작한다.
        if (successorCustody && (retained || !env.matchesProfiles("catalog-split")
                || !"true".equals(env.getProperty("novel.settlement.core-consume.enabled"))
                || !"true".equals(env.getProperty("novel.settlement.core-consume.transport-enabled"))
                || !"true".equals(env.getProperty("novel.settlement.core-consume.custody-approval.enabled"))
                || !"true".equals(env.getProperty("account.deletion.finalization-v2.enabled")))) {
            throw new IllegalStateException("NOVEL_SUCCESSOR_CONFIGURATION");
        }

        // 기존 기동 검증 모드는 기존대로 원장 쓰기와 작업자 시작을 막는다.
        if (!retained && !successorCustody && (!"false".equals(env.getProperty("account.deletion.enabled"))
                || !"false".equals(env.getProperty("account.deletion.worker-enabled")))) {
            throw new IllegalStateException("NOVEL_SUCCESSOR_ADMISSION_HOLD");
        }
    }

    /** 실제 제어 행을 확인한 뒤 해당 Core 런타임의 직접 처리자 유무를 확인한다. */
    @Override
    public void afterSingletonsInstantiated() {
        // 원격 보류 중에도 상태 조회와 다른 앱 기능을 시작한다. 직접 처리 빈은 여전히 금지한다.
        if (!successorCustody) {
            verify(retained, false);
        }
        var existing = cleanup.getIfAvailable();
        if (retained != (existing != null)) {
            throw new IllegalStateException("NOVEL_SUCCESSOR_HANDLER");
        }
        if (existing != null) {
            existing.requireReady();
        }
    }

    /** 구 직접 처리 경로는 접수나 재시도마다 현재 배치를 확인한다. */
    @Override
    public void requireCoreOwner() {
        if (!retained) {
            throw new IllegalStateException("NOVEL_SUCCESSOR_LOCAL_FORBIDDEN");
        }
        verify(true, TransactionSynchronizationManager.isActualTransactionActive());
    }

    /** 설치 세대와 인스턴스에 결속한 두 Core 행을 조회한다. 이는 원격 소유자의 승인과 별개다. */
    @Override
    public boolean allowsRemoteHistory() {
        if (!successorCustody) {
            return false;
        }
        try {
            // 접수·승인·완료 거래와 HOLD의 갱신을 직렬화한다. 외부 요청은 이 잠금 밖에서 수행한다.
            String lock = TransactionSynchronizationManager.isActualTransactionActive() ? " FOR SHARE" : "";
            return jdbc.queryForList(REMOTE_PARENT + lock, Integer.class, parent, child).equals(java.util.List.of(1));
        } catch (DataAccessException unavailable) {
            return false;
        }
    }

    // 동시 이동은 짧은 SQL 거래와 직렬화한다. 외부 객체 호출 동안에는 잠금을 잡지 않는다.
    private void verify(boolean local, boolean lock) {
        String predicate = local ? RETAINED : HANDED_OFF;
        try {
            // MySQL의 잠금절은 집계가 아닌 실제 행에 적용한다.
            boolean custodyLocal = local && !retainedSite.isEmpty();
            String base = custodyLocal ? CUSTODY_BASE : BASE;
            String site = custodyLocal ? " AND BINARY s.site_id=BINARY ?" : "";
            String query = base + predicate + site + (lock ? " FOR SHARE" : "");
            Object[] bindings = custodyLocal ? new Object[]{parent, child, retainedSite}
                    : new Object[]{parent, child};
            if (jdbc.queryForList(query, Integer.class, bindings).size() != 1) {
                throw new IllegalStateException("NOVEL_SUCCESSOR_STATE");
            }
        } catch (DataAccessException failure) {
            throw new IllegalStateException("NOVEL_SUCCESSOR_ACCESS", failure);
        }
    }
}
