package jp.co.translacat.domain.screentranslation;

import jp.co.translacat.domain.user.deletion.AccountDataLifecycleAccess;
import jp.co.translacat.domain.user.deletion.AccountDeletionDomainCleanup;
import jp.co.translacat.domain.user.deletion.AccountDeletionStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 카메라 퇴역과 화면 번역 중지 후에도 접수된 삭제 의무를 단독으로 유지한다. */
@Component
@ConditionalOnProperty(prefix = "translacat.screen-ai", name = "cleanup-enabled", havingValue = "true")
final class ScreenUsageCleanup implements AccountDeletionDomainCleanup {
    private final JdbcTemplate jdbc;
    private final AccountDataLifecycleAccess accounts;
    private final TransactionTemplate transactions;

    // 화면 번역의 활성화나 유료 AI 연결을 요구하지 않는다.
    ScreenUsageCleanup(JdbcTemplate jdbc, AccountDataLifecycleAccess accounts, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.transactions = new TransactionTemplate(manager);
    }

    @Override
    public String domain() {
        return "SCREEN_TRANSLATION";
    }

    @Override
    public void requireReady() {
        jdbc.queryForList("select owner_id, request_id, started_ms, requested_chars, charged_chars "
                + "from screen_translation_usage where 1=0");
    }

    @Override
    public boolean clean(AccountDeletionStore.Operation operation) {
        return Boolean.TRUE.equals(transactions.execute(status -> {
            // 활성 계정과 탈퇴 접수의 경합을 정산 때와 같은 계정 행에서 직렬화한다.
            long owner = operation.userId();
            if (!accounts.lockDeletionAccepted(owner)) {
                return false;
            }

            jdbc.update("delete from screen_translation_usage where owner_id=?", owner);
            return true;
        }));
    }
}
