-- 두 도메인 접수에서 같은 작업의 Archive 세대와 완전한 단계 목록을 고정한다.
-- 기존 Core·가계부·소설 마이그레이션 이후에만 적용하며 종전 작업은 NULL을 유지한다.
ALTER TABLE account_deletion_operation
    ADD COLUMN joint_book_generation VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN joint_step_digest CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN joint_book_evidence CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD CONSTRAINT chk_core_joint_binding CHECK (
        (joint_book_generation IS NULL AND joint_step_digest IS NULL AND joint_book_evidence IS NULL)
        OR (joint_book_generation IS NOT NULL AND joint_step_digest IS NOT NULL
            AND novel_acceptance IS NOT NULL AND novel_authority IS NOT NULL)
    );
