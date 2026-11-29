package jp.co.translacat.domain.documenttranslation;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 공유 DB의 탈퇴 상태에서만 전용 프로세스가 소유하는 파일 정리를 시작한다. */
final class DocumentWorkspaceDeletionWorker {

    private final JdbcTemplate jdbc;
    private final DocumentAccountCleanup cleanup;

    // DB는 계정 소유권과 탈퇴 상태를 제공하며 파일 경로를 전달하지 않는다.
    DocumentWorkspaceDeletionWorker(JdbcTemplate jdbc, DocumentAccountCleanup cleanup) {
        this.jdbc = jdbc;
        this.cleanup = cleanup;
    }

    // 일반 BE의 기존 탈퇴 작업이 참조를 확인할 수 있도록 파일 회수만 수행한다.
    @Scheduled(fixedDelay = 5_000, initialDelay = 5_000)
    void reapDeletionWorkspaces() throws IOException {
        List<Long> owners = jdbc.queryForList("""
                SELECT DISTINCT job.owner_id FROM document_translation_job job
                JOIN `user` account ON account.id=job.owner_id
                WHERE account.account_state IN ('DELETION_PENDING','DELETED')
                  AND job.input_key=CONCAT('ephemeral-', job.id)
                ORDER BY job.owner_id LIMIT 8
                """, Long.class);

        // 한 번의 회수가 파일 작업 스케줄을 오래 막지 않도록 전체 실행 시간을 제한한다.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        for (long owner : owners) {
            if (System.nanoTime() >= deadline) {
                return;
            }
            cleanup.fenceJobs(owner);
            cleanup.discardTransient(owner, deadline);
        }
    }
}
